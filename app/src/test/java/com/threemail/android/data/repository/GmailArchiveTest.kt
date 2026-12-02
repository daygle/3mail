package com.threemail.android.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.threemail.android.data.local.ThreeMailDatabase
import com.threemail.android.data.local.entity.AccountEntity
import com.threemail.android.data.local.entity.FolderEntity
import com.threemail.android.data.local.entity.MessageEntity
import com.threemail.android.data.remote.MailRemote
import com.threemail.android.data.remote.MailRemoteFactory
import com.threemail.android.data.remote.MessageBody
import com.threemail.android.data.remote.OutgoingMessage
import com.threemail.android.data.remote.RemoteCapabilities
import com.threemail.android.data.remote.RemoteFetch
import com.threemail.android.data.remote.gmail.GmailApiClient
import com.threemail.android.data.remote.gmail.GoogleAuthHelper
import com.threemail.android.data.remote.imap.ImapClientFactory
import com.threemail.android.data.security.CredentialStore
import com.threemail.android.domain.model.Account
import com.threemail.android.domain.model.AccountType
import com.threemail.android.domain.model.Attachment
import com.threemail.android.domain.model.FolderType
import com.threemail.android.domain.model.MailFolder
import com.threemail.android.domain.model.MailMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Collections

/**
 * Gmail archiving through [MailActions], against a recording [MailRemote].
 *
 * Gmail accounts have no ARCHIVE folder in the local folder list (and no archive
 * label on the server), so the archive action must not fall back to delete() -
 * that put the message in Trash. These tests pin the intended behaviour:
 *
 *  - [MailActions.archive] removes the row locally and issues a single move to
 *    an ARCHIVE target, never a delete/trash;
 *  - [MailActions.archiveWithUndo] defers that move, and the deferred commit is
 *    still an archive (from INBOX, to ARCHIVE), not a trash;
 *  - Undo restores the local row and discards the server op entirely, so the
 *    message is back in INBOX on both sides.
 */
@RunWith(RobolectricTestRunner::class)
class GmailArchiveTest {

    private lateinit var context: Context
    private lateinit var db: ThreeMailDatabase
    private lateinit var mailActions: MailActions
    private lateinit var undoController: UndoController
    private lateinit var remote: RecordingMailRemote

