package app.inkhome.integration.cloudsync

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream

class CloudSyncTest {

    private class FakeCloudHttpClient(
        private val textHandler: (String, Map<String, String>) -> CloudHttpResponse = { url, _ ->
            error("Unexpected GET text: $url")
        },
        private val postHandler: (String, Map<String, String>) -> CloudHttpResponse = { url, _ ->
            error("Unexpected POST form: $url")
        },
        private val downloadHandler: (String, Map<String, String>) -> ByteArray = { url, _ ->
            error("Unexpected download: $url")
        }
    ) : CloudHttpClient {
        val textRequests = mutableListOf<Pair<String, Map<String, String>>>()
        val postRequests = mutableListOf<Pair<String, Map<String, String>>>()
        val downloadRequests = mutableListOf<Pair<String, Map<String, String>>>()

        override fun getText(
            url: String,
            headers: Map<String, String>,
            isCancelled: () -> Boolean
        ): CloudHttpResponse {
            if (isCancelled()) throw CloudCancelledException()
            textRequests += url to headers
            return textHandler(url, headers)
        }

        override fun postForm(
            url: String,
            formParams: Map<String, String>,
            isCancelled: () -> Boolean
        ): CloudHttpResponse {
            if (isCancelled()) throw CloudCancelledException()
            postRequests += url to formParams
            return postHandler(url, formParams)
        }

        override fun downloadTo(
            url: String,
            headers: Map<String, String>,
            output: OutputStream,
            isCancelled: () -> Boolean
        ): Long {
            if (isCancelled()) throw CloudCancelledException()
            downloadRequests += url to headers
            val bytes = downloadHandler(url, headers)
            output.write(bytes)
            output.flush()
            return bytes.size.toLong()
        }
    }

    private class InMemorySyncTarget(
        var writeAccess: Boolean = true
    ) : LocalSyncTarget {
        // Key: relativeDir to lowercase name -> (actualName, bytes)
        val files = linkedMapOf<Pair<List<String>, String>, Pair<String, ByteArray>>()
        var failFileName: String? = null

        override fun hasWriteAccess(treeUri: String): Boolean = writeAccess

        override fun listFiles(treeUri: String, relativeDir: List<String>): List<LocalFileEntry> =
            files.entries
                .filter { it.key.first == relativeDir }
                .map { LocalFileEntry(it.value.first, it.value.second.size.toLong(), "doc:${it.value.first}") }

        override fun writeFile(
            treeUri: String,
            relativeDir: List<String>,
            fileName: String,
            mimeType: String,
            writer: (OutputStream) -> Long
        ): Boolean {
            if (failFileName == fileName) return false
            val baos = ByteArrayOutputStream()
            writer(baos)
            files[relativeDir to fileName.lowercase()] = fileName to baos.toByteArray()
            return true
        }
    }

    @Test
    fun t01_jsonParserHandlesUnicodeNestedObjectsAndRejectsMalformed() {
        val obj = CloudJson.parseObject(
            """{"name":"\u041a\u043d\u0438\u0433\u0430.epub","size":12345,"ok":true,"arr":[1,null,{"k":"v"}]}"""
        )
        assertEquals("Книга.epub", obj.str("name"))
        assertEquals(12345L, obj.long("size"))
        assertEquals(3, obj.arr("arr")?.items?.size)
        assertThrows(IllegalArgumentException::class.java) { CloudJson.parseObject("[1,2]") }
        assertThrows(IllegalArgumentException::class.java) { CloudJson.parse("{broken") }
    }

    @Test
    fun t02_inputParserValidatesYandexAndGoogleConfigs() {
        assertTrue(CloudInputParser.isSupportedBookFile("Dune.EPUB"))
        assertTrue(CloudInputParser.isSupportedBookFile("Book.fb2.zip"))
        assertTrue(CloudInputParser.isSupportedBookFile("manual.pdf"))
        assertFalse(CloudInputParser.isSupportedBookFile("cover.jpg"))
        assertFalse(CloudInputParser.isSupportedBookFile("../evil.epub"))

        // Yandex public link requires no token
        assertTrue(CloudInputParser.isYandexPublicLink("https://disk.yandex.ru/d/AbCdEf123"))
        assertTrue(CloudInputParser.isYandexPublicLink("https://yadi.sk/d/XYZ987"))
        assertFalse(CloudInputParser.isYandexPublicLink("http://disk.yandex.ru/d/insecure"))
        assertNull(
            CloudInputParser.validateConfig(
                CloudSyncConfig(
                    provider = CloudProvider.YANDEX_DISK,
                    remoteFolder = "https://disk.yandex.ru/d/AbCdEf123",
                    credential = "",
                    localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ABooks"
                )
            )
        )

        // Yandex private folder requires token
        assertNotNull(
            CloudInputParser.validateConfig(
                CloudSyncConfig(
                    provider = CloudProvider.YANDEX_DISK,
                    remoteFolder = "/Книги",
                    credential = "",
                    localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ABooks"
                )
            )
        )
        assertNull(
            CloudInputParser.validateConfig(
                CloudSyncConfig(
                    provider = CloudProvider.YANDEX_DISK,
                    remoteFolder = "disk:/Книги/Фантастика",
                    credential = "OAuth y0_test_token",
                    localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ABooks"
                )
            )
        )
        assertNull(CloudInputParser.normalizeYandexPath("/Books/../Secrets"))

        // Google Drive URL & ID extraction
        assertEquals(
            "1AbCdEfGhIjKlMnOpQr",
            CloudInputParser.extractGoogleDriveFolderId("https://drive.google.com/drive/folders/1AbCdEfGhIjKlMnOpQr?usp=sharing")
        )
        assertEquals(
            "1AbCdEfGhIjKlMnOpQr",
            CloudInputParser.extractGoogleDriveFolderId("https://drive.google.com/drive/u/0/folders/1AbCdEfGhIjKlMnOpQr")
        )
        assertEquals(
            "1AbCdEfGhIjKlMnOpQr",
            CloudInputParser.extractGoogleDriveFolderId("1AbCdEfGhIjKlMnOpQr")
        )
        assertNull(CloudInputParser.extractGoogleDriveFolderId("http://drive.google.com/drive/folders/1AbCdEfGhIjKlMnOpQr"))
        assertTrue(CloudInputParser.isGoogleApiKey("AIzaSyTestApiKey123"))
        assertFalse(CloudInputParser.isGoogleApiKey("ya29.oauth_token"))
    }

