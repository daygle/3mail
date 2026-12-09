package com.threemail.android.data.remote

import com.threemail.android.domain.model.FolderType
import com.threemail.android.domain.model.MailFolder
import com.threemail.android.domain.model.MailMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * [fetchBacklog] drains an incremental backlog page by page (oldest first)
 * but keeps the initial sync to one page.
 */
class FetchBacklogTest {

    private val folder = MailFolder(accountId = 1, serverId = "INBOX", name = "Inbox", type = FolderType.INBOX)

    /** Server with messages numbered 1..[total]; cursor = highest number fetched. */
    private class NumberedRemote(private val total: Int, private val failFromCursor: Long = Long.MAX_VALUE) :
        MailRemote by unusedRemote() {
        val calls = mutableListOf<Long>()

        override suspend fun fetchMessages(folder: MailFolder, sinceCursor: Long, limit: Int): Result<RemoteFetch> {
            calls += sinceCursor
            if (sinceCursor >= failFromCursor) return Result.failure(IllegalStateException("network"))
            val numbers = if (sinceCursor == 0L) {
                (maxOf(1, total - limit + 1)..total)
            } else {
                ((sinceCursor + 1).toInt()..minOf(total.toLong(), sinceCursor + limit).toInt())
            }
            val messages = numbers.map { message(it) }
            return Result.success(RemoteFetch(messages, numbers.lastOrNull()?.toLong() ?: sinceCursor))
        }
    }

    @Test
    fun `incremental fetch drains a backlog larger than one page`() = runBlocking {
        val remote = NumberedRemote(total = 250)

        val fetch = remote.fetchBacklog(folder, sinceCursor = 20, pageSize = 100).getOrThrow()

        assertEquals((21..250).map { "m$it" }, fetch.messages.map { it.messageId })
        assertEquals(250L, fetch.nextCursor)
        assertEquals(listOf(20L, 120L, 220L), remote.calls)
    }

    @Test
    fun `initial sync is a single page of the newest messages`() = runBlocking {
        val remote = NumberedRemote(total = 250)

        val fetch = remote.fetchBacklog(folder, sinceCursor = 0, pageSize = 100).getOrThrow()

        assertEquals(100, fetch.messages.size)
        assertEquals(listOf(0L), remote.calls)
    }

    @Test
    fun `a failing later page keeps what was fetched and its cursor`() = runBlocking {
        val remote = NumberedRemote(total = 500, failFromCursor = 200)

        val fetch = remote.fetchBacklog(folder, sinceCursor = 100, pageSize = 100).getOrThrow()

        assertEquals(100, fetch.messages.size)
        assertEquals(200L, fetch.nextCursor)
    }

    @Test
    fun `the page cap bounds one sync`() = runBlocking {
        val remote = NumberedRemote(total = 10_000)

        val fetch = remote.fetchBacklog(folder, sinceCursor = 1, pageSize = 100, maxPages = 3).getOrThrow()

        assertEquals(300, fetch.messages.size)
        assertEquals(301L, fetch.nextCursor)
    }

    private companion object {
        fun message(n: Int) = MailMessage(
            accountId = 1,
            folderId = 0,
            messageId = "m$n",
            subject = "",
            from = emptyList(),
            to = emptyList(),
            date = n.toLong()
        )

        /** Every MailRemote method except the one under test fails loudly. */
        fun unusedRemote(): MailRemote = Proxy.newProxyInstance(
            MailRemote::class.java.classLoader,
            arrayOf(MailRemote::class.java)
        ) { _, method, _ -> error("unexpected MailRemote.${method.name}") } as MailRemote
    }
}
