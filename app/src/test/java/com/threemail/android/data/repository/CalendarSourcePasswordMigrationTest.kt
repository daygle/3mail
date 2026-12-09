package com.threemail.android.data.repository

import com.threemail.android.data.local.dao.CalendarEventDao
import com.threemail.android.data.local.dao.CalendarSourceDao
import com.threemail.android.data.local.entity.CalendarSourceEntity
import com.threemail.android.data.remote.calendar.CalDavClient
import com.threemail.android.data.remote.calendar.IcsCalendarClient
import com.threemail.android.domain.model.CalendarSourceType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * CalDAV passwords written in plaintext to Room by older builds are moved into
 * the Keystore-backed SecretStore and cleared from the row, and deleting a
 * source removes its secret.
 */
class CalendarSourcePasswordMigrationTest {

    @Test
    fun `syncAll moves legacy plaintext passwords out of Room`() = runBlocking {
        val dao = InMemoryCalendarSourceDao(
            CalendarSourceEntity(
                id = 3L,
                type = CalendarSourceType.CALDAV.name,
                url = "https://dav.example.com/cal/",
                displayName = "Work",
                username = "user",
                password = "legacy-secret",
                // Not sync-enabled: the migration must not depend on a sync pass.
                syncEnabled = false
            )
        )
        val secrets = InMemorySecretStore()
        val repository = repository(dao, secrets)

        repository.syncAll()

        assertEquals("legacy-secret", secrets.getSecret("caldav:3"))
        assertNull("plaintext column must be cleared", dao.rows.getValue(3L).password)

        repository.delete(3L)
        assertNull("deleting the source must delete its secret", secrets.getSecret("caldav:3"))
    }

    private fun repository(dao: CalendarSourceDao, secrets: InMemorySecretStore) =
        CalendarSourceRepository(
            sourceDao = dao,
            eventDao = unusedEventDao(),
            icsClient = IcsCalendarClient(),
            calDavClient = CalDavClient(),
            secretStore = secrets
        )

    /** The migration never touches the event cache; any call fails the test. */
    private fun unusedEventDao(): CalendarEventDao =
        Proxy.newProxyInstance(
            CalendarEventDao::class.java.classLoader,
            arrayOf(CalendarEventDao::class.java)
        ) { _, method, _ -> error("unexpected CalendarEventDao.${method.name}") } as CalendarEventDao

    private class InMemoryCalendarSourceDao(vararg initial: CalendarSourceEntity) : CalendarSourceDao {
        val rows = linkedMapOf<Long, CalendarSourceEntity>().apply { initial.forEach { put(it.id, it) } }

        override fun observeAll(): Flow<List<CalendarSourceEntity>> = emptyFlow()
        override suspend fun getAll(): List<CalendarSourceEntity> = rows.values.toList()
        override suspend fun getById(id: Long): CalendarSourceEntity? = rows[id]
        override suspend fun insert(source: CalendarSourceEntity): Long {
            rows[source.id] = source
            return source.id
        }
        override suspend fun setVisible(id: Long, isVisible: Boolean) = Unit
        override suspend fun setSyncEnabled(id: Long, syncEnabled: Boolean) = Unit
        override suspend fun setDisplayName(id: Long, displayName: String) = Unit
        override suspend fun markSynced(id: Long, syncedAt: Long) = Unit
        override suspend fun markSyncError(id: Long, error: String) = Unit
        override suspend fun clearPassword(id: Long) {
            rows[id]?.let { rows[id] = it.copy(password = null) }
        }
        override suspend fun delete(id: Long) {
            rows.remove(id)
        }
    }
}
