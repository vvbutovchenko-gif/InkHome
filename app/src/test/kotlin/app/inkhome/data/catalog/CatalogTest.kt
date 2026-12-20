package app.inkhome.data.catalog

import app.inkhome.contracts.*
import app.inkhome.feature.library.pageAt
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CatalogTest {
    private val fb = """<FictionBook xmlns:l="http://www.w3.org/1999/xlink">
        <description><title-info><author><first-name>Анна</first-name><last-name>Белова</last-name></author>
        <book-title>Тихий берег</book-title><coverpage><image l:href="#x"/></coverpage></title-info></description>
        <body><p>Текст</p></body><binary id="x">AQID</binary></FictionBook>"""
    private fun zip(vararg files: Pair<String, String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for ((path, text) in files) {
                out.putNextEntry(ZipEntry(path))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
    private fun item(id: String) = Item(id, "content://fixture/$id", "роман.fb2", "application/fb2", 840, 69)
    private fun rows() = (0..24).map { n ->
        val book = BookRef(n.toString(), "content://fixture/$n", "Файл-$n.epub", "application/epub+zip",
            100L + n, Access.READABLE, if (n == 0) null else "Книга ${n % 4}",
            if (n == 0) null else "Автор ${n % 8}")
        Entry(book, 100, 1, if (n == 0) null else 500L - n, listOf(null, 0, 64, 100)[n%4])
    }

    @Test fun fb2AndCompressedFb2() {
        for (name in listOf("пример.fb2", "пример.FB2.ZIP")) {
            val m = BookMetadata.read(name) {
                if (name.endsWith("ZIP")) zip("folder/book.fb2" to fb).inputStream() else fb.byteInputStream()
            }
            assertEquals("Тихий берег", m.title)
            assertEquals("Анна Белова", m.author)
            assertArrayEquals(byteArrayOf(1,2,3), m.image)
        }
    }

    @Test fun epub2And3ResolveRelativeCover() {
        for (v2 in listOf(true, false)) {
            val meta = if (v2) """<meta name="cover" content="a"/>""" else ""
            val flags = if (v2) "" else """properties="cover-image" """
            val book = zip("META-INF/container.xml" to """<container><rootfile full-path="X/b.opf"/></container>""",
                "X/b.opf" to """<package xmlns:dc="urn:test"><metadata><dc:title>Маяк</dc:title>
                <dc:creator>Автор</dc:creator>$meta</metadata><manifest><item id="a"
                media-type="image/jpeg" href="../Images/my%20cover.jpg" $flags/></manifest></package>""",
                "Images/my cover.jpg" to "thumbnail")
            val result = BookMetadata.read("a.epub") { book.inputStream() }
            assertEquals("Маяк", result.title)
            assertEquals("Автор", result.author)
            assertArrayEquals("thumbnail".toByteArray(), result.image)
        }
    }

    @Test fun hugeEmbeddedImageDoesNotBreakTitle() {
        val m = BookMetadata.read("x.fb2") { fb.replace("AQID", "A".repeat(5300000)).byteInputStream() }
        assertNull(m.image)
        assertEquals("Тихий берег", m.title)
    }

    @Test fun offlineCardAndRevokedFolderDoNotEraseHistory() {
        val entry = rows()[1]
        val before = Shelf(mapOf("1" to entry), mapOf("card" to setOf("1")))
        for (exception in listOf(SecurityException(), java.io.IOException())) {
            val next = scan(before, listOf("card"), Indexer(500, { error("unused") }, { _, _ -> null }),
                { throw exception }, { true })
            val row = next.shelf.entries.getValue("1")
            assertEquals(entry.opened, row.opened)
            assertEquals(entry.progress, row.progress)
            assertEquals(if (exception is SecurityException) Access.PERMISSION_REQUIRED else Access.STORAGE_OFFLINE, row.book.access)
            assertEquals(1, next.counts.offline)
        }
    }

    @Test fun twoScansWithNestedDuplicateNamesAndCorruption() {
        val tree = mutableListOf(item("path/1"), item("path/2"), item("path/sub/1"))
        var reads = 0
        fun run(previous: Shelf, now: Long) = scan(previous, listOf("root","root/sub"),
            Indexer(now, {
                reads++
                BookMetadata.read(it.name) { if (it.id == "path/2") "<broken>".byteInputStream() else fb.byteInputStream() }
            }, { _, _ -> null }), { if (it == "root") tree else tree.filter { f -> f.id.startsWith("path/sub") } }, { true })
        val first = run(Shelf(emptyMap(), emptyMap()), 500)
        assertEquals(Counts(added=3, fallback=1), first.counts)
        assertEquals("роман.fb2", first.shelf.entries.getValue("path/2").title)
        val same = run(first.shelf, 600)
        assertEquals(Counts(skipped=3), same.counts)
        assertEquals(3, reads)
        tree[0] = tree[0].copy(modified = 71)
        tree.removeAt(1)
        tree += item("path/3")
        val changed = run(same.shelf, 700)
        assertEquals(Counts(added=1, updated=1, skipped=1, missing=1), changed.counts)
        assertEquals(500L, changed.shelf.entries.getValue("path/1").book.firstSeenAtMillis)
        assertEquals(700L, changed.shelf.entries.getValue("path/3").book.firstSeenAtMillis)
        assertEquals(Access.MISSING, changed.shelf.entries.getValue("path/2").book.access)
        assertEquals(5, reads)
    }

    @Test fun searchAndFilter() {
        val all = rows()
        assertEquals(25, all.select(Query()).size)
        assertEquals(6, all.select(Query("кНИга 3", filter=ReadingFilter.FINISHED)).size)
        assertEquals(1, all.select(Query("фАйЛ-21")).size)
        assertEquals(3, all.select(Query("аВТОР 7")).size)
        assertTrue(all.select(Query("абракадабра")).isEmpty())
        assertEquals(7, all.select(Query(filter=ReadingFilter.UNKNOWN)).size)
        for (state in listOf(ReadingFilter.NEW, ReadingFilter.READING, ReadingFilter.FINISHED)) {
            assertEquals(6, all.select(Query(filter=state)).size)
        }
    }

    @Test fun allOrdersAreStableAndUnknownAlwaysLast() {
        for (sort in SortBy.entries) for (reverse in listOf(false,true)) {
            val query = Query(order=sort, descending=reverse)
            val actual = rows().select(query)
            assertEquals(actual, rows().reversed().select(query))
            assertEquals(25, actual.map { it.book.id }.distinct().size)
            when (sort) {
                SortBy.ADDED -> assertEquals(if (reverse) "24" else "0", actual.first().book.id)
                SortBy.NAME -> assertEquals(if (reverse) "Файл-0.epub" else "Книга 0", actual.first().title)
                SortBy.AUTHOR -> {
                    assertEquals(if (reverse) "Автор 7" else "Автор 0", actual.first().book.author)
                    assertNull(actual.last().book.author)
                }
                SortBy.PROGRESS -> {
                    assertEquals(if (reverse) 100 else 0, actual.first().progress)
                    assertNull(actual.last().progress)
                }
                SortBy.LAST_OPENED -> {
                    assertEquals(if (reverse) 499L else 476L, actual.first().opened)
                    assertNull(actual.last().opened)
                }
            }
        }
    }

    @Test fun failedLaunchPreservesOrder() {
        assertEquals(30L, nextOpened(30L, "a", OpenResult.Failure("bad"), 80))
        assertEquals(30L, nextOpened(30L, "a", OpenResult.Confirmed("b"), 80))
        assertEquals(80L, nextOpened(30L, "a", OpenResult.Sent, 80))
        assertEquals(80L, nextOpened(null, "a", OpenResult.Confirmed("a"), 80))
    }

    @Test fun everyPageHasUniqueRowsAndClampsAfterSearch() {
        val all = rows().select(Query())
        for (size in 1..6) {
            val total = all.pageAt(0, size).total
            assertEquals(all, (0 until total).flatMap { all.pageAt(it, size).items })
            assertEquals(total - 1, all.pageAt(500, size).index)
            assertEquals(0, all.take(1).pageAt(total, size).index)
            val empty = all.take(0).pageAt(total, size)
            assertEquals(1, empty.total)
            assertTrue(empty.items.isEmpty())
        }
    }

    @Test fun recentBooksExcludeUnknownLaunchesAndOfflineFiles() {
        val books = rows().toMutableList()
        assertEquals(listOf("1","2","3"), books.recentBooks().map { it.book.id })
        books[1] = books[1].copy(book = books[1].book.copy(access = Access.STORAGE_OFFLINE))
        books[0] = books[0].copy(opened = nextOpened(null, "0", OpenResult.Failure("cancel"), 600))
        assertEquals(listOf("2","3","4"), books.recentBooks().map { it.book.id })
        books[3] = books[3].copy(opened = nextOpened(books[3].opened, "3", OpenResult.Sent, 601))
        assertEquals(listOf("3","2","4"), books.recentBooks().map { it.book.id })
    }

    @Test fun revokeAndRegrantFolderRestoresAccessWithoutLosingHistoryOrFirstSeen() {
        val initialItems = listOf(
            Item("ext:books/a.epub", "content://ext/tree/old/document/a.epub", "IH-Alpha.epub", "application/epub+zip", 20759, 100),
            Item("ext:books/b.fb2", "content://ext/tree/old/document/b.fb2", "IH-Beta.fb2", "application/x-fb2", 19515, 200)
        )
        var extracts = 0
        val first = scan(
            Shelf(emptyMap(), emptyMap()),
            listOf("root/internal"),
            Indexer(1000L, { extracts++; Metadata("Название ${it.name}", "Автор") }, { id, _ -> "file:///cache/$id.jpg" }),
            { initialItems },
            { true }
        )
        assertEquals(Counts(added = 2), first.counts)
        assertEquals(2, extracts)

        val withHistory = first.shelf.copy(
            entries = first.shelf.entries.mapValues { (id, e) ->
                if (id == "ext:books/a.epub") e.copy(opened = 2000L, progress = 42)
                else e.copy(opened = 2500L, progress = null)
            }
        )

        // Revoke SAF permission -> SecurityException marks entries PERMISSION_REQUIRED without erasing history.
        val revoked = scan(
            withHistory,
            listOf("root/internal"),
            Indexer(3000L, { error("must not extract on revoked root") }, { _, _ -> null }),
            { throw SecurityException("Permission revoked") },
            { true }
        )
        assertEquals(Counts(offline = 1), revoked.counts)
        assertTrue(revoked.shelf.entries.values.all { it.book.access == Access.PERMISSION_REQUIRED })
        assertTrue(revoked.shelf.entries.values.toList().recentBooks().isEmpty())
        assertEquals(1000L, revoked.shelf.entries.getValue("ext:books/a.epub").book.firstSeenAtMillis)
        assertEquals(2000L, revoked.shelf.entries.getValue("ext:books/a.epub").opened)
        assertEquals(42, revoked.shelf.entries.getValue("ext:books/a.epub").progress)

        // Re-grant permission with refreshed tree URI -> restored to READABLE, zero duplicates, history & firstSeen intact.
        val regrantedItems = initialItems.map { it.copy(uri = it.uri.replace("/tree/old/", "/tree/new/")) }
        val restored = scan(
            revoked.shelf,
            listOf("root/internal"),
            Indexer(4000L, { extracts++; Metadata("Не должно читаться", "X") }, { _, _ -> null }),
            { regrantedItems },
            { true }
        )
        assertEquals(Counts(skipped = 2), restored.counts)
        assertEquals(2, extracts)
        assertEquals(2, restored.shelf.entries.size)
        val a = restored.shelf.entries.getValue("ext:books/a.epub")
        val b = restored.shelf.entries.getValue("ext:books/b.fb2")
        assertEquals(Access.READABLE, a.book.access)
        assertEquals(Access.READABLE, b.book.access)
        assertEquals("content://ext/tree/new/document/a.epub", a.book.uri)
        assertEquals(1000L, a.book.firstSeenAtMillis)
        assertEquals(2000L, a.opened)
        assertEquals(42, a.progress)
        assertEquals("file:///cache/ext:books/a.epub.jpg", a.book.coverUri)
        assertEquals(listOf("ext:books/b.fb2", "ext:books/a.epub"), restored.shelf.entries.values.toList().recentBooks().map { it.book.id })
    }

    @Test fun detachAndReattachFolderPreservesHistoryDatesAndAvoidsDuplicates() {
        val file = Item("ext:books/a.epub", "content://ext/tree/r1/document/a.epub", "IH-Alpha.epub", "application/epub+zip", 20759, 100)
        val first = scan(
            Shelf(emptyMap(), emptyMap()),
            listOf("r1"),
            Indexer(1000L, { Metadata("Alpha", "InkHome") }, { _, _ -> null }),
            { listOf(file) },
            { true }
        )
        val withHistory = first.shelf.copy(
            entries = first.shelf.entries.mapValues { (_, e) -> e.copy(opened = 1500L, progress = 15) }
        )

        val detached = detachRoot(withHistory, "r1")
        assertTrue(detached.members.isEmpty())
        val detachedEntry = detached.entries.getValue("ext:books/a.epub")
        assertEquals(Access.MISSING, detachedEntry.book.access)
        assertEquals(1000L, detachedEntry.book.firstSeenAtMillis)
        assertEquals(1500L, detachedEntry.opened)
        assertEquals(15, detachedEntry.progress)

        val reattached = scan(
            detached,
            listOf("r1"),
            Indexer(9000L, { error("unchanged file must skip metadata read") }, { _, _ -> null }),
            { listOf(file) },
            { true }
        )
        assertEquals(Counts(skipped = 1), reattached.counts)
        assertEquals(1, reattached.shelf.entries.size)
        val restored = reattached.shelf.entries.getValue("ext:books/a.epub")
        assertEquals(Access.READABLE, restored.book.access)
        assertEquals(1000L, restored.book.firstSeenAtMillis)
        assertEquals(1500L, restored.opened)
        assertEquals(15, restored.progress)
    }

    @Test fun overlappingRootsDetachParentKeepsSubtreeBookAndSwitchesUriOnRescan() {
        val parentOnly = Item("ext:root/one.fb2", "content://ext/tree/parent/document/one.fb2", "one.fb2", "application/x-fb2", 100, 10)
        val sharedParentUri = Item("ext:root/sub/two.fb2", "content://ext/tree/parent/document/sub%2Ftwo.fb2", "two.fb2", "application/x-fb2", 200, 20)
        val sharedSubUri = sharedParentUri.copy(uri = "content://ext/tree/sub/document/sub%2Ftwo.fb2")

        val initial = scan(
            Shelf(emptyMap(), emptyMap()),
            listOf("parent", "parent/sub"),
            Indexer(500L, { Metadata(it.name, "Author") }, { _, _ -> null }),
            { root -> if (root == "parent") listOf(parentOnly, sharedParentUri) else listOf(sharedSubUri) },
            { true }
        )
        assertEquals(Counts(added = 2), initial.counts)
        assertEquals(2, initial.shelf.entries.size)
        assertEquals(sharedParentUri.uri, initial.shelf.entries.getValue(sharedParentUri.id).book.uri)

        val afterDetach = detachRoot(initial.shelf, "parent")
        assertEquals(Access.MISSING, afterDetach.entries.getValue(parentOnly.id).book.access)
        assertEquals(Access.READABLE, afterDetach.entries.getValue(sharedParentUri.id).book.access)

        val afterRescan = scan(
            afterDetach,
            listOf("parent/sub"),
            Indexer(700L, { error("unchanged shared file must skip re-read") }, { _, _ -> null }),
            { listOf(sharedSubUri) },
            { true }
        )
        assertEquals(Counts(skipped = 1), afterRescan.counts)
        assertEquals(sharedSubUri.uri, afterRescan.shelf.entries.getValue(sharedParentUri.id).book.uri)
        assertEquals(Access.READABLE, afterRescan.shelf.entries.getValue(sharedParentUri.id).book.access)
        assertEquals(Access.MISSING, afterRescan.shelf.entries.getValue(parentOnly.id).book.access)
    }

    @Test fun duplicateIdsWithinRootAndSameFilenamesAcrossFolders() {
        val dupA1 = Item("ext:f1/IH-01.fb2", "content://ext/tree/r/document/f1%2FIH-01.fb2", "IH-01.fb2", "application/x-fb2", 500, 10)
        val dupA2 = dupA1.copy(bytes = 999)
        val sameNameOtherFolder = Item("ext:f2/IH-01.fb2", "content://ext/tree/r/document/f2%2FIH-01.fb2", "IH-01.fb2", "application/x-fb2", 600, 11)

        val result = scan(
            Shelf(emptyMap(), emptyMap()),
            listOf("r"),
            Indexer(500L, { Metadata(null, null) }, { _, _ -> null }),
            { listOf(dupA1, dupA2, sameNameOtherFolder) },
            { true }
        )
        assertEquals(Counts(added = 2), result.counts)
        assertEquals(2, result.shelf.entries.size)
        assertEquals(500L, result.shelf.entries.getValue(dupA1.id).bytes)
        assertEquals(600L, result.shelf.entries.getValue(sameNameOtherFolder.id).bytes)
    }

    @Test fun zeroModifiedTimeAndMissingThumbnailReExtractWhilePreservingHistory() {
        val noDate = Item("ext:nodate.fb2", "content://ext/nodate.fb2", "nodate.fb2", "application/x-fb2", 300, 0L)
        var reads = 0
        val first = scan(
            Shelf(emptyMap(), emptyMap()),
            listOf("r"),
            Indexer(1000L, { reads++; Metadata("V$reads", "Автор") }, { id, _ -> "file:///cache/$id.jpg" }),
            { listOf(noDate) },
            { true }
        )
        val opened = first.shelf.copy(entries = first.shelf.entries.mapValues { (_, e) -> e.copy(opened = 1234L, progress = 55) })

        val second = scan(
            opened,
            listOf("r"),
            Indexer(2000L, { reads++; Metadata("V$reads", "Автор") }, { id, _ -> "file:///cache/$id.jpg" }),
            { listOf(noDate) },
            { true }
        )
        assertEquals(Counts(updated = 1), second.counts)
        assertEquals(2, reads)
        val row = second.shelf.entries.getValue(noDate.id)
        assertEquals("V2", row.book.title)
        assertEquals(1000L, row.book.firstSeenAtMillis)
        assertEquals(1234L, row.opened)
        assertEquals(55, row.progress)

        // With valid modified time, missing thumbnail cache also forces re-extract while preserving history.
        val dated = noDate.copy(modified = 50L)
        val third = scan(
            second.shelf.copy(entries = mapOf(dated.id to row.copy(modified = 50L))),
            listOf("r"),
            Indexer(3000L, { reads++; Metadata("V$reads", "Автор") }, { id, _ -> "file:///cache/$id-new.jpg" }),
            { listOf(dated) },
            { false }
        )
        assertEquals(Counts(updated = 1), third.counts)
        assertEquals(3, reads)
        assertEquals(1000L, third.shelf.entries.getValue(dated.id).book.firstSeenAtMillis)
        assertEquals(1234L, third.shelf.entries.getValue(dated.id).opened)
    }

    @Test fun metadataBlocksExternalEntityAndPreservesTitleOnBrokenBase64Cover() {
        val secretFile = java.io.File.createTempFile("ih05-xxe-", ".txt")
        try {
            secretFile.writeText("SECRET_XXE_TOKEN")
            val xxe = """<!DOCTYPE foo [<!ENTITY xxe SYSTEM "${secretFile.toURI()}">]><FictionBook><description><title-info><book-title>&xxe;</book-title></title-info></description></FictionBook>"""
            val meta = runCatching { BookMetadata.read("xxe.fb2") { xxe.byteInputStream() } }.getOrNull()
            if (meta != null) {
                assertNull("External entity must not populate title", meta.title)
            }
        } finally {
            secretFile.delete()
        }

        val brokenCover = """<FictionBook xmlns:l="http://www.w3.org/1999/xlink">
            <description><title-info><author><first-name>Иван</first-name><middle-name>Петрович</middle-name><last-name>Соколов</last-name></author>
            <book-title>Северный путь</book-title><coverpage><image l:href="#c"/></coverpage></title-info></description>
            <body><p>Текст</p></body><binary id="c">A</binary></FictionBook>"""
        val meta = BookMetadata.read("broken.fb2") { brokenCover.byteInputStream() }
        assertEquals("Северный путь", meta.title)
        assertEquals("Иван Петрович Соколов", meta.author)
        assertNull(meta.image)
    }

    @Test fun largeTreeFiveThousandBooksScanAndSelectBudgetForIh14() {
        val count = 5000
        val tree = MutableList(count) { i ->
            val ext = if (i % 2 == 0) "epub" else "fb2"
            Item(
                id = "ext:lib/dir${i / 100}/book_$i.$ext",
                uri = "content://ext/tree/lib/document/dir${i / 100}%2Fbook_$i.$ext",
                name = "Book-$i.$ext",
                mime = if (ext == "epub") "application/epub+zip" else "application/x-fb2",
                bytes = 10_000L + i,
                modified = 1_700_000_000_000L + i
            )
        }
        var extracts = 0
        val t0 = System.nanoTime()
        val first = scan(
            Shelf(emptyMap(), emptyMap()),
            listOf("lib"),
            Indexer(10_000L, { item ->
                extracts++
                val n = item.name.substringAfter('-').substringBefore('.').toInt()
                Metadata(
                    title = if (n % 2 == 0) "Книга ${5000 - n}" else "Book ${5000 - n}",
                    author = if (n % 5 == 0) null else "Автор ${n % 120}"
                )
            }, { _, _ -> null }),
            { tree },
            { true }
        )
        val fullScanMs = (System.nanoTime() - t0) / 1_000_000L
        assertEquals(Counts(added = count), first.counts)
        assertEquals(count, extracts)

        // Repeat scan with no changes -> 0 metadata reads.
        val t1 = System.nanoTime()
        val repeat = scan(
            first.shelf,
            listOf("lib"),
            Indexer(11_000L, { extracts++; Metadata() }, { _, _ -> null }),
            { tree },
            { true }
        )
        val noopScanMs = (System.nanoTime() - t1) / 1_000_000L
        assertEquals(Counts(skipped = count), repeat.counts)
        assertEquals(count, extracts)

        // Incremental scan: 10 updated, 10 deleted, 10 added.
        val mutated = tree.toMutableList()
        for (i in 0 until 10) mutated[i] = mutated[i].copy(modified = mutated[i].modified + 1000L)
        for (i in 10 until 20) mutated.removeAt(10)
        for (i in 0 until 10) {
            mutated += Item("ext:lib/new/n_$i.fb2", "content://ext/tree/lib/document/n_$i.fb2", "New-$i.fb2", "application/x-fb2", 5000L, 1_700_009_000_000L + i)
        }
        val t2 = System.nanoTime()
        val delta = scan(
            repeat.shelf,
            listOf("lib"),
            Indexer(12_000L, { extracts++; Metadata("Обновлённая", "Автор 1") }, { _, _ -> null }),
            { mutated },
            { true }
        )
        val deltaScanMs = (System.nanoTime() - t2) / 1_000_000L
        assertEquals(Counts(added = 10, updated = 10, skipped = count - 20, missing = 10), delta.counts)
        assertEquals(count + 20, extracts)

        // Populate opened/progress on subset and benchmark select() across all SortBy orders.
        val visible = delta.shelf.entries.values
            .filter { it.book.access != Access.MISSING }
            .mapIndexed { idx, e ->
                e.copy(
                    opened = if (idx % 4 == 0) 50_000L + idx else null,
                    progress = if (idx % 3 == 0) idx % 101 else null
                )
            }
        val t3 = System.nanoTime()
        for (sort in SortBy.entries) {
            val sorted = visible.select(Query(order = sort, descending = true))
            assertEquals(count, sorted.size)
            assertEquals(count, sorted.map { it.book.id }.distinct().size)
            when (sort) {
                SortBy.AUTHOR -> assertNull(sorted.last().book.author)
                SortBy.LAST_OPENED -> assertNull(sorted.last().opened)
                SortBy.PROGRESS -> assertNull(sorted.last().progress)
                else -> Unit
            }
        }
        val selectAllSortsMs = (System.nanoTime() - t3) / 1_000_000L
        val searchHits = visible.select(Query(text = "Автор 77"))
        assertTrue(searchHits.isNotEmpty())
        assertEquals(3, visible.recentBooks().size)

        println("IH05_BENCH_5000: fullScanMs=$fullScanMs noopScanMs=$noopScanMs deltaScanMs=$deltaScanMs selectAll5SortsMs=$selectAllSortsMs")
        assertTrue("Full scan of 5000 entries exceeded budget (${fullScanMs}ms)", fullScanMs < 5000L)
        assertTrue("No-op rescan of 5000 entries exceeded budget (${noopScanMs}ms)", noopScanMs < 2000L)
        assertTrue("5x select() on 5000 entries exceeded budget (${selectAllSortsMs}ms)", selectAllSortsMs < 5000L)
    }
}
