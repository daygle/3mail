package com.threemail.android.data.repository

import com.sun.net.httpserver.HttpServer
import com.threemail.android.data.local.dao.CalendarEventDao
import com.threemail.android.data.local.dao.CalendarSourceDao
import com.threemail.android.data.local.entity.CalendarEventEntity
import com.threemail.android.data.local.entity.CalendarSourceEntity
import com.threemail.android.data.remote.calendar.CalDavClient
import com.threemail.android.data.remote.calendar.IcsCalendarClient
import com.threemail.android.domain.model.CalendarSource
import com.threemail.android.domain.model.CalendarSourceType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections

/**
 * The legacy-row branch of [CalendarSourceRepository.syncSource].
 *
 * The https:// rule moved to input validation, but a row saved by an older
 * build (or restored from an imported database) can still hold a plaintext
 * `http://` CalDAV URL. The sync path must report that reason on the row -
 * the user sees it in Manage Calendars - instead of throwing once per pass,
 * and it must do so before any request is made: every CalDAV request attaches
 * HTTP Basic credentials, so fetching would put the account password on the
 * wire.
 *
 * Both clients are the real ones; the source URL points at a loopback HTTP
 * server that counts requests, so "no network call" is observed rather than
 * inferred from the error message. The DAOs are recording/failing stand-ins
 * (no mockito), matching the hand-written fakes used elsewhere in this suite.
 */
class CalendarSourceLegacyRowSyncTest {

    @Test
    fun `a stored plaintext CALDAV row records the reason and sends no request`() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            requests += exchange.requestURI.toString()
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
        }
        server.start()

        try {
            val url = "http://${server.address.address.hostAddress}:${server.address.port}/legacy/cal/"
            val sourceDao = RecordingCalendarSourceDao()
            val repository = CalendarSourceRepository(
                sourceDao = sourceDao,
                eventDao = FailingCalendarEventDao(),
                icsClient = IcsCalendarClient(),
                calDavClient = CalDavClient(),
                secretStore = InMemorySecretStore()
            )
            val legacy = CalendarSource(
                id = 7L,
                type = CalendarSourceType.CALDAV,
                url = url,
                displayName = "Old Nextcloud"
            )

            val result = repository.syncSource(legacy, windowStartMs = 1_000L, windowEndMs = 2_000L)

            val expected = "Not synced: CalDAV requires an https:// URL: " +
                "HTTP Basic credentials are sent with every request"
            assertTrue("a legacy plaintext row must be reported as a failure: $result", result.isFailure)
            assertEquals(expected, result.exceptionOrNull()?.message)
            assertEquals("error is stamped on the row itself", expected, sourceDao.lastError)
            assertEquals(7L, sourceDao.lastErrorSourceId)
            assertTrue("a rejected row must not be stamped as synced", sourceDao.markSyncedCalls.isEmpty())
            assertTrue("nothing may be fetched from the server: $requests", requests.isEmpty())
        } finally {
            server.stop(0)
        }
    }

    /** Records the sync bookkeeping calls the repository makes. */
    private class RecordingCalendarSourceDao : CalendarSourceDao {
        var lastErrorSourceId: Long? = null
        var lastError: String? = null
        val markSyncedCalls = mutableListOf<Long>()

        override fun observeAll(): Flow<List<CalendarSourceEntity>> = emptyFlow()

        override suspend fun getAll(): List<CalendarSourceEntity> = emptyList()

        override suspend fun getById(id: Long): CalendarSourceEntity? = null

        override suspend fun insert(source: CalendarSourceEntity): Long = notStubbed()

        override suspend fun setVisible(id: Long, isVisible: Boolean) = notStubbed()

        override suspend fun setSyncEnabled(id: Long, syncEnabled: Boolean) = notStubbed()

        override suspend fun setDisplayName(id: Long, displayName: String) = notStubbed()

        override suspend fun markSynced(id: Long, syncedAt: Long) {
            markSyncedCalls += id
        }

        override suspend fun markSyncError(id: Long, error: String) {
            lastErrorSourceId = id
            lastError = error
        }

        override suspend fun clearPassword(id: Long) = notStubbed()

        override suspend fun delete(id: Long) = notStubbed()

        private fun notStubbed(): Nothing =
            error("CalendarSourceDao method not stubbed for this test")
    }

    /**
     * The rejected row must never reach the cache: any event write here means
     * the sync path tried to fetch and store instead of reporting the reason.
     */
    private class FailingCalendarEventDao : CalendarEventDao {
        override fun getInRange(
            accountId: Long,
            startMs: Long,
            endMs: Long
        ): Flow<List<CalendarEventEntity>> = notStubbed()

        override fun getInRangeForVisibleSources(
            startMs: Long,
            endMs: Long
        ): Flow<List<CalendarEventEntity>> = notStubbed()

        override fun getInRangeForSource(
            sourceId: Long,
            startMs: Long,
            endMs: Long
        ): Flow<List<CalendarEventEntity>> = notStubbed()

        override suspend fun getById(id: Long): CalendarEventEntity? = notStubbed()

        override suspend fun getByRemoteId(
            accountId: Long,
            calendarId: String,
            eventId: String
        ): CalendarEventEntity? = notStubbed()

        override suspend fun insert(event: CalendarEventEntity): Long = notStubbed()

        override suspend fun insertAll(events: List<CalendarEventEntity>): List<Long> = notStubbed()

        override suspend fun update(event: CalendarEventEntity) = notStubbed()

        override suspend fun delete(event: CalendarEventEntity) = notStubbed()

        override suspend fun deleteById(id: Long) = notStubbed()

        override suspend fun deleteOlderThan(accountId: Long, calendarId: String, cutoffMs: Long) =
            notStubbed()

        override suspend fun deleteBySource(sourceId: Long) = notStubbed()

        private fun notStubbed(): Nothing =
            error("a rejected legacy row must not touch the event cache")
    }
}