    @Test
    fun t03_yandexDiskPublicAndPrivateListingAndDownload() {
        val http = FakeCloudHttpClient(
            textHandler = { url, headers ->
                when {
                    url.contains("/public/resources?") && url.contains("path=%2F&") -> {
                        assertTrue("Public call must not send Auth", headers.isEmpty())
                        CloudHttpResponse(
                            200,
                            """{
                              "type":"dir",
                              "_embedded":{
                                "total":3,
                                "items":[
                                  {"type":"file","name":"alpha.epub","path":"/alpha.epub","size":5,"file":"https://downloader.disk.yandex.ru/a"},
                                  {"type":"file","name":"photo.png","path":"/photo.png","size":99},
                                  {"type":"dir","name":"SciFi","path":"/SciFi"}
                                ]
                              }
                            }"""
                        )
                    }
                    url.contains("/public/resources?") && url.contains("SciFi") -> {
                        CloudHttpResponse(
                            200,
                            """{
                              "type":"dir",
                              "_embedded":{
                                "total":1,
                                "items":[
                                  {"type":"file","name":"dune.fb2.zip","path":"/SciFi/dune.fb2.zip","size":4}
                                ]
                              }
                            }"""
                        )
                    }
                    url.contains("/public/resources/download") -> {
                        CloudHttpResponse(200, """{"href":"https://downloader.disk.yandex.ru/dune"}""")
                    }
                    url.contains("/v1/disk/resources?") -> {
                        assertEquals("OAuth tok123", headers["Authorization"])
                        CloudHttpResponse(
                            200,
                            """{"type":"dir","_embedded":{"total":1,"items":[{"type":"file","name":"priv.pdf","path":"disk:/Books/priv.pdf","size":3}]}}"""
                        )
                    }
                    url.contains("/v1/disk/resources/download") -> {
                        assertEquals("OAuth tok123", headers["Authorization"])
                        CloudHttpResponse(200, """{"href":"https://downloader.disk.yandex.ru/priv"}""")
                    }
                    else -> CloudHttpResponse(404, "{}")
                }
            },
            downloadHandler = { url, headers ->
                assertTrue("CDN download must not carry Authorization", headers.isEmpty())
                when (url) {
                    "https://downloader.disk.yandex.ru/a" -> "hello".toByteArray()
                    "https://downloader.disk.yandex.ru/dune" -> "dune".toByteArray()
                    "https://downloader.disk.yandex.ru/priv" -> "pdf".toByteArray()
                    else -> error("Unexpected url $url")
                }
            }
        )

        val client = YandexDiskClient(http)
        val pubCfg = CloudSyncConfig(
            provider = CloudProvider.YANDEX_DISK,
            remoteFolder = "https://disk.yandex.ru/d/MyBooks123",
            localTreeUri = "content://tree/1"
        )
        val pubBooks = client.listBooks(pubCfg)
        assertEquals(2, pubBooks.size)
        assertEquals("alpha.epub", pubBooks[0].name)
        assertEquals(emptyList<String>(), pubBooks[0].relativeDir)
        assertEquals("dune.fb2.zip", pubBooks[1].name)
        assertEquals(listOf("SciFi"), pubBooks[1].relativeDir)

        val out1 = ByteArrayOutputStream()
        assertEquals(4L, client.downloadBook(pubCfg, pubBooks[1], out1))
        assertEquals("dune", out1.toString("UTF-8"))

        val privCfg = CloudSyncConfig(
            provider = CloudProvider.YANDEX_DISK,
            remoteFolder = "/Books",
            credential = "OAuth tok123",
            localTreeUri = "content://tree/1"
        )
        val privBooks = client.listBooks(privCfg)
        assertEquals(1, privBooks.size)
        val out2 = ByteArrayOutputStream()
        assertEquals(3L, client.downloadBook(privCfg, privBooks[0], out2))
        assertEquals("pdf", out2.toString("UTF-8"))
    }

    @Test
    fun t04_googleDriveApiKeyAndBearerPaginationAndCycleSafety() {
        val http = FakeCloudHttpClient(
            textHandler = { url, headers ->
                when {
                    url.contains("rootFolderId123") && !url.contains("pageToken=p2") -> {
                        assertTrue(url.contains("key=AIzaTestKey12345"))
                        assertTrue(headers.isEmpty())
                        CloudHttpResponse(
                            200,
                            """{
                              "nextPageToken":"p2",
                              "files":[
                                {"id":"f1","name":"one.epub","mimeType":"application/epub+zip","size":"6"},
                                {"id":"doc1","name":"notes.txt","mimeType":"application/vnd.google-apps.document"},
                                {"id":"sub1","name":"Classics","mimeType":"application/vnd.google-apps.folder"}
                              ]
                            }"""
                        )
                    }
                    url.contains("pageToken=p2") -> {
                        CloudHttpResponse(
                            200,
                            """{"files":[{"id":"f2","name":"two.fb2","mimeType":"application/x-fb2","size":"3"}]}"""
                        )
                    }
                    url.contains("sub1") -> {
                        // Contains a cyclic reference back to rootFolderId123 to test cycle protection
                        CloudHttpResponse(
                            200,
                            """{
                              "files":[
                                {"id":"rootFolderId123","name":"Loop","mimeType":"application/vnd.google-apps.folder"},
                                {"id":"f3","name":"war.pdf","mimeType":"application/pdf","size":"4"}
                              ]
                            }"""
                        )
                    }
                    url.contains("privFolder99999") -> {
                        assertEquals("Bearer ya29.secret", headers["Authorization"])
                        assertFalse(url.contains("key="))
                        CloudHttpResponse(
                            200,
                            """{"files":[{"id":"pf1","name":"priv.epub","mimeType":"application/epub+zip","size":"2"}]}"""
                        )
                    }
                    else -> CloudHttpResponse(404, "{}")
                }
            },
            downloadHandler = { url, headers ->
                if (url.contains("/files/pf1")) {
                    assertEquals("Bearer ya29.secret", headers["Authorization"])
                    "ok".toByteArray()
                } else {
                    assertTrue(url.contains("key=AIzaTestKey12345"))
                    "book".toByteArray()
                }
            }
        )

        val client = GoogleDriveClient(http)
        val keyCfg = CloudSyncConfig(
            provider = CloudProvider.GOOGLE_DRIVE,
            remoteFolder = "https://drive.google.com/drive/folders/rootFolderId123",
            credential = "AIzaTestKey12345",
            localTreeUri = "content://tree/1"
        )
        val books = client.listBooks(keyCfg)
        assertEquals(listOf("one.epub", "two.fb2", "war.pdf"), books.map { it.name })
        assertEquals(listOf("Classics"), books[2].relativeDir)

        val bearerCfg = CloudSyncConfig(
            provider = CloudProvider.GOOGLE_DRIVE,
            remoteFolder = "privFolder99999",
            credential = "ya29.secret",
            localTreeUri = "content://tree/1"
        )
        val privBooks = client.listBooks(bearerCfg)
        assertEquals(1, privBooks.size)
        val baos = ByteArrayOutputStream()
        assertEquals(2L, client.downloadBook(bearerCfg, privBooks[0], baos))
        assertEquals("ok", baos.toString("UTF-8"))
    }

