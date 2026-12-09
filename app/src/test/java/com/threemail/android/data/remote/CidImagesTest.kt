package com.threemail.android.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CidImagesTest {

    @Test
    fun `referenced ids are normalised`() {
        val html = """<img src="cid:Logo@Example.COM"><img src='cid:part%401.2'>"""
        assertEquals(setOf("logo@example.com", "part@1.2"), CidImages.referencedIds(html))
        assertEquals("logo@example.com", CidImages.normalizeId("<Logo@Example.COM>"))
    }

    @Test
    fun `inline replaces only resolved references`() {
        val html = """<img src="cid:a@x"><img src="cid:b@x">"""
        val out = CidImages.inline(html, mapOf("a@x" to "data:image/png;base64,AAAA"))
        assertEquals("""<img src="data:image/png;base64,AAAA"><img src="cid:b@x">""", out)
    }

    @Test
    fun `only plain raster types become data URIs`() {
        assertTrue(CidImages.dataUri("image/PNG; name=a.png", byteArrayOf(1))!!.startsWith("data:image/png;base64,"))
        assertNull("SVG can carry script", CidImages.dataUri("image/svg+xml", byteArrayOf(1)))
    }

    @Test
    fun `budget caps each image and the message total`() {
        val budget = CidImages.Budget()
        assertFalse(budget.take(CidImages.MAX_IMAGE_BYTES + 1))
        var taken = 0
        while (budget.take(CidImages.MAX_IMAGE_BYTES)) taken += CidImages.MAX_IMAGE_BYTES
        assertTrue(taken <= CidImages.MAX_TOTAL_BYTES)
        assertTrue(taken > 0)
    }
}
