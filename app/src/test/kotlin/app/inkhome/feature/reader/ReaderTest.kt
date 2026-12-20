package app.inkhome.feature.reader

import app.inkhome.contracts.Access
import app.inkhome.contracts.BookRef
import app.inkhome.contracts.OpenResult
import app.inkhome.contracts.ReadingState
import app.inkhome.data.catalog.Entry
import app.inkhome.data.catalog.nextOpened
import app.inkhome.data.catalog.recentBooks
import app.inkhome.integration.alreader.AlReaderProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTest {
    @Test fun zippedFb2BeforeZip() = assertEquals("application/fb2+zip", readerMime("A.FB2.ZIP", "application/zip"))
    @Test fun fb2() = assertEquals("application/x-fb2", readerMime("тест.FB2", "application/xml"))
    @Test fun epub() = assertEquals("application/epub+zip", readerMime("a.epub", "application/zip"))
    @Test fun text() = assertEquals("text/plain", readerMime("a.txt", ""))
    @Test fun pdf() = assertEquals("application/pdf", readerMime("a.PDF", ""))
    @Test fun oddExtension() = assertEquals("application/zip", readerMime("a.epub.zip", "application/zip"))
    @Test fun emptyReportedMime() = assertEquals("application/octet-stream", readerMime("file", " "))
    @Test fun trimmedAndMixedCaseExtensions() {
        assertEquals("application/pdf", readerMime("  Report.PdF  ", "application/octet-stream"))
        assertEquals("application/fb2+zip", readerMime("  Book.Fb2.ZiP ", ""))
        assertEquals("application/rtf", readerMime("note.rtf", "  application/rtf  "))
    }

    @Test fun staleBackupCannotEstablishActiveSession() {
        val observation = AlReaderProbe { 123L }.unavailable()
        assertEquals(123L, observation.observedAtMillis)
        assertEquals(ReadingState.UNKNOWN, observation.state)
        assertNull(observation.percent)
        assertNull(observation.activeBookId)
        assertNull(observation.position)
    }

    @Test fun directOpenPreservesExactTreeUriAndMimeForEpubAndFb2() {
        val gw = FakeBookOpenGateway()
        val dispatcher = BookOpenDispatcher("com.neverland.alreaderext", gw)
        val epubUri = "content://com.android.externalstorage.documents/tree/primary%3ABooks/document/primary%3ABooks%2FIH-Alpha.epub"
        val fb2Uri = "content://com.android.externalstorage.documents/tree/primary%3ABooks/document/primary%3ABooks%2FIH-Beta.fb2"

        val epubRes = dispatcher.open(book(id = "a", uri = epubUri, fileName = "IH-Alpha.epub", mime = "application/octet-stream"))
        assertEquals(OpenResult.Sent, epubRes)
        assertFalse(dispatcher.chooserShown)
        assertEquals(OpenDispatchKind.DIRECT, dispatcher.lastDispatchKind)
        assertTrue(shouldRecordDirectOpen(epubRes, dispatcher.chooserShown))

        val fb2Res = dispatcher.open(book(id = "b", uri = fb2Uri, fileName = "IH-Beta.fb2", mime = "text/xml"))
        assertEquals(OpenResult.Sent, fb2Res)
        assertFalse(dispatcher.chooserShown)
        assertEquals(OpenDispatchKind.DIRECT, dispatcher.lastDispatchKind)

        // Repeat launch of EPUB from the same SAF tree must keep identical URI.
        val repeatRes = dispatcher.open(book(id = "a", uri = epubUri, fileName = "IH-Alpha.epub", mime = "application/epub+zip"))
        assertEquals(OpenResult.Sent, repeatRes)
        assertEquals(
            listOf(
                Triple(epubUri, "application/epub+zip", "com.neverland.alreaderext"),
                Triple(fb2Uri, "application/x-fb2", "com.neverland.alreaderext"),
                Triple(epubUri, "application/epub+zip", "com.neverland.alreaderext")
            ),
            gw.directCalls
        )
        assertTrue(gw.chooserCalls.isEmpty())
    }

    @Test fun pdfFallsBackToChooserWhenPrimaryReaderDoesNotSupportIt() {
        val gw = FakeBookOpenGateway(
            directOutcome = { StartOutcome.NoHandler },
            declaredFallback = { _, mime -> mime == "application/pdf" }
        )
        val dispatcher = BookOpenDispatcher("com.neverland.alreaderext", gw)
        val pdfUri = "content://com.android.externalstorage.documents/document/primary%3ADownload%2Fsample.pdf"

        val result = dispatcher.open(book(id = "pdf", uri = pdfUri, fileName = "sample.pdf", mime = ""))
        assertEquals(OpenResult.Sent, result)
        assertTrue(dispatcher.chooserShown)
        assertEquals(OpenDispatchKind.CHOOSER, dispatcher.lastDispatchKind)
        assertFalse(shouldRecordDirectOpen(result, dispatcher.chooserShown))
        assertEquals(listOf(pdfUri to "application/pdf"), gw.chooserCalls)
    }

    @Test fun missingReaderAndNoFallbackHandlerForDeclaredMimeReturnsFailureWithoutEmptyChooser() {
        val gw = FakeBookOpenGateway(
            directOutcome = { StartOutcome.NoHandler },
            declaredFallback = { _, _ -> false }
        )
        val dispatcher = BookOpenDispatcher("com.neverland.alreaderext", gw)

        val result = dispatcher.open(book(id = "pdf", fileName = "sample.pdf"))
        assertEquals(OpenResult.Failure(REASON_NO_READER), result)
        assertFalse(dispatcher.chooserShown)
        assertEquals(OpenDispatchKind.NONE, dispatcher.lastDispatchKind)
        assertTrue(gw.chooserCalls.isEmpty())
    }

    @Test fun fb2AndFb2ZipOpenDirectlyInReaderUsingStandardMimeAliases() {
        val gw = FakeBookOpenGateway(
            directOutcomeFor = { _, mime, pkg ->
                if (pkg == "com.haoqing.app.hqreader" &&
                    (mime == "application/x-fictionbook+xml" || mime == "application/zip")
                ) StartOutcome.Started else StartOutcome.NoHandler
            }
        )
        val dispatcher = BookOpenDispatcher("com.haoqing.app.hqreader", gw)

        val fb2Res = dispatcher.open(book(id = "fb2", fileName = "War.fb2", mime = "application/octet-stream"))
        assertEquals(OpenResult.Sent, fb2Res)
        assertFalse(dispatcher.chooserShown)
        assertEquals(OpenDispatchKind.DIRECT, dispatcher.lastDispatchKind)

        val fb2ZipRes = dispatcher.open(book(id = "fb2z", fileName = "Peace.fb2.zip", mime = ""))
        assertEquals(OpenResult.Sent, fb2ZipRes)
        assertFalse(dispatcher.chooserShown)
        assertEquals(OpenDispatchKind.DIRECT, dispatcher.lastDispatchKind)
        assertTrue(gw.chooserCalls.isEmpty())
    }

    @Test fun undeclaredMimeStillAttemptsChooserWhenPrimaryReaderMissing() {
        val gw = FakeBookOpenGateway(
            directOutcome = { StartOutcome.NoHandler },
            declaredFallback = { _, _ -> null }
        )
        val dispatcher = BookOpenDispatcher("com.neverland.alreaderext", gw)

        val result = dispatcher.open(book(id = "z", fileName = "book.fb2.zip", mime = "application/zip"))
        assertEquals(OpenResult.Sent, result)
        assertTrue(dispatcher.chooserShown)
        assertEquals(listOf(DEFAULT_URI to "application/fb2+zip"), gw.chooserCalls)
    }

    @Test fun blankReaderPackageSkipsDirectDispatchAndUsesFallback() {
        val gw = FakeBookOpenGateway(declaredFallback = { _, _ -> true })
        val dispatcher = BookOpenDispatcher("   ", gw)

        val result = dispatcher.open(book(id = "a", fileName = "IH-Alpha.epub"))
        assertEquals(OpenResult.Sent, result)
        assertTrue(dispatcher.chooserShown)
        assertTrue(gw.directCalls.isEmpty())
        assertEquals(1, gw.chooserCalls.size)
    }

    @Test fun missingAndDeletedFileFailWithoutDispatching() {
        val gw = FakeBookOpenGateway()
        val dispatcher = BookOpenDispatcher("com.neverland.alreaderext", gw)

        val missingMeta = dispatcher.open(book(access = Access.MISSING))
        assertEquals(OpenResult.Failure(REASON_MISSING_FILE), missingMeta)
        assertEquals(0, gw.readChecks)
        assertTrue(gw.directCalls.isEmpty())

        val gwDeleted = FakeBookOpenGateway(readCheck = { ReadCheck.Failed(REASON_MISSING_FILE) })
        val deletedDispatcher = BookOpenDispatcher("com.neverland.alreaderext", gwDeleted)
        assertEquals(OpenResult.Failure(REASON_MISSING_FILE), deletedDispatcher.open(book()))
        assertEquals(1, gwDeleted.readChecks)
        assertTrue(gwDeleted.directCalls.isEmpty())

        val gwNullFd = FakeBookOpenGateway(readCheck = { ReadCheck.Failed(REASON_UNREADABLE) })
        val nullFdDispatcher = BookOpenDispatcher("com.neverland.alreaderext", gwNullFd)
        assertEquals(OpenResult.Failure(REASON_UNREADABLE), nullFdDispatcher.open(book()))
        assertTrue(gwNullFd.directCalls.isEmpty())
    }

    @Test fun revokedAndOfflineAccessFailWithoutDispatching() {
        val gwMeta = FakeBookOpenGateway()
        assertEquals(
            OpenResult.Failure(REASON_REVOKED_FOLDER),
            BookOpenDispatcher("com.neverland.alreaderext", gwMeta).open(book(access = Access.PERMISSION_REQUIRED))
        )
        assertEquals(
            OpenResult.Failure(REASON_STORAGE_OFFLINE),
            BookOpenDispatcher("com.neverland.alreaderext", gwMeta).open(book(access = Access.STORAGE_OFFLINE))
        )
        assertEquals(0, gwMeta.readChecks)

        val gwRead = FakeBookOpenGateway(readCheck = { ReadCheck.Failed(REASON_REVOKED) })
        assertEquals(
            OpenResult.Failure(REASON_REVOKED),
            BookOpenDispatcher("com.neverland.alreaderext", gwRead).open(book())
        )
        assertTrue(gwRead.directCalls.isEmpty())

        val gwStart = FakeBookOpenGateway(directOutcome = { StartOutcome.Failed(REASON_REVOKED) })
        assertEquals(
            OpenResult.Failure(REASON_REVOKED),
            BookOpenDispatcher("com.neverland.alreaderext", gwStart).open(book())
        )
        assertTrue(gwStart.chooserCalls.isEmpty())
    }

    @Test fun nonContentUriAndCoverFilePathAreRejectedBeforeReadCheck() {
        val gw = FakeBookOpenGateway()
        val dispatcher = BookOpenDispatcher("com.neverland.alreaderext", gw)

        val invalidUris = listOf(
            "file:///sdcard/Download/IH-Alpha.epub",
            "/data/user/0/app.inkhome/files/covers/cover.png",
            "content:///no-authority/book.epub",
            "https://example.invalid/book.epub"
        )
        for (bad in invalidUris) {
            val res = dispatcher.open(book(uri = bad))
            assertEquals("Expected failure for uri=$bad", OpenResult.Failure(REASON_NON_CONTENT_URI), res)
            assertFalse(dispatcher.chooserShown)
        }
        assertEquals(0, gw.readChecks)
        assertTrue(gw.directCalls.isEmpty())
    }

    @Test fun launchCancellationBlocksBothDirectAndFallbackStart() {
        val gwBeforeDirect = FakeBookOpenGateway(canLaunch = { false })
        val resDirect = BookOpenDispatcher("com.neverland.alreaderext", gwBeforeDirect).open(book())
        assertEquals(OpenResult.Failure(REASON_CANCELLED), resDirect)
        assertTrue(gwBeforeDirect.directCalls.isEmpty())
        assertTrue(gwBeforeDirect.chooserCalls.isEmpty())

        var checks = 0
        val gwBeforeChooser = FakeBookOpenGateway(
            canLaunch = { (++checks) == 1 },
            directOutcome = { StartOutcome.NoHandler },
            declaredFallback = { _, _ -> true }
        )
        val resFallback = BookOpenDispatcher("com.neverland.alreaderext", gwBeforeChooser).open(book())
        assertEquals(OpenResult.Failure(REASON_CANCELLED), resFallback)
        assertEquals(1, gwBeforeChooser.directCalls.size)
        assertTrue(gwBeforeChooser.chooserCalls.isEmpty())
    }

    @Test fun chooserFlagResetsAcrossSequentialCalls() {
        var failNext = false
        val gw = FakeBookOpenGateway(
            readCheck = { if (failNext) ReadCheck.Failed(REASON_IO_UNAVAILABLE) else ReadCheck.Readable },
            directOutcome = { StartOutcome.NoHandler },
            declaredFallback = { _, _ -> true }
        )
        val dispatcher = BookOpenDispatcher("com.neverland.alreaderext", gw)

        assertEquals(OpenResult.Sent, dispatcher.open(book(fileName = "a.pdf")))
        assertTrue(dispatcher.chooserShown)
        assertEquals(OpenDispatchKind.CHOOSER, dispatcher.lastDispatchKind)

        failNext = true
        assertEquals(OpenResult.Failure(REASON_IO_UNAVAILABLE), dispatcher.open(book(fileName = "a.pdf")))
        assertFalse(dispatcher.chooserShown)
        assertEquals(OpenDispatchKind.NONE, dispatcher.lastDispatchKind)
    }

    @Test fun failureAndChooserNeverAlterRecentOrderOrPreviousOpenedTimestamp() {
        val alpha = Entry(book = book(id = "alpha", fileName = "IH-Alpha.epub"), bytes = 20759L, modified = 10L, opened = 200L)
        val beta = Entry(book = book(id = "beta", fileName = "IH-Beta.fb2"), bytes = 19515L, modified = 10L, opened = 100L)

        // Failure keeps previous timestamp and recent order intact.
        val failedResult = OpenResult.Failure(REASON_MISSING_FILE)
        val betaAfterFailure = beta.copy(opened = nextOpened(beta.opened, beta.book.id, failedResult, 999L))
        assertEquals(100L, betaAfterFailure.opened)
        assertEquals(listOf("alpha", "beta"), listOf(alpha, betaAfterFailure).recentBooks().map { it.book.id })

        // Chooser dispatch does not record a direct open in catalog.
        val chooserResult = OpenResult.Sent
        assertFalse(shouldRecordDirectOpen(chooserResult, chooserShown = true))
        val betaAfterChooser = if (shouldRecordDirectOpen(chooserResult, chooserShown = true)) {
            beta.copy(opened = nextOpened(beta.opened, beta.book.id, chooserResult, 999L))
        } else {
            beta
        }
        assertEquals(100L, betaAfterChooser.opened)
        assertEquals(listOf("alpha", "beta"), listOf(alpha, betaAfterChooser).recentBooks().map { it.book.id })

        // Direct open updates only the opened book and preserves confirmation semantics.
        assertTrue(shouldRecordDirectOpen(OpenResult.Sent, chooserShown = false))
        assertEquals(999L, nextOpened(beta.opened, beta.book.id, OpenResult.Sent, 999L))
        assertEquals(100L, nextOpened(beta.opened, beta.book.id, OpenResult.Confirmed("other"), 999L))
        assertEquals(999L, nextOpened(beta.opened, beta.book.id, OpenResult.Confirmed("beta"), 999L))
    }

    private class FakeBookOpenGateway(
        private val readCheck: (String) -> ReadCheck = { ReadCheck.Readable },
        private val canLaunch: () -> Boolean = { true },
        private val declaredFallback: (String, String) -> Boolean? = { _, _ -> true },
        private val directOutcome: () -> StartOutcome = { StartOutcome.Started },
        private val directOutcomeFor: ((String, String, String) -> StartOutcome)? = null,
        private val chooserOutcome: () -> StartOutcome = { StartOutcome.Started }
    ) : BookOpenGateway {
        var readChecks: Int = 0
            private set
        val directCalls = mutableListOf<Triple<String, String, String>>()
        val chooserCalls = mutableListOf<Pair<String, String>>()

        override fun isContentUriWithAuthority(uri: String): Boolean {
            if (!uri.startsWith("content://", ignoreCase = true)) return false
            val rest = uri.substring("content://".length)
            val authority = rest.substringBefore('/')
            return authority.isNotBlank()
        }

        override fun checkReadable(uri: String): ReadCheck {
            readChecks += 1
            return readCheck(uri)
        }

        override fun canLaunchNow(): Boolean = canLaunch()

        override fun hasDeclaredFallbackHandler(uri: String, mime: String): Boolean? =
            declaredFallback(uri, mime)

        override fun startDirect(uri: String, mime: String, readerPackage: String): StartOutcome {
            directCalls += Triple(uri, mime, readerPackage)
            return directOutcomeFor?.invoke(uri, mime, readerPackage) ?: directOutcome()
        }

        override fun startChooser(uri: String, mime: String): StartOutcome {
            chooserCalls += uri to mime
            return chooserOutcome()
        }
    }

    private fun book(
        id: String = "book-1",
        uri: String = DEFAULT_URI,
        fileName: String = "IH-Alpha.epub",
        mime: String = "application/epub+zip",
        access: Access = Access.READABLE
    ) = BookRef(
        id = id,
        uri = uri,
        fileName = fileName,
        mime = mime,
        firstSeenAtMillis = 1L,
        access = access
    )

    companion object {
        private const val DEFAULT_URI =
            "content://com.android.externalstorage.documents/document/primary%3ADownload%2FIH-Alpha.epub"
    }
}
