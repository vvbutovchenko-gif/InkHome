package app.inkhome.feature.home

import app.inkhome.contracts.*
import app.inkhome.data.catalog.Entry
import app.inkhome.data.catalog.nextOpened
import org.junit.Assert.*
import org.junit.Test

class HomeModelTest {
    @Test fun swipingAcrossRecentBooksLeavesHistoryUntouched() {
        val original = shelf(catalog)
        assertEquals(listOf("3","2","4"), original.atIndex(1, ShelfMode.FEATURED).ids())
        assertEquals(listOf("2"), original.atIndex(2, ShelfMode.SINGLE).ids())
        assertTrue(shelf(emptyList()).atIndex(1, ShelfMode.SINGLE).entries.isEmpty())
        assertEquals(listOf("4","3","2"), original.ids())
        assertEquals(original.ids(), shelf(catalog).ids())
    }

    private fun entry(id: Int, progress: Int? = null, access: Access = Access.READABLE) = Entry(
        BookRef("$id", "content://test/$id", "Одинаковое имя.fb2", "application/x-fb2", 1, access),
        100, 1, id.toLong(), progress
    )
    private val catalog = (1..4).map { entry(it) }
    private fun shelf(rows: List<Entry>, mode: ShelfMode = ShelfMode.FEATURED) = homeShelf(rows, mode)
    private fun Shelf.ids() = entries.map { it.book.id }

    @Test fun emptyLibraryAndNoHistoryHaveDifferentHints() {
        assertFalse(shelf(emptyList()).hasCatalog)
        val unread = shelf(listOf(entry(1).copy(opened = null)))
        assertTrue(unread.hasCatalog)
        assertTrue(unread.entries.isEmpty())
    }

    @Test fun zeroThroughFourBooksWithSameNameHaveUniqueTargets() {
        for (size in 0..4) {
            val result = shelf(catalog.take(size))
            assertEquals((size downTo 1).take(3).map { "content://test/$it" }, result.entries.map { it.book.uri })
        }
    }

    @Test fun sendingSecondAgainMovesJustThatIdOnce() {
        val updated = catalog.map {
            if (it.book.id != "3") it else it.copy(opened = nextOpened(it.opened, "3", OpenResult.Sent, 55))
        }
        assertEquals(listOf("3", "4", "2"), shelf(updated).ids())
    }

    @Test fun failedOrMismatchedTransmissionDoesNotChangeHistory() {
        for (result in listOf(OpenResult.Failure("Ошибка"), OpenResult.Confirmed("2"))) {
            assertEquals(1L, nextOpened(1, "1", result, 15))
        }
    }

    @Test fun changingLayoutIsReversibleWithoutMutatingCatalog() {
        assertEquals(listOf("4"), shelf(catalog, ShelfMode.SINGLE).ids())
        assertEquals(listOf("4", "3", "2"), shelf(catalog, ShelfMode.EQUAL).ids())
        assertEquals(listOf("4", "3", "2"), shelf(catalog).ids())
    }

    @Test fun inaccessibleRowsDoNotReplaceReadableTitles() {
        val lost = Access.entries.filterNot { it == Access.READABLE }.mapIndexed { i, a -> entry(10 + i, access = a) }
        assertEquals(shelf(catalog), shelf(catalog + lost))
    }

    @Test fun missingCoverAndMissingProgressAreIndependentOfZero() {
        val unknown = shelf(listOf(entry(1)))
        assertNull(unknown.entries.single().book.coverUri)
        assertNull(unknown.entries.single().progress)
        assertEquals("Недавно открывали", unknown.title)
        for (progress in listOf(0, 64, 100)) {
            val known = shelf(listOf(entry(1, progress)))
            assertEquals(progress, known.entries.single().progress)
            assertEquals(if (progress == 100) "Недавно открывали" else "Продолжить чтение", known.title)
        }
    }

    @Test fun pinsSwapAndReplaceWithoutDuplicates() {
        val changed = HomeOptions().pin(0, FILES).pin(2, "com.example/.App")
        assertEquals(listOf(FILES, READER, "com.example/.App"), changed.pins)
        assertEquals(changed, changed.pin(0, FILES))
    }

    @Test fun preferencesRoundTripIncludingUnavailableApplication() {
        ShelfMode.entries.forEach { mode ->
            val selected = HomeOptions(mode, "reader.test", hidden = setOf(Strip.APPS, Strip.SYNC))
                .pin(0, "missing.test/.Gone")
            assertEquals(selected, HomeOptions.decode(selected.encode()))
        }
    }

    @Test fun corruptPrefsFallBackToUsableHome() {
        assertEquals(HomeOptions(), HomeOptions.decode(mapOf(
            "mode" to "removed", "reader" to "", "pins" to "a,a,b", "hidden" to "unknown"
        )))
    }
}
