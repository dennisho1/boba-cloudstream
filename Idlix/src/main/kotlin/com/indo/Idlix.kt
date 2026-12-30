package com.indo

import android.util.Log
import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

class Idlix : MainAPI() {
    override var mainUrl = "https://z4.idlixku.com"
    override var name = "Idlix"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.AsianDrama,
        TvType.Anime,
    )

    private val cfKiller = CloudflareKiller()

    // A getter, so the Referer follows mainUrl when the domain moves.
    private val apiHeaders
        get() = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "application/json",
            "Referer" to "$mainUrl/"
        )

    private fun jsonHeaders(
        referer: String = "$mainUrl/",
        userAgent: String? = USER_AGENT,
        cookie: String? = null,
    ): Map<String, String> = buildMap {
        put("Accept", "application/json")
        put("Content-Type", "application/json")
        put("Origin", mainUrl)
        put("Referer", referer)
        if (!userAgent.isNullOrBlank()) put("User-Agent", userAgent)
        if (!cookie.isNullOrBlank()) put("Cookie", cookie)
    }

    /**
     * Katalog halaman (/anime, /korean-drama, ...) sebagai filter /api/browse.
     * Format: slug to (label to queryFilter)
     */
    private val catalogues = listOf(
        "trending-24h" to ("Trending 24h" to "path=api/trending/top&limit=15&period=24h"),
        "trending-id-24h" to ("Trending Indonesia" to "path=api/trending/top&limit=15&period=24h&country=ID"),
        "anime" to ("Anime" to "genre=animation&country=JP&language=ja"),
        "korean-drama" to ("Korean Drama" to "genre=drama&country=KR&language=ko"),
        "chinese-drama" to ("Chinese Drama" to "genre=drama&country=CN&language=zh"),
        "japanese-drama" to ("Japanese Drama" to "genre=drama&excludeGenre=animation&country=JP&language=ja"),
        "thai-drama" to ("Thai Drama" to "genre=drama&country=TH&language=th"),
        "netflix" to ("Netflix" to "network=netflix&sort=latest"),
        "hbo" to ("HBO" to "network=hbo&sort=latest"),
        "prime-video" to ("Prime Video" to "network=prime-video&sort=latest"),
        "disney-plus" to ("Disney+" to "network=disney-plus&sort=latest"),
        "apple-tv-plus" to ("Apple TV+" to "network=apple-tv-plus&sort=latest"),
    )

    /** Daftar Networks lengkap mengikuti urutan halaman Networks IdlixProvider. */
    private val networks = listOf(
        "netflix" to "Netflix",
        "hbo" to "HBO",
        "prime-video" to "Prime Video",
        "disney-plus" to "Disney+",
        "apple-tv-plus" to "Apple TV+",
        "tencent-video" to "Tencent Video",
        "tvn" to "tvN",
        "iqiyi" to "iQIYI",
        "sbs" to "SBS",
        "mbc" to "MBC",
        "tv-tokyo" to "TV Tokyo",
        "kbs" to "KBS",
        "jtbc" to "JTBC",
        "fuji-tv" to "Fuji TV",
        "youku" to "Youku",
        "nbc" to "NBC",
        "tving" to "TVING",
        "paramount-plus" to "Paramount+",
        "mango-tv" to "Mango TV",
        "bbc" to "BBC",
        "wavve" to "Wavve",
        "fox" to "FOX",
        "peacock" to "Peacock",
        "cbs" to "CBS",
        "youtube" to "YouTube",
        "bilibili" to "bilibili",
        "showtime" to "Showtime",
        "cartoon-network" to "Cartoon Network",
        "starz" to "STARZ",
        "sky" to "Sky",
        "channel-4" to "Channel 4",
        "crunchyroll" to "Crunchyroll",
    )

    /** Opsi pengurutan kategori; item pertama adalah default. */
    private val sorts = listOf(
        "latest" to "Latest",
        "popular" to "Popular",
        "rating" to "Top Rated",
        "views" to "Most Viewed",
        "release" to "Release Date",
    )

    // Baris beranda persis seperti IdlixProvider: 2 baris terbaru + 5 katalog utama.
    // Networks & opsi urutan tersedia di menu Kategori (csCategories / csCategoryPage).
    override val mainPage = buildList {
        add(MainPageData("Recently Added Movies", "movies"))
        add(MainPageData("Recently Added Series", "series"))
        catalogues.forEach { (slug, v) ->
            val filter = v.second
            val dataKey = when {
                filter.startsWith("path=") -> slug
                filter.contains("sort=") -> "browse&$filter"
                else -> "browse&$filter&sort=latest"
            }
            add(MainPageData(v.first, dataKey))
        }
    }

    /**
     * Kontrak kategori untuk aplikasi klien yang mendukung `cs3engine.categories`
     * (seperti SkyStream Dev / StreamLah), menghasilkan baris pill "Kategori" di atas beranda.
     * Dipanggil lewat reflection sehingga harus public & non-suspending.
     */
    fun csCategories(): String {
        val sortsArray = JSONArray().apply {
            sorts.forEach { (value, label) ->
                put(JSONObject().put("value", value).put("label", label))
            }
        }
        val categories = JSONArray()
        val networkOptions = JSONArray().apply {
            networks.forEach { (slug, label) ->
                put(JSONObject().put("value", slug).put("label", label))
            }
        }
        val networkFilter = JSONObject()
            .put("key", "network")
            .put("name", "Network")
            .put("options", networkOptions)
        // Urutan Kategori: Networks, Anime, Korean Drama, Chinese Drama, Japanese Drama, Thai Drama
        categories.put(
            JSONObject()
                .put("id", "network")
                .put("name", "Networks")
                .put("filters", JSONArray().put(networkFilter))
                .put("sorts", sortsArray)
        )
        catalogues.forEach { (slug, v) ->
            // Katalog Trending (path=) dan 5 network utama (network=) hanya tampil di beranda.
            if (v.second.startsWith("path=") || v.second.startsWith("network=")) return@forEach
            categories.put(
                JSONObject()
                    .put("id", slug)
                    .put("name", v.first)
                    .put("filters", JSONArray())
                    .put("sorts", sortsArray)
            )
        }
        return categories.toString()
    }

    /**
     * Mengambil satu halaman dari menu Kategori (`cs3engine.categories`).
     * Dipanggil lewat reflection sehingga harus public & non-suspending.
     */
    fun csCategoryPage(
        categoryId: String,
        filtersJson: String,
        query: String,
        page: Int,
    ): SearchResponseList = runBlocking {
        ensureMainUrl()
        val trimmedQuery = query.trim()
        if (trimmedQuery.isNotEmpty()) {
            val items = if (page <= 1) search(trimmedQuery) else emptyList()
            return@runBlocking newSearchResponseList(items.distinctBy { it.url }, false)
        }
        val chosen = parseChosenFilters(filtersJson)
        val sort = chosen["sort"]?.takeIf { s -> sorts.any { it.first == s } } ?: "latest"
        val rawFilter = when (categoryId) {
            "network" -> {
                val selectedNet = chosen["network"]
                    ?.takeIf { n -> networks.any { it.first == n } }
                    ?: networks.first().first
                "network=$selectedNet"
            }
            else -> {
                catalogues.firstOrNull { it.first == categoryId }?.second?.second
                    ?.takeUnless { it.startsWith("path=") || it.startsWith("network=") }
                    ?: throw ErrorLoadingException("Kategori tidak ditemukan: $categoryId")
            }
        }
        val label = if (categoryId == "network") "Networks"
        else catalogues.firstOrNull { it.first == categoryId }?.second?.first ?: categoryId
        val extraQuery = "$rawFilter&sort=$sort"
        val result = getApiSection(
            name = label,
            page = page.coerceAtLeast(1),
            apiPath = "api/browse",
            extraQuery = extraQuery,
            defaultIsSeries = false,
            limit = 36,
        )
        val items = result.section?.list.orEmpty().distinctBy { it.url }
        newSearchResponseList(items, result.hasNext && items.isNotEmpty())
    }

    private fun parseChosenFilters(filtersJson: String): Map<String, String> = try {
        val obj = JSONObject(filtersJson.ifBlank { "{}" })
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (obj.isNull(key)) continue
            val value = obj.optString(key, "").trim()
            if (value.isNotEmpty()) out[key] = value
        }
        out
    } catch (_: Exception) {
        emptyMap()
    }

    private var mainUrlCheckedAt = 0L
    private val mainUrlLock = Mutex()

    /**
     * The site keeps moving between mirror domains (z2.idlixku.com, z3.idlixku.com, ...).
     * The BACKUP_HOSTS stay put and answer with a 301 to the current domain, so read the Location
     * of the first one that answers (without following it) and switch mainUrl to that host.
     * Checked at most once per MAIN_URL_CHECK_MS; when no backup can be reached (a provider may
     * block one of them), the last known domain stays. Stored links from an older domain keep
     * working: load and loadLinks only use their slug.
     */
    private suspend fun ensureMainUrl() {
        if (System.currentTimeMillis() - mainUrlCheckedAt < MAIN_URL_CHECK_MS) return
        mainUrlLock.withLock {
            if (System.currentTimeMillis() - mainUrlCheckedAt < MAIN_URL_CHECK_MS) return
            mainUrlCheckedAt = System.currentTimeMillis()
            for (backup in BACKUP_HOSTS) {
                val target = currentDomainFrom(backup) ?: continue
                val newMainUrl = "${target.scheme}://${target.host}"
                if (newMainUrl != mainUrl) {
                    Log.d(TAG, "main domain moved: $mainUrl -> $newMainUrl (via $backup)")
                    mainUrl = newMainUrl
                } else {
                    Log.d(TAG, "main domain still $mainUrl (via $backup)")
                }
                return
            }
            Log.d(TAG, "no backup domain answered, keeping $mainUrl")
        }
    }

    /** The host a backup address redirects to, or null if it did not answer with a usable 301. */
    private suspend fun currentDomainFrom(backup: String): HttpUrl? {
        val location = runCatching {
            app.get("https://$backup/", allowRedirects = false, timeout = 5L).okhttpResponse.header("Location")
        }.onFailure { Log.d(TAG, "backup $backup failed: $it") }.getOrNull()
        val target = location?.toHttpUrlOrNull()
        // Only ever follow a redirect to an *.idlixku.com mirror.
        val whitelisted = target != null && target.scheme == "https" &&
            (target.host == "idlixku.com" || target.host.endsWith(".idlixku.com"))
        if (!whitelisted) {
            Log.d(TAG, "backup $backup gave no redirect to a whitelisted mirror")
            return null
        }
        return target
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureMainUrl()
        val dataKey = request.data
        val rawPath = catalogues.firstOrNull { it.first == dataKey }?.second?.second
            ?.takeIf { it.startsWith("path=") }
            ?: dataKey.takeIf { it.startsWith("path=") }
        val target = when {
            rawPath != null -> {
                val raw = rawPath.removePrefix("path=")
                val apiPath = raw.substringBefore("&")
                val queryParams = raw.substringAfter("&", "")
                BrowseTarget(apiPath, queryParams, defaultIsSeries = false, limit = 15, paginate = false)
            }
            dataKey.startsWith("browse&") -> {
                BrowseTarget("api/browse", dataKey.removePrefix("browse&"), defaultIsSeries = false, limit = 36)
            }
            dataKey == "series" -> {
                BrowseTarget("api/series", "", defaultIsSeries = true, limit = 30)
            }
            else -> {
                BrowseTarget("api/movies", "", defaultIsSeries = false, limit = 30)
            }
        }
        if (!target.paginate && page > 1) {
            return newHomePageResponse(emptyList(), hasNext = false)
        }
        val (section, hasNext, errorMsg) = getApiSection(
            name = request.name,
            page = page,
            apiPath = target.apiPath,
            extraQuery = target.extraQuery,
            defaultIsSeries = target.defaultIsSeries,
            limit = target.limit,
            paginate = target.paginate,
        )
        if (section == null && page <= 1) {
            throw ErrorLoadingException(
                "Katalog ${request.name} gagal dimuat" +
                    (if (!errorMsg.isNullOrBlank()) " ($errorMsg)" else " (kosong dari server)") +
                    ". Coba lagi sebentar lagi."
            )
        }
        return newHomePageResponse(
            list = if (section != null) listOf(section) else emptyList(),
            hasNext = hasNext,
        )
    }

    private data class BrowseTarget(
        val apiPath: String,
        val extraQuery: String,
        val defaultIsSeries: Boolean,
        val limit: Int,
        val paginate: Boolean = true,
    )

    private data class SectionResult(
        val section: HomePageList?,
        val hasNext: Boolean,
        val error: String?,
    )

    private suspend fun getApiSection(
        name: String,
        page: Int,
        apiPath: String,
        extraQuery: String = "",
        defaultIsSeries: Boolean = apiPath.contains("series"),
        limit: Int = 24,
        paginate: Boolean = true,
    ): SectionResult {
        val url = if (paginate) {
            val querySuffix = if (extraQuery.isNotBlank()) "&$extraQuery" else ""
            "$mainUrl/$apiPath?page=$page&limit=$limit$querySuffix"
        } else {
            val querySuffix = if (extraQuery.isNotBlank()) "?$extraQuery" else ""
            "$mainUrl/$apiPath$querySuffix"
        }
        val resp = try {
            app.get(url, headers = apiHeaders, interceptor = cfKiller, timeout = 25L)
        } catch (e: Exception) {
            Log.d(TAG, "section $url failed: $e")
            return SectionResult(null, false, "jaringan: ${e.message ?: e.javaClass.simpleName}")
        }
        if (resp.code !in 200..299) {
            Log.d(TAG, "section $url answered ${resp.code}")
            return SectionResult(null, false, "HTTP ${resp.code}")
        }
        val trimmed = resp.text.trim()
        val json = if (trimmed.startsWith("{")) {
            try { JSONObject(trimmed) } catch (_: Exception) { null }
        } else null
        val data = when {
            trimmed.startsWith("[") -> try { JSONArray(trimmed) } catch (_: Exception) { null }
            json != null -> json.optJSONArray("data")
                ?: json.optJSONArray("items")
                ?: json.optJSONArray("results")
            else -> null
        } ?: return SectionResult(null, false, "respons tidak terbaca (HTTP ${resp.code})")
        val isBrowse = apiPath.contains("browse")
        val items = (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            parseSearchResponse(item, defaultIsSeries = defaultIsSeries, fallbackToSeriesOnBlank = isBrowse)
        }
        val distinctItems = items.distinctBy { it.url }
        val pagination = json?.optJSONObject("pagination")
        val hasNext = when {
            !paginate -> false
            pagination != null && pagination.has("totalPages") -> page < pagination.optInt("totalPages", 1)
            else -> distinctItems.size >= limit
        }
        return if (distinctItems.isEmpty()) {
            SectionResult(null, false, null)
        } else {
            SectionResult(HomePageList(name, distinctItems), hasNext, null)
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        ensureMainUrl()
        val q = URLEncoder.encode(query, "UTF-8")
        val resp = try {
            app.get("$mainUrl/api/search?q=$q", headers = apiHeaders, interceptor = cfKiller, timeout = 25L)
        } catch (e: Exception) {
            Log.d(TAG, "search failed: $e")
            throw ErrorLoadingException(
                "Pencarian Idlix gagal (jaringan: ${e.message ?: e.javaClass.simpleName}). " +
                    "Coba lagi sebentar lagi."
            )
        }
        if (resp.code !in 200..299) {
            Log.d(TAG, "search answered ${resp.code}")
            throw ErrorLoadingException(
                "Pencarian Idlix gagal (HTTP ${resp.code}). Coba lagi sebentar lagi."
            )
        }
        val text = resp.text
        val data = try { JSONObject(text).optJSONArray("results") } catch (e: Exception) { null }
            ?: throw ErrorLoadingException(
                "Pencarian Idlix gagal (respons tidak terbaca, HTTP ${resp.code}). " +
                    "Coba lagi sebentar lagi."
            )
        // Kosong sah (HTTP 200, results kosong) tetap kosong.
        return (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            parseSearchResponse(item, defaultIsSeries = false, fallbackToSeriesOnBlank = false)
        }.distinctBy { it.url }
    }

    private fun parseSearchResponse(
        item: JSONObject,
        defaultIsSeries: Boolean,
        fallbackToSeriesOnBlank: Boolean,
    ): SearchResponse? {
        val slug = item.optStringOrNull("slug") ?: return null
        val title = item.optStringOrNull("title") ?: return null
        val poster = tmdbImageUrl(item.optStringOrNull("posterPath"))
        val voteAvg = item.optDoubleOrNull("voteAverage")
        val contentType = item.optStringOrNull("contentType")
        val isSeries = when {
            contentType.equals("movie", ignoreCase = true) -> false
            contentType != null -> true
            fallbackToSeriesOnBlank -> true
            else -> defaultIsSeries
        }
        val year = yearOf(item, isSeries)
        val href = fixUrl(if (isSeries) "/series/$slug" else "/movie/$slug")
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.score = Score.from10(voteAvg)
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.score = Score.from10(voteAvg)
                this.year = year
            }
        }
    }

    private fun tmdbImageUrl(path: String?, size: String = "w500"): String? {
        val cleaned = path?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) } ?: return null
        return if (cleaned.startsWith("http")) cleaned else "https://image.tmdb.org/t/p/$size$cleaned"
    }

    private fun extractGenres(json: JSONObject): List<String> {
        val genresArray = json.optJSONArray("genres") ?: return emptyList()
        return (0 until genresArray.length()).mapNotNull { i ->
            genresArray.optJSONObject(i)?.optStringOrNull("name")
        }
    }

    /** Tahun dari releaseDate (film) / firstAirDate (serial) pada item API. */
    private fun yearOf(item: JSONObject, isSeries: Boolean): Int? {
        val primary = if (isSeries) "firstAirDate" else "releaseDate"
        val secondary = if (isSeries) "releaseDate" else "firstAirDate"
        return item.optStringOrNull(primary)?.take(4)?.toIntOrNull()
            ?: item.optStringOrNull(secondary)?.take(4)?.toIntOrNull()
    }

    /**
     * Pemeran dari cast[] API sendiri (name/character/profilePath),
     * ditambah sutradara dari field director bila ada dan belum
     * termasuk pemeran. Field yang tidak ada = dilewati diam-diam.
     */
    private fun siteActors(json: JSONObject): List<ActorData> {
        val actors = mutableListOf<ActorData>()
        json.optJSONArray("cast")?.let { cast ->
            for (i in 0 until cast.length()) {
                val c = cast.optJSONObject(i) ?: continue
                val actorName = c.optStringOrNull("name") ?: continue
                val profilePath = c.optStringOrNull("profilePath")
                    ?: c.optStringOrNull("profile_path")
                val photo = tmdbImageUrl(profilePath)
                actors.add(
                    ActorData(
                        actor = Actor(actorName, photo),
                        roleString = c.optStringOrNull("character")
                    )
                )
            }
        }
        val director = json.optStringOrNull("director")
            ?: json.optJSONObject("director")?.optStringOrNull("name")
        if (director != null && actors.none { it.actor.name == director }) {
            actors.add(ActorData(actor = Actor(director, null), roleString = "Sutradara"))
        }
        return actors
    }

    /** Trailer dari trailerUrl API sendiri, hanya bila berupa URL. */
    private fun siteTrailer(json: JSONObject): String? =
        json.optStringOrNull("trailerUrl")?.takeIf { it.startsWith("http") }

    override suspend fun load(url: String): LoadResponse {
        ensureMainUrl()
        val isSeries = url.contains("/series/")
        val slug = if (isSeries) {
            url.substringAfter("/series/").substringBefore("/").substringBefore("?")
        } else {
            url.substringAfter("/movie/").substringBefore("/").substringBefore("?")
        }

        if (isSeries) {
            try {
                val seriesResp = app.get("$mainUrl/api/series/$slug", headers = apiHeaders, interceptor = cfKiller, timeout = 25L)
                if (seriesResp.code in 200..299) {
                    val seriesJson = JSONObject(seriesResp.text)
                    val title = seriesJson.optStringOrNull("title")
                    if (title != null) {
                        val poster = tmdbImageUrl(seriesJson.optStringOrNull("posterPath"))
                        val backdrop = tmdbImageUrl(seriesJson.optStringOrNull("backdropPath"), "original")
                        val plot = seriesJson.optStringOrNull("overview")
                        val year = yearOf(seriesJson, isSeries = true)
                        val score = Score.from10(seriesJson.optDoubleOrNull("voteAverage"))
                        val tags = extractGenres(seriesJson)
                        val episodes = parseSeriesEpisodes(slug, seriesJson)
                        if (episodes.isNotEmpty()) {
                            val origLang = seriesJson.optStringOrNull("originalLanguage")
                            val country = seriesJson.optStringOrNull("country")
                            val type = when {
                                origLang == "ja" && tags.any { it.equals("Animation", ignoreCase = true) } -> TvType.Anime
                                country == "KR" || origLang in setOf("ko", "zh", "th", "ja") -> TvType.AsianDrama
                                else -> TvType.TvSeries
                            }
                            val response = newTvSeriesLoadResponse(title, url, type, episodes) {
                                posterUrl = poster
                                backgroundPosterUrl = backdrop
                                this.plot = plot
                                this.tags = tags
                                this.year = year
                                this.score = score
                                this.duration = seriesJson.optInt("runtime", 0).takeIf { it > 0 }
                                val actors = siteActors(seriesJson)
                                if (actors.isNotEmpty()) this.actors = actors
                                siteTrailer(seriesJson)?.let { trailers.add(TrailerData(it, null, false)) }
                            }
                            TmdbHelper.enrich(response, isMovie = false)
                            return response
                        }
                    }
                } else {
                    Log.d(TAG, "load series API answered ${seriesResp.code} for $slug")
                }
            } catch (e: Exception) {
                Log.d(TAG, "load series API failed for $slug: $e")
            }
        } else {
            try {
                val movieResp = app.get("$mainUrl/api/movies/$slug", headers = apiHeaders, interceptor = cfKiller, timeout = 25L)
                if (movieResp.code in 200..299) {
                    val movieJson = JSONObject(movieResp.text)
                    val title = movieJson.optStringOrNull("title")
                    if (title != null) {
                        val poster = tmdbImageUrl(movieJson.optStringOrNull("posterPath"))
                        val backdrop = tmdbImageUrl(movieJson.optStringOrNull("backdropPath"), "original")
                        val plot = movieJson.optStringOrNull("overview")
                        val year = yearOf(movieJson, isSeries = false)
                        val score = Score.from10(movieJson.optDoubleOrNull("voteAverage"))
                        val tags = extractGenres(movieJson)
                        val movieId = movieJson.optStringOrNull("id")
                        val movieData = url + (if (movieId != null) "#movieId=$movieId" else "")
                        val response = newMovieLoadResponse(title, url, TvType.Movie, movieData) {
                            posterUrl = poster
                            backgroundPosterUrl = backdrop
                            this.plot = plot
                            this.tags = tags
                            this.year = year
                            this.score = score
                            this.duration = movieJson.optInt("runtime", 0).takeIf { it > 0 }
                            val actors = siteActors(movieJson)
                            if (actors.isNotEmpty()) this.actors = actors
                            siteTrailer(movieJson)?.let { trailers.add(TrailerData(it, null, false)) }
                        }
                        TmdbHelper.enrich(response, isMovie = true)
                        return response
                    }
                } else {
                    Log.d(TAG, "load movie API answered ${movieResp.code} for $slug")
                }
            } catch (e: Exception) {
                Log.d(TAG, "load movie API failed for $slug: $e")
            }
        }

        // HTML fallback
        val resp = app.get(onMainDomain(url), interceptor = cfKiller, timeout = 25L)
        val raw = resp.text
        val html = raw.replace("\\\"", "\"")

        val rawHtmlTitle = Regex("\"og:title\",\"content\":\"([^\"]+)\"").find(html)?.groupValues?.getOrNull(1)
            ?: Regex("<title>([^<]+)</title>").find(html)?.groupValues?.getOrNull(1)
            ?: throw ErrorLoadingException("Title not found")
        val title = cleanHtmlTitle(rawHtmlTitle)

        val poster = Regex("\"og:image\",\"content\":\"([^\"]+)\"").find(html)?.groupValues?.getOrNull(1)
            ?.ifBlank { null }

        val description = Regex("\"og:description\",\"content\":\"([^\"]+)\"").find(html)?.groupValues?.getOrNull(1)
            ?.ifBlank { null }

        val year = Regex("\\b(19\\d{2}|20\\d{2})\\b").find(rawHtmlTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("\"releaseDate\":\"(\\d{4})").find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("\"firstAirDate\":\"(\\d{4})").find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val tags = Regex("\"genres\":\\[([^\\]]+)\\]").find(html)?.let { m ->
            Regex("\"name\":\"([^\"]+)\"").findAll(m.value).map { it.groupValues[1] }.toList()
        } ?: emptyList()

        val voteAvg = Regex("\"voteAverage\":\"?([0-9.]+)\"?").find(html)?.groupValues?.getOrNull(1)
            ?.toDoubleOrNull()?.takeIf { it > 0.0 }
        val score = Score.from10(voteAvg)

        val response = if (isSeries) {
            val episodeUrls = mutableListOf<Episode>()
            Regex("""/series/[^/]+/season/(\d+)/episode/(\d+)""").findAll(html).forEach { m ->
                val seasonNum = m.groupValues[1].toIntOrNull() ?: 1
                val epNum = m.groupValues[2].toIntOrNull()
                if (epNum != null) {
                    episodeUrls.add(newEpisode(fixUrl(m.value)) {
                        this.name = "S${seasonNum}E$epNum"
                        this.episode = epNum
                        this.season = seasonNum
                    })
                }
            }
            val distinctEpisodes = episodeUrls
                .distinctBy { "${it.season}-${it.episode}" }
                .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, distinctEpisodes) {
                posterUrl = poster
                plot = description
                this.tags = tags
                this.year = year
                this.score = score
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                posterUrl = poster
                plot = description
                this.tags = tags
                this.year = year
                this.score = score
            }
        }
        TmdbHelper.enrich(response, isMovie = !isSeries)
        return response
    }

    private suspend fun parseSeriesEpisodes(slug: String, seriesJson: JSONObject): List<Episode> {
        val seasonsArray = seriesJson.optJSONArray("seasons") ?: return emptyList()
        if (seasonsArray.length() == 0) return emptyList()
        val defaultSeason = seriesJson.optJSONObject("defaultSeason")
        val defaultSeasonNum = defaultSeason?.optInt("seasonNumber", 1) ?: 1
        val episodes = mutableListOf<Episode>()

        for (i in 0 until seasonsArray.length()) {
            val sObj = seasonsArray.optJSONObject(i) ?: continue
            val sNum = sObj.optInt("seasonNumber", i + 1)
            val episodesArray = if (sNum == defaultSeasonNum && defaultSeason != null) {
                defaultSeason.optJSONArray("episodes")
            } else {
                try {
                    val sResp = app.get(
                        "$mainUrl/api/series/$slug/season/$sNum",
                        headers = apiHeaders,
                        interceptor = cfKiller,
                        timeout = 25L,
                    )
                    if (sResp.code in 200..299) {
                        val sJson = JSONObject(sResp.text)
                        sJson.optJSONObject("season")?.optJSONArray("episodes")
                            ?: sJson.optJSONArray("episodes")
                    } else {
                        Log.d(TAG, "season $sNum API answered ${sResp.code} for $slug")
                        null
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "season $sNum API failed for $slug: $e")
                    null
                }
            } ?: continue

            for (j in 0 until episodesArray.length()) {
                val ep = episodesArray.optJSONObject(j) ?: continue
                val epNum = ep.optInt("episodeNumber", 0)
                if (epNum <= 0) continue
                val epId = ep.optStringOrNull("id")
                val epName = ep.optStringOrNull("name")
                    ?: ep.optStringOrNull("title")
                    ?: "S${sNum}E$epNum"
                val still = tmdbImageUrl(ep.optStringOrNull("stillPath"))
                val epUrl = fixUrl("/series/$slug/season/$sNum/episode/$epNum") +
                    (if (epId != null) "#episodeId=$epId" else "")
                episodes.add(newEpisode(epUrl) {
                    this.name = epName
                    this.episode = epNum
                    this.season = sNum
                    this.posterUrl = still
                    this.description = ep.optStringOrNull("overview")
                    this.runTime = ep.optInt("runtime", 0).takeIf { it > 0 }
                })
            }
        }
        return episodes
            .distinctBy { it.data }
            .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ensureMainUrl()
        if (tryLoadFromApi(data, subtitleCallback, callback)) return true
        if (tryLoadFromWebView(data, subtitleCallback, callback)) return true

        var found = false
        val resp = runCatching {
            app.get(onMainDomain(data.substringBefore("#")), interceptor = cfKiller, timeout = 25L)
        }.getOrNull() ?: throw ErrorLoadingException(
            "Stream Idlix tidak tersedia saat ini, coba lagi sebentar lagi"
        )
        val raw = resp.text
        val html = raw.replace("\\\"", "\"")

        val sources = listOf(
            Regex("""sources":\[([^\]]+)\]"""),
            Regex("""playlist":\[([^\]]+)\]"""),
            Regex("""playerSources":\[([^\]]+)\]"""),
        )

        val seenUrls = mutableSetOf<String>()
        suspend fun emitFallback(rawUrl: String, qualityLabel: String?) {
            val url = fixUrl(rawUrl)
            if (!seenUrls.add(url)) return
            val quality = if (qualityLabel != null) {
                parseQuality(qualityLabel)
            } else {
                parseQuality(
                    Regex("""(2160|1440|1080|720|480|360)p""").find(url)
                        ?.groupValues?.getOrNull(1) ?: ""
                )
            }
            val label = if (quality == Qualities.Unknown.value) {
                "Idlix"
            } else {
                "Idlix ${quality}p"
            }
            callback(
                newExtractorLink(
                    "Idlix", label, url,
                    type = if (url.contains(".m3u8")) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    }
                ) {
                    this.quality = quality
                    this.referer = "$mainUrl/"
                    this.headers = mapOf(
                        "Origin" to mainUrl,
                        "Referer" to "$mainUrl/",
                        "User-Agent" to USER_AGENT,
                    )
                }
            )
            found = true
        }
        for (pattern in sources) {
            val match = pattern.find(html) ?: continue
            val content = match.groupValues[1]
            Regex("""https?://[^\s"',]+\.(?:m3u8|mp4)[^\s"',]*""")
                .findAll(content).forEach { m -> emitFallback(m.value, null) }
            // Quality belongs to its own object, not the whole block.
            Regex("""\{[^{}]*"playbackUrl"\s*:\s*"([^"]+)"[^{}]*\}""")
                .findAll(content).forEach { m ->
                    val quality = Regex("""quality"\s*:\s*"([^"]+)""")
                        .find(m.value)?.groupValues?.getOrNull(1)
                    emitFallback(m.groupValues[1], quality)
                }
            Regex("""playbackUrl"\s*:\s*"([^"]+)""").findAll(content)
                .forEach { m -> emitFallback(m.groupValues[1], null) }
        }

        if (!found) {
            throw ErrorLoadingException(
                "Stream Idlix tidak tersedia saat ini, coba lagi sebentar lagi"
            )
        }
        return true
    }

    /** "Nonton Film X (2024) Subtitle Indonesia | Idlix" -> "X". */
    private fun cleanHtmlTitle(raw: String): String {
        var title = raw.trim()
            .substringBefore(" | ")
            .replace(Regex("""(?i)^nonton\s+(?:film|series|serial|drama)\s+"""), "")
            .replace(Regex("""(?i)\s+subtitle\s+indonesia.*$"""), "")
            .replace(Regex("""(?i)\s+sub\s+indo.*$"""), "")
            .replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
            .trim(' ', '-', '|', ':')
            .trim()
        if (title.isBlank()) title = raw.trim()
        return title
    }

    private suspend fun tryLoadFromApi(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val directEpId = Regex("""#episodeId=([a-zA-Z0-9_-]+)""").find(data)?.groupValues?.getOrNull(1)
        val directMovieId = Regex("""#movieId=([a-zA-Z0-9_-]+)""").find(data)?.groupValues?.getOrNull(1)
        val cleanData = data.substringBefore("#")

        val slug: String
        val contentType: String
        val extra: Map<String, String>

        val episodeMatch = Regex("/series/([^/]+)/season/(\\d+)/episode/(\\d+)").find(cleanData)
        if (episodeMatch != null) {
            slug = episodeMatch.groupValues[1]
            contentType = "tv_series"
            extra = mapOf("season" to episodeMatch.groupValues[2], "episode" to episodeMatch.groupValues[3])
        } else if (cleanData.contains("/series/")) {
            slug = cleanData.substringAfter("/series/").substringBefore("/").substringBefore("?")
            contentType = "tv_series"
            extra = emptyMap()
        } else {
            slug = cleanData.substringAfter("/movie/").substringBefore("/").substringBefore("?")
            contentType = "movie"
            extra = emptyMap()
        }
        if (slug.isBlank()) return false

        val pageUrl = if (contentType == "movie") "$mainUrl/movie/$slug"
        else if (extra.containsKey("season")) "$mainUrl/series/$slug/season/${extra["season"]}/episode/${extra["episode"]}"
        else "$mainUrl/series/$slug"

        try {
            app.get(pageUrl, interceptor = cfKiller, timeout = 25L)
        } catch (_: Exception) {}

        val contentId: String
        try {
            val refererHeaders = apiHeaders + mapOf("Referer" to "$pageUrl/")
            contentId = when {
                !directEpId.isNullOrBlank() -> directEpId
                !directMovieId.isNullOrBlank() -> directMovieId
                contentType == "movie" -> {
                    val movieResp = app.get("$mainUrl/api/movies/$slug", headers = refererHeaders, interceptor = cfKiller, timeout = 25L)
                    if (movieResp.code !in 200..299) return false
                    JSONObject(movieResp.text).optStringOrNull("id").orEmpty()
                }
                extra.containsKey("season") -> {
                    val sNum = extra["season"] ?: "1"
                    val epNum = extra["episode"]?.toIntOrNull() ?: 1
                    var matchedId = ""
                    try {
                        val seasonResp = app.get("$mainUrl/api/series/$slug/season/$sNum", headers = refererHeaders, interceptor = cfKiller, timeout = 25L)
                        if (seasonResp.code in 200..299) {
                            val seasonJson = JSONObject(seasonResp.text)
                            val episodes = seasonJson.optJSONObject("season")?.optJSONArray("episodes")
                                ?: seasonJson.optJSONArray("episodes")
                            matchedId = findEpisodeId(episodes, epNum).orEmpty()
                        }
                    } catch (_: Exception) {}

                    if (matchedId.isBlank()) {
                        try {
                            val seriesResp = app.get("$mainUrl/api/series/$slug", headers = refererHeaders, interceptor = cfKiller, timeout = 25L)
                            if (seriesResp.code in 200..299) {
                                val defEps = JSONObject(seriesResp.text).optJSONObject("defaultSeason")?.optJSONArray("episodes")
                                matchedId = findEpisodeId(defEps, epNum).orEmpty()
                            }
                        } catch (_: Exception) {}
                    }
                    matchedId
                }
                else -> {
                    val seriesResp = app.get("$mainUrl/api/series/$slug", headers = refererHeaders, interceptor = cfKiller, timeout = 25L)
                    if (seriesResp.code !in 200..299) return false
                    val seriesJson = JSONObject(seriesResp.text)
                    seriesJson.optJSONObject("defaultSeason")?.optJSONArray("episodes")?.optJSONObject(0)?.optStringOrNull("id")
                        ?: seriesJson.optStringOrNull("id").orEmpty()
                }
            }
            if (contentId.isBlank()) return false
        } catch (_: Exception) {
            return false
        }

        try {
            val playInfoType = if (contentType == "tv_series" || extra.containsKey("season") || !directEpId.isNullOrBlank()) "episode" else "movie"
            val playInfoResp = app.get(
                "$mainUrl/api/watch/play-info/$playInfoType/$contentId",
                headers = apiHeaders + mapOf("Referer" to "$pageUrl/"),
                interceptor = cfKiller,
                timeout = 25L,
            )
            if (playInfoResp.code !in 200..299) return false
            val playInfo = JSONObject(playInfoResp.text)
            val gateToken = playInfo.optStringOrNull("gateToken") ?: return false
            // A Turnstile-gated claim always fails here; let the WebView path handle it right away.
            if (!playInfo.isNull("verification")) return false

            val kind = playInfo.optStringOrNull("kind").orEmpty()
            if (kind == "gate") {
                val unlockAt = playInfo.optLong("unlockAt", 0L)
                val serverNow = playInfo.optLong("serverNow", 0L)
                val waitMs = if (unlockAt > 0 && serverNow > 0) maxOf(0L, unlockAt - serverNow) else 0L
                if (waitMs in 1L..15500L) {
                    delay(waitMs + 300L)
                }
            }

            var claimJson = postClaim(gateToken, pageUrl)

            var retries = 0
            while (claimJson.optStringOrNull("kind") == "pending" && retries < 3) {
                val remainingMs = claimJson.optLong("remainingMs", 1000L)
                delay(minOf(maxOf(500L, remainingMs + 200L), 3000L))
                claimJson = postClaim(gateToken, pageUrl)
                retries++
            }

            val rawRedeemUrl = claimJson.optStringOrNull("redeemUrl").orEmpty()
            val claim = claimJson.optStringOrNull("claim")
            val initialMaster = claimJson.optStringOrNull("initialMasterUrl")

            var streamUrl: String? = null
            var subtitles: List<Pair<String, String>> = emptyList()

            if (claim != null) {
                val fullRedeemUrl = resolveRedeemUrl(rawRedeemUrl)
                val redeemPayload = JSONObject().put("claim", claim).put("mode", "browser").toString()
                val redeemHeaders = jsonHeaders()

                try {
                    val redeemResp = app.post(
                        fullRedeemUrl,
                        headers = redeemHeaders,
                        json = JsonAsString(redeemPayload),
                        interceptor = cfKiller,
                        timeout = 25L,
                    )
                    if (redeemResp.code in 200..299) {
                        val redeemJson = JSONObject(redeemResp.text)
                        streamUrl = redeemJson.optStringOrNull("url")
                        subtitles = parseSubtitles(redeemJson.optJSONArray("subtitles"))
                    }
                } catch (_: Exception) {}

                if (streamUrl == null && !fullRedeemUrl.contains("majorplay.net")) {
                    try {
                        val pentosResp = app.post(
                            "https://e2e.majorplay.net/api/play",
                            headers = redeemHeaders,
                            json = JsonAsString(redeemPayload),
                            timeout = 25L,
                        )
                        if (pentosResp.code in 200..299) {
                            val pentosJson = JSONObject(pentosResp.text)
                            streamUrl = pentosJson.optStringOrNull("url")
                            if (subtitles.isEmpty()) {
                                subtitles = parseSubtitles(pentosJson.optJSONArray("subtitles"))
                            }
                        }
                    } catch (_: Exception) {}
                }

                if (streamUrl == null && initialMaster != null) {
                    streamUrl = initialMaster
                }

                if (streamUrl != null) {
                    emitSubtitles(subtitles, USER_AGENT, subtitleCallback)
                    val maxHeight = claimJson.optInt("maxHeight", 0)
                    registerSession(streamUrl, claimJson, USER_AGENT, null)
                    emitStream(streamUrl, maxHeight, USER_AGENT, callback)
                    return true
                }
            }

            if (initialMaster != null) {
                val maxHeight = claimJson.optInt("maxHeight", 0)
                registerSession(initialMaster, claimJson, USER_AGENT, null)
                emitStream(initialMaster, maxHeight, USER_AGENT, callback)
                return true
            }
        } catch (_: Exception) {
            return false
        }

        return false
    }

    private fun findEpisodeId(episodes: JSONArray?, epNum: Int): String? {
        if (episodes == null) return null
        for (i in 0 until episodes.length()) {
            val ep = episodes.optJSONObject(i) ?: continue
            if (ep.optInt("episodeNumber", 0) == epNum) {
                return ep.optStringOrNull("id")
            }
        }
        return null
    }

    private fun resolveRedeemUrl(raw: String): String = when {
        raw.startsWith("http") -> raw
        raw.startsWith("/api") -> "$mainUrl$raw"
        raw.startsWith("/") -> "$mainUrl/api$raw"
        raw.isNotBlank() -> "$mainUrl/api/$raw"
        else -> "$mainUrl/api/watch/session/redeem"
    }

    private suspend fun tryLoadFromWebView(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = onMainDomain(data.substringBefore("#"))
        var lastStatus = ""
        val sessionData = AtomicReference<JSONObject?>(null)
        return try {
            val resolver = WebViewResolver(
                interceptUrl = MASTER_URL_REGEX,
                additionalUrls = listOf(TRACE_URL_REGEX, SESSION_URL_REGEX),
                userAgent = null,
                useOkhttp = false,
                script = PLAYER_AUTOSTART_JS,
                scriptCallback = { status ->
                    if (status != lastStatus) {
                        lastStatus = status
                        Log.d(TAG, "player state: $status")
                    }
                },
                timeout = 45_000L
            )
            Log.d(TAG, "webview start: $pageUrl")
            val (request, _) = resolver.resolveUsingWebView(
                url = pageUrl,
                referer = "$mainUrl/",
                headers = emptyMap(),
                method = "GET"
            ) { req ->
                if (req.url.encodedPath == SESSION_PATH) {
                    val json = req.url.queryParameter("d")?.let { runCatching { JSONObject(it) }.getOrNull() }
                    Log.d(TAG, "webview session: ${json?.keys()?.asSequence()?.toList()}")
                    if (json != null) sessionData.set(json)
                    json?.optStringOrNull("url") != null
                } else {
                    Log.d(TAG, "webview request: ${req.method} ${req.url.host}${req.url.encodedPath}")
                    false
                }
            }
            val session = sessionData.get()
            val streamUrl = session?.optStringOrNull("url") ?: request?.url?.toString()
            if (streamUrl == null) {
                Log.d(TAG, "webview gave no stream, last player state: $lastStatus")
                return false
            }
            val userAgent = request?.header("User-Agent") ?: WebViewResolver.webViewUserAgent
            val cookie = runCatching { CookieManager.getInstance().getCookie(mainUrl) }.getOrNull()
            registerSession(streamUrl, session, userAgent, cookie)
            session?.optJSONArray("subtitles")?.let { emitSubtitles(parseSubtitles(it), userAgent, subtitleCallback) }
            emitStream(streamUrl, session?.optInt("maxHeight", 0) ?: 0, userAgent, callback)
            true
        } catch (e: Exception) {
            Log.d(TAG, "webview failed: $e")
            false
        }
    }

    private fun parseSubtitles(subs: JSONArray?): List<Pair<String, String>> {
        if (subs == null) return emptyList()
        return (0 until subs.length()).mapNotNull { i ->
            val sub = subs.optJSONObject(i) ?: return@mapNotNull null
            val label = sub.optStringOrNull("label") ?: sub.optStringOrNull("lang") ?: return@mapNotNull null
            val path = sub.optStringOrNull("path") ?: return@mapNotNull null
            label to path
        }
    }

    private suspend fun emitSubtitles(
        subtitles: List<Pair<String, String>>,
        userAgent: String?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        if (subtitles.isEmpty()) return
        val subHeaders = buildMap {
            put("Origin", mainUrl)
            put("Referer", "$mainUrl/")
            if (!userAgent.isNullOrBlank()) put("User-Agent", userAgent)
        }
        subtitles.forEach { (label, path) ->
            subtitleCallback(newSubtitleFile(label, fixUrl(path)) {
                this.headers = subHeaders
            })
        }
    }

    private suspend fun postClaim(gateToken: String, pageUrl: String): JSONObject {
        val claimResp = app.post(
            "$mainUrl/api/watch/session/claim",
            headers = jsonHeaders(referer = "$pageUrl/"),
            json = JsonAsString(JSONObject().put("gateToken", gateToken).toString()),
            interceptor = cfKiller,
            timeout = 25L,
        )
        return JSONObject(claimResp.text)
    }

    private suspend fun emitStream(
        streamUrl: String,
        maxHeight: Int,
        userAgent: String?,
        callback: (ExtractorLink) -> Unit
    ) {
        val linkHeaders = mutableMapOf("Origin" to mainUrl, "Referer" to "$mainUrl/")
        if (!userAgent.isNullOrBlank()) linkHeaders["User-Agent"] = userAgent
        val linkName = if (maxHeight > 0) "Idlix ${maxHeight}p" else "Idlix"
        val linkQuality = when {
            maxHeight >= 1080 -> Qualities.P1080.value
            maxHeight >= 720 -> Qualities.P720.value
            maxHeight >= 480 -> Qualities.P480.value
            maxHeight >= 360 -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
        callback(newExtractorLink("Idlix", linkName, streamUrl, type = ExtractorLinkType.M3U8) {
            this.quality = linkQuality
            this.referer = "$mainUrl/"
            this.headers = linkHeaders
        })
    }

    private class StreamSession(
        masterUrl: HttpUrl,
        var claim: String?,
        var redeemUrl: String?,
        var renewalToken: String?,
        var progressToken: String?,
        val userAgent: String?,
        val cookie: String?
    ) {
        val pathPrefix: String = masterUrl.encodedPath.substringBeforeLast("/") + "/"
        @Volatile var query: String = masterUrl.encodedQuery.orEmpty()
        var lastRefreshAt = 0L

        val canRefresh get() = claim != null || renewalToken != null

        val expiresAt: Long
            get() {
                val t = runCatching { URLDecoder.decode(query, "UTF-8") }.getOrDefault(query)
                return Regex("""/\.(\d{9,11})-""").find(t)?.groupValues?.get(1)?.toLongOrNull()
                    ?: Long.MAX_VALUE
            }

        fun covers(url: HttpUrl) = url.encodedPath.startsWith(pathPrefix) && url.queryParameter("t") == null

        fun sign(request: Request, withQuery: String): Request {
            val url = request.url
            val builder = url.newBuilder()
            withQuery.split("&").forEach { pair ->
                val key = pair.substringBefore("=")
                if (key.isNotBlank() && url.queryParameter(key) == null) {
                    builder.addEncodedQueryParameter(key, pair.substringAfter("=", ""))
                }
            }
            return request.newBuilder().url(builder.build()).build()
        }
    }

    private val sessions = ConcurrentHashMap<String, StreamSession>()

    private fun registerSession(streamUrl: String, data: JSONObject?, userAgent: String?, cookie: String?) {
        val master = streamUrl.toHttpUrlOrNull() ?: return
        if (sessions.size >= MAX_SESSIONS) sessions.clear()
        sessions[streamUrl] = StreamSession(
            masterUrl = master,
            claim = data?.optStringOrNull("claim"),
            redeemUrl = data?.optStringOrNull("redeemUrl"),
            renewalToken = data?.optStringOrNull("renewalToken"),
            progressToken = data?.optStringOrNull("progressToken"),
            userAgent = userAgent,
            cookie = cookie
        )
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        val session = sessions[extractorLink.url] ?: run {
            val master = extractorLink.url.toHttpUrlOrNull() ?: return null
            StreamSession(master, null, null, null, null, null, null)
        }
        if (session.query.isBlank()) return null
        return Interceptor { chain -> interceptStream(chain, session) }
    }

    private fun interceptStream(chain: Interceptor.Chain, session: StreamSession): Response {
        val request = chain.request()
        if (!session.covers(request.url)) return chain.proceed(request)
        if (session.canRefresh && session.expiresAt - nowSec() < TOKEN_REFRESH_MARGIN_SEC) {
            refreshStreamToken(session, usedQuery = null)
        }
        val used = session.query
        val response = chain.proceed(session.sign(request, used))
        if (response.code != 401 && response.code != 403) return response
        Log.d(TAG, "stream request refused (${response.code}): ${request.url.encodedPath}")
        if (!session.canRefresh || !refreshStreamToken(session, usedQuery = used)) return response
        response.close()
        return chain.proceed(session.sign(request, session.query))
    }

    private fun refreshStreamToken(session: StreamSession, usedQuery: String?): Boolean = synchronized(session) {
        if (usedQuery != null && session.query != usedQuery) return@synchronized true
        if (usedQuery == null && session.expiresAt - nowSec() >= TOKEN_REFRESH_MARGIN_SEC) return@synchronized true
        if (nowSec() - session.lastRefreshAt < 15) return@synchronized false
        session.lastRefreshAt = nowSec()
        val newUrl = runCatching { runBlocking { redeemStream(session) } }
            .onFailure { Log.d(TAG, "token refresh failed: $it") }
            .getOrNull()
            ?.toHttpUrlOrNull()
        if (newUrl == null) {
            Log.d(TAG, "token refresh gave no stream URL")
            return@synchronized false
        }
        val newPrefix = newUrl.encodedPath.substringBeforeLast("/") + "/"
        if (newPrefix != session.pathPrefix) Log.d(TAG, "token refresh moved the stream to $newPrefix")
        session.query = newUrl.encodedQuery.orEmpty()
        Log.d(TAG, "stream token refreshed, expires at ${session.expiresAt}")
        true
    }

    private suspend fun redeemStream(session: StreamSession): String? {
        session.claim?.let { claim -> postRedeem(session, claim)?.let { return it } }
        val renewal = session.renewalToken ?: return null
        val payload = JSONObject().put("renewalToken", renewal)
        session.progressToken?.let { payload.put("progressToken", it) }
        val resp = app.post(
            "$mainUrl/api/watch/session/refresh-claim",
            headers = jsonHeaders(userAgent = session.userAgent, cookie = session.cookie),
            json = JsonAsString(payload.toString())
        )
        val json = runCatching { JSONObject(resp.text) }.getOrNull()
            ?.takeIf { it.optStringOrNull("kind") == "pentos" && it.optStringOrNull("claim") != null }
        if (json == null) {
            Log.d(TAG, "claim renewal refused (${resp.code})")
            return null
        }
        val claim = json.optStringOrNull("claim") ?: return null
        session.claim = claim
        json.optStringOrNull("renewalToken")?.let { session.renewalToken = it }
        json.optStringOrNull("progressToken")?.let { session.progressToken = it }
        json.optStringOrNull("redeemUrl")?.let { session.redeemUrl = it }
        return postRedeem(session, claim)
    }

    private suspend fun postRedeem(session: StreamSession, claim: String): String? {
        val raw = session.redeemUrl.orEmpty()
        val external = raw.startsWith("http")
        val url = resolveRedeemUrl(raw)
        val resp = app.post(
            url,
            headers = jsonHeaders(
                userAgent = session.userAgent,
                cookie = if (external) null else session.cookie,
            ),
            json = JsonAsString(JSONObject().put("claim", claim).put("mode", "browser").toString())
        )
        if (!resp.isSuccessful) {
            Log.d(TAG, "redeem refused (${resp.code})")
            return null
        }
        return runCatching { JSONObject(resp.text).optStringOrNull("url") }.getOrNull()
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() && !it.equals("null", true) }

    private fun JSONObject.optDoubleOrNull(key: String): Double? = when (val v = opt(key)) {
        is Number -> v.toDouble().takeIf { it.isFinite() && it > 0.0 }
        is String -> v.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        else -> null
    }

    private fun nowSec() = System.currentTimeMillis() / 1000

    private fun parseQuality(q: String): Int {
        return when {
            q.contains("4K", true) || q.contains("2160", true) -> Qualities.P2160.value
            q.contains("1440", true) -> Qualities.P1440.value
            q.contains("1080", true) || q.contains("FHD", true) -> Qualities.P1080.value
            q.contains("720", true) || q.contains("HD", true) -> Qualities.P720.value
            q.contains("480", true) -> Qualities.P480.value
            q.contains("360", true) -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    // Stored links may still point at an older mirror domain.
    private fun onMainDomain(url: String) = url.replace(Regex("""^https?://[^/]+"""), mainUrl)

    private fun fixUrl(url: String): String {
        if (url.startsWith("http")) return url
        return "$mainUrl$url"
    }

    companion object {
        private const val TAG = "Idlix"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        private const val MAX_SESSIONS = 50

        // Stable addresses that redirect (301) to the current mirror domain, tried in this order.
        private val BACKUP_HOSTS = listOf("idlixian.com", "idlix.com")
        private const val MAIN_URL_CHECK_MS = 30 * 60 * 1000L

        // Get a new stream token this long before the current one runs out.
        private const val TOKEN_REFRESH_MARGIN_SEC = 120L

        // Request the injected script makes to hand the claim/redeem data to the extension.
        private const val SESSION_PATH = "/__cs_session.png"
        private val SESSION_URL_REGEX = Regex("""/__cs_session\.png\?""")

        private val MASTER_URL_REGEX = Regex("""majorplay\.net/v/[^?#]+/config-[^/?#]+\.json|\.m3u8""")

        // Requests logged while the WebView runs, to see how far the player got.
        private val TRACE_URL_REGEX = Regex("""/api/watch/|majorplay\.net/|challenges\.cloudflare\.com/""")

        private const val PLAYER_AUTOSTART_JS = """
            (function () {
                if (!window.__csIdlixCss) {
                    window.__csIdlixCss = true;
                    window.addEventListener('error', function (e) {
                        var t = e.target;
                        if (t && t.tagName === 'LINK' && /\/_next\/static\/.+\.css/.test(t.href || '')) {
                            e.stopImmediatePropagation();
                            setTimeout(function () { t.dispatchEvent(new Event('load')); }, 0);
                        }
                    }, true);
                }
                if (!window.__csIdlixFetch && window.fetch) {
                    window.__csIdlixFetch = true;
                    var origFetch = window.fetch, session = {};
                    window.fetch = function (input) {
                        var url = typeof input === 'string' ? input : (input && input.url) || String(input);
                        var p = origFetch.apply(this, arguments);
                        if (!/\/watch\/session\/|majorplay\.net\/api\//.test(url)) return p;
                        return p.then(function (res) {
                            return res.clone().json().then(function (j) {
                                if (j && j.kind === 'pentos' && j.claim) {
                                    session.claim = j.claim;
                                    session.redeemUrl = j.redeemUrl;
                                    session.renewalToken = j.renewalToken;
                                    session.progressToken = j.progressToken;
                                } else if (j && j.url && j.mode === 'browser') {
                                    session.url = j.url;
                                    session.subtitles = j.subtitles || [];
                                    new Image().src = location.origin + '/__cs_session.png?d='
                                        + encodeURIComponent(JSON.stringify(session));
                                }
                                return res;
                            }, function () { return res; });
                        });
                    };
                }
                var root = document.head || document.documentElement;
                if (root && !document.getElementById('__csIdlixStyle')) {
                    var st = document.createElement('style');
                    st.id = '__csIdlixStyle';
                    st.textContent = '.turnstile-probe,.turnstile-widget,.turnstile-widget__host'
                        + '{display:block!important;width:320px!important;min-height:80px!important}'
                        + 'html body>div.turnstile-probe:not(#__cs_none){display:block!important}';
                    root.appendChild(st);
                }
                function state() {
                    var s = [];
                    if (/\bnb-asset-failed\b/.test(document.documentElement.className)) s.push('asset-failed');
                    if (document.querySelector('button.group.cursor-pointer.z-10')) s.push('play-button');
                    var w = document.querySelector('.turnstile-widget');
                    if (w) s.push('turnstile w=' + w.clientWidth + ' rendered=' + (w.dataset.rendered || '-')
                        + ' size=' + (w.dataset.size || '-'));
                    if (document.querySelector('.turnstile-probe')) s.push('probe');
                    if (document.querySelector('.player-status__check')) s.push('turnstile-interactive');
                    var pill = document.querySelector('.player-pill--status');
                    if (pill) s.push('status: ' + (pill.innerText || '').trim().slice(0, 80));
                    if (document.querySelector('video')) s.push('video');
                    return s.join(', ') || 'waiting';
                }
                if (!window.__csIdlixAuto) {
                    window.__csIdlixAuto = true;
                    setInterval(function () {
                        var play = document.querySelector('button.group.cursor-pointer.z-10');
                        if (play) play.click();
                        document.querySelectorAll('button').forEach(function (b) {
                            var t = (b.innerText || '').trim();
                            if (!b.disabled && /^(skip ad|lewati iklan)/i.test(t)) b.click();
                        });
                    }, 1000);
                }
                return state();
            })();
        """
    }
}