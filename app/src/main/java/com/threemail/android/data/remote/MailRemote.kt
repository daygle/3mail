package com.threemail.android.data.remote

import com.threemail.android.domain.model.Attachment
import com.threemail.android.domain.model.MailFolder
import com.threemail.android.domain.model.MailMessage
import java.io.File

/**
 * Provider-agnostic mail operations. Implemented by [com.threemail.android.data.remote.imap.ImapRemote]
 * for IMAP/SMTP accounts and [com.threemail.android.data.remote.gmail.GmailRemote] for Gmail
 * accounts (native Gmail REST API). Call sites work against this interface so the
 * rest of the app never branches on account type.
 *
 * The [sinceCursor] passed to [fetchMessages] is a monotonic value each provider
 * defines for itself (IMAP: highest UID; Gmail: latest internalDate in millis) and
 * round-trips through [RemoteFetch.nextCursor].
 */
interface MailRemote {

    /**
     * Probe the account's mail server. Returns the parsed CAPABILITY list
     * alongside a connect-success / connect-failure signal so callers can
     * honor opportunistic TLS upgrades (e.g. [com.threemail.android.ui.screens.account.AddAccountViewModel]
     * auto-bumps Security.NONE -> Security.STARTTLS when STARTTLS is in
     * the banner).
     *
     * Result.success is returned iff the connect handshake itself succeeded;
     * the inner `capabilities` list may still be empty when the server did
     * not advertise its capabilities.
     */
    suspend fun testConnection(): Result<RemoteCapabilities>

    suspend fun fetchFolders(): Result<List<MailFolder>>

    suspend fun fetchMessages(folder: MailFolder, sinceCursor: Long, limit: Int): Result<RemoteFetch>

    /**
     * Search the provider rather than only the local Room cache. Implementations
     * should preserve the supplied folder id on returned messages so a result
     * can be opened immediately even when it was not previously cached.
     */
    suspend fun search(query: String, folders: List<MailFolder>, limit: Int = 100): Result<List<MailMessage>> =
        Result.failure(UnsupportedOperationException("Server-side search is unavailable for this account type"))

    /**
     * Given the provider ids ([cachedUids] - IMAP UIDs) currently cached
     * locally for [folder], return the subset that STILL EXIST on the server.
     * Sync deletes the difference (cached ids the server didn't return) so a
     * message removed from another client also disappears here.
     *
     * The default keeps every id (a safe no-op) for transports that can't
     * answer this cheaply (Gmail REST, POP3), so they never wrongly drop
     * cached mail. On any error the caller must skip reconciliation rather
     * than treat "unknown" as "deleted".
     */
    suspend fun listExistingMessageUids(folder: MailFolder, cachedUids: List<Long>): Result<Set<Long>> =
        Result.success(cachedUids.toSet())

    /**
     * Batch counterpart to [listExistingMessageUids]: given each folder's
     * cached uids, return the surviving subset per folder. IMAP overrides this
     * to probe every folder over a SINGLE connection (the periodic
     * deletion-reconcile sweep touches every opened folder, so one connection
     * instead of N matters). The default just loops the single-folder probe.
     *
     * A folder whose probe fails is OMITTED from the result (its cache is then
     * left untouched by the caller) rather than failing the whole batch, so one
     * vanished folder never blocks the others. A total failure (e.g. the
     * connection dropping) is only surfaced by transports that choose to; the
     * default never fails.
     */
    suspend fun listExistingMessageUidsBatch(
        folderUids: Map<MailFolder, List<Long>>
    ): Result<Map<MailFolder, Set<Long>>> {
        val out = HashMap<MailFolder, Set<Long>>(folderUids.size)
        for ((folder, uids) in folderUids) {
            listExistingMessageUids(folder, uids).onSuccess { out[folder] = it }
        }
        return Result.success(out)
    }

    suspend fun fetchBody(folder: MailFolder, message: MailMessage): Result<MessageBody>

    /**
     * Fetch the message's full raw RFC 5322 header block as text (one
     * "Name: value" line per header). Default returns an empty string for any
     * transport that can't supply it, so callers can invoke it uniformly.
     */
    suspend fun fetchRawHeaders(folder: MailFolder, message: MailMessage): Result<String> =
        Result.success("")

    suspend fun setSeen(folder: MailFolder, message: MailMessage, seen: Boolean): Result<Unit>

    suspend fun setFlagged(folder: MailFolder, message: MailMessage, flagged: Boolean): Result<Unit>

