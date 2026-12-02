package com.threemail.android.data.crypto

/**
 * zbase32 encoder (RFC 6189) used by WKD SHA-1 email-hash to URL paths.
 * Different alphabet from RFC 4648 base32 - the y-b-n-d-r-f-g-... ordering
 * is a human-friendly variant that minimises visual ambiguity by skipping
 * I, L, O, U, to avoid 1/0/letter confusion.
 *
 * Output is lowercase with no padding characters, so a 20-byte SHA-1 digest
 * encodes to exactly 32 characters. The caller is responsible for truncating
 * the encoded string at the byte length appropriate for the input.
 */
object ZBase32 {

    /**
     * zbase32 alphabet from RFC 6189 \u00a72 (WKD uses `ybndrfg8ejkmcpqxot1uwisza345h769`).
     */
    private const val ALPHABET = "ybndrfg8ejkmcpqxot1uwisza345h769"

    /**
     * Encode [data] as zbase32. Returns a lowercase string with padding
     * characters stripped; lengths are exact multiples of `ceil(8 * data.size / 5)`.
     */
    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder((data.size * 8 + 4) / 5)
        var buffer = 0
        var bitsLeft = 0
        for (byte in data) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                bitsLeft -= 5
                out.append(ALPHABET[(buffer shr bitsLeft) and 0x1F])
            }
        }
        if (bitsLeft > 0) {
            out.append(ALPHABET[(buffer shl (5 - bitsLeft)) and 0x1F])
        }
        return out.toString()
    }
}
