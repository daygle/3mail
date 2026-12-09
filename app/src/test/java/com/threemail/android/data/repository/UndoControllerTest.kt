package com.threemail.android.data.repository

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class UndoControllerTest {

    private suspend fun awaitCount(counter: AtomicInteger, expected: Int) {
        withTimeout(2_000) { while (counter.get() < expected) yield() }
    }

    @Test
    fun `undo runs revert only`() = runBlocking {
        val controller = UndoController()
        val commits = AtomicInteger()
        val reverts = AtomicInteger()
        controller.enqueue(UndoKind.ARCHIVE, { commits.incrementAndGet() }, { reverts.incrementAndGet() })

        controller.undo()
        controller.undo() // second tap is a no-op
        controller.flush() // nothing left to commit
        awaitCount(reverts, 1)

        assertEquals(0, commits.get())
        assertEquals(1, reverts.get())
        assertNull(controller.pending.value)
    }

    @Test
    fun `enqueue commits the previous pending action exactly once`() = runBlocking {
        val controller = UndoController()
        val commits = AtomicInteger()
        controller.enqueue(UndoKind.DELETE, { commits.incrementAndGet() }, {})
        controller.enqueue(UndoKind.DELETE, {}, {})
        awaitCount(commits, 1)

        controller.undo() // reverts the second, must not re-commit the first
        assertEquals(1, commits.get())
    }
}
