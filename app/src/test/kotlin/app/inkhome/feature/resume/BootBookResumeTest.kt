package app.inkhome.feature.resume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BootBookResumeTest {

    @Test
    fun resumesBookOnceAfterColdRebootWhenUserWasReading() {
        val reading = BootResumeSnapshot(
            enabled = true,
            activeBookId = "book-42",
            activeAtBootCount = 35,
            lastConsumedBootCount = 34
        )
        // Same boot: user returned to InkHome -> never auto-reopen
        assertNull(evaluateBootBookResume(reading, isHomeEntry = true, currentBootCount = 35))
        // Preview entry (MainActivity instead of HomeActivity): never auto-reopen
        assertNull(evaluateBootBookResume(reading, isHomeEntry = false, currentBootCount = 36))
        // Next cold boot as HOME -> returns book-42
        assertEquals("book-42", evaluateBootBookResume(reading, isHomeEntry = true, currentBootCount = 36))
        // After claiming for boot 36 -> never loops in same boot
        val consumed = reading.copy(activeAtBootCount = 36, lastConsumedBootCount = 36)
        assertNull(evaluateBootBookResume(consumed, isHomeEntry = true, currentBootCount = 36))
        // Power off directly from resumed book again -> next boot (37) resumes again!
        assertEquals("book-42", evaluateBootBookResume(consumed, isHomeEntry = true, currentBootCount = 37))
    }

    @Test
    fun respectsDisabledSettingAndClearedShelfState() {
        val disabled = BootResumeSnapshot(
            enabled = false,
            activeBookId = "book-42",
            activeAtBootCount = 35
        )
        assertNull(evaluateBootBookResume(disabled, isHomeEntry = true, currentBootCount = 36))

        val clearedOnShelf = BootResumeSnapshot(
            enabled = true,
            activeBookId = null,
            activeAtBootCount = -1
        )
        assertNull(evaluateBootBookResume(clearedOnShelf, isHomeEntry = true, currentBootCount = 36))

        val unknownBoot = BootResumeSnapshot(
            enabled = true,
            activeBookId = "book-42",
            activeAtBootCount = 35
        )
        assertNull(evaluateBootBookResume(unknownBoot, isHomeEntry = true, currentBootCount = -1))
    }

    @Test
    fun resumesReaderAppDirectlyWhenOpenedFromHomeShortcut() {
        val readerOnly = BootResumeSnapshot(
            enabled = true,
            activeBookId = null,
            activeReaderPackage = "com.flyersoft.moonreader",
            activeAtBootCount = 36,
            lastConsumedBootCount = 35
        )
        assertEquals(
            BootResumeTarget.ReaderApp("com.flyersoft.moonreader"),
            evaluateBootResumeTarget(readerOnly, isHomeEntry = true, currentBootCount = 37)
        )
        assertNull(evaluateBootResumeTarget(readerOnly, isHomeEntry = true, currentBootCount = 36))
    }
}
