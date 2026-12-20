package app.inkhome.feature.resume

import app.inkhome.contracts.Access
import app.inkhome.contracts.BookOpener
import app.inkhome.contracts.BookRef
import app.inkhome.contracts.OpenResult
import app.inkhome.contracts.ReaderSnapshot
import app.inkhome.contracts.ReadingState
import org.junit.Assert.*
import org.junit.Test

class ResumePolicyTest {
    private val book = BookRef("alpha", "content://test/alpha", "alpha.epub", "application/epub+zip", 1, Access.READABLE)
    private val text = ReaderSnapshot(ReadingState.READING, book.id, "test", 42)
    private val restore = ResumePlan.Restore(book.id)
    private var launches = 0
    private val opener = BookOpener { launches++; OpenResult.Sent }

    @Test fun eighteenBoundaryCasesWithVerifiedSnapshots() {
        val screens = mapOf(
            "text" to text,
            "book menu" to text.copy(state = ReadingState.BOOK_MENU),
            "font" to text.copy(state = ReadingState.BOOK_MENU),
            "home" to text.copy(state = ReadingState.OUTSIDE),
            "library" to text.copy(state = ReadingState.OUTSIDE),
            "sync" to text.copy(state = ReadingState.OUTSIDE)
        )
        for (mode in listOf("sleep", "power", "auto power")) {
            for ((screen, snapshot) in screens) {
                val cause = if (mode == "sleep") ResumeCause.WAKE else ResumeCause.VERIFIED_BOOT
                val reading = screen in listOf("text", "book menu", "font")
                val expected = when {
                    !reading -> ResumePlan.Shelf()
                    mode == "sleep" -> ResumePlan.LeaveReaderVisible
                    else -> restore
                }
                assertEquals("$mode $screen", expected, resumePlan(cause, snapshot, mode == "sleep" && reading))
            }
        }
    }

    @Test fun visibleTextDoesNotRelaunchEvenWhenSnapshotMissing() {
        assertEquals(ResumePlan.LeaveReaderVisible, resumePlan(ResumeCause.WAKE, readerAlreadyVisible = true))
        assertEquals(ResumePlan.LeaveReaderVisible, resumePlan(ResumeCause.VERIFIED_BOOT, text, true))
        assertEquals(restore, resumePlan(ResumeCause.WAKE, text, false))
    }

    @Test fun homeAndPreviewWinEvenWithRecentBook() {
        for (cause in listOf(ResumeCause.HOME, ResumeCause.PREVIEW)) {
            assertEquals(ResumePlan.Shelf(), resumePlan(cause, text, true))
        }
    }

    @Test fun incompleteAndUnknownObservationsNeverOpenHistory() {
        for (snapshot in listOf(null, text.copy(state = ReadingState.UNKNOWN), text.copy(bookId = null),
                text.copy(bookId = " "), text.copy(source = ""), text.copy(observedAtMillis = 0))) {
            val result = resumePlan(ResumeCause.VERIFIED_BOOT, snapshot)
            assertTrue(result is ResumePlan.Shelf && result.message != null)
        }
    }

    @Test fun bootCounterIsOnlyEvidenceOfADeviceRestart() {
        assertEquals(BootChange.UNKNOWN, bootChange(6, -1))
        assertEquals(BootChange.UNKNOWN, bootChange(6, 3))
        assertEquals(BootChange.UNKNOWN, bootChange(6, null))
        assertEquals(BootChange.FIRST_SAMPLE, bootChange(null, 6))
        assertEquals(BootChange.SAME, bootChange(6, 6))
        assertEquals(BootChange.CHANGED, bootChange(6, 7))
    }

    @Test fun waitForUnlockAndStorageThenSendOnceEvenAfterRecreation() {
        val claims = mutableSetOf<Int>()
        fun attempt() = ResumeAttempt(restore) { claims.add(9) }
        val a = attempt()
        assertNull(a.run(false, true, book, opener))
        assertNull(a.run(true, false, book, opener))
        assertTrue(claims.isEmpty())
        assertEquals(OpenResult.Sent, a.run(true, true, book, opener))
        assertNull(a.run(true, true, book, opener))
        assertNull(attempt().run(true, true, book, opener))
        assertEquals(1, launches)
    }

    @Test fun homeDuringWaitCancelsAttempt() {
        val a = ResumeAttempt(restore) { error("must not claim") }
        assertNull(a.run(false, false, null, opener))
        a.cancel()
        assertNull(a.run(true, true, book, opener))
        assertEquals(0, launches)
    }

    @Test fun missingChangedOrUnreadableBookIsTerminal() {
        for (file in listOf(null, book.copy(id = "beta"), book.copy(access = Access.MISSING),
                book.copy(access = Access.PERMISSION_REQUIRED), book.copy(access = Access.STORAGE_OFFLINE))) {
            val a = ResumeAttempt(restore) { true }
            assertTrue(a.run(true, true, file, opener) is OpenResult.Failure)
            assertNull(a.run(true, true, book, opener))
        }
        assertEquals(0, launches)
    }

    @Test fun wrongBookAndErrorsAreNeverConfirmationOrRetry() {
        for (bad in listOf(BookOpener { OpenResult.Confirmed("beta") }, BookOpener { throw SecurityException() },
                BookOpener { OpenResult.Failure("missing") })) {
            val a = ResumeAttempt(restore) { true }
            assertTrue(a.run(true, true, book, bad) is OpenResult.Failure)
            assertNull(a.run(true, true, book, opener))
        }
        assertTrue(ResumeAttempt(restore) { error("disk") }.run(true, true, book, opener) is OpenResult.Failure)
        assertEquals(0, launches)
    }
}
