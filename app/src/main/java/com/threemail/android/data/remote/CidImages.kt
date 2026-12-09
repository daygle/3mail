package com.threemail.android.data.remote

import java.util.Base64

/**
 * Resolves `cid:` image references in a received HTML body (RFC 2392) to
 * `data:` URIs built from the message's own inline image parts, so embedded
 * images (signature logos, pasted screenshots) render without the network.
 *
 * The resolved body is cached in Room, so the inlined bytes are budgeted:
 * [MAX_IMAGE_BYTES] per image and [MAX_TOTAL_BYTES] per message keep a row
 * well below Android's ~2 MB CursorWindow limit. Images over budget keep
 * their `cid:` reference (they render as broken images, as before).
 */
object CidImages {
    const val MAX_IMAGE_BYTES = 256 * 1024
    const val MAX_TOTAL_BYTES = 768 * 1024

    /** Image types a WebView renders; anything else (e.g. SVG with script) is skipped. */
    private val SAFE_TYPES = setOf("image/png", "image/jpeg", "image/jpg", "image/gif", "image/webp", "image/bmp")

    private val CID_REFERENCE = Regex("""cid:([^"'\s<>)]+)""", RegexOption.IGNORE_CASE)

    /** Running total of inlined bytes for one message. */
    class Budget(private var remaining: Int = MAX_TOTAL_BYTES) {
        fun take(bytes: Int): Boolean {
            if (bytes > MAX_IMAGE_BYTES || bytes > remaining) return false
            remaining -= bytes
            return true
        }
    }

    /** A Content-ID or cid: URL normalised for matching: no angle brackets, URL-decoded, lowercase. */
    fun normalizeId(raw: String): String {
        val trimmed = raw.trim().removePrefix("<").removeSuffix(">")
        val decoded = runCatching { java.net.URLDecoder.decode(trimmed, "UTF-8") }.getOrDefault(trimmed)
        return decoded.lowercase()
    }

    /** Normalised ids of every `cid:` reference in [html]. */
    fun referencedIds(html: String): Set<String> =
        CID_REFERENCE.findAll(html).map { normalizeId(it.groupValues[1]) }.toSet()

    /** `data:` URI for [bytes], or null for a type that is not a plain raster image. */
    fun dataUri(mimeType: String, bytes: ByteArray): String? {
        val type = mimeType.substringBefore(';').trim().lowercase()
        if (type !in SAFE_TYPES) return null
        return "data:$type;base64," + Base64.getEncoder().encodeToString(bytes)
    }

    /** Replace each `cid:` reference in [html] whose id is in [images] (normalised id -> data URI). */
    fun inline(html: String, images: Map<String, String?>): String {
        if (images.isEmpty()) return html
        return CID_REFERENCE.replace(html) { match ->
            images[normalizeId(match.groupValues[1])] ?: match.value
        }
    }
}
