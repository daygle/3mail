package com.threemail.android.data.remote.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The HTTPS rule for CalDAV base URLs, enforced at input validation instead of
 * by a `require` inside the client's sync path. [CalDavClient.validationError]
 * is the reason the Manage Calendars screen shows; [CalDavClient.normalizeBaseUrl]
 * is what the client uses once a URL has been accepted.
 */
class CalDavClientUrlTest {

    private val httpsReason =
        "CalDAV requires an https:// URL: HTTP Basic credentials are sent with every request"

    @Test
    fun `plaintext http is rejected with the reason shown to the user`() {
        assertEquals(httpsReason, CalDavClient.validationError("http://dav.example.com/cal"))
    }

    @Test
    fun `http is rejected regardless of case or surrounding whitespace`() {
        assertEquals(httpsReason, CalDavClient.validationError("  HTTP://dav.example.com/cal  "))
    }

    @Test
    fun `blank urls are rejected`() {
        val expected = "Enter the CalDAV server URL"
        assertEquals(expected, CalDavClient.validationError(""))
        assertEquals(expected, CalDavClient.validationError("   "))
    }

    @Test
    fun `https and scheme-less hosts are accepted`() {
        assertNull(CalDavClient.validationError("https://dav.example.com/cal"))
        assertNull(CalDavClient.validationError("dav.example.com/cal"))
        assertNull(CalDavClient.validationError("dav.example.com"))
    }

    @Test
    fun `normalizeBaseUrl trims and upgrades a scheme-less host`() {
        assertEquals(
            "https://dav.example.com/cal",
            CalDavClient.normalizeBaseUrl("  dav.example.com/cal  ")
        )
        assertEquals(
            "https://dav.example.com/cal",
            CalDavClient.normalizeBaseUrl("https://dav.example.com/cal")
        )
    }

    @Test
    fun `normalizeBaseUrl refuses http rather than accepting a plaintext base`() {
        val message = runCatching {
            CalDavClient.normalizeBaseUrl("http://dav.example.com/cal")
        }.exceptionOrNull()?.message

        assertEquals(httpsReason, message)
    }
}