    private val accountId = 1L
    private val inboxId = 2L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, ThreeMailDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        remote = RecordingMailRemote()
        val accountRepository = AccountRepository(
            accountDao = db.accountDao(),
            credentialStore = NoopCredentialStore(context)
        )
        val mailRepository = MailRepository(
            folderDao = db.folderDao(),
            messageDao = db.messageDao(),
            messageFlagDao = db.messageFlagDao()
        )
        undoController = UndoController()
        mailActions = MailActions(
            accountRepository = accountRepository,
            mailRepository = mailRepository,
            mailRemoteFactory = recordingRemoteFactory(remote),
            imapClientFactory = ImapClientFactory(GoogleAuthHelper(context)),
            undoController = undoController
        )
        seedFixtures()
    }

    @After
    fun tearDown() { if (::db.isInitialized) db.close() }

    @Test
    fun `archive unlabels from INBOX instead of trashing`() = runBlocking {
        val result = mailActions.archive(mailMessage())

        assertTrue("archive should succeed: $result", result.isSuccess)
        assertEquals("exactly one server op", 1, remote.moveCalls.size)
        val call = remote.moveCalls.single()
        assertEquals("unlabel the source folder", "INBOX", call.from.serverId)
        assertEquals(
            "archive must target the ARCHIVE type (Gmail: remove label, add none)",
            FolderType.ARCHIVE,
            call.to.type
        )
        assertTrue("archive must never call delete()/trash()", remote.deleteCalls.isEmpty())
        assertNull(
            "the row leaves the inbox locally because Gmail has no archive folder row",
            db.messageDao().getById(10L)
        )
    }

    @Test
    fun `archiveWithUndo defers an archive, not a trash`() = runBlocking {
        mailActions.archiveWithUndo(mailMessage())

        assertEquals(UndoKind.ARCHIVE, undoController.pending.value?.kind)
        assertNull("optimistic local removal", db.messageDao().getById(10L))
        assertTrue("server op is deferred until the undo window ends", remote.moveCalls.isEmpty())

        undoController.flush()

        val call = await { remote.moveCalls.firstOrNull() }
        assertNotNull("deferred commit must issue the archive move", call)
        assertEquals("INBOX", call!!.from.serverId)
        assertEquals(FolderType.ARCHIVE, call.to.type)
        assertTrue("deferred commit must not trash", remote.deleteCalls.isEmpty())
    }

    @Test
    fun `undo restores the inbox row and never touches the server`() = runBlocking {
        mailActions.archiveWithUndo(mailMessage())
        undoController.undo()

        assertNull(undoController.pending.value)
        val restored = await { db.messageDao().getById(10L) }
        assertNotNull("undo must put the message back in the inbox", restored)
        assertEquals(inboxId, restored!!.folderId)
        assertTrue("undo discards the server op", remote.moveCalls.isEmpty())
        assertTrue("undo must not trash either", remote.deleteCalls.isEmpty())
    }

    /** Polls [read] for up to ~2s: the deferred commit and the undo run off-thread. */
    private suspend fun <T> await(read: suspend () -> T?): T? {
        repeat(200) {
            read()?.let { return it }
            delay(10)
        }
        return null
    }

    private fun seedFixtures() = runBlocking {
        db.accountDao().insert(
            AccountEntity(
                id = accountId,
                email = "user@gmail.com",
                displayName = "User",
                accountType = AccountType.GMAIL
            )
        )
        db.folderDao().insert(
            FolderEntity(
                id = inboxId,
                accountId = accountId,
                serverId = "INBOX",
                name = "Inbox",
                type = FolderType.INBOX
            )
        )
        db.messageDao().insert(
            MessageEntity(
                id = 10L,
                accountId = accountId,
                folderId = inboxId,
                messageId = "gmail-msg-10",
                subject = "Subject 10",
                fromJson = "[]", toJson = "[]", ccJson = "[]", bccJson = "[]",
                date = 1_700_000_000_000L,
                syncedAt = 1_700_000_000_000L,
                remoteId = "18c1f0d2a3b4c5d6"
            )
        )
    }

    private fun mailMessage() = MailMessage(
        id = 10L,
        accountId = accountId,
        folderId = inboxId,
        messageId = "gmail-msg-10",
        subject = "Subject 10",
        from = emptyList(),
        to = emptyList(),
        cc = emptyList(),
        date = 1_700_000_000_000L,
        remoteId = "18c1f0d2a3b4c5d6"
    )

    // Under Robolectric the AndroidKeyStore-backed CredentialStore cannot
    // encrypt; Gmail accounts never read a password, but the repository still
    // constructs the store, so stub it out.
    private class NoopCredentialStore(context: Context) : CredentialStore(context) {
        override fun savePassword(email: String, password: String?) {}
        override fun getPassword(email: String): String? = null
        override fun deletePassword(email: String) {}
        override fun saveOutgoingPassword(email: String, password: String?) {}
        override fun getOutgoingPassword(email: String): String? = null
        override fun deleteOutgoingPassword(email: String) {}
    }

    private fun recordingRemoteFactory(remote: MailRemote): MailRemoteFactory {
        val base = ImapClientFactory(GoogleAuthHelper(context))
        val gmail = GmailApiClient(context)
        return object : MailRemoteFactory(base, gmail) {
            override fun create(account: Account): MailRemote = remote
        }
    }

    private data class MoveCall(
        val from: MailFolder,
        val message: MailMessage,
        val to: MailFolder
    )

    private data class DeleteCall(
        val folder: MailFolder,
        val message: MailMessage,
        val trash: MailFolder?
    )

    /**
     * Records move/delete calls instead of hitting Gmail. Both are synchronous
     * lists so assertions can run after awaiting the deferred commit/undo.
     */
    private class RecordingMailRemote : MailRemote {
        val moveCalls = Collections.synchronizedList(mutableListOf<MoveCall>())
        val deleteCalls = Collections.synchronizedList(mutableListOf<DeleteCall>())

        override suspend fun testConnection(): Result<RemoteCapabilities> =
            Result.success(RemoteCapabilities(emptyList()))

        override suspend fun fetchFolders(): Result<List<MailFolder>> =
            Result.success(emptyList())

        override suspend fun fetchMessages(
            folder: MailFolder,
            sinceCursor: Long,
            limit: Int
        ): Result<RemoteFetch> = Result.success(RemoteFetch(emptyList(), sinceCursor))

        override suspend fun move(
            from: MailFolder,
            message: MailMessage,
            to: MailFolder
        ): Result<Unit> {
            moveCalls += MoveCall(from, message, to)
            return Result.success(Unit)
        }

        override suspend fun delete(
            folder: MailFolder,
            message: MailMessage,
            trash: MailFolder?
        ): Result<Unit> {
            deleteCalls += DeleteCall(folder, message, trash)
            return Result.success(Unit)
        }

        // Other paths aren't exercised; failing loud catches a future regression.
        override suspend fun fetchBody(folder: MailFolder, message: MailMessage): Result<MessageBody> = notStubbed()
        override suspend fun setSeen(folder: MailFolder, message: MailMessage, seen: Boolean): Result<Unit> = notStubbed()
        override suspend fun setFlagged(folder: MailFolder, message: MailMessage, flagged: Boolean): Result<Unit> = notStubbed()
        override suspend fun downloadAttachment(
            folder: MailFolder,
            message: MailMessage,
            attachment: Attachment,
            dest: File
        ): Result<File> = notStubbed()
        override suspend fun send(message: OutgoingMessage): Result<Unit> = notStubbed()
        override suspend fun sendRaw(messageBytes: ByteArray): Result<Unit> = notStubbed()
        override suspend fun appendDraft(draftsFolder: MailFolder, message: OutgoingMessage): Result<Unit> = notStubbed()

        private fun notStubbed(): Nothing =
            error("RecordingMailRemote method not stubbed for this test")
    }
}
