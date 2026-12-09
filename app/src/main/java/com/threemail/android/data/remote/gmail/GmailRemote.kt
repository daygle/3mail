package com.threemail.android.data.remote.gmail

import android.util.Base64
import com.google.api.client.googleapis.batch.json.JsonBatchCallback
import com.google.api.client.googleapis.extensions.android.gms.auth.UserRecoverableAuthIOException
import com.google.api.client.googleapis.json.GoogleJsonError
import com.google.api.client.http.HttpHeaders
import com.google.api.services.gmail.Gmail
import com.google.api.services.gmail.model.BatchDeleteMessagesRequest
import com.google.api.services.gmail.model.Draft
import com.google.api.services.gmail.model.Label
import com.google.api.services.gmail.model.MessagePart
import com.google.api.services.gmail.model.ModifyMessageRequest
import com.threemail.android.data.remote.CidImages
import com.threemail.android.data.remote.MailRemote
import com.threemail.android.data.remote.MessageBody
import com.threemail.android.data.remote.RemoteCapabilities
import com.threemail.android.data.remote.MimeBuilder
import com.threemail.android.data.remote.OutgoingMessage
import com.threemail.android.data.remote.RemoteFetch
import com.threemail.android.domain.model.Account
import com.threemail.android.domain.model.Attachment
import com.threemail.android.domain.model.EmailAddress
import com.threemail.android.domain.model.FolderType
import com.threemail.android.domain.model.MailFolder
import com.threemail.android.domain.model.MailMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import javax.mail.internet.InternetAddress
import com.google.api.services.gmail.model.Message as GmailMessage

/**
 * [MailRemote] backed by the native Gmail REST API. Unlike the IMAP path this
 * gives real Gmail labels (as folders) and server-side thread ids, and performs
 * read/star/delete/move as label mutations.
 */
