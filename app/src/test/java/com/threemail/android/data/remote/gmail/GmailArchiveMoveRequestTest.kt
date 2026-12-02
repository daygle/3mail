package com.threemail.android.data.remote.gmail

import com.threemail.android.domain.model.FolderType
import com.threemail.android.domain.model.MailFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire shape of a Gmail move, without a live Gmail service.
 *
 * Gmail has no archive label: archiving is removing the source label (INBOX)
 * and adding nothing, while a real move adds the target label and removes the
 * source. The two must never be confused, because the archive path used to fall
 * through to `trash()` when no ARCHIVE label existed. [GmailRemote.moveRequest]
 * is the pure decision point behind [GmailRemote.move], so these assertions are
 * what pins "unlabelled from INBOX rather than trashed" at the API level.
 */
class GmailArchiveMoveRequestTest {

    private fun folder(serverId: String, type: FolderType, name: String = serverId) =
        MailFolder(accountId = 1L, serverId = serverId, name = name, type = type)

    private val inbox = folder("INBOX", FolderType.INBOX)
    private val archiveTarget = folder("", FolderType.ARCHIVE, name = "Archive")

    @Test
    fun `archive target removes INBOX and adds no label`() {
        val request = GmailRemote.moveRequest(from = inbox, to = archiveTarget)

        assertEquals(listOf("INBOX"), request.removeLabelIds)
        assertTrue(
            "archive must not add a label - Gmail rejects unknown/system ids and " +
                "an add would have made this a move, not an archive: ${request.addLabelIds}",
            request.addLabelIds.isNullOrEmpty()
        )
    }

    @Test
    fun `ALL_MAIL target is treated as an archive too`() {
        val request = GmailRemote.moveRequest(
            from = inbox,
            to = folder("ALL_MAIL", FolderType.ALL_MAIL, name = "All Mail")
        )

        assertEquals(listOf("INBOX"), request.removeLabelIds)
        assertTrue(request.addLabelIds.isNullOrEmpty())
    }

    @Test
    fun `moving to a real label adds it and removes INBOX`() {
        val request = GmailRemote.moveRequest(
            from = inbox,
            to = folder("Label_42", FolderType.CUSTOM, name = "Projects")
        )

        assertEquals(listOf("Label_42"), request.addLabelIds)
        assertEquals(listOf("INBOX"), request.removeLabelIds)
    }

    @Test
    fun `archiving from a labelled folder removes only that label`() {
        // Archiving a message the user had filed under a custom label must
        // unlabel that folder, not blindly strip INBOX.
        val request = GmailRemote.moveRequest(
            from = folder("Label_7", FolderType.CUSTOM, name = "Receipts"),
            to = archiveTarget
        )

        assertEquals(listOf("Label_7"), request.removeLabelIds)
        assertTrue(request.addLabelIds.isNullOrEmpty())
    }
}
