package com.astra.player.player

import com.astra.player.vfs.SmbConnectionPool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.channels.ClosedByInterruptException
import java.util.concurrent.ExecutionException

class LibraryScrollAndSmbCancellationTest {

    @Test
    fun `directory scroll memory preserves position across reopen and trailing slashes`() {
        val memory = LibraryScrollMemory()
        val key = LibraryScrollMemory.directoryScopeKey("smb://nas-1/Videos/Japan/")
        val sameKeyNoSlash = LibraryScrollMemory.directoryScopeKey("smb://nas-1/Videos/Japan")

        assertEquals(key, sameKeyNoSlash)
        memory.save(key, firstVisibleItemIndex = 14, firstVisibleItemScrollOffset = 72)

        val restored = memory.get(sameKeyNoSlash, itemCount = 40)
        assertEquals(14, restored.firstVisibleItemIndex)
        assertEquals(72, restored.firstVisibleItemScrollOffset)
    }

    @Test
    fun `directory scroll memory clamps index when entries shrink and preserves tabs across sort clear`() {
        val memory = LibraryScrollMemory()
        val dirKey = LibraryScrollMemory.directoryScopeKey("file:///sdcard/Movies")
        memory.save(dirKey, firstVisibleItemIndex = 20, firstVisibleItemScrollOffset = 48)
        memory.save(LibraryScrollMemory.RECENT_SCOPE_KEY, firstVisibleItemIndex = 5, firstVisibleItemScrollOffset = 18)
        memory.save(LibraryScrollMemory.FAVORITES_SCOPE_KEY, firstVisibleItemIndex = 2, firstVisibleItemScrollOffset = 9)

        val clamped = memory.get(dirKey, itemCount = 8)
        assertEquals(7, clamped.firstVisibleItemIndex)
        assertEquals(0, clamped.firstVisibleItemScrollOffset)

        memory.clearDirectoryScopes()
        assertEquals(LibraryScrollPosition(0, 0), memory.get(dirKey, itemCount = 8))
        assertEquals(LibraryScrollPosition(5, 18), memory.get(LibraryScrollMemory.RECENT_SCOPE_KEY, itemCount = 20))
        assertEquals(LibraryScrollPosition(2, 9), memory.get(LibraryScrollMemory.FAVORITES_SCOPE_KEY, itemCount = 10))
    }

    @Test
    fun `smb interrupt cancellation detector distinguishes interrupts from transport io errors`() {
        val wrappedInterrupt = ExecutionException(RuntimeException(InterruptedException("cancelled")))
        assertTrue(SmbConnectionPool.isInterruptCancellation(wrappedInterrupt))
        assertTrue(SmbConnectionPool.isInterruptCancellation(InterruptedIOException("aborted")))
        assertTrue(SmbConnectionPool.isInterruptCancellation(ClosedByInterruptException()))

        val realIoFailure = IOException("Connection reset by peer")
        assertFalse(SmbConnectionPool.isInterruptCancellation(realIoFailure))
    }
}
