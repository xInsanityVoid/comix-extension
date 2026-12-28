package eu.kanade.tachiyomi.extension.en.comickreader

import android.content.SharedPreferences
import android.webkit.WebResourceResponse
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.MirrorPreferences
import keiyoushi.utils.NativeWebViewApi
import keiyoushi.utils.asJsoup
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Source
abstract class ComicK :
    KeiSource(),
    ConfigurableSource {

    private val preferences: SharedPreferences by getPreferencesLazy()

    // COMIX is a reading provider. Reuse the old mirror key and index order
    // without changing ComicK's public catalog URL when users switch providers.
    private val comixMirrors by lazy {
        MirrorPreferences(
            preferences = preferences,
            mirrors = COMIX_ORIGINS.map { "" to it }.toTypedArray(),
            title = "Preferred COMIX mirror",
        )
    }
    private val comixUrl get() = comixMirrors.baseUrl

    private val siteClient by lazy {
        client.newBuilder().callTimeout(12, TimeUnit.SECONDS).build()
    }

    private fun siteHeaders(url: HttpUrl) = headersBuilder()
        .removeAll("Origin")
        .removeAll("Referer")
        .set("Referer", "https://" + url.host + "/")
        .build()

    private suspend fun document(url: String): Document? {
        val address = url.toHttpUrl()
        return siteClient.get(address, siteHeaders(address), CacheControl.FORCE_NETWORK, ensureSuccess = false).use { response ->
            when {
                response.code == 404 -> null
                !response.isSuccessful -> throw IOException(address.host + " returned HTTP " + response.code)
                else -> response.asJsoup()
            }
        }
    }

    private suspend fun siteJson(url: HttpUrl): JsonObject {
        val requestHeaders = siteHeaders(url).newBuilder().set("Accept", "application/json").build()
        return siteClient.get(url, requestHeaders, CacheControl.FORCE_NETWORK).parseAs()
    }

    private val koma = KomaScans(::document)
    private val readers = listOf(
        koma,
        MangaRead(::document),
        MangaDex(::siteJson),
        Scanlator(::document),
        Webtoon(::document, ::siteJson),
    )

    private fun enabled(key: String) = preferences.getBoolean(SITE_PREF + key, true)

    private fun catalogHeaders() = headers.newBuilder()
        .set("Origin", "https://comick.dev")
        .set("Referer", "https://comick.dev/")
        .set("Accept", "application/json")
        .build()

    private val popular = ComicKPopular(request = { url ->
        val payload = siteClient.get(url, catalogHeaders()).parseAs<JsonElement>()
        // The documented ranked array can also be grouped by window in days.
        val ranked = if (payload is JsonObject) payload["7"] else payload
        ranked?.parseAs<List<ComicKTitle>>() ?: throw IOException("ComicK did not return its seven-day chart")
    })

    private val latest = ComicKLatest { url ->
        val payload = catalogDocument(url, 10.seconds)?.takeIf { it.startsWith('[') }
            ?: throw IOException("Could not load ComicK updates. Check comick.dev in WebView and refresh.")
        payload.parseAs<List<ComicKUpdate>>()
    }

    private suspend fun titleMetadata(url: HttpUrl): ComicKDetails? = catalogDocument(url, 5.seconds)?.parseAs<ComicKDetails>()

    // Both public documents are served as JSON in the reader's WebView.
    private suspend fun catalogDocument(url: HttpUrl, timeout: Duration): String? = runWebView<String?>(timeout = timeout) {
        blockImages = true
        val bridge = randomName()
        jsBridge(bridge) { resolve(it.takeIf(String::isNotBlank)) }
        onPageFinished { finished ->
            val current = finished.toHttpUrlOrNull()
            if (current == null || !current.isHttps || current.host != url.host || current.port != url.port ||
                current.encodedPath.trimEnd('/') != url.encodedPath.trimEnd('/')
            ) {
                resolve(null)
            } else {
                evaluateJs(
                    """
                            (() => {
                                const raw = (document.querySelector('pre') || document.body)?.textContent?.trim() || '';
                                window.$bridge.post(raw.startsWith('{') || raw.startsWith('[') ? raw : '');
                            })();
                    """.trimIndent(),
                )
            }
        }
        loadUrl(url.toString())
    }

    private fun catalog() = ComicKCatalog(
        maxRating = preferences.contentRating(),
        request = { url ->
            client.get(url, catalogHeaders(), cacheControl = CacheControl.FORCE_NETWORK).parseAs<List<ComicKTitle>>()
        },
        searchReader = { title ->
            val url = comixUrl.toHttpUrl().newBuilder()
                .addPathSegment("browse")
                .addQueryParameter("q", title)
                .addQueryParameter("sort", "relevance:desc")
                .addQueryParameter("page", "1")
                .build()
            browseResults(url).result.items
        },
        readChapters = ::readComix,
        providers = readers.filter { enabled(it.key) },
        useComix = enabled("title"),
        verifyLatest = ::hasFirstImage,
        requestDetails = ::titleMetadata,
    )

    private suspend fun hasFirstImage(chapter: SChapter): Boolean {
        return try {
            val image = koma.pages(chapter).firstOrNull()?.imageUrl ?: return false
            val request = Request.Builder().url(image).head().cacheControl(CacheControl.FORCE_NETWORK).build()
            siteClient.newCall(request).await().use { it.code != 404 && it.code != 410 }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            // A transient failure does not prove an image is missing.
            true
        }
    }

    override fun OkHttpClient.Builder.configureClient() = addInterceptor(Descrambler.interceptor)
        .addInterceptor(::altHostFallback)
        .addInterceptor { chain ->
            val request = chain.request()
            // Image-path retries belong exclusively to pages built by the COMIX reader.
            if (request.url.fragment != COMIX_IMAGE) {
                return@addInterceptor chain.proceed(request)
            }

            var response = proceedWithRetry(chain, request)
            if (response.isSuccessful) return@addInterceptor response

            val url = request.url.toString()
            val fallbacks = listOf("/hi/", "/fcf/", "/i5/", "/si/", "/i/", "/sii/", "/ii/")
                .map { url.replaceFirst(SCRAMBLE_PATH_FALLBACK_REGEX, it) }
                .filter { it != url }

            if (fallbacks.isEmpty()) return@addInterceptor response

            for (fallbackUrl in fallbacks) {
                response.close()
                response = proceedWithRetry(chain, request.newBuilder().url(fallbackUrl).build())
                if (response.isSuccessful) break
            }
            response
        }
        .rateLimit(2) { it.host in COMIX_HOSTS || it.host == "api.comick.dev" }
        .rateLimit(2) { it.host == "komascans.com" }
        .rateLimit(3) { it.host == "api.mangadex.org" }
        .rateLimit(2) { it.host == "www.mangaread.org" }
        .rateLimit(2) { it.host == "en-thunderscans.com" }
        .rateLimit(2) { it.host.endsWith(".webtoons.com") }
        .rateLimit(5) { it.host !in SITE_HOSTS }

    // Comix blocks chapter-list paging that is too fast or evenly spaced
    private class RequestPacer(private val minGapMs: Long, private val maxGapMs: Long) {
        private var nextNanos = 0L

        fun waitForSlot() {
            val waitNanos = synchronized(this) {
                val now = System.nanoTime()
                val start = maxOf(now, nextNanos)
                nextNanos = start + Random.nextLong(minGapMs, maxGapMs) * 1_000_000
                start - now
            }
            if (waitNanos > 0) Thread.sleep(waitNanos / 1_000_000)
        }
    }

    // Retry failed images on alt hosts, like the site's reader
    private fun altHostFallback(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val altHosts = request.url.altHosts()
        if (altHosts.isEmpty()) return chain.proceed(request)

        val urls = listOf(request.url) + altHosts.mapIndexed { i, host ->
            request.url.newBuilder()
                .host(host)
                .setQueryParameter("r", (i + 1).toString())
                .build()
        }
        var failed: Response? = null
        var error: IOException? = null
        for (url in urls) {
            if (failed != null) {
                failed.close()
                failed = null
                runCatching { Thread.sleep(2000) }
            }
            try {
                val response = chain.proceed(request.newBuilder().url(url).build())
                if (response.isSuccessful) return response
                failed = response
            } catch (e: IOException) {
                if (chain.call().isCanceled()) throw e
                error = e
            }
        }
        return failed ?: throw error!!
    }

    private fun HttpUrl.altHosts(): List<String> = fragment
        ?.takeIf { it.startsWith(ALT_HOSTS_FRAGMENT) }
        ?.removePrefix(ALT_HOSTS_FRAGMENT)
        ?.split(',')
        .orEmpty()

    private fun proceedWithRetry(chain: Interceptor.Chain, request: Request): Response {
        var response = chain.proceed(request)
        if (response.isSuccessful) return response

        for (attempt in 1..10) {
            if (response.code !in SERVER_ERROR_CODES && response.code != 404) break

            response.close()
            runCatching { Thread.sleep(1500) }

            val urlBuilder = request.url.newBuilder()
                .setQueryParameter("r", attempt.toString())

            val retryUrl = urlBuilder.build()
            response = chain.proceed(request.newBuilder().url(retryUrl).build())
            if (response.isSuccessful) break
        }

        return response
    }

    override fun Headers.Builder.configureHeaders() = add("Accept", "*/*")

    override suspend fun getPopularManga(page: Int) = popular.page(
        page,
        preferences.contentRating(),
        preferences.getBoolean(PREF_PUBLIC_CHART, true),
    )

    override suspend fun getLatestUpdates(page: Int) = latest.page(
        page,
        preferences.contentRating(),
        preferences.getString(PREF_LATEST_ORDER, "new") ?: "new",
        preferences.getBoolean(PREF_ENGLISH_UPDATES, false),
    )

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val keyword = query.trim()
        keyword.toHttpUrlOrNull()?.let { url ->
            if (url.host == "comick.dev") return MangasPage(listOfNotNull(catalog().byUrl(url)), false)
        }
        return catalog().browse(page, keyword, filters = filters)
    }

    override fun getFilterList(data: JsonElement?): FilterList = ComicKFilters.list()

    override suspend fun getMangaByUrl(url: HttpUrl) = catalog().byUrl(url)

    override fun getMangaUrl(manga: SManga) = ComicKCatalog.webUrl(manga)

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = catalog().update(manga, chapters, fetchDetails, fetchChapters)

    private suspend fun readComix(reader: SManga, saved: List<SChapter>): List<SChapter> {
        val ids = if (preferences.getBoolean(PREF_INCREMENTAL, true)) saved.knownReleaseIds() else emptyList()
        val result = getWebViewChapterList(reader, ids)
        return result.releases(reader.url.removePrefix("/"), saved, ids.isNotEmpty())
    }

    private suspend fun browseResults(url: HttpUrl): SearchResponse {
        val expectedKeyword = JSONObject.quote(url.queryParameter("q").orEmpty())
        return runInWebView(
            url = url.toString(),
            operation = "browse results",
            buildScript = { passPayloadName ->
                """
                    (function () {
                        const payloadKey = '__comixBrowsePayload';
                        const expectedKeyword = $expectedKeyword;
                        const capture = (parsed, allowEmpty = false) => {
                            try {
                                if (parsed && Array.isArray(parsed.items)) {
                                    parsed = { result: parsed };
                                }
                                if (
                                    parsed &&
                                    parsed.result &&
                                    Array.isArray(parsed.result.items) &&
                                    (allowEmpty || parsed.result.items.length > 0)
                                ) {
                                    window[payloadKey] = JSON.stringify(parsed);
                                    window.$passPayloadName(window[payloadKey]);
                                    return true;
                                }
                            } catch (e) {}
                            return false;
                        };

                        if (window[payloadKey]) return window[payloadKey];

                        try {
                            const raw = document.querySelector('script#initial-data')?.textContent;
                            const queries = raw && JSON.parse(raw).queries;
                            if (queries) Object.values(queries).some(capture);
                        } catch (e) {}

                        if (window[payloadKey]) return window[payloadKey];
                        if (window.__comixBrowseCaptureInstalled) return null;
                        window.__comixBrowseCaptureInstalled = true;

                        const captureText = text => {
                            try {
                                if (text) capture(JSON.parse(text), true);
                            } catch (e) {}
                        };

                        const shouldCaptureUrl = rawUrl => {
                            try {
                                const url = new URL(rawUrl || '', window.location.origin);
                                if (url.origin !== window.location.origin || url.pathname !== '/api/v1/manga') return false;
                                if (!expectedKeyword) return true;
                                // The browse page uses q, but its manga API still sends keyword.
                                return url.searchParams.get('keyword') === expectedKeyword;
                            } catch (e) {
                                return false;
                            }
                        };

                        const originalFetch = window.fetch;
                        if (typeof originalFetch === 'function') {
                            window.fetch = function () {
                                return originalFetch.apply(this, arguments).then(response => {
                                    try {
                                        const url = response && response.url || '';
                                        if (response.ok && shouldCaptureUrl(url)) {
                                            response.clone().text().then(captureText).catch(() => {});
                                        }
                                    } catch (e) {}
                                    return response;
                                });
                            };
                        }

                        const originalOpen = XMLHttpRequest.prototype.open;
                        const originalSend = XMLHttpRequest.prototype.send;
                        XMLHttpRequest.prototype.open = function (method, url) {
                            this.__comixBrowseUrl = String(url || '');
                            return originalOpen.apply(this, arguments);
                        };
                        XMLHttpRequest.prototype.send = function () {
                            this.addEventListener('load', function () {
                                try {
                                    if (this.status < 200 || this.status >= 300 || !shouldCaptureUrl(this.__comixBrowseUrl)) return;
                                    if (this.responseType === 'json') {
                                        capture(this.response, true);
                                    } else if (this.responseType === 'arraybuffer') {
                                        // The site now reads browse JSON as bytes.
                                        const type = this.getResponseHeader('content-type')?.toLowerCase();
                                        if (type?.startsWith('application/json')) {
                                            captureText(new TextDecoder().decode(this.response));
                                        }
                                    } else if (!this.responseType || this.responseType === 'text') {
                                        captureText(this.responseText);
                                    }
                                } catch (e) {}
                            });
                            return originalSend.apply(this, arguments);
                        };

                        const originalParse = JSON.parse;
                        const proxiedParse = new Proxy(originalParse, {
                            apply(target, thisArg, args) {
                                const parsed = Reflect.apply(target, thisArg, args);
                                if (!expectedKeyword) capture(parsed);
                                return parsed;
                            }
                        });
                        JSON.parse = proxiedParse;
                        return window[payloadKey] || null;
                    })();
                """.trimIndent()
            },
        ).parseAs<SearchResponse>()
    }

    override fun getChapterUrl(chapter: SChapter) = readers.forChapter(chapter)?.webUrl(chapter)
        ?: "$comixUrl/${chapter.url}"

    private suspend fun getWebViewChapterList(
        manga: SManga,
        knownIds: List<Int>,
    ): ChapterList {
        val mangaId = manga.url.removePrefix("/").substringBefore('-')
        val payload = chapterRefreshQueue.load("$comixUrl/title/$mangaId".toHttpUrl()) { address ->
            val resume = if (knownIds.isEmpty()) readChapterListResume(mangaId) else null
            runInWebView(
                url = address.toString(),
                operation = "chapter list",
                isDataRequest = { it.isChapterListRequest() },
                onProgress = { saveChapterListResume(mangaId, it) },
            ) { passPayloadName, _, progressName ->
                "(${asset("chapter_list.js")})(${asset("site_api.js")}, " +
                    "${knownIds.joinToString(",", "[", "]")}, ${JSONObject.quote(mangaId)}, ${JSONObject.quote("/title/$mangaId-")}, " +
                    "$MAX_CHAPTER_PAGES, window.$passPayloadName, (state, page) => window.$progressName.post(state || String(page)), $resume);"
            }
        }
        return payload.parseAs<ChapterList>()
    }

    private fun readChapterListResume(mangaId: String): JsonObject? = try {
        synchronized(preferences) {
            val state = preferences.getString(CHAPTER_LIST_RESUME_PREFIX + mangaId, null)
                ?.takeIf { it.toByteArray().size <= MAX_CHAPTER_LIST_RESUME_BYTES }
                ?: return@synchronized null
            val resume = state.parseAs<JsonObject>()
            val savedAt = (resume["savedAt"] as? JsonPrimitive)?.longOrNull
            if (savedAt != null && System.currentTimeMillis() - savedAt !in 0L until 300_000L) {
                return@synchronized null
            }
            saveChapterListResume(mangaId, state)
            resume
        }
    } catch (_: Exception) {
        null
    }

    private fun saveChapterListResume(mangaId: String, state: String) {
        if (state.isEmpty() || state.toByteArray().size > MAX_CHAPTER_LIST_RESUME_BYTES) return
        try {
            synchronized(preferences) {
                val previous = preferences.getString(CHAPTER_LIST_RESUME_ORDER, "").orEmpty().split(',')
                val order = (listOf(mangaId) + previous).filter(String::isNotEmpty).distinct()
                preferences.edit().apply {
                    order.drop(MAX_CHAPTER_LIST_RESUMES).forEach { remove(CHAPTER_LIST_RESUME_PREFIX + it) }
                    putString(CHAPTER_LIST_RESUME_PREFIX + mangaId, state)
                    putString(CHAPTER_LIST_RESUME_ORDER, order.take(MAX_CHAPTER_LIST_RESUMES).joinToString(","))
                }.apply()
            }
        } catch (_: Exception) {
            // Resume caching is optional; storage failures must not fail the chapter fetch.
        }
    }

    // Comix image domains block any image requests with Referer/Origin
    override fun imageRequest(page: Page): Request {
        val imageUrl = page.imageUrl ?: return super.imageRequest(page)
        val builder = headersBuilder().removeAll("Origin").removeAll("Referer")
        val host = imageUrl.toHttpUrl().host
        when {
            host.endsWith(".pstatic.net") -> builder.set("Referer", "https://www.webtoons.com/")
            host.endsWith(".mangaread.org") -> builder.set("Referer", "https://www.mangaread.org/")
            host.endsWith(".mangadex.network") || host.endsWith(".mangadex.org") -> builder.set("Referer", "https://mangadex.org/")
        }
        return GET(imageUrl, builder.build())
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        readers.forChapter(chapter)?.let { provider ->
            return provider.pages(chapter).ifEmpty { throw IOException(provider.label + " has no pages for this release yet.") }
        }
        val chapterId = chapter.releaseId() ?: throw Exception("Could not find the chapter id")
        val chapterUrl = getChapterUrl(chapter)
        suspend fun load(url: String): ChapterPages? = runInWebView(
            url = url,
            operation = "chapter pages",
            isDataRequest = { it.isChapterPagesRequest() },
        ) { passPayloadName, rejectName, progressName ->
            "(${asset("chapter_pages.js")})(${asset("site_api.js")}, $chapterId, window.$passPayloadName, window.$rejectName, () => window.$progressName.post('0'));"
        }.parseAs()

        // A reader navigation fetches these pages itself. The parent title has the same client.
        val pages = readerTitleUrl(chapterUrl, chapterId)?.let { load(it) }
            ?: load(chapterUrl)
            ?: throw Exception("Could not load the site's chapter request client")
        return buildPages(pages)
    }

    private fun readerTitleUrl(chapterUrl: String, chapterId: Int): String? {
        val url = chapterUrl.toHttpUrlOrNull() ?: return null
        val path = url.pathSegments
        if (path.size != 3 || path[0] != "title" || path[1].isBlank() || !path[2].startsWith("$chapterId-chapter-")) {
            return null
        }
        return url.newBuilder().removePathSegment(2).query(null).fragment(null).build().toString()
    }

    private fun buildPages(pages: ChapterPages): List<Page> {
        val base = pages.baseUrl.trimEnd('/').ifEmpty { comixUrl }
        return pages.items.mapIndexed { index, img ->
            val full = when {
                img.url.startsWith("http") -> img.url
                img.url.startsWith("//") -> "https:${img.url}"
                else -> "$base/${img.url.trimStart('/')}"
            }.toHttpUrl()
            // V3 pages need the query flag so the server returns grid-scramble headers
            val isV3 = img.s == 1 || "v3" in full.queryParameterNames
            val url = full.newBuilder().apply {
                if (isV3 && "v3" !in full.queryParameterNames) {
                    addQueryParameter("v3", null)
                }
                val altHosts = pages.altHosts(full.host, index)
                fragment(if (altHosts.isEmpty()) COMIX_IMAGE else ALT_HOSTS_FRAGMENT + altHosts.joinToString(","))
            }.build().toString()
            Page(index, imageUrl = url)
        }
    }

    @OptIn(NativeWebViewApi::class)
    private suspend fun runInWebView(
        url: String,
        operation: String,
        isDataRequest: ((HttpUrl) -> Boolean)? = null,
        buildScript: ((passPayloadName: String) -> String)? = null,
        onProgress: (String) -> Unit = {},
        pageScript: (passPayloadName: String, rejectName: String, progressName: String) -> String = { _, _, _ -> "" },
    ): String {
        val chapterList = operation == "chapter list"
        val waitSeconds = when {
            chapterList -> CHAPTER_LIST_IDLE_SECONDS
            isDataRequest != null -> DATA_REQUEST_WAIT_SECONDS
            else -> WEBVIEW_TIMEOUT_SECONDS
        }
        // -1 before data starts, 0 for an unpaged request, otherwise the requested list page.
        val requestedPage = AtomicInteger(-1)
        val (bridgeName, errorBridgeName, passPayloadName, rejectName, progressName) = List(5) { randomName() }
        val siteOrigin = url.toHttpUrl().run { "$scheme://$host" }
        return runWebView(timeout = Duration.INFINITE) {
            val timeoutDeadline = AtomicLong(Long.MAX_VALUE)
            val canRetry = AtomicBoolean(chapterList)
            userAgent = headers["User-Agent"].orEmpty()
            blockImages = true

            val emptyResponse = WebResourceResponse("text/plain", "utf-8", Buffer().inputStream())
            interceptRequest { request ->
                val requestUrl = request.url?.toString()?.toHttpUrlOrNull()
                    ?: return@interceptRequest emptyResponse
                if (UNUSED_SITE_PATHS.any(requestUrl.encodedPath::startsWith)) return@interceptRequest emptyResponse
                if (requestUrl.encodedPath.startsWith("/@waf/") || requestUrl.host == "challenges.cloudflare.com") {
                    canRetry.set(false)
                }
                if (requestUrl.encodedPath == WAF_CHALLENGE_PATH && isHtmlRequest(request.requestHeaders)) {
                    reject(Exception("Open $siteOrigin in WebView to complete verification, then refresh."))
                    return@interceptRequest emptyResponse
                }
                val isData = isDataRequest?.invoke(requestUrl) == true
                if (isData) requestedPage.compareAndSet(-1, 0)
                if (requestUrl.isChapterListRequest()) {
                    // Only two list browsers can contend here. Keep native pacing for
                    // overlapping archive pages without charging this wait as network time.
                    if (isData) timeoutDeadline.set(System.nanoTime() + (waitSeconds + 5L).seconds.inWholeNanoseconds)
                    chapterListPacer.waitForSlot()
                }
                if (isData) {
                    timeoutDeadline.set(System.nanoTime() + waitSeconds.seconds.inWholeNanoseconds)
                }
                val allowed = requestUrl.host == "challenges.cloudflare.com" ||
                    COMIX_HOSTS.any { requestUrl.host == it || requestUrl.host.endsWith(".$it") }
                if (allowed) null else emptyResponse
            }

            jsBridge(bridgeName) { resolve(it) }
            jsBridge(errorBridgeName) { reject(Exception(it)) }
            // Some hosts do not intercept WebView traffic; paging progress keeps long walks alive too.
            jsBridge(progressName) {
                timeoutDeadline.set(System.nanoTime() + waitSeconds.seconds.inWholeNanoseconds)
                if (it.startsWith("{")) {
                    onProgress(it)
                } else {
                    it.toIntOrNull()?.let(requestedPage::set)
                }
            }
            // Refuse the site's first-tap ad window
            withNativeWebView { it.settings.setSupportMultipleWindows(true) }

            val captureScript = buildScript?.invoke(passPayloadName)
            if (captureScript != null) {
                onPageStarted { evaluateJs(captureScript) }
                onPageFinished { evaluateJs(captureScript) }
            }
            poll(SCRIPT_RETRY_INTERVAL_MS.milliseconds) {
                if (System.nanoTime() >= timeoutDeadline.get()) {
                    val message = timeoutMessage(operation, url.toHttpUrl().host, requestedPage.get())
                    reject(if (canRetry.get()) ChapterListStall(message) else IOException(message))
                } else if (captureScript != null) {
                    evaluateJs(captureScript)
                }
            }

            // The site's current build flags foreign inline head scripts, so inject with no element left behind
            val startFlagName = "window.${randomName()}"
            val previewScript = if (isDataRequest != null) asset("skip_preview.js") else ""
            val bootstrapScript = """
                (() => {
                if (window.top !== window || $startFlagName) return;
                $startFlagName = true;
                // Mark the site's ad overlay as already shown so it never covers the page
                try { localStorage.setItem("__pu1", "[" + Date.now() + "]"); } catch (e) {}
                window.$passPayloadName = payload => window.$bridgeName.post(payload);
                window.$rejectName = message => window.$errorBridgeName.post(message);
                $previewScript
                ${captureScript.orEmpty()}
                ${pageScript(passPayloadName, rejectName, progressName)}
                })();
            """.trimIndent()
            val origins = COMIX_ORIGINS + siteOrigin
            injectAtDocumentStart(bootstrapScript, origins)
            if (chapterList) {
                // Starting after the site has already loaded misses the request client.
                // Only report a missed startup on a real title document, never an error page.
                onPageFinished { finished ->
                    val current = finished.toHttpUrlOrNull()
                    if (current != null && current.isHttps && current.port == 443 &&
                        ("https://" + current.host) in origins && current.pathSegments.firstOrNull() == "title" &&
                        requestedPage.get() <= 0
                    ) {
                        evaluateJs("!$startFlagName && !!document.querySelector('script#initial-data')") { missed ->
                            if (missed == "true" && canRetry.get() && requestedPage.get() <= 0) {
                                reject(ChapterListStall("Chapter list did not start on ${current.host}. Refresh to retry."))
                            }
                        }
                    }
                }
            }
            timeoutDeadline.set(System.nanoTime() + waitSeconds.seconds.inWholeNanoseconds)
            loadUrl(url)
        }
    }

    private fun timeoutMessage(operation: String, host: String, page: Int): String = when {
        page > 0 -> "Timed out loading $operation page $page on $host. Refresh to retry."
        page == 0 -> "Timed out waiting for $operation on $host. Refresh to retry."
        else -> "Timed out opening $operation on $host. Check the site in WebView."
    }

    private fun randomName() = (1..(10..20).random())
        .map { (('a'..'z') + ('A'..'Z')).random() }
        .joinToString("")

    private fun asset(name: String) = javaClass.getResource("/assets/$name")!!.readText()

    private fun isHtmlRequest(headers: Map<String, String>?): Boolean = headers.orEmpty().any { (name, value) ->
        name.equals("Accept", ignoreCase = true) && value.contains("text/html", ignoreCase = true)
    }

    private fun HttpUrl.isChapterPagesRequest(): Boolean = pathSegments.size == 4 &&
        pathSegments[0] == "api" &&
        pathSegments[1] == "v1" &&
        pathSegments[2] == "chapters"

    private fun HttpUrl.isChapterListRequest(): Boolean = pathSegments.size == 5 &&
        pathSegments[0] == "api" &&
        pathSegments[1] == "v1" &&
        pathSegments[2] == "manga" &&
        pathSegments[4] == "chapters"

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        comixMirrors.setupPreferenceScreen(screen)

        ListPreference(screen.context).apply {
            key = PREF_LATEST_ORDER
            title = "Latest order"
            summary = "ComicK Updates · %s"
            entries = arrayOf("New", "Hot")
            entryValues = arrayOf("new", "hot")
            setDefaultValue("new")
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_ENGLISH_UPDATES
            title = "English updates only"
            summary = "Limit Latest to English uploads. When off, show all languages like ComicK’s public feed. Reading sites still return English chapters."
            setDefaultValue(false)
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_PUBLIC_CHART
            title = "Match ComicK’s public Popular chart"
            summary = "Show safe, non-graphic titles from the seven-day chart. Turn off to use your content rating setting."
            setDefaultValue(true)
        }.let(screen::addPreference)

        val sites = listOf("title" to "COMIX") + readers.map { it.key to it.label }
        for ((id, site) in sites) {
            SwitchPreferenceCompat(screen.context).apply {
                key = SITE_PREF + id
                title = "Include $site"
                summary = "Show releases from $site on the next chapter refresh."
                setDefaultValue(true)
            }.let(screen::addPreference)
        }

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_INCREMENTAL
            title = "Faster COMIX refreshes"
            summary = "Keep previously loaded releases when the upload count agrees. Turn off to reload the full archive."
            setDefaultValue(true)
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_CONTENT_RATING
            title = "Content rating"
            summary = "Maximum content rating for ComicK results. Current setting is %s."
            entries = arrayOf("Show all", "Safe only", "Up to Suggestive", "Up to Erotica", "Up to Pornographic")
            entryValues = arrayOf("", "safe", "suggestive", "erotica", "pornographic")
            setDefaultValue(DEFAULT_CONTENT_RATING)
        }.let(screen::addPreference)
    }

    private fun SharedPreferences.contentRating() = getString(PREF_CONTENT_RATING, DEFAULT_CONTENT_RATING) ?: DEFAULT_CONTENT_RATING

    companion object {
        private const val PREF_LATEST_ORDER = "comicKLatestOrder"
        private const val PREF_ENGLISH_UPDATES = "comicKEnglishUpdates"
        private const val PREF_PUBLIC_CHART = "comicKPublicChart"
        private const val PREF_CONTENT_RATING = "pref_content_rating"
        private const val PREF_INCREMENTAL = "comick_incremental_releases"
        private const val DEFAULT_CONTENT_RATING = "suggestive"
        private const val SITE_PREF = "comick_reader_"
        private const val COMIX_IMAGE = "comix-image"
        private val COMIX_ORIGINS = linkedSetOf("https://comix.li", "https://comix.ws")
        private val COMIX_HOSTS = COMIX_ORIGINS.map { it.toHttpUrl().host } + "comix.to"
        private val SITE_HOSTS = setOf(
            "api.mangadex.org",
            "www.mangaread.org",
            "komascans.com",
            "en-thunderscans.com",
            "www.webtoons.com",
            "m.webtoons.com",
        )
        private const val WEBVIEW_TIMEOUT_SECONDS = 12L
        private const val DATA_REQUEST_WAIT_SECONDS = 15L
        private const val SCRIPT_RETRY_INTERVAL_MS = 100L
        private const val MAX_CHAPTER_PAGES = 1000
        private const val CHAPTER_LIST_RESUME_PREFIX = "chapterListResume_"
        private const val CHAPTER_LIST_RESUME_ORDER = "chapterListResumeOrder"
        private const val MAX_CHAPTER_LIST_RESUMES = 8
        private const val MAX_CHAPTER_LIST_RESUME_BYTES = 1024 * 1024
        private const val CHAPTER_LIST_IDLE_SECONDS = 15L
        private val chapterRefreshQueue = ChapterRefreshQueue()
        private val chapterListPacer = RequestPacer(minGapMs = 2500, maxGapMs = 5000)
        private val SCRAMBLE_PATH_FALLBACK_REGEX = Regex("/(?:i5|s?i+)/")
        private val SERVER_ERROR_CODES = setOf(502, 503, 522, 523)
        private const val ALT_HOSTS_FRAGMENT = "alt="

        // Site requests in the WebView that the extension has no use for: error reports, comments, upload images
        private val UNUSED_SITE_PATHS = listOf("/api/v1/client-errors", "/api/v1/threads/", "/assets/uploads/")

        // Site's captcha page, shown when the API answers 403 captcha_required
        private const val WAF_CHALLENGE_PATH = "/@waf/challenge"
    }
}
