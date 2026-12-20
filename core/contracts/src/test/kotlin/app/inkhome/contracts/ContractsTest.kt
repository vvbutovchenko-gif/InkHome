package app.inkhome.contracts

import org.junit.Assert.*
import org.junit.Test

class ContractsTest {
    private fun observed(state: ReadingState, percent: Int? = null, id: String? = "A") =
        ReaderSnapshot(state, id, "fixture", 42L, percent)

    @Test fun menuKeepsCurrentBook() {
        assertEquals("A", observed(ReadingState.READING).activeBookId)
        assertEquals("A", observed(ReadingState.BOOK_MENU).activeBookId)
    }

    @Test fun historyAloneDoesNotImplyReading() {
        assertNull(observed(ReadingState.OUTSIDE).activeBookId)
        assertNull(observed(ReadingState.UNKNOWN).activeBookId)
        assertNull(observed(ReadingState.BOOK_MENU, id = null).activeBookId)
        assertNull(observed(ReadingState.READING, id = "  ").activeBookId)
    }

    @Test fun progressCanBeUnknownOrZero() {
        assertNull(observed(ReadingState.READING).percent)
        assertEquals(0, observed(ReadingState.READING, 0).percent)
        assertEquals(100, observed(ReadingState.READING, 100).percent)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidProgressRejected() { observed(ReadingState.READING, 101) }

    @Test(expected = IllegalArgumentException::class)
    fun negativeBrightnessRejected() { DeviceAction.SetLight(-1) }

    @Test fun unavailableIsNotSuccess() {
        val port = DevicePort { ActionResult.Unsupported("Нет доступа") }
        assertTrue(port.perform(DeviceAction.FullRefresh) is ActionResult.Unsupported)
    }

    @Test fun sentIsNotConfirmed() {
        val book = BookRef("A", "content://example/A", "A.epub", "application/epub+zip", 1, Access.READABLE)
        val opener = BookOpener { OpenResult.Sent }
        val sync = SyncPort { SyncState.Requested }
        assertFalse(opener.open(book) is OpenResult.Confirmed)
        assertFalse(sync.request() is SyncState.Confirmed)
    }
}