    @Test
    fun t05_engineOneWaySyncSkipsExistingNeverDeletesRefreshesCatalogOnceAndHandlesOfflineAndCancel() {
        val remote = listOf(
            CloudRemoteFile("1", emptyList(), "existing.epub", 4L, "application/epub+zip"),
            CloudRemoteFile("2", emptyList(), "new.epub", 7L, "application/epub+zip"),
            CloudRemoteFile("3", listOf("Sub"), "updated.fb2", 9L, "application/x-fb2")
        )
        val fakeProvider = object : CloudProviderClient {
            override fun listBooks(config: CloudSyncConfig, isCancelled: () -> Boolean) = remote
            override fun downloadBook(
                config: CloudSyncConfig,
                file: CloudRemoteFile,
                output: OutputStream,
                isCancelled: () -> Boolean
            ): Long {
                if (isCancelled()) throw CloudCancelledException()
                val bytes = ByteArray(file.size.toInt()) { 0x41 }
                output.write(bytes)
                return bytes.size.toLong()
            }
        }

        val target = InMemorySyncTarget()
        // Pre-populate: one matching file, one outdated file, and one local-only book (MUST NOT be deleted!)
        target.files[emptyList<String>() to "existing.epub"] = "existing.epub" to ByteArray(4)
        target.files[emptyList<String>() to "local_only.pdf"] = "local_only.pdf" to ByteArray(10)
        target.files[listOf("Sub") to "updated.fb2"] = "updated.fb2" to ByteArray(2)

        var networkUp = false
        var catalogRefreshes = 0
        val engine = CloudSyncEngine(
            yandexClient = fakeProvider,
            googleClient = fakeProvider,
            localTarget = target,
            isNetworkAvailable = { networkUp },
            refreshCatalog = {
                catalogRefreshes += 1
                CatalogRefreshSummary(updated = true)
            }
        )
        val cfg = CloudSyncConfig(
            provider = CloudProvider.YANDEX_DISK,
            remoteFolder = "https://disk.yandex.ru/d/TestBooks1",
            localTreeUri = "content://tree/books"
        )

        // 1. Offline check
        assertTrue(engine.sync(cfg) is CloudSyncOutcome.NetworkUnavailable)
        assertEquals(0, catalogRefreshes)

        // 2. Online sync -> downloads 2 (new + updated), skips 1 (existing), preserves local_only.pdf, refreshes catalog ONCE
        networkUp = true
        val res1 = engine.sync(cfg) as CloudSyncOutcome.Completed
        assertEquals(2, res1.downloaded)
        assertEquals(1, res1.skipped)
        assertEquals(0, res1.failed)
        assertEquals(3, res1.totalFound)
        assertTrue(res1.catalogUpdated)
        assertEquals(1, catalogRefreshes)
        assertTrue("Local-only file must never be deleted", (emptyList<String>() to "local_only.pdf") in target.files)
        assertEquals(9, target.files[listOf("Sub") to "updated.fb2"]?.second?.size)

        // 3. Repeat sync -> all 3 skipped, 0 downloaded, catalog NOT rescanned needlessly
        val res2 = engine.sync(cfg) as CloudSyncOutcome.Completed
        assertEquals(0, res2.downloaded)
        assertEquals(3, res2.skipped)
        assertFalse(res2.catalogUpdated)
        assertEquals(1, catalogRefreshes)

        // 4. Revoked SAF write access -> ConfigurationError
        target.writeAccess = false
        assertTrue(engine.sync(cfg) is CloudSyncOutcome.ConfigurationError)

        // 5. Cancellation -> Cancelled
        target.writeAccess = true
        assertTrue(engine.sync(cfg, isCancelled = { true }) is CloudSyncOutcome.Cancelled)
    }