class GmailRemote(
    private val account: Account,
    private val apiClient: GmailApiClient
) : MailRemote {

    companion object {
        private const val USER = "me"
        private val METADATA_HEADERS = listOf("Subject", "From", "To", "Cc", "Date", "Message-ID")

        /** Gmail recommends at most 50 calls per batch request. */
        private const val BATCH_SIZE = 50
        private const val LIST_PAGE_SIZE = 500L
        /** Upper bound on ids listed for one incremental fetch. */
        private const val MAX_INCREMENTAL_REFS = 5_000

        /**
         * The label mutation behind [move]. Gmail has no archive label, so an
         * ARCHIVE/ALL_MAIL target means "remove the source label" (INBOX) and
         * nothing else - adding a label id there is rejected by the API, which
         * is what previously left archiving falling back to trash(). Extracted
         * so the archive-vs-trash wire shape is unit-testable without a live
         * Gmail service.
         */
        internal fun moveRequest(from: MailFolder, to: MailFolder): ModifyMessageRequest =
            ModifyMessageRequest().apply {
                if (to.type == FolderType.ARCHIVE || to.type == FolderType.ALL_MAIL) {
                    removeLabelIds = listOf(from.serverId)
                } else {
                    addLabelIds = listOf(to.serverId)
                    removeLabelIds = listOf(from.serverId)
                }
            }
    }

    private fun service(): Gmail = apiClient.buildService(account)

    private suspend fun <T> gmail(block: (Gmail) -> T): Result<T> = withContext(Dispatchers.IO) {
        try {
            Result.success(block(service()))
        } catch (e: UserRecoverableAuthIOException) {
            throw RecoverableAuthException(e.intent, "Google consent required for mail access")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Gmail authenticates via OAuth XOAUTH2 against the REST API - it never
     * goes through IMAP, so there is no CAPABILITY list to read here. We
     * return success with an empty capabilities list to signal "no IMAP
     * TLS upgrade possible" without making the upstream caller's
     * auto-upgrade logic Gmail-aware.
     */
    override suspend fun testConnection(): Result<RemoteCapabilities> =
        gmail { it.users().getProfile(USER).execute() }.map { RemoteCapabilities(emptyList()) }

    override suspend fun fetchFolders(): Result<List<MailFolder>> = gmail { svc ->
        val labels = svc.users().labels().list(USER).execute().labels ?: emptyList<Label>()
        labels.map { label ->
            MailFolder(
                accountId = account.id,
                serverId = label.id,
                name = displayName(label),
                type = labelType(label.id)
            )
        }
    }

    override suspend fun fetchMessages(folder: MailFolder, sinceCursor: Long, limit: Int): Result<RemoteFetch> =
        gmail { svc ->
            val refs = if (sinceCursor <= 0) {
                // Initial sync: the newest `limit` messages are the window.
                svc.users().messages().list(USER)
                    .setLabelIds(listOf(folder.serverId))
                    .setMaxResults(limit.toLong())
                    .execute().messages.orEmpty()
            } else {
                // Incremental: list (newest first) everything after the
                // cursor and keep the OLDEST `limit`. Taking the newest page
                // and advancing the cursor past it would skip the rest of a
                // larger backlog forever; this way the next sync continues.
                val all = mutableListOf<GmailMessage>()
                var pageToken: String? = null
                do {
                    val page = svc.users().messages().list(USER)
                        .setLabelIds(listOf(folder.serverId))
                        .setQ("after:${sinceCursor / 1000}")
                        .setMaxResults(LIST_PAGE_SIZE)
                        .setPageToken(pageToken)
                        .execute()
                    all += page.messages.orEmpty()
                    pageToken = page.nextPageToken
                } while (pageToken != null && all.size < MAX_INCREMENTAL_REFS)
                all.takeLast(limit)
            }
            val messages = fetchMetadata(svc, refs.map { it.id })
                .mapNotNull { runCatching { toHeaderMessage(it) }.getOrNull() }
            val nextCursor = messages.maxOfOrNull { it.date } ?: sinceCursor
            RemoteFetch(messages, nextCursor)
        }

    /** Gmail's q parameter searches the complete mailbox, including mail not cached locally. */
    override suspend fun search(query: String, folders: List<MailFolder>, limit: Int): Result<List<MailMessage>> =
        gmail { svc ->
            val request = svc.users().messages().list(USER)
                .setMaxResults(limit.toLong())
            request.q = query.trim()
            val refs = request.execute().messages ?: emptyList<GmailMessage>()
            fetchMetadata(svc, refs.map { it.id }).mapNotNull { full ->
                runCatching {
                    val preferredFolder = folders.firstOrNull { folder ->
                        full.labelIds?.contains(folder.serverId) == true
                    }
                    // Prefer an actual local label, but retain a stable
                    // fallback folder for provider results whose labels are
                    // system-only or not present in the local cache yet.
                    val fallbackFolder = folders.firstOrNull { it.type == FolderType.INBOX }
                    toHeaderMessage(full).copy(folderId = preferredFolder?.id ?: fallbackFolder?.id ?: 0L)
                }.getOrNull()
            }
        }

    override suspend fun createFolder(parentServerId: String?, name: String): Result<MailFolder> =
        gmail { svc ->
            val fullName = if (parentServerId.isNullOrBlank()) name.trim()
            else {
                // Gmail nested labels use '/' in their display name. The
                // parentServerId is already the label id, so resolve it first.
                val parent = svc.users().labels().get(USER, parentServerId).execute()
                "${parent.name}/$name"
            }
            val created = svc.users().labels().create(
                USER,
                Label().setName(fullName).setType("user")
            ).execute()
            MailFolder(
                accountId = account.id,
                serverId = created.id,
                name = created.name ?: fullName.substringAfterLast('/'),
                type = FolderType.CUSTOM
            )
        }

    override suspend fun fetchBody(folder: MailFolder, message: MailMessage): Result<MessageBody> = gmail { svc ->
        val full = svc.users().messages().get(USER, message.remoteId).setFormat("full").execute()
        val html = StringBuilder()
        val plain = StringBuilder()
        val attachments = mutableListOf<Attachment>()
        full.payload?.let { collect(it, html, plain, attachments) }
        val htmlText = html.toString().takeIf { it.isNotBlank() }
        MessageBody(
            html = htmlText?.let { text ->
                CidImages.inline(text, full.payload?.let { inlineImages(svc, message.remoteId, it, text) }.orEmpty())
            },
            plain = plain.toString().takeIf { it.isNotBlank() },
            attachments = attachments
        )
    }

    override suspend fun fetchRawHeaders(folder: MailFolder, message: MailMessage): Result<String> = gmail { svc ->
        val meta = svc.users().messages().get(USER, message.remoteId).setFormat("metadata").execute()
        meta.payload?.headers
            ?.joinToString("\r\n") { "${it.name}: ${it.value}" }
            ?: ""
    }

    override suspend fun setSeen(folder: MailFolder, message: MailMessage, seen: Boolean): Result<Unit> =
        gmail { svc ->
            val req = ModifyMessageRequest().apply {
                if (seen) removeLabelIds = listOf("UNREAD") else addLabelIds = listOf("UNREAD")
            }
            svc.users().messages().modify(USER, message.remoteId, req).execute()
        }.map { }

    override suspend fun setFlagged(folder: MailFolder, message: MailMessage, flagged: Boolean): Result<Unit> =
        gmail { svc ->
            val req = ModifyMessageRequest().apply {
                if (flagged) addLabelIds = listOf("STARRED") else removeLabelIds = listOf("STARRED")
            }
            svc.users().messages().modify(USER, message.remoteId, req).execute()
        }.map { }

    override suspend fun delete(folder: MailFolder, message: MailMessage, trash: MailFolder?): Result<Unit> =
        gmail { svc ->
            if (folder.type == FolderType.TRASH || trash == null) {
                // Permanent delete (also used when emptying trash).
                svc.users().messages().delete(USER, message.remoteId).execute()
            } else {
                svc.users().messages().trash(USER, message.remoteId).execute()
            }
        }.map { }

    /**
     * Gmail label ids (e.g. "TRASH") are not IMAP mailbox names, so emptying
     * trash must go through the REST API: list the label's ids page by page
     * and permanently remove them with `batchDelete` (max 1000 ids a call).
     */
    override suspend fun emptyFolder(folder: MailFolder): Result<Int> = gmail { svc ->
        val ids = mutableListOf<String>()
        var pageToken: String? = null
        do {
            val page = svc.users().messages().list(USER)
                .setLabelIds(listOf(folder.serverId))
                .setIncludeSpamTrash(true)
                .setMaxResults(500L)
                .setPageToken(pageToken)
                .execute()
            page.messages?.mapNotNullTo(ids) { it.id }
            pageToken = page.nextPageToken
        } while (pageToken != null)
        ids.chunked(1000).forEach { chunk ->
            svc.users().messages().batchDelete(USER, BatchDeleteMessagesRequest().setIds(chunk)).execute()
        }
        ids.size
    }

    override suspend fun move(from: MailFolder, message: MailMessage, to: MailFolder): Result<Unit> =
        gmail { svc ->
            svc.users().messages().modify(USER, message.remoteId, moveRequest(from, to)).execute()
        }.map { }

    override suspend fun downloadAttachment(
        folder: MailFolder,
        message: MailMessage,
        attachment: Attachment,
        dest: File
    ): Result<File> = gmail { svc ->
        val attachmentId = attachment.remoteId ?: throw IllegalStateException("Missing attachment id")
        val body = svc.users().messages().attachments().get(USER, message.remoteId, attachmentId).execute()
        val bytes = Base64.decode(body.data, Base64.URL_SAFE or Base64.NO_WRAP)
        dest.parentFile?.mkdirs()
        dest.outputStream().use { it.write(bytes) }
        dest
    }

    override suspend fun send(message: OutgoingMessage): Result<Unit> = gmail { svc ->
        svc.users().messages().send(USER, GmailMessage().setRaw(rawOf(message))).execute()
    }.map { }

    override suspend fun sendRaw(messageBytes: ByteArray): Result<Unit> = gmail { svc ->
        val raw = android.util.Base64.encodeToString(
            messageBytes,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )
        svc.users().messages().send(USER, GmailMessage().setRaw(raw)).execute()
    }.map { }

    override suspend fun appendDraft(draftsFolder: MailFolder, message: OutgoingMessage): Result<Unit> = gmail { svc ->
        val draft = Draft().setMessage(GmailMessage().setRaw(rawOf(message)))
        svc.users().drafts().create(USER, draft).execute()
    }.map { }

    // region helpers

    /**
     * Metadata for [ids] via Gmail batch requests ([BATCH_SIZE] per HTTP
     * round-trip) instead of one `messages.get` call each. Keeps [ids]'
     * order; a message that fails individually (e.g. deleted meanwhile) is
     * skipped, as before.
     */
    private fun fetchMetadata(svc: Gmail, ids: List<String>): List<GmailMessage> {
        val results = arrayOfNulls<GmailMessage>(ids.size)
        ids.indices.chunked(BATCH_SIZE).forEach { chunk ->
            val batch = svc.batch()
            chunk.forEach { index ->
                svc.users().messages().get(USER, ids[index])
                    .setFormat("metadata")
                    .setMetadataHeaders(METADATA_HEADERS)
                    .queue(batch, object : JsonBatchCallback<GmailMessage>() {
                        override fun onSuccess(message: GmailMessage, responseHeaders: HttpHeaders) {
                            results[index] = message
                        }

                        override fun onFailure(error: GoogleJsonError, responseHeaders: HttpHeaders) = Unit
                    })
            }
            batch.execute()
        }
        return results.filterNotNull()
    }

    private fun rawOf(message: OutgoingMessage): String {
        val mime = MimeBuilder.build(account.email, account.displayName, message)
        val out = ByteArrayOutputStream()
        mime.writeTo(out)
        return Base64.encodeToString(out.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun toHeaderMessage(msg: GmailMessage): MailMessage {
        val headers = msg.payload?.headers.orEmpty().associate { it.name.lowercase() to it.value }
        val labelIds = msg.labelIds ?: emptyList()
        return MailMessage(
            accountId = account.id,
            folderId = 0,
            messageId = headers["message-id"] ?: msg.id,
            threadId = msg.threadId,
            subject = headers["subject"] ?: "(no subject)",
            from = parseAddresses(headers["from"]),
            to = parseAddresses(headers["to"]),
            cc = parseAddresses(headers["cc"]),
            date = msg.internalDate ?: System.currentTimeMillis(),
            bodyPreview = msg.snippet.orEmpty(),
            isRead = !labelIds.contains("UNREAD"),
            isStarred = labelIds.contains("STARRED"),
            isDraft = labelIds.contains("DRAFT"),
            remoteId = msg.id
        )
    }

    private fun collect(
        part: MessagePart,
        html: StringBuilder,
        plain: StringBuilder,
        attachments: MutableList<Attachment>
    ) {
        val filename = part.filename
        val mimeType = part.mimeType.orEmpty()
        when {
            !filename.isNullOrBlank() -> {
                val attachmentId = part.body?.attachmentId
                attachments.add(
                    Attachment(
                        fileName = filename,
                        mimeType = mimeType.substringBefore(";").ifBlank { "application/octet-stream" },
                        size = part.body?.size?.toLong() ?: 0L,
                        remoteId = attachmentId
                    )
                )
            }
            mimeType == "text/html" -> part.body?.data?.let { html.append(decode(it)) }
            mimeType == "text/plain" -> part.body?.data?.let { plain.append(decode(it)) }
            part.parts != null -> part.parts.forEach { collect(it, html, plain, attachments) }
        }
    }

    /**
     * Data URIs for the inline image parts [html] references by `cid:`. Gmail
     * only ships small part bodies inline; larger ones are fetched through
     * `messages.attachments.get`, within [CidImages]'s size budget.
     */
    private fun inlineImages(svc: Gmail, messageId: String, payload: MessagePart, html: String): Map<String, String> {
        val referenced = CidImages.referencedIds(html)
        if (referenced.isEmpty()) return emptyMap()
        val budget = CidImages.Budget()
        val result = mutableMapOf<String, String>()
        fun walk(part: MessagePart) {
            part.parts?.forEach(::walk)
            val mimeType = part.mimeType.orEmpty()
            if (!mimeType.startsWith("image/", ignoreCase = true)) return
            val contentId = part.headers.orEmpty()
                .firstOrNull { it.name.equals("Content-ID", ignoreCase = true) }?.value ?: return
            val id = CidImages.normalizeId(contentId)
            if (id !in referenced || id in result) return
            val declaredSize = part.body?.size ?: 0
            if (declaredSize > CidImages.MAX_IMAGE_BYTES) return
            runCatching {
                val encoded = part.body?.data
                    ?: part.body?.attachmentId?.let { attachmentId ->
                        svc.users().messages().attachments().get(USER, messageId, attachmentId).execute().data
                    }
                    ?: return@runCatching
                val bytes = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP)
                val uri = CidImages.dataUri(mimeType, bytes) ?: return@runCatching
                if (budget.take(bytes.size)) result[id] = uri
            }
        }
        walk(payload)
        return result
    }

    private fun decode(data: String): String =
        runCatching { String(Base64.decode(data, Base64.URL_SAFE or Base64.NO_WRAP)) }.getOrDefault("")

    private fun parseAddresses(header: String?): List<EmailAddress> {
        if (header.isNullOrBlank()) return emptyList()
        return runCatching {
            InternetAddress.parse(header, false).map {
                EmailAddress(name = it.personal ?: "", address = it.address ?: it.toString())
            }
        }.getOrDefault(emptyList())
    }

    private fun displayName(label: Label): String {
        val name = label.name ?: label.id
        // System labels come back upper-cased (e.g. "INBOX"); title-case them.
        return if (label.id == name && name == name.uppercase()) {
            name.lowercase().replaceFirstChar { it.uppercase() }
        } else name
    }

    private fun labelType(labelId: String): FolderType = when (labelId.uppercase()) {
        "INBOX" -> FolderType.INBOX
        "SENT" -> FolderType.SENT
        "DRAFT" -> FolderType.DRAFTS
        "TRASH" -> FolderType.TRASH
        "SPAM" -> FolderType.SPAM
        "STARRED" -> FolderType.STARRED
        "IMPORTANT" -> FolderType.IMPORTANT
        "ALL_MAIL" -> FolderType.ALL_MAIL
        else -> FolderType.CUSTOM
    }

    // endregion
}
