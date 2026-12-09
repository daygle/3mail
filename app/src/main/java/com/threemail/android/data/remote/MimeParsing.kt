package com.threemail.android.data.remote

import com.threemail.android.domain.model.Attachment
import com.threemail.android.domain.model.EmailAddress
import javax.mail.Address
import javax.mail.Header
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimePart
import com.threemail.android.util.readAtMost

/**
 * Provider-agnostic MIME part walking shared by the IMAP and POP3 transports
 * (Gmail's REST payload has its own walker in GmailRemote).
 */
object MimeParsing {

    /**
     * Body text, attachment metadata and resolved inline images of [message].
     * `cid:` references in the HTML are replaced by `data:` URIs of the
     * matching inline image parts (see [CidImages]), so embedded images such
     * as signature logos render without any network access.
     */
    fun extractBody(message: Part): MessageBody {
        val html = StringBuilder()
        val plain = StringBuilder()
        val attachments = mutableListOf<Attachment>()
        extractParts(message, html, plain, attachments)
        val htmlText = html.toString().takeIf { it.isNotBlank() }
        return MessageBody(
            html = htmlText?.let { CidImages.inline(it, inlineImages(message, htmlText)) },
            plain = plain.toString().takeIf { it.isNotBlank() },
            attachments = attachments
        )
    }

    /**
     * Data URIs for the image parts with a Content-ID that [html] actually
     * references, within [CidImages]'s size budget.
     */
    private fun inlineImages(root: Part, html: String): Map<String, String> {
        val referenced = CidImages.referencedIds(html)
        if (referenced.isEmpty()) return emptyMap()
        val budget = CidImages.Budget()
        val result = mutableMapOf<String, String>()
        fun walk(part: Part) {
            try {
                if (part.isMimeType("multipart/*")) {
                    val multipart = part.content as? Multipart ?: return
                    for (i in 0 until multipart.count) walk(multipart.getBodyPart(i))
                    return
                }
                if (!part.isMimeType("image/*")) return
                val id = (part as? MimePart)?.contentID?.let(CidImages::normalizeId) ?: return
                if (id !in referenced || id in result) return
                val bytes = part.inputStream.use { it.readAtMost(CidImages.MAX_IMAGE_BYTES) } ?: return
                val uri = CidImages.dataUri(part.contentType ?: return, bytes) ?: return
                if (!budget.take(bytes.size)) return
                result[id] = uri
            } catch (_: Exception) {
                // An unreadable image part just stays unresolved.
            }
        }
        walk(root)
        return result
    }

    /** Recursively walks [part], appending HTML/plain text and collecting attachment metadata. */
    fun extractParts(
        part: Part,
        html: StringBuilder,
        plain: StringBuilder,
        attachments: MutableList<Attachment>
    ) {
        try {
            val disposition = part.disposition
            val fileName = part.fileName
            val isAttachment = Part.ATTACHMENT.equals(disposition, ignoreCase = true) ||
                (!fileName.isNullOrBlank() && !part.isMimeType("multipart/*"))

            when {
                isAttachment -> attachments.add(
                    Attachment(
                        fileName = fileName ?: "attachment",
                        mimeType = part.contentType?.substringBefore(";")?.trim() ?: "application/octet-stream",
                        size = part.size.toLong().coerceAtLeast(0),
                        remoteId = fileName
                    )
                )
                part.isMimeType("text/html") -> html.append(part.content?.toString().orEmpty())
                part.isMimeType("text/plain") -> plain.append(part.content?.toString().orEmpty())
                part.isMimeType("multipart/*") -> {
                    val multipart = part.content as? Multipart ?: return
                    for (i in 0 until multipart.count) {
                        extractParts(multipart.getBodyPart(i), html, plain, attachments)
                    }
                }
                part.isMimeType("message/rfc822") -> {
                    (part.content as? Part)?.let { extractParts(it, html, plain, attachments) }
                }
            }
        } catch (_: Exception) {
            // Skip parts we cannot decode rather than failing the whole message.
        }
    }

    /**
     * Reconstruct a message's header block as "Name: value" lines (one per
     * header, in server order). Uses [Part.getAllHeaders], so it works on any
     * javax.mail Part without a MimeMessage-specific cast (getAllHeaderLines is
     * not declared on the base Part/Message types).
     */
    fun buildHeaderText(part: Part): String {
        val builder = StringBuilder()
        val headers = part.allHeaders
        while (headers.hasMoreElements()) {
            val header = headers.nextElement() as Header
            builder.append(header.name).append(": ").append(header.value).append("\r\n")
        }
        return builder.toString()
    }

    /** Finds the first attachment part whose file name matches [targetName]. */
    fun findAttachmentPart(part: Part, targetName: String): Part? {
        return try {
            if (part.isMimeType("multipart/*")) {
                val multipart = part.content as? Multipart ?: return null
                for (i in 0 until multipart.count) {
                    findAttachmentPart(multipart.getBodyPart(i), targetName)?.let { return it }
                }
                null
            } else if (part.fileName == targetName) {
                part
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Top-level (not a member of [MimeParsing]) so callers can import and use it as
 * a normal extension without needing the object as a dispatch receiver.
 */
fun Address.toEmailAddress(): EmailAddress {
    val internet = this as? InternetAddress
    return EmailAddress(
        name = internet?.personal ?: "",
        address = internet?.address ?: toString()
    )
}