    @Test
    fun t06_oauthFlowYandexAndGooglePkceStateAndTokenExchange() {
        // RFC 7636 Appendix B known PKCE S256 test vector
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            CloudOAuthFlow.pkceS256("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        )

        // 1. Yandex browser auth URL + fragment callback + CSRF state check
        val (yPending, yUrl) = CloudOAuthFlow.startAuth(
            CloudProvider.YANDEX_DISK,
            "ya_client_123",
            stateOverride = "st_ya_1"
        )
        assertTrue(yUrl.startsWith("https://oauth.yandex.ru/authorize?"))
        assertTrue(yUrl.contains("response_type=token"))
        assertTrue(yUrl.contains("client_id=ya_client_123"))
        assertTrue(yUrl.contains("state=st_ya_1"))

        val yOk = CloudOAuthFlow.parseCallback(
            "inkhome://oauth/yandex#access_token=y0_fresh_token&state=st_ya_1&token_type=bearer",
            yPending
        )
        assertEquals(OAuthCallbackResult.TokenReady(CloudProvider.YANDEX_DISK, "y0_fresh_token"), yOk)

        // Wrong CSRF state must be rejected
        assertTrue(
            CloudOAuthFlow.parseCallback(
                "inkhome://oauth/yandex#access_token=y0_evil&state=WRONG",
                yPending
            ) is OAuthCallbackResult.Error
        )
        // User cancel error
        val yDenied = CloudOAuthFlow.parseCallback(
            "inkhome://oauth/yandex#error=access_denied&state=st_ya_1",
            yPending
        ) as OAuthCallbackResult.Error
        assertTrue(yDenied.message.contains("отменён"))

        // 2. Google PKCE auth URL + code callback + token exchange + refresh
        val (gPending, gUrl) = CloudOAuthFlow.startAuth(
            CloudProvider.GOOGLE_DRIVE,
            "12345.apps.googleusercontent.com",
            stateOverride = "st_g_1",
            verifierOverride = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        )
        assertTrue(gUrl.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
        assertTrue(gUrl.contains("code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"))
        assertTrue(gUrl.contains("code_challenge_method=S256"))
        assertTrue(gUrl.contains("access_type=offline"))

        val gCode = CloudOAuthFlow.parseCallback(
            "inkhome://oauth/google?code=4%2F0AuthCode123&state=st_g_1",
            gPending
        )
        assertEquals(OAuthCallbackResult.AuthorizationCode(CloudProvider.GOOGLE_DRIVE, "4/0AuthCode123"), gCode)

        val http = FakeCloudHttpClient(
            postHandler = { url, params ->
                assertEquals("https://oauth2.googleapis.com/token", url)
                when (params["grant_type"]) {
                    "authorization_code" -> {
                        assertEquals("4/0AuthCode123", params["code"])
                        assertEquals("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk", params["code_verifier"])
                        CloudHttpResponse(200, """{"access_token":"ya29.access1","refresh_token":"1//ref1"}""")
                    }
                    "refresh_token" -> {
                        assertEquals("1//ref1", params["refresh_token"])
                        CloudHttpResponse(200, """{"access_token":"ya29.access2"}""")
                    }
                    else -> CloudHttpResponse(400, "{}")
                }
            }
        )
        val exchanged = CloudOAuthFlow.exchangeGoogleCode(http, gPending, "4/0AuthCode123")
        assertEquals(OAuthTokenResult.Success("ya29.access1", "1//ref1"), exchanged)

        val refreshed = CloudOAuthFlow.refreshGoogleToken(http, gPending.clientId, "1//ref1")
        assertEquals(OAuthTokenResult.Success("ya29.access2", null), refreshed)
    }

    @Test
    fun t07_visualFolderBrowserAndGoogleAutoRefreshOn401() {
        val http = FakeCloudHttpClient(
            textHandler = { url, headers ->
                when {
                    url.startsWith("https://cloud-api.yandex.net/v1/disk/resources") -> {
                        assertEquals("OAuth ya_tok", headers["Authorization"])
                        CloudHttpResponse(
                            200,
                            """{"type":"dir","_embedded":{"total":3,"items":[
                              {"type":"dir","name":"Языки","path":"disk:/Языки"},
                              {"type":"file","name":"readme.txt","path":"disk:/readme.txt"},
                              {"type":"dir","name":"Книги","path":"disk:/Книги"}
                            ]}}"""
                        )
                    }
                    url.startsWith("https://www.googleapis.com/drive/v3/files") -> {
                        if (headers["Authorization"] == "Bearer expired_tok") {
                            CloudHttpResponse(401, """{"error":{"code":401}}""")
                        } else {
                            assertEquals("Bearer fresh_tok", headers["Authorization"])
                            if (url.contains("mimeType+%3D+%27application%2Fvnd.google-apps.folder%27") ||
                                url.contains("folder")
                            ) {
                                CloudHttpResponse(
                                    200,
                                    """{"files":[{"id":"id_b","name":"Books"},{"id":"id_a","name":"Archive"}]}"""
                                )
                            } else {
                                CloudHttpResponse(
                                    200,
                                    """{"files":[{"id":"f1","name":"book.epub","mimeType":"application/epub+zip","size":"4"}]}"""
                                )
                            }
                        }
                    }
                    else -> CloudHttpResponse(404, "{}")
                }
            },
            downloadHandler = { _, _ -> "epub".toByteArray() }
        )

        val yaClient = YandexDiskClient(http)
        val yaFolders = yaClient.listSubfolders(
            CloudSyncConfig(provider = CloudProvider.YANDEX_DISK, credential = "ya_tok"),
            "/"
        )
        assertEquals(listOf(CloudFolderEntry("/Книги", "Книги"), CloudFolderEntry("/Языки", "Языки")), yaFolders)

        val gClient = GoogleDriveClient(http)
        val gFolders = gClient.listSubfolders(
            CloudSyncConfig(provider = CloudProvider.GOOGLE_DRIVE, credential = "fresh_tok"),
            "root"
        )
        assertEquals(listOf(CloudFolderEntry("id_a", "Archive"), CloudFolderEntry("id_b", "Books")), gFolders)

        // Engine auto-refreshes expired Google token on HTTP 401 and downloads book cleanly
        val target = InMemorySyncTarget()
        var refreshCalls = 0
        val engine = CloudSyncEngine(
            yandexClient = yaClient,
            googleClient = gClient,
            localTarget = target,
            isNetworkAvailable = { true },
            refreshCatalog = { CatalogRefreshSummary(updated = true) },
            refreshAccessToken = { cfg, _ ->
                refreshCalls += 1
                cfg.copy(credential = "fresh_tok")
            }
        )
        val res = engine.sync(
            CloudSyncConfig(
                provider = CloudProvider.GOOGLE_DRIVE,
                remoteFolder = "root",
                credential = "expired_tok",
                refreshToken = "1//ref",
                googleClientId = "cid.apps.googleusercontent.com",
                localTreeUri = "content://tree/books"
            )
        ) as CloudSyncOutcome.Completed
        assertEquals(1, refreshCalls)
        assertEquals(1, res.downloaded)
        assertTrue(res.catalogUpdated)
    }

    @Test
    fun t08_yandexVerificationCodePkceFlowAndRefreshWithoutClientSecret() {
        val (pending, authUrl) = CloudOAuthFlow.startYandexVerificationCodeAuth(
            rawClientId = "ya_app_123",
            stateOverride = "st_1",
            verifierOverride = "verifier_abc_1234567890"
        )
        assertTrue(authUrl.startsWith("https://oauth.yandex.ru/authorize?"))
        assertTrue(authUrl.contains("response_type=code"))
        assertTrue(authUrl.contains("client_id=ya_app_123"))
        assertTrue(authUrl.contains("redirect_uri=https%3A%2F%2Foauth.yandex.ru%2Fverification_code"))
        assertTrue(authUrl.contains("code_challenge_method=S256"))
        assertTrue(authUrl.contains("code_challenge=" + CloudOAuthFlow.pkceS256("verifier_abc_1234567890")))

        var lastForm: Map<String, String> = emptyMap()
        val http = FakeCloudHttpClient(
            textHandler = { _, _ -> CloudHttpResponse(404, "{}") },
            downloadHandler = { _, _ -> ByteArray(0) },
            postHandler = { url, params ->
                assertEquals("https://oauth.yandex.ru/token", url)
                lastForm = params
                CloudHttpResponse(200, """{"access_token":"ya_access_1","refresh_token":"ya_ref_1"}""")
            }
        )

        val exchanged = CloudOAuthFlow.exchangeYandexCode(http, pending, " ab12cd34 ef56gh78\n") as OAuthTokenResult.Success
        assertEquals("ya_access_1", exchanged.accessToken)
        assertEquals("ya_ref_1", exchanged.refreshToken)
        assertEquals("authorization_code", lastForm["grant_type"])
        assertEquals("ab12cd34ef56gh78", lastForm["code"])
        assertEquals("ya_app_123", lastForm["client_id"])
        assertEquals("verifier_abc_1234567890", lastForm["code_verifier"])
        assertEquals(CloudOAuthFlow.REDIRECT_YANDEX_CODE, lastForm["redirect_uri"])
        assertFalse(lastForm.containsKey("client_secret"))

        // Non-ASCII (e.g. Cyrillic mistype) must fail cleanly before HTTP call
        assertTrue(CloudOAuthFlow.exchangeYandexCode(http, pending, "код1234") is OAuthTokenResult.Failure)

        val refreshed = CloudOAuthFlow.refreshYandexToken(http, "ya_app_123", "ya_ref_1") as OAuthTokenResult.Success
        assertEquals("ya_access_1", refreshed.accessToken)
        assertEquals("refresh_token", lastForm["grant_type"])
        assertEquals("ya_ref_1", lastForm["refresh_token"])
        assertFalse(lastForm.containsKey("client_secret"))
    }

    @Test
    fun t09_googleLoopbackOAuthServerAndTokenExchangeWithClientSecret() {
        val server = LoopbackOAuthServer(timeoutMs = 5_000)
        val (pending, authUrl) = CloudOAuthFlow.startGoogleLoopbackAuth(
            rawClientId = "99999.apps.googleusercontent.com",
            port = server.port,
            stateOverride = "st_loop_1",
            verifierOverride = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        )
        assertTrue(authUrl.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
        assertTrue(authUrl.contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A${server.port}%2Foauth%2Fgoogle"))
        assertEquals("http://127.0.0.1:${server.port}/oauth/google", pending.redirectUri)

        val delivered = java.util.concurrent.atomic.AtomicReference<String?>()
        val latch = java.util.concurrent.CountDownLatch(1)
        server.startAsync(
            onCallbackUri = { uri ->
                delivered.set(uri)
                latch.countDown()
            },
            onTimeoutOrClosed = { latch.countDown() }
        )

        try {
            // 1. Browser /favicon.ico probe gets 404 without terminating the server
            val favConn = java.net.URL("http://127.0.0.1:${server.port}/favicon.ico").openConnection() as java.net.HttpURLConnection
            assertEquals(404, favConn.responseCode)
            favConn.disconnect()

            // 2. Real OAuth callback gets 200 HTML with inkhome://oauth/return deep link
            val cbConn = java.net.URL("http://127.0.0.1:${server.port}/oauth/google?code=4%2F0LoopCode&state=st_loop_1")
                .openConnection() as java.net.HttpURLConnection
            assertEquals(200, cbConn.responseCode)
            val html = cbConn.inputStream.bufferedReader().readText()
            assertTrue(html.contains(LoopbackOAuthServer.RETURN_DEEP_LINK))
            cbConn.disconnect()

            assertTrue(latch.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val callbackUri = delivered.get()
            assertNotNull(callbackUri)

            val parsed = CloudOAuthFlow.parseCallback(callbackUri!!, pending)
            assertEquals(OAuthCallbackResult.AuthorizationCode(CloudProvider.GOOGLE_DRIVE, "4/0LoopCode"), parsed)

            var lastForm: Map<String, String> = emptyMap()
            val http = FakeCloudHttpClient(
                postHandler = { url, params ->
                    assertEquals("https://oauth2.googleapis.com/token", url)
                    lastForm = params
                    CloudHttpResponse(200, """{"access_token":"ya29.loop1","refresh_token":"1//loop_ref"}""")
                }
            )
            val exchanged = CloudOAuthFlow.exchangeGoogleCode(
                http = http,
                pending = pending,
                code = "4/0LoopCode",
                clientSecret = "GOCSPX-test-secret"
            ) as OAuthTokenResult.Success
            assertEquals("ya29.loop1", exchanged.accessToken)
            assertEquals("1//loop_ref", exchanged.refreshToken)
            assertEquals("http://127.0.0.1:${server.port}/oauth/google", lastForm["redirect_uri"])
            assertEquals("GOCSPX-test-secret", lastForm["client_secret"])

            val refreshed = CloudOAuthFlow.refreshGoogleToken(
                http = http,
                clientId = pending.clientId,
                refreshToken = "1//loop_ref",
                clientSecret = "GOCSPX-test-secret"
            ) as OAuthTokenResult.Success
            assertEquals("ya29.loop1", refreshed.accessToken)
            assertEquals("GOCSPX-test-secret", lastForm["client_secret"])
        } finally {
            server.close()
        }
    }

    @Test
    fun t10_dualCloudSyncSupportsSameAndSeparateLocalFoldersAndPartialFailure() {
        val yandexClient = object : CloudProviderClient {
            override fun listBooks(config: CloudSyncConfig, isCancelled: () -> Boolean) = listOf(
                CloudRemoteFile("y1", emptyList(), "ya_book.epub", 5L, "application/epub+zip")
            )
            override fun downloadBook(config: CloudSyncConfig, file: CloudRemoteFile, output: OutputStream, isCancelled: () -> Boolean): Long {
                output.write("12345".toByteArray())
                return 5L
            }
        }
        var failGoogle = false
        val googleClient = object : CloudProviderClient {
            override fun listBooks(config: CloudSyncConfig, isCancelled: () -> Boolean): List<CloudRemoteFile> {
                if (failGoogle) throw CloudApiException("Google 401", 401)
                return listOf(CloudRemoteFile("g1", emptyList(), "go_book.fb2", 4L, "application/x-fb2"))
            }
            override fun downloadBook(config: CloudSyncConfig, file: CloudRemoteFile, output: OutputStream, isCancelled: () -> Boolean): Long {
                output.write("abcd".toByteArray())
                return 4L
            }
        }

        // Per-tree in-memory target so both shared and separate local folders are verified
        val storedByTree = linkedMapOf<String, MutableMap<String, Int>>()
        val target = object : LocalSyncTarget {
            override fun hasWriteAccess(treeUri: String): Boolean = true
            override fun listFiles(treeUri: String, relativeDir: List<String>): List<LocalFileEntry> =
                storedByTree[treeUri].orEmpty().map { LocalFileEntry(it.key, it.value.toLong(), it.key) }
            override fun writeFile(treeUri: String, relativeDir: List<String>, fileName: String, mimeType: String, writer: (OutputStream) -> Long): Boolean {
                val baos = ByteArrayOutputStream()
                writer(baos)
                storedByTree.getOrPut(treeUri) { linkedMapOf() }[fileName] = baos.size()
                return true
            }
        }

        val refreshedBatches = mutableListOf<List<String>>()
        val engine = CloudSyncEngine(
            yandexClient = yandexClient,
            googleClient = googleClient,
            localTarget = target,
            isNetworkAvailable = { true },
            refreshCatalog = { CatalogRefreshSummary(true) },
            refreshCatalogs = { uris ->
                refreshedBatches += uris
                CatalogRefreshSummary(updated = true)
            }
        )

        val yaShared = CloudSyncConfig(
            provider = CloudProvider.YANDEX_DISK,
            remoteFolder = "/Books",
            credential = "ya_tok",
            localTreeUri = "content://tree/shared"
        )
        val goShared = CloudSyncConfig(
            provider = CloudProvider.GOOGLE_DRIVE,
            remoteFolder = "root",
            credential = "go_tok",
            localTreeUri = "content://tree/shared"
        )

        // 1. Both clouds -> SAME shared local folder; catalog refreshed ONCE with 1 unique URI
        val resShared = engine.syncAll(listOf(yaShared, goShared)) as CloudSyncOutcome.Completed
        assertEquals(2, resShared.downloaded)
        assertEquals(2, resShared.providerReports.size)
        assertTrue(resShared.catalogUpdated)
        assertEquals(listOf(listOf("content://tree/shared")), refreshedBatches)
        assertEquals(setOf("ya_book.epub", "go_book.fb2"), storedByTree["content://tree/shared"]?.keys)

        // 2. Both clouds -> SEPARATE local folders; catalog refreshed ONCE with BOTH unique URIs
        storedByTree.clear()
        refreshedBatches.clear()
        val yaSep = yaShared.copy(localTreeUri = "content://tree/yandex")
        val goSep = goShared.copy(localTreeUri = "content://tree/google")
        val resSep = engine.syncAll(listOf(yaSep, goSep)) as CloudSyncOutcome.Completed
        assertEquals(2, resSep.downloaded)
        assertEquals(listOf(listOf("content://tree/yandex", "content://tree/google")), refreshedBatches)
        assertEquals(setOf("ya_book.epub"), storedByTree["content://tree/yandex"]?.keys)
        assertEquals(setOf("go_book.fb2"), storedByTree["content://tree/google"]?.keys)

        // 3. Partial failure: Yandex succeeds, Google fails -> Yandex book preserved & reported alongside Google error
        storedByTree.clear()
        refreshedBatches.clear()
        failGoogle = true
        val resPartial = engine.syncAll(listOf(yaSep, goSep)) as CloudSyncOutcome.Completed
        assertEquals(1, resPartial.downloaded)
        assertEquals(2, resPartial.providerReports.size)
        assertTrue(resPartial.providerReports[0].outcome is CloudSyncOutcome.Completed)
        assertTrue(resPartial.providerReports[1].outcome is CloudSyncOutcome.Failure)
        assertEquals(listOf(listOf("content://tree/yandex")), refreshedBatches)
    }

    @Test
    fun t11_googleProactiveRefreshDownload401RetryAndInvalidGrantAuthRequired() {
        // 1. invalid_grant parsing returns isInvalidGrant = true and actionable Google Testing hint
        val invalidGrantHttp = FakeCloudHttpClient(
            postHandler = { _, _ ->
                CloudHttpResponse(
                    400,
                    """{"error":"invalid_grant","error_description":"Token has been expired or revoked."}"""
                )
            }
        )
        val failRes = CloudOAuthFlow.refreshGoogleToken(
            http = invalidGrantHttp,
            clientId = "12345.apps.googleusercontent.com",
            refreshToken = "1//expired_refresh",
            clientSecret = "GOCSPX-secret"
        ) as OAuthTokenResult.Failure
        assertTrue(failRes.isInvalidGrant)
        assertTrue(failRes.message.contains("invalid_grant"))
        assertTrue(failRes.message.contains("Testing"))

        // 2. Success parsing extracts expires_in
        val okHttp = FakeCloudHttpClient(
            postHandler = { _, _ ->
                CloudHttpResponse(200, """{"access_token":"ya29.fresh","expires_in":3599}""")
            }
        )
        val okRes = CloudOAuthFlow.refreshGoogleToken(
            http = okHttp,
            clientId = "12345.apps.googleusercontent.com",
            refreshToken = "1//valid_refresh",
            clientSecret = "GOCSPX-secret"
        ) as OAuthTokenResult.Success
        assertEquals("ya29.fresh", okRes.accessToken)
        assertEquals(3599L, okRes.expiresInSeconds)

        // 3. Proactive refresh before listBooks + mid-batch downloadBook 401 refresh retry
        val target = InMemorySyncTarget()
        var refreshCount = 0
        var downloadAttempts = 0
        val googleClient = object : CloudProviderClient {
            override fun listBooks(config: CloudSyncConfig, isCancelled: () -> Boolean): List<CloudRemoteFile> {
                assertEquals("tok_proactive", config.credential)
                return listOf(CloudRemoteFile("id1", emptyList(), "novel.epub", 4L, "application/epub+zip"))
            }

            override fun downloadBook(
                config: CloudSyncConfig,
                file: CloudRemoteFile,
                output: OutputStream,
                isCancelled: () -> Boolean
            ): Long {
                downloadAttempts += 1
                if (config.credential == "tok_proactive") {
                    throw CloudApiException("Expired mid-download", 401)
                }
                assertEquals("tok_download_fresh", config.credential)
                val bytes = "epub".toByteArray()
                output.write(bytes)
                return bytes.size.toLong()
            }
        }
        val engine = CloudSyncEngine(
            yandexClient = googleClient,
            googleClient = googleClient,
            localTarget = target,
            isNetworkAvailable = { true },
            refreshCatalog = { CatalogRefreshSummary(updated = true) },
            refreshTokenDetailed = { cfg, _ ->
                refreshCount += 1
                val nextTok = if (refreshCount == 1) "tok_proactive" else "tok_download_fresh"
                CloudTokenRefreshResult.Refreshed(
                    cfg.copy(credential = nextTok, tokenExpiresAtMillis = 2_000_000L)
                )
            },
            clockMillis = { 1_000_000L }
        )

        val done = engine.sync(
            CloudSyncConfig(
                provider = CloudProvider.GOOGLE_DRIVE,
                remoteFolder = "root",
                credential = "tok_old",
                refreshToken = "1//valid_refresh",
                localTreeUri = "content://tree/books",
                tokenExpiresAtMillis = 1_030_000L // within 60s expiry margin -> triggers proactive refresh
            )
        ) as CloudSyncOutcome.Completed
        assertEquals(1, done.downloaded)
        assertEquals(0, done.failed)
        assertEquals(2, refreshCount)
        assertEquals(2, downloadAttempts)

        // 4. ReauthRequired surfaces CloudSyncOutcome.AuthRequired cleanly (never silent 401)
        val reauthEngine = CloudSyncEngine(
            yandexClient = googleClient,
            googleClient = googleClient,
            localTarget = target,
            isNetworkAvailable = { true },
            refreshCatalog = { CatalogRefreshSummary(updated = false) },
            refreshTokenDetailed = { _, _ -> CloudTokenRefreshResult.ReauthRequired("Session revoked (invalid_grant)") },
            clockMillis = { 1_000_000L }
        )
        val authRes = reauthEngine.sync(
            CloudSyncConfig(
                provider = CloudProvider.GOOGLE_DRIVE,
                remoteFolder = "root",
                credential = "tok_old",
                refreshToken = "1//revoked",
                localTreeUri = "content://tree/books",
                tokenExpiresAtMillis = 500_000L
            )
        ) as CloudSyncOutcome.AuthRequired
        assertEquals(CloudProvider.GOOGLE_DRIVE, authRes.provider)
        assertTrue(authRes.message.contains("invalid_grant"))
    }

    @Test
    fun t12_webDavClientListsFoldersBooksAndDownloadsWithBasicAuth() {
        val rootXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/Books/</d:href>
                <d:propstat>
                  <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
              <d:response>
                <d:href>/Books/SciFi/</d:href>
                <d:propstat>
                  <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
              <d:response>
                <d:href>/Books/Dune.epub</d:href>
                <d:propstat>
                  <d:prop>
                    <d:resourcetype/>
                    <d:getcontentlength>4096</d:getcontentlength>
                    <d:getcontenttype>application/epub+zip</d:getcontenttype>
                  </d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
              <d:response>
                <d:href>/Books/cover.jpg</d:href>
                <d:propstat>
                  <d:prop><d:resourcetype/><d:getcontentlength>1024</d:getcontentlength></d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val subXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/Books/SciFi/</d:href>
                <d:propstat>
                  <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
              <d:response>
                <d:href>/Books/SciFi/%D0%A1%D0%BE%D0%BB%D1%8F%D1%80%D0%B8%D1%81.fb2</d:href>
                <d:propstat>
                  <d:prop><d:resourcetype/><d:getcontentlength>2048</d:getcontentlength></d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()

        var seenBasicHeader = ""
        val fakeHttp = object : CloudHttpClient {
            override fun getText(url: String, headers: Map<String, String>, isCancelled: () -> Boolean) =
                CloudHttpResponse(404, "")

            override fun propfind(
                url: String,
                headers: Map<String, String>,
                body: String,
                isCancelled: () -> Boolean
            ): CloudHttpResponse {
                seenBasicHeader = headers["Authorization"].orEmpty()
                return when {
                    url.endsWith("/Books/") -> CloudHttpResponse(207, rootXml)
                    url.endsWith("/Books/SciFi/") -> CloudHttpResponse(207, subXml)
                    else -> CloudHttpResponse(404, "")
                }
            }

            override fun downloadTo(
                url: String,
                headers: Map<String, String>,
                output: OutputStream,
                isCancelled: () -> Boolean
            ): Long {
                assertTrue(headers["Authorization"].orEmpty().startsWith("Basic "))
                val data = "EPUB-DATA".toByteArray()
                output.write(data)
                return data.size.toLong()
            }
        }

        val cfg = CloudSyncConfig(
            provider = CloudProvider.WEBDAV,
            webDavUrl = "https://webdav.yandex.ru",
            webDavUsername = "reader@yandex.ru",
            credential = "app-pass-1234",
            remoteFolder = "/Books",
            localTreeUri = "content://tree/books"
        )
        assertNull(CloudInputParser.validateConfig(cfg))
        assertNull(CloudInputParser.normalizeWebDavBaseUrl("http://insecure.example.com"))
        assertEquals("https://webdav.yandex.ru", CloudInputParser.normalizeWebDavBaseUrl("webdav.yandex.ru/"))

        val client = WebDavClient(fakeHttp)
        val folders = client.listSubfolders(cfg, "/Books")
        assertEquals(listOf("SciFi"), folders.map { it.name })
        assertTrue(seenBasicHeader.startsWith("Basic "))

        val books = client.listBooks(cfg)
        assertEquals(listOf("Dune.epub", "Солярис.fb2"), books.map { it.name })
        assertEquals(listOf("SciFi"), books[1].relativeDir)

        val baos = ByteArrayOutputStream()
        assertEquals(9L, client.downloadBook(cfg, books[0], baos))
        assertEquals("EPUB-DATA", baos.toString("UTF-8"))
    }

    @Test
    fun t13_googleAndroidOAuthAndYandexPkceWorkWithoutClientSecret() {
        val androidId = "632913649887-sampleandroidclient.apps.googleusercontent.com"
        assertEquals(
            "com.googleusercontent.apps.632913649887-sampleandroidclient:/oauth2redirect",
            CloudOAuthFlow.googleAndroidRedirectUri(androidId)
        )
        val (pending, authUrl) = CloudOAuthFlow.startGoogleAndroidAuth(
            rawClientId = androidId,
            stateOverride = "st123",
            verifierOverride = "ver1234567890123456789012345678901234567890"
        )
        assertTrue(authUrl.contains("code_challenge_method=S256"))
        assertTrue(authUrl.contains("redirect_uri=com.googleusercontent.apps.632913649887-sampleandroidclient%3A%2Foauth2redirect"))

        val cb = CloudOAuthFlow.parseCallback(
            "com.googleusercontent.apps.632913649887-sampleandroidclient:/oauth2redirect?code=authCode777&state=st123",
            pending
        )
        assertTrue(cb is OAuthCallbackResult.AuthorizationCode)
        assertEquals("authCode777", (cb as OAuthCallbackResult.AuthorizationCode).code)

        // Exchange must succeed without client_secret parameter
        var capturedForm = emptyMap<String, String>()
        val fakeHttp = object : CloudHttpClient {
            override fun getText(url: String, headers: Map<String, String>, isCancelled: () -> Boolean) =
                CloudHttpResponse(200, "")
            override fun postForm(url: String, formParams: Map<String, String>, isCancelled: () -> Boolean): CloudHttpResponse {
                capturedForm = formParams
                return CloudHttpResponse(200, """{"access_token":"ya29.pub","refresh_token":"1//pub","expires_in":3600}""")
            }
            override fun downloadTo(url: String, headers: Map<String, String>, output: OutputStream, isCancelled: () -> Boolean) = 0L
        }
        val exchanged = CloudOAuthFlow.exchangeGoogleCode(fakeHttp, pending, "authCode777", clientSecret = "")
        assertTrue(exchanged is OAuthTokenResult.Success)
        assertFalse("Android OAuth exchange must not send client_secret", capturedForm.containsKey("client_secret"))
        assertEquals(pending.codeVerifier, capturedForm["code_verifier"])

        // Yandex PKCE exchange must also omit client_secret when empty
        val (yPending, _) = CloudOAuthFlow.startYandexVerificationCodeAuth("yandexPubId", "stY", "verY123456789012345678901234567890123456789")
        val yExchanged = CloudOAuthFlow.exchangeYandexCode(fakeHttp, yPending, "abc1234", clientSecret = "")
        assertTrue(yExchanged is OAuthTokenResult.Success)
        assertFalse("Yandex PKCE exchange must not send client_secret", capturedForm.containsKey("client_secret"))
        assertEquals(yPending.codeVerifier, capturedForm["code_verifier"])
    }

    @Test
    fun t14_googleDrivePublicLinkUsesBuiltInRestrictedApiKeyWithAndroidHeaders() {
        val prevFlag = CloudInputParser.hasBuiltInGooglePublicApiKey
        try {
            CloudInputParser.hasBuiltInGooglePublicApiKey = true
            val cfg = CloudSyncConfig(
                provider = CloudProvider.GOOGLE_DRIVE,
                remoteFolder = "https://drive.google.com/drive/folders/1PublicFolderId999",
                credential = "",
                localTreeUri = "content://tree/books"
            )
            assertTrue(CloudInputParser.isGoogleDrivePublicLink(cfg.remoteFolder))
            assertNull(CloudInputParser.validateConfig(cfg))

            var seenListUrl = ""
            var seenListHeaders = emptyMap<String, String>()
            var seenDownloadHeaders = emptyMap<String, String>()
            val fakeHttp = object : CloudHttpClient {
                override fun getText(url: String, headers: Map<String, String>, isCancelled: () -> Boolean): CloudHttpResponse {
                    seenListUrl = url
                    seenListHeaders = headers
                    return CloudHttpResponse(
                        200,
                        """{"files":[{"id":"book1","name":"Hobbit.epub","mimeType":"application/epub+zip","size":"512"}]}"""
                    )
                }

                override fun downloadTo(
                    url: String,
                    headers: Map<String, String>,
                    output: OutputStream,
                    isCancelled: () -> Boolean
                ): Long {
                    assertTrue(url.contains("key=AIzaBuiltInRestrictedKey"))
                    seenDownloadHeaders = headers
                    val data = "BOOK".toByteArray()
                    output.write(data)
                    return data.size.toLong()
                }
            }

            val client = GoogleDriveClient(
                http = fakeHttp,
                builtInPublicApiKey = "AIzaBuiltInRestrictedKey",
                androidPackageName = "app.inkhome",
                androidCertSha1Hex = "580fbaab649098247d2687705baf4499166abe2a"
            )
            val books = client.listBooks(cfg)
            assertEquals(listOf("Hobbit.epub"), books.map { it.name })
            assertTrue(seenListUrl.contains("key=AIzaBuiltInRestrictedKey"))
            assertEquals("app.inkhome", seenListHeaders["X-Android-Package"])
            assertEquals("580fbaab649098247d2687705baf4499166abe2a", seenListHeaders["X-Android-Cert"])

            val out = ByteArrayOutputStream()
            assertEquals(4L, client.downloadBook(cfg, books[0], out))
            assertEquals("app.inkhome", seenDownloadHeaders["X-Android-Package"])
            assertEquals("580fbaab649098247d2687705baf4499166abe2a", seenDownloadHeaders["X-Android-Cert"])
        } finally {
            CloudInputParser.hasBuiltInGooglePublicApiKey = prevFlag
        }
    }
}
