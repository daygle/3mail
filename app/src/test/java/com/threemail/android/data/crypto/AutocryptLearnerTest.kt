package com.threemail.android.data.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Trust rules for [AutocryptLearner.keyFromHeaders]: a key is only learned
 * when the message's single From address announces it for itself.
 */
class AutocryptLearnerTest {

    private fun headers(from: List<String>, autocrypt: List<String>) =
        mapOf("From" to from, "Autocrypt" to autocrypt)

    @Test
    fun `learns the key announced for the sender`() {
        val parsed = AutocryptLearner.keyFromHeaders(
            headers(listOf("Alice <Alice@Example.org>"), listOf("addr=alice@example.org; keydata=AAAA"))
        )
        assertEquals("alice@example.org", parsed?.email)
        assertEquals("AAAA", parsed?.keyDataBase64)
    }

    @Test
    fun `ignores a header announcing someone else's key`() {
        // A spoofed or forwarded header must not overwrite another person's key.
        val parsed = AutocryptLearner.keyFromHeaders(
            headers(listOf("mallory@evil.test"), listOf("addr=alice@example.org; keydata=AAAA"))
        )
        assertNull(parsed)
    }

    @Test
    fun `ignores ambiguous messages`() {
        assertNull(
            AutocryptLearner.keyFromHeaders(
                headers(
                    listOf("alice@example.org"),
                    listOf("addr=alice@example.org; keydata=AAAA", "addr=alice@example.org; keydata=BBBB")
                )
            )
        )
        assertNull(
            AutocryptLearner.keyFromHeaders(
                headers(listOf("alice@example.org, bob@example.org"), listOf("addr=alice@example.org; keydata=AAAA"))
            )
        )
    }

    @Test
    fun `ignores messages without a From header`() {
        assertNull(AutocryptLearner.keyFromHeaders(mapOf("Autocrypt" to listOf("addr=a@b.c; keydata=AAAA"))))
    }
}