    suspend fun delete(folder: MailFolder, message: MailMessage, trash: MailFolder?): Result<Unit>

    suspend fun move(from: MailFolder, message: MailMessage, to: MailFolder): Result<Unit>

    suspend fun downloadAttachment(
        folder: MailFolder,
        message: MailMessage,
        attachment: Attachment,
        dest: File
    ): Result<File>

    suspend fun send(message: OutgoingMessage): Result<Unit>

    /**
     * Send a pre-built RFC 5322 wire-format message (e.g. a
     * multipart/encrypted envelope from
     * [com.threemail.android.data.crypto.MailPgpOutbound]). Bypasses
     * [com.threemail.android.data.remote.MimeBuilder.build] entirely -
     * the caller already has the full wire form, so we just parse +
     * send. Used by the opportunistic-encryption send path.
     */
    suspend fun sendRaw(messageBytes: ByteArray): Result<Unit>

    suspend fun appendDraft(draftsFolder: MailFolder, message: OutgoingMessage): Result<Unit>

    /**
     * Subscribe / unsubscribe a folder on the server (IMAP LSUB). Controls
     * whether other clients list the folder by default. No-op success for
     * transports without a subscription concept (Gmail REST, POP3), so callers
     * can invoke it uniformly.
     */
    suspend fun setSubscribed(folder: MailFolder, subscribed: Boolean): Result<Unit> = Result.success(Unit)

    /**
     * Rename (or reparent) a folder by changing its full server path from
     * [oldServerId] to [newServerId]. IMAP's RENAME moves the folder and every
     * descendant server-side in one command, so callers supply only the folder's
     * own new path. The default fails: only [com.threemail.android.data.remote.imap.ImapRemote]
     * supports structural folder edits (Gmail's labels and POP3's fixed inbox do not).
     */
    suspend fun renameFolder(oldServerId: String, newServerId: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("This account type does not support folder renames"))

    /**
     * Delete a folder (and its subfolders) from the server. Default fails for
     * the same reason as [renameFolder] - IMAP only.
     */
    suspend fun deleteFolder(serverId: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("This account type does not support folder deletion"))

    /** Create a mailbox/label on the server. [parentServerId] is null for a top-level folder. */
    suspend fun createFolder(parentServerId: String?, name: String): Result<MailFolder> =
        Result.failure(UnsupportedOperationException("This account type does not support folder creation"))

    /**
     * The server's folder-hierarchy separator (e.g. '/' or '.'), used to build
     * the target path for a rename/move. Only IMAP reports an authoritative
     * separator; the default fails so callers fall back to inferring it from
     * the folder list.
     */
    suspend fun folderSeparator(): Result<Char> =
        Result.failure(UnsupportedOperationException("This account type has no folder separator"))

    /**
     * Permanently delete every message in [folder] (used by "Empty trash").
     * Returns how many were removed. Default fails: POP3 has no folders.
     */
    suspend fun emptyFolder(folder: MailFolder): Result<Int> =
        Result.failure(UnsupportedOperationException("This account type does not support emptying a folder"))
}

/**
 * [MailRemote.fetchMessages], following an incremental fetch page by page.
 *
 * An incremental fetch (cursor > 0) returns the OLDEST [pageSize] messages
 * after the cursor, so a backlog larger than one page needs several calls;
 * this keeps going while pages come back full and the cursor advances, up to
 * [maxPages]. The initial fetch (cursor 0) is a single page: the newest
 * [pageSize] messages are the synced window. If a later page fails, what was
 * already fetched is returned with its matching cursor, so it is not lost and
 * the next sync resumes from there.
 */
suspend fun MailRemote.fetchBacklog(
    folder: MailFolder,
    sinceCursor: Long,
    pageSize: Int = 100,
    maxPages: Int = 10
): Result<RemoteFetch> {
    val first = fetchMessages(folder, sinceCursor, pageSize).getOrElse { return Result.failure(it) }
    if (sinceCursor <= 0) return Result.success(first)
    val messages = first.messages.toMutableList()
    var cursor = first.nextCursor
    var lastPage = first
    var previousCursor = sinceCursor
    var pages = 1
    while (pages < maxPages && lastPage.messages.size >= pageSize && cursor > previousCursor) {
        lastPage = fetchMessages(folder, cursor, pageSize).getOrNull() ?: break
        messages += lastPage.messages
        previousCursor = cursor
        cursor = lastPage.nextCursor
        pages++
    }
    return Result.success(RemoteFetch(messages, cursor))
}
