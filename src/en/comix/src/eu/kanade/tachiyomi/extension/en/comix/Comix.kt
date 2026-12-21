package eu.kanade.tachiyomi.extension.en.comix

import android.content.SharedPreferences
import android.webkit.WebResourceResponse
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.NativeWebViewApi
import keiyoushi.utils.booleanOrNull
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.int
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.string
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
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
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Comix :
    KeiSource(),
    ConfigurableSource {

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val tagIdCache = object : LinkedHashMap<String, List<String>>(
        TAG_ID_CACHE_SIZE,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?) = size > TAG_ID_CACHE_SIZE
    }

    override fun OkHttpClient.Builder.configureClient() = addInterceptor(Descrambler.interceptor)
        .addInterceptor(::altHostFallback)
        .addInterceptor { chain ->
            val request = chain.request()
            if (request.url.fragment?.startsWith(ALT_HOSTS_FRAGMENT) == true || request.url.host == baseUrlHost) {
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
        .rateLimit(2) { it.host == baseUrlHost }
        .rateLimit(5)

    private val baseUrlHost get() = baseUrl.toHttpUrl().host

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

    override suspend fun getPopularManga(page: Int): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("browse")
            addQueryParameter("sort", "score:desc")
            addQueryParameter("page", page.toString())
            applyPreferenceFilters()
        }.build()
        return getMangaListFromBrowse(url).toMangasPage()
    }

    private suspend fun getMangaListFromBrowse(url: HttpUrl): SearchResponse.Items {
        val browseUrl = url.joinBrowseParameters().toString()
        val expectedUrl = JSONObject.quote(browseUrl)
        val searchResponse = runInWebView(
            url = browseUrl,
            operation = "browse results",
            buildScript = { passPayloadName ->
                """
                    (function () {
                        const expected = new URL($expectedUrl).searchParams;
                        const page = Number(expected.get('page') || 1);
                        const [sort, direction] = (expected.get('sort') || '').split(':');
                        const matches = (keyword, number, order, values) => {
                            if ((keyword || '') !== (expected.get('q') || '') || Number(number || 1) !== page) return false;
                            if (sort && order !== direction) return false;
                            // The site expands comma-separated browse filters into repeated API parameters.
                            return ['types', 'content_rating', 'genres_ex'].every(name => {
                                const selected = expected.get(name);
                                if (!selected && name === 'content_rating') return true;
                                const wanted = selected ? selected.split(',').sort().join(',') : '';
                                return wanted === values(name).map(String).sort().join(',');
                            });
                        };
                        const deliver = () => {
                            if (!window.__comixBrowseSent && typeof window.$passPayloadName === 'function') {
                                window.$passPayloadName(window.__comixBrowsePayload);
                                window.__comixBrowseSent = true;
                            }
                        };
                        const capture = parsed => {
                            const result = parsed?.result || parsed;
                            if (!Array.isArray(result?.items)) return;
                            const actualPage = result.meta?.page ?? result.pagination?.page;
                            if (actualPage != null && Number(actualPage) !== page) return;
                            if (!window.__comixBrowsePayload) window.__comixBrowsePayload = JSON.stringify({result});
                            deliver();
                        };
                        // A navigation callback may install capture before the native bridge is ready.
                        if (window.__comixBrowsePayload) return deliver();
                        try {
                            const raw = document.querySelector('script#initial-data')?.textContent;
                            const queries = raw && JSON.parse(raw).queries;
                            for (const [key, value] of Object.entries(queries || {})) {
                                if (!key.startsWith('["manga","list",')) continue;
                                const params = JSON.parse(key)[2];
                                if (!params.scope && matches(params.keyword, params.page, params.order?.[sort], name => params[name] || [])) {
                                    capture(value);
                                    if (window.__comixBrowsePayload) return;
                                }
                            }
                        } catch (e) {}
                        if (window.__comixBrowseCaptureInstalled) return;
                        window.__comixBrowseCaptureInstalled = true;

                        const captureText = text => {
                            try {
                                if (text) capture(JSON.parse(text));
                            } catch (e) {}
                        };

                        const shouldCaptureUrl = rawUrl => {
                            try {
                                const url = new URL(rawUrl || '', window.location.origin);
                                if (url.origin !== window.location.origin || url.pathname !== '/api/v1/manga') return false;
                                const params = url.searchParams;
                                return !params.get('scope') && matches(params.get('keyword'), params.get('page'), params.get('order[' + sort + ']'),
                                    name => params.getAll(name + '[]'));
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
                                        capture(this.response);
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
                    })();
                """.trimIndent()
            },
        ).parseAs<SearchResponse>()

        return searchResponse.result
    }

    private fun SearchResponse.Items.toMangasPage(): MangasPage {
        val mangaList = items.map {
            it.toBasicSManga(baseUrl, preferences.posterQuality())
        }
        return MangasPage(mangaList, hasNextPage())
    }

    private val latestUpdates = LatestUpdates()

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("browse")
            addQueryParameter("sort", "chapter_updated_at:desc")
            addQueryParameter("page", page.toString())
            applyPreferenceFilters()
        }.build()
        return latestUpdates.load(url, ::getMangaListFromBrowse).toMangasPage()
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val keyword = query.trim()
        val authorIds = filters.firstInstanceOrNull<Filters.AuthorFilter>()?.state
            ?.let { resolveTagIdsForNames("author", it) }
            .orEmpty()
        val artistIds = filters.firstInstanceOrNull<Filters.ArtistFilter>()?.state
            ?.let { resolveTagIdsForNames("artist", it) }
            .orEmpty()
        val tagIds = filters.firstInstanceOrNull<Filters.TagsFilter>()?.state
            ?.let { resolveTagIdsForNames("tag", it) }
            .orEmpty()
        val hasTermSelection = filters.filterIsInstance<Filters.TermFilter>()
            .any { it.hasSelection } || tagIds.isNotEmpty()
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("browse")
            .apply {
                if (keyword.isNotEmpty()) {
                    addQueryParameter("q", keyword)
                    addQueryParameter("sort", "relevance:desc")
                }

                filters.filterIsInstance<Filters.UriFilter>()
                    .filterNot { it is Filters.RequiresTermSelection && !hasTermSelection }
                    .forEach {
                        if (it is Filters.QueryAwareFilter) {
                            it.addToUri(this, keyword)
                        } else {
                            it.addToUri(this)
                        }
                    }

                authorIds.forEach { addQueryParameter("authors", it) }
                artistIds.forEach { addQueryParameter("artists", it) }
                tagIds.forEach { addQueryParameter("genres_in", it) }

                addQueryParameter("page", page.toString())
            }.build()

        return getMangaListFromBrowse(url).toMangasPage()
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!isComixHost(url.host, baseUrlHost)) return null
        if (url.pathSegments.size < 2 || url.pathSegments[0] != "title") return null

        val mangaSlug = url.pathSegments[1]
        val mangaId = mangaSlug.substringBefore("-").takeIf { it.isNotEmpty() } ?: return null
        val manga = SManga.create().apply {
            this.url = "/$mangaSlug"
            memo = buildJsonObject { put(MANGA_ID_MEMO, mangaId) }
        }
        return fetchMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga.apply {
            this.url = manga.url
        }
    }

    private fun sourceFilters() = Filters(
        contentRating = preferences.contentRating(),
        selectedTypes = preferences.defaultTypes(),
        selectedDemographics = preferences.defaultDemographics(),
        blockedGenres = preferences.blockedGenres(),
    )

    private fun HttpUrl.Builder.applyPreferenceFilters() {
        sourceFilters().getFilterList()
            .filterIsInstance<Filters.PreferenceFilter>()
            .forEach { it.addToUri(this) }
    }

    private suspend fun resolveTagIdsForNames(type: String, raw: String): List<String> {
        val names = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return buildList {
            names.forEach { addAll(resolveTagIds(type, it)) }
        }
    }

    private suspend fun resolveTagIds(type: String, name: String): List<String> {
        val cacheKey = "$type\u0000${name.lowercase()}"
        synchronized(tagIdCache) { tagIdCache[cacheKey] }?.let { return it }

        val payload = runInWebView("$baseUrl/browse", "tag search") { passPayloadName, rejectName, _ ->
            "(${asset("tags_search.js")})(${asset("site_api.js")}, " +
                "${JSONObject.quote(type)}, ${JSONObject.quote(name)}, " +
                "window.$passPayloadName, window.$rejectName);"
        }
        val ids = payload.parseAs<TagSearchResponse>().matchingIds(type, name)
        synchronized(tagIdCache) { tagIdCache[cacheKey] = ids }
        return ids
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        var cachedQueries: JsonObject? = null
        suspend fun getQueries(): JsonObject {
            cachedQueries?.let { return it }
            return navigateForQueries(getMangaUrl(manga)).also { cachedQueries = it }
        }

        val deduplicateChapters = preferences.deduplicateChapters()
        val scanlatorBlacklist = preferences.scanlatorBlacklist()
        val blacklistSignature = scanlatorBlacklist.sorted().joinToString(",")
        // List settings live on the newest chapter; browse and search results replace a non-library entry's memo
        val listMemo = chapters.chapterListMemo() ?: manga.memo
        val fetchUntilKnown = fetchChapters &&
            preferences.fetchChaptersUntilKnown() &&
            listMemo[CHAPTER_LIST_DEDUPLICATED_MEMO]?.booleanOrNull == deduplicateChapters &&
            listMemo[CHAPTER_LIST_BLACKLIST_MEMO]?.string == blacklistSignature &&
            listMemo[CHAPTER_LIST_COMPLETE_MEMO]?.booleanOrNull != false
        // Restores and some hosts keep the chapter URLs but omit the extension memo.
        // Only reuse these releases if the live first page accounts for the entire list.
        val sourceId = manga.url.removePrefix("/").substringBefore('-')
        val verifyCoverage = fetchChapters && !fetchUntilKnown && preferences.fetchChaptersUntilKnown() &&
            CHAPTER_LIST_DEDUPLICATED_MEMO !in listMemo && CHAPTER_LIST_COMPLETE_MEMO !in listMemo &&
            !deduplicateChapters && scanlatorBlacklist.isEmpty() && chapters.isNotEmpty() &&
            chapters.all { it.url.startsWith("title/$sourceId-") || it.url.startsWith("title/$sourceId/") }
        val knownIds = if (fetchUntilKnown) {
            // The newest upload may be hidden by deduplication or a scanlator filter.
            // Keep its ID too, so unchanged lists do not walk through those uploads again.
            chapters.mapNotNull { it.chapterId() } + listOfNotNull(listMemo[CHAPTER_LIST_LATEST_ID_MEMO]?.int)
        } else if (verifyCoverage) {
            chapters.mapNotNull { it.chapterId() }.distinct().takeIf { it.size == chapters.size }.orEmpty()
        } else {
            emptyList()
        }

        var walkedQueries: JsonObject? = null
        val updatedChapters = if (fetchChapters) {
            // Site dates are relative ("2w ago"), so keep the date a chapter was first stored with
            val savedById = chapters.mapNotNull { chapter ->
                chapter.chapterId()?.let { it to chapter }
            }.toMap()
            val mangaSlug = manga.url.removePrefix("/")
            val fetchStartedAt = System.currentTimeMillis()
            val chapterList = getWebViewChapterList(manga, knownIds, verifyCoverage)
            // A failed refresh must not be reported as an unchanged list or overwrite saved chapters.
            if (!chapterList.complete) {
                throw Exception(chapterList.error ?: "Chapter list is incomplete")
            }
            // The chapter page carried the detail too, so the manga comes from this same navigation
            walkedQueries = chapterList.queries?.also {
                cachedQueries = it
                rememberQueries(getMangaUrl(manga), it)
            }
            val fetched = chapterList.chapters.map { it.toSChapter(mangaSlug) }.onEach { chapter ->
                chapter.chapterId()?.let(savedById::get)?.let { saved ->
                    if (saved.date_upload > 0) chapter.date_upload = saved.date_upload
                    // Readers key progress by URL. A changed title slug is still the same upload.
                    if (saved.url.startsWith("title/$sourceId-") || saved.url.startsWith("title/$sourceId/")) {
                        chapter.url = saved.url
                    }
                }
            }
            val mergeSaved = fetchUntilKnown || (verifyCoverage && knownIds.isNotEmpty() && chapterList.usedSaved)
            val candidates = if (mergeSaved) fetched + chapters else fetched
            selectChapters(candidates, deduplicateChapters, scanlatorBlacklist).also { selected ->
                selected.firstOrNull()?.apply {
                    memo = buildJsonObject {
                        memo.forEach { (key, value) -> if (key != CHAPTER_LIST_FETCHED_AT_MEMO) put(key, value) }
                        put(CHAPTER_LIST_DEDUPLICATED_MEMO, deduplicateChapters)
                        put(CHAPTER_LIST_BLACKLIST_MEMO, blacklistSignature)
                        put(CHAPTER_LIST_COMPLETE_MEMO, chapterList.complete)
                        put(CHAPTER_LIST_FETCHED_AT_MEMO, fetchStartedAt)
                        chapterList.chapters.firstOrNull()?.id?.let { put(CHAPTER_LIST_LATEST_ID_MEMO, it) }
                    }
                }
            }
        } else {
            chapters
        }
        val walked = walkedQueries
        val detail = when {
            !fetchDetails -> null
            walked != null -> walked.mangaDetail()
            else -> getQueries().mangaDetail()
        }
        val updatedManga = detail?.takeIf { fetchDetails }?.let(::parseMangaDetails) ?: manga
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun JsonObject.mangaDetail(): Manga = entries
        .firstOrNull { (key, _) -> key.contains("\"detail\"") }
        ?.value
        ?.parseAs<Manga>()
        ?: throw Exception("Could not find manga detail in queries")

    // The title route refuses the app's OkHttp client, so read the page's initial data from a WebView navigation
    private suspend fun navigateForQueries(url: String): JsonObject {
        val payload = runInWebView(
            url = url,
            operation = "title details",
            buildScript = { passPayloadName ->
                """
                (function () {
                    // script#initial-data is partial while the document is still parsing
                    if (document.readyState === 'loading') return;
                    const raw = document.querySelector('script#initial-data')?.textContent;
                    if (raw) window.$passPayloadName(raw);
                })();
                """.trimIndent()
            },
        )
        return (
            payload.parseAs<JsonObject>()["queries"] as? JsonObject
                ?: throw Exception("Could not find queries in initial data")
            )
            .also { rememberQueries(url, it) }
    }

    // The detail page's data, reused briefly so opening a title and its related list is one navigation
    private var lastQueries: CachedQueries? = null

    private class CachedQueries(val url: String, val atNanos: Long, val queries: JsonObject)

    private fun recentQueries(url: String): JsonObject? = synchronized(this) {
        lastQueries?.takeIf { it.url == url && System.nanoTime() - it.atNanos < RECENT_QUERIES_TTL_NANOS }?.queries
    }

    private fun rememberQueries(url: String, queries: JsonObject) = synchronized(this) {
        lastQueries = CachedQueries(url, System.nanoTime(), queries)
    }

    private fun parseMangaDetails(detail: Manga): SManga = detail.toSManga(
        baseUrl,
        preferences.posterQuality(),
        preferences.alternativeNamesInDescription(),
        preferences.scorePosition(),
        preferences.showExtraInfo(),
        preferences.showTagsInGenres(),
    )

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/title${manga.url}"

    override val supportsRelatedMangas = true

    override suspend fun fetchRelatedMangaList(manga: SManga): List<SManga> {
        val url = getMangaUrl(manga)
        val related = (recentQueries(url) ?: navigateForQueries(url))
            .entries.firstOrNull { (key, _) -> key.contains("\"recommended\"") }
            ?.value
            ?: return emptyList()

        return related.parseAs<SearchResponse.Items>().items.map {
            it.toBasicSManga(baseUrl, preferences.posterQuality())
        }
    }

    override fun getChapterUrl(chapter: SChapter) = "$baseUrl/${chapter.url}"

    private fun SChapter.chapterId(): Int? = memo[CHAPTER_ID_MEMO]?.int
        ?: getChapterUrl(this).toHttpUrlOrNull()
            ?.pathSegments
            ?.lastOrNull()
            ?.substringBefore("-chapter-")
            ?.toIntOrNull()

    private suspend fun getWebViewChapterList(
        manga: SManga,
        knownIds: List<Int>,
        verifyCoverage: Boolean,
    ): ChapterList {
        val mangaId = manga.url.removePrefix("/").substringBefore('-')
        val payload = chapterRefreshQueue.load(getMangaUrl(manga).toHttpUrl()) { address ->
            val resume = if (knownIds.isEmpty() || verifyCoverage) readChapterListResume(mangaId) else null
            runInWebView(
                url = address.toString(),
                operation = "chapter list",
                isDataRequest = { it.isChapterListRequest() },
                onProgress = { saveChapterListResume(mangaId, it) },
            ) { passPayloadName, _, progressName ->
                "(${asset("chapter_list.js")})(${asset("site_api.js")}, " +
                    "${knownIds.joinToString(",", "[", "]")}, ${JSONObject.quote(mangaId)}, ${JSONObject.quote("/title/$mangaId-")}, " +
                    "$MAX_CHAPTER_PAGES, window.$passPayloadName, (state, page) => window.$progressName.post(state || String(page)), $resume, $verifyCoverage);"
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

    private fun selectChapters(
        allChapters: List<SChapter>,
        shouldDeduplicate: Boolean,
        scanlatorBlacklist: Set<String>,
    ): List<SChapter> {
        val uniqueChapters = allChapters.distinctBy(SChapter::url)
        val filteredChapters = if (scanlatorBlacklist.isEmpty()) {
            uniqueChapters
        } else {
            uniqueChapters.filter { chapter ->
                chapter.scanlator.orEmpty().trim().lowercase() !in scanlatorBlacklist &&
                    chapter.groupId()?.toString() !in scanlatorBlacklist
            }
        }

        val finalChapters = if (shouldDeduplicate) {
            val chapterMap = LinkedHashMap<Float, SChapter>()
            deduplicateChapters(chapterMap, filteredChapters)
            chapterMap.values.toList()
        } else {
            filteredChapters
        }

        return finalChapters.sortedByDescending(SChapter::chapter_number)
    }

    private fun deduplicateChapters(
        chapterMap: LinkedHashMap<Float, SChapter>,
        items: List<SChapter>,
    ) {
        for (ch in items) {
            val key = ch.chapter_number
            val current = chapterMap[key]
            if (current == null) {
                chapterMap[key] = ch
            } else {
                val newIsOfficial = ch.isOfficial()
                val currentIsOfficial = current.isOfficial()
                val newIsOfficialGroup = ch.groupId() == OFFICIAL_GROUP_ID
                val currentIsOfficialGroup = current.groupId() == OFFICIAL_GROUP_ID

                val better = when {
                    newIsOfficial && !currentIsOfficial -> true
                    !newIsOfficial && currentIsOfficial -> false
                    newIsOfficialGroup && !currentIsOfficialGroup -> true
                    !newIsOfficialGroup && currentIsOfficialGroup -> false
                    else -> when {
                        ch.votes() > current.votes() -> true
                        ch.votes() < current.votes() -> false
                        else -> (ch.chapterId() ?: 0) > (current.chapterId() ?: 0)
                    }
                }
                if (better) chapterMap[key] = ch
            }
        }
    }

    private fun SChapter.votes(): Int = memo[CHAPTER_VOTES_MEMO]?.int ?: 0

    private fun SChapter.isOfficial(): Boolean = memo[CHAPTER_OFFICIAL_MEMO]?.booleanOrNull == true

    private fun SChapter.groupId(): Int? = memo[CHAPTER_GROUP_ID_MEMO]?.int

    // Comix image domains block any image requests with Referer/Origin
    override fun imageRequest(page: Page): Request {
        val imageUrl = page.imageUrl ?: return super.imageRequest(page)
        val requestHeaders = headersBuilder()
            .removeAll("Origin")
            .removeAll("Referer")
            .build()
        return GET(imageUrl, requestHeaders)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterId = chapter.chapterId() ?: throw Exception("Could not find the chapter id")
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
        val base = pages.baseUrl.trimEnd('/')
        return pages.items.mapIndexed { index, img ->
            val full = (if (img.url.startsWith("http")) img.url else "$base/${img.url.trimStart('/')}").toHttpUrl()
            // V3 pages need the query flag so the server returns grid-scramble headers
            val isV3 = img.s == 1 || "v3" in full.queryParameterNames
            val url = full.newBuilder().apply {
                if (isV3 && "v3" !in full.queryParameterNames) {
                    addQueryParameter("v3", null)
                }
                val altHosts = pages.altHosts(full.host, index)
                if (altHosts.isNotEmpty()) fragment(ALT_HOSTS_FRAGMENT + altHosts.joinToString(","))
            }.build().toString()
            Page(index, imageUrl = url)
        }
    }

    override fun getFilterList(data: JsonElement?) = sourceFilters().getFilterList()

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
                // The solver's own request for this path reads the site's page
                val isFrameLoad = isHtmlRequest(request.requestHeaders)
                if (requestUrl.encodedPath.startsWith("/@waf/") || requestUrl.host == "challenges.cloudflare.com") {
                    canRetry.set(false)
                }
                if (requestUrl.encodedPath == WAF_CHALLENGE_PATH && isFrameLoad) {
                    if (!preferences.solveCaptchas()) {
                        reject(Exception("Open in WebView to solve the captcha, or turn on \"Solve captchas\" in extension settings"))
                        return@interceptRequest emptyResponse
                    }
                    val page = "<script>(${asset("solve_captcha.js")})(parent.$rejectName)</script>"
                    return@interceptRequest WebResourceResponse("text/html", "utf-8", page.byteInputStream())
                }
                val isData = isDataRequest?.invoke(requestUrl) == true
                if (isData) requestedPage.compareAndSet(-1, 0)
                if (requestUrl.isChapterListRequest()) {
                    // Only two list browsers can contend here. Keep native pacing for
                    // overlapping archive pages without charging this wait as network time.
                    if (isData) timeoutDeadline.set(System.nanoTime() + (waitSeconds + 5L).seconds.inWholeNanoseconds)
                    chapterListPacer.waitForSlot()
                }
                if (isData || requestUrl.encodedPath.startsWith(WAF_PATH)) {
                    timeoutDeadline.set(System.nanoTime() + waitSeconds.seconds.inWholeNanoseconds)
                }
                val allowed = requestUrl.host == baseUrlHost ||
                    requestUrl.host.endsWith(".$baseUrlHost") ||
                    requestUrl.host == "comix.li" ||
                    requestUrl.host.endsWith(".comix.li") ||
                    requestUrl.host == "comix.to" ||
                    requestUrl.host.endsWith(".comix.to") ||
                    requestUrl.host == "comix.ws" ||
                    requestUrl.host.endsWith(".comix.ws") ||
                    requestUrl.host == "challenges.cloudflare.com"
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
            val siteOrigin = url.toHttpUrl().run { "$scheme://$host" }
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
            val origins = setOf(siteOrigin, "https://comix.li")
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

    private fun isComixHost(host: String, selectedHost: String): Boolean {
        val normalizedHost = host.removePrefix("www.")
        return normalizedHost == selectedHost.removePrefix("www.") ||
            normalizedHost == "comix.li" || normalizedHost == "comix.to" || normalizedHost == "comix.ws"
    }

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
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SOLVE_CAPTCHA
            title = "Solve captchas"
            summary = "Solve the site's \"Verify you're human\" captcha automatically"
            setDefaultValue(false)
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_FETCH_CHAPTERS_UNTIL_KNOWN
            title = "Faster chapter list fetching"
            summary = "Enabled: Uses fewer requests, but may miss newly added older chapters " +
                "(e.g. chapter 5.5 when the latest known chapter is 150).\n\n" +
                "Disabled: Finds older chapter additions, but fetching large chapter lists is slower."
            setDefaultValue(true)
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_POSTER_QUALITY
            title = "Thumbnail Quality"
            summary = "Change the quality of the thumbnail. Current: %s."
            entryValues = arrayOf("small", "medium", "large")
            entries = arrayOf("Small", "Medium", "Large")
            setDefaultValue("large")
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_CONTENT_RATING
            title = "Content rating"
            summary = "Maximum content rating shown in popular, latest, and search " +
                "results. The Content rating filter in search overrides this. " +
                "Current: %s."
            entries = arrayOf("Show all", "Safe only", "Up to Suggestive", "Up to Erotica", "Up to Pornographic")
            entryValues = arrayOf("", "safe", "suggestive", "erotica", "pornographic")
            setDefaultValue(DEFAULT_CONTENT_RATING)
        }.let(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_DEFAULT_TYPES
            title = "Default types"
            summary = "Types to include in popular, latest, and search results. " +
                "The Type filter in search overrides this."
            entries = Filters.getTypes().map { it.first }.toTypedArray()
            entryValues = Filters.getTypes().map { it.second }.toTypedArray()
            setDefaultValue(Filters.getTypes().map { it.second }.toSet())
        }.let(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_DEFAULT_DEMOGRAPHICS
            title = "Default demographics"
            summary = "Unticked demographics are hidden from popular, latest, and search " +
                "results. The Demographic filter in search overrides this."
            entries = Filters.getDemographics().map { it.first }.toTypedArray()
            entryValues = Filters.getDemographics().map { it.second }.toTypedArray()
            setDefaultValue(Filters.getDemographics().map { it.second }.toSet())
        }.let(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_BLOCKED_GENRES
            title = "Blocked genres"
            summary = "Genres always excluded from results. The search filter " +
                "can still include a blocked genre as a one-off override."
            entries = Filters.getGenres().map { it.first }.toTypedArray()
            entryValues = Filters.getGenres().map { it.second }.toTypedArray()
            setDefaultValue(emptySet<String>())
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = DEDUPLICATE_CHAPTERS
            title = "Deduplicate Chapters"
            summary = "Remove duplicate chapters from the chapter list.\n" +
                "Official chapters (Comix-marked) are preferred, followed by the highest-voted or most recent.\n" +
                "Warning: It can be slow on large lists."
            setDefaultValue(false)
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_SCANLATOR_BLACKLIST
            title = "Scanlator Blacklist"
            summary = "Filter out chapters from specific groups. Comma-separated list of group names or group IDs (e.g., 'Violet Scans, 307')."
            dialogTitle = "Exclude groups"
            setDefaultValue("")
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = ALTERNATIVE_NAMES_IN_DESCRIPTION
            title = "Show Alternative Names in Description"
            setDefaultValue(false)
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_EXTRA_INFO
            title = "Show extra info in description"
            summary = "Append publication year, language, content rating, rank, " +
                "ratings count, follower count, and tracker links to the manga description."
            setDefaultValue(true)
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_TAGS_IN_GENRES
            title = "Show tags in genre chips"
            summary = "Include the site's narrative tag list (e.g. Demons, " +
                "Vampires, Time Travel) alongside the curated genres in the " +
                "manga details. Off by default — the curated set matches what " +
                "the site itself shows on the page."
            setDefaultValue(false)
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SCORE_POSITION
            title = "Score display position"
            summary = "%s"
            entries = arrayOf("Top of description", "Bottom of description", "Don't show")
            entryValues = arrayOf("top", "bottom", "none")
            setDefaultValue("top")
        }.let(screen::addPreference)
    }

    private fun SharedPreferences.posterQuality() = getString(PREF_POSTER_QUALITY, "large")

    private fun SharedPreferences.deduplicateChapters() = getBoolean(DEDUPLICATE_CHAPTERS, false)

    private fun SharedPreferences.fetchChaptersUntilKnown() = getBoolean(PREF_FETCH_CHAPTERS_UNTIL_KNOWN, true)

    private fun SharedPreferences.scanlatorBlacklist(): Set<String> = getString(PREF_SCANLATOR_BLACKLIST, "")
        ?.split(",")
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
        ?.toSet() ?: emptySet()

    private fun SharedPreferences.solveCaptchas() = getBoolean(PREF_SOLVE_CAPTCHA, false)

    private fun SharedPreferences.alternativeNamesInDescription() = getBoolean(ALTERNATIVE_NAMES_IN_DESCRIPTION, false)

    private fun SharedPreferences.scorePosition() = getString(PREF_SCORE_POSITION, "top") ?: "top"

    private fun SharedPreferences.showExtraInfo() = getBoolean(PREF_SHOW_EXTRA_INFO, true)

    private fun SharedPreferences.showTagsInGenres() = getBoolean(PREF_SHOW_TAGS_IN_GENRES, false)

    private fun SharedPreferences.defaultTypes(): Set<String> {
        val all = Filters.getTypes().map { it.second }.toSet()
        return getStringSet(PREF_DEFAULT_TYPES, all) ?: all
    }

    private fun SharedPreferences.defaultDemographics(): Set<String> {
        val all = Filters.getDemographics().map { it.second }.toSet()
        return getStringSet(PREF_DEFAULT_DEMOGRAPHICS, all)?.ifEmpty { all } ?: all
    }

    private fun SharedPreferences.blockedGenres(): Set<String> = getStringSet(PREF_BLOCKED_GENRES, emptySet()) ?: emptySet()

    // The legacy "Hide NSFW" boolean still exists in some users' preferences;
    // map it to a sensible default until they pick a value explicitly.
    private fun SharedPreferences.contentRating(): String {
        if (contains(PREF_CONTENT_RATING)) {
            return getString(PREF_CONTENT_RATING, DEFAULT_CONTENT_RATING) ?: DEFAULT_CONTENT_RATING
        }
        if (contains(LEGACY_HIDE_NSFW_PREF) && !getBoolean(LEGACY_HIDE_NSFW_PREF, true)) {
            return ""
        }
        return DEFAULT_CONTENT_RATING
    }

    companion object {
        private const val PREF_POSTER_QUALITY = "pref_poster_quality"
        private const val PREF_CONTENT_RATING = "pref_content_rating"
        private const val PREF_DEFAULT_TYPES = "pref_default_types"
        private const val PREF_DEFAULT_DEMOGRAPHICS = "pref_default_demographics"
        private const val PREF_BLOCKED_GENRES = "pref_blocked_genres"
        private const val LEGACY_HIDE_NSFW_PREF = "nsfw_pref"
        private const val DEDUPLICATE_CHAPTERS = "pref_deduplicate_chapters"
        private const val PREF_FETCH_CHAPTERS_UNTIL_KNOWN = "pref_fetch_chapters_until_known"
        private const val PREF_SCANLATOR_BLACKLIST = "pref_scanlator_blacklist"
        private const val ALTERNATIVE_NAMES_IN_DESCRIPTION = "pref_alt_names_in_description"
        private const val PREF_SHOW_EXTRA_INFO = "pref_show_extra_info"
        private const val PREF_SHOW_TAGS_IN_GENRES = "pref_show_tags_in_genres"
        private const val PREF_SCORE_POSITION = "pref_score_position"
        private const val PREF_SOLVE_CAPTCHA = "pref_solve_captcha"

        private const val DEFAULT_CONTENT_RATING = "suggestive"
        private const val WEBVIEW_TIMEOUT_SECONDS = 120L
        private const val DATA_REQUEST_WAIT_SECONDS = 60L
        private val RECENT_QUERIES_TTL_NANOS = 120.seconds.inWholeNanoseconds
        private const val SCRIPT_RETRY_INTERVAL_MS = 100L
        private const val MAX_CHAPTER_PAGES = 1000
        private const val CHAPTER_LIST_RESUME_PREFIX = "chapterListResume_"
        private const val CHAPTER_LIST_RESUME_ORDER = "chapterListResumeOrder"
        private const val MAX_CHAPTER_LIST_RESUMES = 8
        private const val MAX_CHAPTER_LIST_RESUME_BYTES = 1024 * 1024
        private const val CHAPTER_LIST_IDLE_SECONDS = 15L
        private val chapterRefreshQueue = ChapterRefreshQueue()
        private val chapterListPacer = RequestPacer(minGapMs = 2500, maxGapMs = 5000)
        private const val OFFICIAL_GROUP_ID = 10702
        private const val TAG_ID_CACHE_SIZE = 50
        private val SCRAMBLE_PATH_FALLBACK_REGEX = Regex("/(?:i5|s?i+)/")
        private val SERVER_ERROR_CODES = setOf(502, 503, 522, 523)
        private const val ALT_HOSTS_FRAGMENT = "alt="

        // Site requests in the WebView that the extension has no use for: error reports, comments, upload images
        private val UNUSED_SITE_PATHS = listOf("/api/v1/client-errors", "/api/v1/threads/", "/assets/uploads/")

        // Site's captcha page, shown when the API answers 403 captcha_required
        private const val WAF_CHALLENGE_PATH = "/@waf/challenge"

        // Site's captcha endpoints, which also keep a WebView run alive while the solver works
        private const val WAF_PATH = "/@waf/"
    }
}
