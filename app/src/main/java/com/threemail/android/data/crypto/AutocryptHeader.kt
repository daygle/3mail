package com.threemail.android.data.crypto

/**
 * Autocrypt header parser. The `Autocrypt` header (and `Autocrypt-Gossip`,
 * which is only meaningful inside an encrypted payload) use the same
 * semicolon-separated `key=value` format.
 *
 * Fields we care about:
 *  - `addr`           - the email address the key relates to (required).
 *  - `keydata`        - base64 of the binary OpenPGP public key (required).
 *  - `type`           - must be `openpgp` when present (`1` in Level 1).
 *  - `prefer-encrypt` - surfaced raw so the UX can decide.
 *
 * The parser never throws: malformed input yields `null`. Deciding whether a
 * parsed key should be trusted (e.g. `addr` must match the sender) is the
 * caller's job - see [AutocryptLearner].
 */
object AutocryptHeader {

    data class Parsed(val email: String, val keyDataBase64: String, val preferEncrypt: String? = null)

    /**
     * Parse `headerValue` (the substring after the colon of an
     * `Autocrypt:` or `Autocrypt-Gossip:` header). Returns `null` on
     * malformed input or unknown `type`. Case-insensitive on field names.
     */
    fun parse(headerValue: String?): Parsed? {
        if (headerValue.isNullOrBlank()) return null
        val fields = headerValue.split(';').map { it.trim() }
        var addr: String? = null
        var keyData: String? = null
        var typeIsOpenPgp = true
        var prefer: String? = null
        for (field in fields) {
            val idx = field.indexOf('=')
            if (idx < 0) continue
            val key = field.substring(0, idx).trim().lowercase()
            val value = field.substring(idx + 1).trim()
            when (key) {
                "addr" -> addr = value
                "keydata" -> keyData = value
                "type" -> typeIsOpenPgp = value.equals("openpgp", ignoreCase = true) || value == "1"
                "prefer-encrypt" -> prefer = value
                else -> Unit // unknown keys: forward-compat, drop
            }
        }
        if (!typeIsOpenPgp) return null
        if (addr.isNullOrBlank() || keyData.isNullOrBlank()) return null
        return Parsed(email = addr.trim().lowercase(), keyDataBase64 = keyData, preferEncrypt = prefer)
    }
}
