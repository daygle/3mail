package com.threemail.android.data.repository

import com.threemail.android.data.local.dao.CalendarEventDao
import com.threemail.android.data.local.dao.CalendarSourceDao
import com.threemail.android.data.local.entity.CalendarEventEntity
import com.threemail.android.data.local.entity.CalendarSourceEntity
import com.threemail.android.data.remote.calendar.CalDavClient
import com.threemail.android.data.remote.calendar.IcsCalendarClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CalendarSourceRepository.addCalDavSources] validates the whole discovered
 * batch before persisting anything.
 *
 * The hrefs come from the server, not the user: discovery resolves them
 * against the already-validated base URL, but a server can still answer with
 * a plaintext `http://` collection. Such a source could never sync - every
 * CalDAV request attaches HTTP Basic credentials - so it must be rejected at
 * add time instead of being stored and failing on every later sync pass. The
 * whole batch is rejected, including the collections that were valid, so the
 * user is left with nothing half-subscribed.
 *
 * The DAOs are recording/failing stand-ins and the clients are the real ones;
 * the repository never gets far enough to use either client here.
 */
class CalendarSourceAddCalDavSourcesTest {

    @Test
    fun `a plaintext href rejects the whole batch and persists no source`() = runBlocking {
        val sourceDao = RecordingCalendarSourceDao()
        val repository = CalendarSourceRepository(
            sourceDao = sourceDao,
            eventDao = FailingCalendarEventDao(),
            icsClient = IcsCalendarClient(),
            calDavClient = CalDavClient(),
            secretStore = InMemorySecretStore()
        )
        // Valid collection first: a per-calendar check would have persisted it
        // before reaching the bad href.
        val batch = listOf(
            CalDavClient.DiscoveredCalendar(
                url = "https://dav.example.com/cal/work/",
                displayName = "Work",
                color = null
            ),
            CalDavClient.DiscoveredCalendar(
                url = "http://dav.example.com/cal/legacy/",
                displayName = "Legacy",
                color = "#3B82F6"
            )
        )

        val thrown = runCatching {
            repository.addCalDavSources(batch, username = "user", password = "secret")
        }.exceptionOrNull()

        assertTrue("the batch must be rejected, got $thrown", thrown is IllegalArgumentException)
        assertEquals(
            "Legacy: CalDAV requires an https:// URL: HTTP Basic credentials are sent with every request",
            thrown?.message
        )
        assertTrue(
            "a rejected batch must persist nothing, not even the valid collections: ${sourceDao.inserted}",
            sourceDao.inserted.isEmpty()
        )
    }

    /** Records any insert, so "nothing was persisted" is observed directly. */
    private class RecordingCalendarSourceDao : CalendarSourceDao {
        val inserted = mutableListOf<CalendarSourceEntity>()

        override fun observeAll(): Flow<List<CalendarSourceEntity>> = emptyFlow()

        override suspend fun getAll(): List<CalendarSourceEntity> = emptyList()

        override suspend fun getById(id: Long): CalendarSourceEntity? = null

        override suspend fun insert(source: CalendarSourceEntity): Long {
            inserted += source
            return inserted.size.toLong()
        }

        // A rejected batch must not reach sync bookkeeping either.
        override suspend fun setVisible(id: Long, isVisible: Boolean) = notStubbed()

        override suspend fun setSyncEnabled(id: Long, syncEnabled: Boolean) = notStubbed()

        override suspend fun setDisplayName(id: Long, displayName: String) = notStubbed()

        override suspend fun markSynced(id: Long, syncedAt: Long) = notStubbed()

        override suspend fun markSyncError(id: Long, error: String) = notStubbed()

        override suspend fun clearPassword(id: Long) = notStubbed()

        override suspend fun delete(id: Long) = notStubbed()

        private fun notStubbed(): Nothing =
            error("CalendarSourceDao method not stubbed for this test")
    }

    /** Nothing may be cached for a batch that was never accepted. */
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
            error("a rejected CalDAV batch must not touch the event cache")
    }
}
