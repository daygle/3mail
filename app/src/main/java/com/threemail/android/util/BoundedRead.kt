package com.threemail.android.util

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Reads the whole stream, or returns null once it exceeds [maxBytes].
 *
 * For untrusted HTTP bodies (autoconfig XML, WKD keys): an unbounded
 * `readBytes()` lets a hostile or broken server exhaust the heap.
 */
fun InputStream.readAtMost(maxBytes: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0
    while (true) {
        val n = read(buffer)
        if (n < 0) return out.toByteArray()
        total += n
        if (total > maxBytes) return null
        out.write(buffer, 0, n)
    }
}
