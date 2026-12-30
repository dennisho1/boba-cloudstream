package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

class MovieBox : MainAPI() {
    override var mainUrl = "https://themoviebox.org"
    private val playApiHosts = listOf(
        "https://h5.aoneroom.com",
        "https://moviebox.biz"
    )
    private val playRefererHosts = listOf(
        "https://123movienow.cc",
        "https://lok-lok.cc"
    )
    private val streamRefererHost = "https://123movienow.cc"
    private val mirrorHosts = listOf(
        "https://h5-api.aoneroom.com",
        "https://movieboxonline.net",
        "https://moviebox.biz",
        "https://h5.inmoviebox.com"
    )

    override var name = "MovieBox"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Others)

    private var bearerToken: String? = null

    // "rank:<id>" = a curated ranking list from the site's home page.
    // "filter:<tabId>|<country>|<genre>|<sort>|<year>|<subjectTypes>" = the site's category filter
    // (tabId 2 = movies, 5 = series). Note: API currently only returns items for sort "Hottest"/"ForYou".
    // Year "now" = the current year.
    override val mainPage = mainPageOf(
        "rank:872031290915189720" to "Trending",
        "rank:4019055174353407000" to "Baru Ditambahkan",
        "filter:5|Korea|Drama|Hottest|All|2" to "Drakor Terbaru",
        "filter:5|China|Drama|Hottest|All|2" to "Drachin Terbaru",
        "filter:5|Indonesia|Drama|Hottest|All|2" to "Series Indonesia Terbaru",
        "filter:5|United States|Drama|Hottest|All|1,2" to "Western Terbaru",
        "filter:5|All|Anime|Hottest|All|1,2" to "Anime Terbaru",
        "filter:2|All|All|Hottest|now|1" to "Film Populer Tahun Ini",
        "filter:2|Indonesia|All|Hottest|All|1" to "Film Indonesia",
        "rank:4380734070238626200" to "K-Drama: New Release",
        "rank:5283462032510044280" to "Trending Drama Indonesia",
        "rank:6528093688173053896" to "Trending Film Indonesia",
        "rank:1164329479448281992" to "Thai Drama",
        "rank:4133256925603588432" to "Japanese Drama",
        "rank:8617025562613270856" to "Animeverse",
        "rank:5549742004948601072" to "Dubbing Indonesia",
        "rank:5848753831881965888" to "Horor Indonesia",
    )

    private val trendingSeries = listOf(
        "4380734070238626200" to "K-Drama",
        "5283462032510044280" to "Indo Drama",
        "8624142774394406504" to "C-Drama",
        "8617025562613270856" to "Anime",
        "1164329479448281992" to "Thai-Drama",
        "5307082080063488480" to "Western",
        "5720220657917522824" to "Reality",
        "4133256925603588432" to "J-Drama",
        "1458805601336804584" to "Malay Drama",
        "9074502099328815672" to "Romance",
        "356843563721936608" to "Action",
        "6110262456431923480" to "Mystery",
    )

    private val trendingMovies = listOf(
        "6528093688173053896" to "Indonesia",
        "997144265920760504" to "Hollywood",
        "4230655749032234008" to "Other Asian",
        "7132534597631837112" to "Animation",
        "5848753831881965888" to "Horror",
        "2117365787374534736" to "Malaysia",
        "5863917898430924656" to "Action",
        "7267828779190834440" to "Romance",
        "3770510954220470720" to "Family",
        "115536228191297832" to "Global Horror",
    )

    private val defaultTrendingSeriesId = "4809349160627587984"
    private val defaultTrendingMoviesId = "8821254238245470240"

    /**
     * Kontrak kategori untuk aplikasi klien yang mendukung `cs3engine.categories`
     * (seperti SkyStream Dev / StreamLah), menghasilkan baris pill "Kategori" di atas beranda.
     * Dipanggil lewat reflection sehingga harus public & non-suspending.
     */
    fun csCategories(): String {
        fun buildOptions(list: List<Pair<String, String>>) = JSONArray().apply {
            list.forEach { (id, label) ->
                put(JSONObject().put("value", id).put("label", label))
            }
        }
        val categories = JSONArray()
        categories.put(
            JSONObject()
                .put("id", "trending-series")
                .put("name", "Trending Series")
                .put(
                    "filters",
                    JSONArray().put(
                        JSONObject()
                            .put("key", "ranking")
                            .put("name", "Kategori")
                            .put("options", buildOptions(trendingSeries))
                    )
                )
                .put("sorts", JSONArray())
        )
        categories.put(
            JSONObject()
                .put("id", "trending-movies")
                .put("name", "Trending Movie")
                .put(
                    "filters",
                    JSONArray().put(
                        JSONObject()
                            .put("key", "ranking")
                            .put("name", "Kategori")
                            .put("options", buildOptions(trendingMovies))
                    )
                )
                .put("sorts", JSONArray())
        )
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
        val trimmedQuery = query.trim()
        if (trimmedQuery.isNotEmpty()) {
            val items = if (page <= 1) search(trimmedQuery) else emptyList()
            return@runBlocking newSearchResponseList(items.distinctBy { it.url }, false)
        }
        val (list, defaultId) = when (categoryId) {
            "trending-series" -> trendingSeries to defaultTrendingSeriesId
            "trending-movies" -> trendingMovies to defaultTrendingMoviesId
            else -> throw ErrorLoadingException("Kategori tidak ditemukan: $categoryId")
        }
        val chosen = parseChosenFilters(filtersJson)
        val rankingId = chosen["ranking"]
            ?.takeIf { id -> list.any { it.first == id } }
            ?: defaultId
        val currentPage = page.coerceAtLeast(1)
        val raw = apiGetWithToken("/wefeed-h5api-bff/ranking-list/content?id=$rankingId&page=$currentPage&perPage=24")
        val items = toSubjectList(raw)
            .filter { isSafeSubject(it) }
            .mapNotNull { toSearchResponseFromSubject(it) }
            .distinctBy { it.url }
        val pager = (tryParseJson<Map<String, Any?>>(raw)?.get("data") as? Map<*, *>)
            ?.get("pager") as? Map<*, *>
        val hasNext = (pager?.get("hasMore") as? Boolean) ?: items.isNotEmpty()
        newSearchResponseList(items, hasNext && items.isNotEmpty())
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

    private val baseHeaders = mapOf(
        "Accept" to "application/json",
        "User-Agent" to USER_AGENT,
        "X-Client-Info" to "{\"timezone\":\"Asia/Jakarta\"}"
    )

    private suspend fun fetchWithFallback(
        path: String,
        headers: Map<String, String>,
        referer: String? = null,
        postJson: String? = null,
        timeout: Long = 20L
    ): String {
        var lastError: Throwable? = null
        var lastBody = ""
        for (host in mirrorHosts) {
            try {
                val respText = if (postJson != null) {
                    app.post("$host$path", json = JsonAsString(postJson), headers = headers, referer = referer, timeout = timeout).text
                } else {
                    app.get("$host$path", headers = headers, referer = referer, timeout = timeout).text
                }
                if (respText.isNotBlank() && respText.trimStart().startsWith("{")) {
                    return respText
                }
                lastBody = respText
            } catch (t: Throwable) {
                lastError = t
            }
        }
        if (lastBody.isNotBlank()) return lastBody
        throw lastError ?: IllegalStateException("Semua mirror MovieBox gagal diakses")
    }

    private suspend fun apiPost(path: String, data: String): String {
        val headers = baseHeaders + mapOf(
            "Content-Type" to "application/json",
            "Authorization" to "",
            "X-Request-Lang" to "en"
        )
        return fetchWithFallback(path, headers = headers, referer = "$mainUrl/", postJson = data, timeout = 20L)
    }

    private suspend fun getBearerToken(): String {
        bearerToken?.let { return it }
        val headers = baseHeaders + mapOf(
            "Authorization" to "",
            "X-Request-Lang" to "en"
        )
        for (host in mirrorHosts) {
            val ok = runCatching {
                val resp = app.get(
                    "$host/wefeed-h5api-bff/ranking-list/content?id=872031290915189720&page=1&perPage=1",
                    headers = headers,
                    referer = "$mainUrl/",
                    timeout = 12L
                )
                val xUser = resp.headers["x-user"] ?: ""
                val token = tryParseJson<Map<String, Any?>>(xUser)?.get("token")?.toString()
                if (!token.isNullOrBlank()) {
                    bearerToken = token
                    true
                } else false
            }.getOrDefault(false)
            if (ok) break
        }
        return bearerToken ?: ""
    }

    private suspend fun apiGetWithToken(path: String): String {
        val headers = baseHeaders + mapOf(
            "Authorization" to "",
            "X-Request-Lang" to "en"
        )
        return fetchWithFallback(path, headers = headers, referer = "$mainUrl/", timeout = 20L)
    }

    private fun detailPathFromUrl(url: String): String {
        return url.substringBefore("?").substringAfterLast("/")
    }

    // subjectType 2 adalah series biasa, bukan anime. Label Anime hanya
    // bila genre-nya memang mengandung Anime.
    private fun toTvType(subjectType: Int?, genre: String? = null): TvType = when {
        // subjectType 6 adalah musik/audio; katalog tetap tampil, tetapi
        // labelnya bukan Movie.
        subjectType == 6 -> TvType.Others
        genre?.contains("Anime", ignoreCase = true) == true -> TvType.Anime
        subjectType == 2 || subjectType == 3 -> TvType.TvSeries
        else -> TvType.Movie
    }

    private fun toInt(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> v.toInt()
        is Double -> v.toInt()
        is Float -> v.toInt()
        is String -> v.toIntOrNull()
        else -> null
    }

    private fun toSubjectList(raw: String): List<Map<String, Any?>> {
        val root = tryParseJson<Map<String, Any?>>(raw) ?: return emptyList()
        val data = root["data"] as? Map<*, *> ?: return emptyList()
        val list = (data["subjectList"] as? List<*>)
            ?: (data["items"] as? List<*>)
            ?: return emptyList()
        return list.mapNotNull { it as? Map<String, Any?> }
    }

    private fun toSearchResponseFromSubject(s: Map<String, Any?>): SearchResponse? {
        val path = s["detailPath"]?.toString()?.ifBlank { null } ?: return null
        val title = s["title"]?.toString()?.ifBlank { null } ?: return null
        val subjectType = toInt(s["subjectType"])
        // Field yang sama dengan yang dibaca di detail: genre untuk label
        // Anime, releaseDate untuk tahun kartu. (SearchResponse tidak punya
        // field genre/tags, jadi genre kartu hanya dipakai untuk label itu;
        // tags lengkap tampil di detail.)
        val genre = s["genre"]?.toString()
        val tvType = toTvType(subjectType, genre)
        val cover = (s["cover"] as? Map<*, *>)?.get("url")?.toString()
        val imdbRating = s["imdbRatingValue"]?.toString()?.toDoubleOrNull()
        val year = s["releaseDate"]?.toString()?.take(4)?.toIntOrNull()

        return when (tvType) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, "$mainUrl/moviesDetail/$path", TvType.TvSeries) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
                this.year = year
            }
            TvType.Anime -> newAnimeSearchResponse(title, "$mainUrl/moviesDetail/$path", TvType.Anime) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
                this.year = year
            }
            TvType.Others -> newMovieSearchResponse(title, "$mainUrl/moviesDetail/$path", TvType.Others) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
                this.year = year
            }
            else -> newMovieSearchResponse(title, "$mainUrl/moviesDetail/$path", TvType.Movie) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
                this.year = year
            }
        }
    }

    private fun isSafeSubject(s: Map<String, Any?>): Boolean =
        (s["isPornographic"] as? Boolean) != true && toInt(s["subjectType"]) != 6

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
        bytes >= 1_048_576L -> String.format(Locale.US, "%.0f MB", bytes / 1_048_576.0)
        else -> ""
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val raw: String
        val subjects = if (request.data.startsWith("filter:")) {
            val f = request.data.removePrefix("filter:").split("|")
            val tabId = f.getOrElse(0) { "2" }.toIntOrNull() ?: 2
            val country = f.getOrElse(1) { "All" }
            val genre = f.getOrElse(2) { "All" }
            val sort = f.getOrElse(3) { "Latest" }
            val yearRaw = f.getOrElse(4) { "All" }
            val types = f.getOrElse(5) { "1,2" }
            val year = if (yearRaw == "now") Calendar.getInstance().get(Calendar.YEAR).toString() else yearRaw
            val allowed = types.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()
            val body = JSONObject()
                .put("tabId", tabId)
                .put("classify", "All")
                .put("country", country)
                .put("genre", genre)
                .put("sort", sort)
                .put("year", year)
                .put("page", page)
                .put("perPage", 24)
                .toString()
            raw = apiPost("/wefeed-h5api-bff/subject/filter", body)
            toSubjectList(raw).filter { toInt(it["subjectType"]) in allowed }
        } else {
            val rankingId = request.data.removePrefix("rank:")
            raw = apiGetWithToken("/wefeed-h5api-bff/ranking-list/content?id=$rankingId&page=$page&perPage=12")
            toSubjectList(raw)
        }
        val items = subjects
            .filter { isSafeSubject(it) }
            .mapNotNull { toSearchResponseFromSubject(it) }
            .distinctBy { it.url }
        val pager = (tryParseJson<Map<String, Any?>>(raw)?.get("data") as? Map<*, *>)
            ?.get("pager") as? Map<*, *>
        val hasNext = (pager?.get("hasMore") as? Boolean) ?: items.isNotEmpty()

        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val words = query.lowercase().split(Regex("""[^a-z0-9]+"""))
            .filter { it.length >= 2 }
        // subjectType 6 = musik/audio, bukan hasil tontonan; judul
        // tanpa satu pun kata query adalah rekomendasi tak relevan.
        fun relevant(s: Map<String, Any?>): Boolean =
            toInt(s["subjectType"]) != 6 &&
                (words.isEmpty() || words.any { word ->
                    (s["title"]?.toString() ?: "").lowercase().contains(word)
                })

        var token = getBearerToken()
        // Token basi bisa menjawab 401/kosong: refresh sekali saja,
        // lalu ulangi search dengan token baru sebelum fallback.
        for (attempt in 0..1) {
            if (token.isNotBlank()) {
                val headers = baseHeaders + mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer $token",
                    "X-Request-Lang" to "en"
                )
                val allItems = mutableListOf<Map<String, Any?>>()
                var page = 1
                val maxPages = 3
                var hasMore = true

                while (page <= maxPages && hasMore) {
                    // Encoder JSON sungguhan: query berisi kutip/backslash tidak
                    // boleh merusak body.
                    val body = JSONObject()
                        .put("keyword", query)
                        .put("page", page)
                        .put("perPage", 28)
                        .put("subjectType", 0)
                        .toString()
                    val raw = runCatching {
                        fetchWithFallback(
                            "/wefeed-h5api-bff/subject/search",
                            headers = headers,
                            referer = "$mainUrl/",
                            postJson = body,
                            timeout = 20L
                        )
                    }.getOrDefault("")
                    val root = tryParseJson<Map<String, Any?>>(raw)
                    if (toInt(root?.get("code")) == 401) break
                    val data = root?.get("data") as? Map<*, *> ?: break
                    val pager = data["pager"] as? Map<*, *>
                    hasMore = pager?.get("hasMore") as? Boolean ?: false
                    val items = data["items"] as? List<*> ?: emptyList<Any>()
                    if (items.isEmpty()) break
                    allItems.addAll(items.mapNotNull { it as? Map<String, Any?> })
                    page++
                }

                val results = allItems
                    .distinctBy { it["detailPath"]?.toString() }
                    .filter { it["detailPath"]?.toString()?.isNotBlank() == true }
                    .filter { isSafeSubject(it) }
                    .filter { relevant(it) }
                    .mapNotNull { toSearchResponseFromSubject(it) }
                if (results.isNotEmpty()) return results
            }
            if (attempt == 0) {
                bearerToken = null
                token = getBearerToken()
            }
        }

        // mainPage: hanya seksi "rank:" yang dipakai sebagai pool cadangan.
        val pools = mainPage.filter { it.data.startsWith("rank:") }.flatMap { (data, _) ->
            val id = data.removePrefix("rank:")
            val r = apiGetWithToken("/wefeed-h5api-bff/ranking-list/content?id=$id&page=1&perPage=20")
            toSubjectList(r)
        }

        return pools
            .distinctBy { it["detailPath"]?.toString() }
            .filter { isSafeSubject(it) }
            .filter { (it["title"]?.toString() ?: "").contains(query, ignoreCase = true) }
            .mapNotNull { toSearchResponseFromSubject(it) }
    }

    private suspend fun fetchDetailData(detailPath: String): Map<*, *>? {
        runCatching {
            val raw = apiGetWithToken("/wefeed-h5api-bff/detail?detailPath=$detailPath")
            val data = tryParseJson<Map<String, Any?>>(raw)?.get("data") as? Map<*, *>
            if (data != null && data["subject"] is Map<*, *>) return data
        }
        for (playHost in playApiHosts) {
            val fallbackData = runCatching {
                val fallbackRaw = app.get(
                    "$playHost/wefeed-h5-bff/web/subject/detail?detailPath=$detailPath",
                    headers = baseHeaders + mapOf("Referer" to "$streamRefererHost/"),
                    referer = "$streamRefererHost/",
                    timeout = 20L
                ).text
                tryParseJson<Map<String, Any?>>(fallbackRaw)?.get("data") as? Map<*, *>
            }.getOrNull()
            if (fallbackData != null && fallbackData["subject"] is Map<*, *>) return fallbackData
        }
        return null
    }

    override suspend fun load(url: String): LoadResponse {
        val detailPath = detailPathFromUrl(url)
        val data = fetchDetailData(detailPath) ?: throw ErrorLoadingException("Missing data")
        val subject = data["subject"] as? Map<*, *> ?: throw ErrorLoadingException("Missing subject")
        val resource = data["resource"] as? Map<*, *>

        val title = subject["title"]?.toString() ?: throw ErrorLoadingException("Title not found")
        val subjectId = subject["subjectId"]?.toString().orEmpty()
        val imdbRating = subject["imdbRatingValue"]?.toString()?.toDoubleOrNull()
        val plot = subject["description"]?.toString()
        val poster = (subject["cover"] as? Map<*, *>)?.get("url")?.toString()
        val tags = subject["genre"]?.toString()?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
        val subjectType = toInt(subject["subjectType"])
        val tvType = toTvType(subjectType, subject["genre"]?.toString())
        // Field API terbukti ada: duration (detik), stills.url (backdrop),
        // trailer.videoAddress.url, dan data.stars (nama/karakter/avatar).
        val durationSec = toInt(subject["duration"]) ?: 0
        val durationMin = if (durationSec > 0) (durationSec / 60).takeIf { it > 0 } else null
        val backdrop = (subject["stills"] as? Map<*, *>)?.get("url")?.toString()
            ?.takeIf { it.startsWith("http") }
        val trailerUrl = ((subject["trailer"] as? Map<*, *>)?.get("videoAddress") as? Map<*, *>)
            ?.get("url")?.toString()?.takeIf { it.startsWith("http") }
        val stars = (data["stars"] as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?.mapNotNull { star ->
                val starName = star["name"]?.toString()?.ifBlank { null } ?: return@mapNotNull null
                ActorData(
                    actor = Actor(
                        starName,
                        star["avatarUrl"]?.toString()?.takeIf { it.startsWith("http") }
                    ),
                    roleString = star["character"]?.toString()?.ifBlank { null }
                )
            }
            .orEmpty()
        val year = subject["releaseDate"]?.toString()?.take(4)?.toIntOrNull()
        val dubs = (subject["dubs"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()

        val recommendations = if (subjectId.isNotBlank()) {
            runCatching {
                val recRaw = apiGetWithToken("/wefeed-h5api-bff/subject/detail-rec?subjectId=$subjectId&page=1&perPage=12")
                val recData = tryParseJson<Map<String, Any?>>(recRaw)?.get("data") as? Map<*, *>
                (recData?.get("items") as? List<*>)
                    ?.mapNotNull { it as? Map<String, Any?> }
                    ?.filter { isSafeSubject(it) }
                    ?.mapNotNull { toSearchResponseFromSubject(it) }
                    ?.filterNot { it.url == url }
                    ?.distinctBy { it.url }
                    .orEmpty()
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val seasons = (resource?.get("seasons") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            .orEmpty()

        // Series 1 episode tetap series: penentu subjectType, bukan
        // jumlah episode (maxEp > 1 hanya cadangan bila tipe absen).
        val hasEpisode = seasons.any {
            (toInt(it["maxEp"]) ?: 0) >= 1 || !it["allEp"]?.toString().isNullOrBlank()
        }
        val isSeriesLike = seasons.isNotEmpty() && hasEpisode &&
            (subjectType == 2 || subjectType == 3 ||
                (toInt(seasons.first()["maxEp"]) ?: 0) > 1)

        if (isSeriesLike) {
            val episodes = mutableListOf<Episode>()

            val primaryDubs = dubs.filter { it["type"] as? Int == 5 || it["type"] as? Int == 0 }
            val primaryDub = primaryDubs.firstOrNull()
            val dubSubjectId = primaryDub?.get("subjectId")?.toString() ?: subjectId

            seasons.forEach { s ->
                val seasonNo = toInt(s["se"]) ?: return@forEach
                val allEp = s["allEp"]?.toString()
                val eps = if (!allEp.isNullOrBlank()) {
                    allEp.split(',').mapNotNull { it.trim().toIntOrNull() }
                } else {
                    val max = toInt(s["maxEp"]) ?: 0
                    (1..max).toList()
                }

                eps.forEach { ep ->
                    episodes.add(newEpisode("$mainUrl/moviesDetail/$detailPath?sid=$dubSubjectId&se=$seasonNo&ep=$ep") {
                        this.season = seasonNo
                        this.episode = ep
                        this.name = "Episode $ep"
                    })
                }
            }

            return newTvSeriesLoadResponse(title, url, tvType, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.tags = tags
                this.year = year
                this.duration = durationMin
                this.recommendations = recommendations
                if (stars.isNotEmpty()) this.actors = stars
                addTrailer(trailerUrl)
                this.score = Score.from10(imdbRating)
            }
        }

        val firstSeason = seasons.firstOrNull()
        val defaultSe = toInt(firstSeason?.get("se")) ?: 0
        val defaultEp = if ((toInt(firstSeason?.get("maxEp")) ?: 0) >= 1) 1 else 0

        return newMovieLoadResponse(title, url, tvType, "$mainUrl/movies/$detailPath?id=$subjectId&type=/movie/detail&detailSe=$defaultSe&detailEp=$defaultEp&lang=en") {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.tags = tags
            this.year = year
            this.duration = durationMin
            this.recommendations = recommendations
            if (stars.isNotEmpty()) this.actors = stars
            addTrailer(trailerUrl)
            this.score = Score.from10(imdbRating)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val detailPath = detailPathFromUrl(data)
        val sid = Regex("[?&](sid|id)=([^&]+)").find(data)?.groupValues?.getOrNull(2)
        var se = Regex("[?&](?:se|detailSe)=(\\d+)").find(data)?.groupValues?.getOrNull(1) ?: "0"
        var ep = Regex("[?&](?:ep|detailEp)=(\\d+)").find(data)?.groupValues?.getOrNull(1) ?: "0"

        val detData = fetchDetailData(detailPath)
        val detSubject = detData?.get("subject") as? Map<*, *>
        val detResource = detData?.get("resource") as? Map<*, *>

        val subjectId = if (!sid.isNullOrBlank()) sid else detSubject?.get("subjectId")?.toString().orEmpty()
        if (subjectId.isBlank()) return false
        // Data episode series memakai se=/ep= persis; data movie
        // memakai detailSe=/detailEp=. Konfigurasi cadangan
        // (0,0)/(1,1) hanya untuk movie — untuk series ia bisa
        // memutar episode lain dari yang dipilih.
        val detSubjectType = toInt(detSubject?.get("subjectType"))
        val isSeriesPlay = detSubjectType == 2 || detSubjectType == 3 ||
            Regex("""[?&]se=\d+""").containsMatchIn(data)

        if (se == "0" && ep == "0") {
            val rSeasons = (detResource?.get("seasons") as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
            val firstS = rSeasons.firstOrNull()
            if (firstS != null && (toInt(firstS["se"]) ?: 0) >= 1) {
                se = (toInt(firstS["se"]) ?: 1).toString()
                ep = if ((toInt(firstS["maxEp"]) ?: 0) >= 1) "1" else "0"
            }
        }

        val dubs = (detSubject?.get("dubs") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            .orEmpty()

        val allDubs = dubs.ifEmpty {
            listOf(mapOf<String, Any?>("subjectId" to subjectId, "lanName" to "Original"))
        }

        // Prioritaskan Original, Indonesian, dan English agar pilihan multi-bahasa lengkap tanpa spam duplikat.
        fun isOriginal(dub: Map<*, *>): Boolean =
            dub["original"] as? Boolean == true ||
                dub["lanName"]?.toString()?.contains("Original", true) == true
        fun isIndonesian(dub: Map<*, *>): Boolean =
            dub["lanCode"]?.toString()?.equals("id", true) == true ||
                dub["lanName"]?.toString()?.contains("Indonesian", true) == true ||
                dub["lanName"]?.toString()?.contains("Indonesia", true) == true
        fun isEnglish(dub: Map<*, *>): Boolean =
            dub["lanCode"]?.toString()?.equals("en", true) == true ||
                dub["lanName"]?.toString()?.contains("English", true) == true
        val prioritized = (
            allDubs.filter { isIndonesian(it) }.take(2) +
                allDubs.filter { isOriginal(it) }.take(1) +
                allDubs.filter { isEnglish(it) && !isOriginal(it) }.take(1)
            ).distinctBy { it["subjectId"]?.toString() }
        val selectedDubs = (
            prioritized.ifEmpty { allDubs.take(1) } +
                listOf(mapOf<String, Any?>("subjectId" to subjectId, "lanName" to "Original"))
            ).distinctBy { it["subjectId"]?.toString() }

        var found = false
        val seenStreams = mutableSetOf<String>()
        val seenCaptions = mutableSetOf<String>()

        for ((dubIndex, dub) in selectedDubs.withIndex()) {
            val dubId = dub["subjectId"]?.toString() ?: continue
            val dubName = dub["lanName"]?.toString() ?: "Unknown"

            // Konfigurasi cadangan (se/ep alternatif) hanya untuk
            // movie, dub pertama; series konfigurasi persis saja.
            val tryConfigs = mutableListOf(Pair(se, ep))
            if (dubIndex == 0 && !isSeriesPlay) {
                if (se == "0" && ep == "0") {
                    tryConfigs.add(Pair("1", "1"))
                } else {
                    tryConfigs.add(Pair("0", "0"))
                }
            }

            var dubFound = false
            var captionStreamId: String? = null
            var captionHeaders: Map<String, String>? = null
            var captionReferer: String? = null
            var captionApiHost: String? = null
            var captionFromWebApi = false
            var inlineCaptionsAdded = false

            fun isDummyUpgradeVideo(item: Map<*, *>, url: String): Boolean {
                if (url.contains("macdn.aoneroom.com/other/", true)) return true
                if (url.contains("80da52722ee7de7a4303290af6783424", true)) return true
                val dur = toInt(item["duration"]) ?: 0
                val size = item["size"]?.toString()?.toLongOrNull() ?: 0L
                val resStr = (item["resolutions"] ?: item["resolution"])?.toString()?.trim().orEmpty()
                return dur in 1..30 && size in 1..2_000_000L && resStr.isBlank()
            }

            suspend fun emitCaptions(list: List<Map<*, *>>) {
                list.sortedByDescending { cap ->
                    val lang = (cap["lanName"]?.toString() ?: cap["lan"]?.toString()).orEmpty().lowercase()
                    lang.contains("indonesia") || lang == "id" || lang == "ind"
                }.forEach { capMap ->
                    val capUrl = capMap["url"]?.toString()?.takeIf { it.startsWith("http") } ?: return@forEach
                    val capLang = capMap["lanName"]?.toString() ?: capMap["lan"]?.toString() ?: "Unknown"
                    if (!seenCaptions.add("$capLang|$capUrl")) return@forEach
                    subtitleCallback(newSubtitleFile(capLang, capUrl))
                    inlineCaptionsAdded = true
                }
            }

            suspend fun emitItems(
                items: List<Pair<Map<*, *>, ExtractorLinkType>>,
                sourceHeaders: Map<String, String>,
                linkRefererHost: String,
                fromWebApi: Boolean,
                sourceApiHost: String? = null,
                sourceReferer: String? = null
            ): Boolean {
                var added = false
                val streamHeaders = mapOf(
                    "Referer" to "$linkRefererHost/",
                    "Origin" to linkRefererHost,
                    "User-Agent" to USER_AGENT,
                    "Accept" to "*/*"
                )
                items.sortedByDescending { (item, _) ->
                    val r = (item["resolutions"] ?: item["resolution"])?.toString().orEmpty()
                    Regex("""(\d{3,4})""").find(r)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                }.forEach { (item, baseType) ->
                    val u = item["url"]?.toString()?.takeIf { it.startsWith("http") } ?: return@forEach
                    if (isDummyUpgradeVideo(item, u)) return@forEach
                    val resRaw = (item["resolutions"] ?: item["resolution"])?.toString()?.trim()?.ifBlank { null }
                    val streamId = item["id"]?.toString()?.takeIf { it.isNotBlank() }
                    val streamKey = streamId ?: u.substringBefore("?")
                    if (!seenStreams.add(streamKey)) return@forEach

                    val linkType = when {
                        baseType == ExtractorLinkType.M3U8 || u.contains(".m3u8", true) -> ExtractorLinkType.M3U8
                        baseType == ExtractorLinkType.DASH || u.contains(".mpd", true) -> ExtractorLinkType.DASH
                        else -> ExtractorLinkType.VIDEO
                    }
                    val fmtTag = item["format"]?.toString()?.ifBlank { null }
                        ?: when (linkType) {
                            ExtractorLinkType.M3U8 -> "HLS"
                            ExtractorLinkType.DASH -> "DASH"
                            else -> "MP4"
                        }
                    val codecTag = item["codecName"]?.toString()?.uppercase()?.ifBlank { null }
                    val sizeBytes = item["size"]?.toString()?.toLongOrNull() ?: 0L
                    val sizeTag = if (sizeBytes > 0L) formatSize(sizeBytes).ifBlank { null } else null
                    val metaSuffix = listOfNotNull(fmtTag, codecTag, sizeTag).joinToString(" • ")
                    val resLabel = resRaw?.let { if (it.endsWith("p", true)) it else "${it}p" } ?: "Auto"
                    val label = buildString {
                        if (dubs.isNotEmpty()) append(dubName).append(" ")
                        append(resLabel)
                        if (metaSuffix.isNotBlank()) append(" (").append(metaSuffix).append(")")
                    }

                    val q = when {
                        (resRaw ?: "").contains("2160") || u.contains("2160", true) -> Qualities.P2160.value
                        (resRaw ?: "").contains("1440") || u.contains("1440", true) -> Qualities.P1440.value
                        (resRaw ?: "").contains("1080") || u.contains("1080", true) -> Qualities.P1080.value
                        (resRaw ?: "").contains("720") || u.contains("720", true) -> Qualities.P720.value
                        (resRaw ?: "").contains("480") || u.contains("480", true) -> Qualities.P480.value
                        (resRaw ?: "").contains("360") || u.contains("360", true) -> Qualities.P360.value
                        else -> Qualities.Unknown.value
                    }

                    callback(
                        newExtractorLink(name, label, u, type = linkType) {
                            this.quality = q
                            this.referer = "$linkRefererHost/"
                            this.headers = streamHeaders
                        }
                    )
                    found = true
                    dubFound = true
                    added = true
                    if (captionStreamId == null && streamId != null) {
                        captionStreamId = streamId
                        captionHeaders = sourceHeaders
                        captionReferer = sourceReferer
                        captionApiHost = sourceApiHost
                        captionFromWebApi = fromWebApi
                    }
                }
                return added
            }

            for ((curSe, curEp) in tryConfigs) {
                // 1) Utama: /wefeed-h5-bff/web/subject/play via h5.aoneroom.com -> moviebox.biz
                //    dengan Referer SPA eksplisit (123movienow.cc -> lok-lok.cc).
                //    Tanpa path /spa/videoPlayPage/... yang tepat API menjawab hasResource=false!
                for (playHost in playApiHosts) {
                    for (refHost in playRefererHosts) {
                        val webSpaRef = "$refHost/spa/videoPlayPage/movies/$detailPath?id=$dubId&type=/movie/detail&detailSe=$curSe&detailEp=$curEp&lang=en"
                        val webHeaders = mapOf(
                            "Accept" to "application/json",
                            "User-Agent" to USER_AGENT,
                            "X-Client-Info" to "{\"timezone\":\"Asia/Jakarta\"}",
                            "X-Request-Lang" to "en",
                            "Referer" to webSpaRef
                        )
                        val webPlayRaw = runCatching {
                            app.get(
                                "$playHost/wefeed-h5-bff/web/subject/play?subjectId=$dubId&se=$curSe&ep=$curEp&detail_path=$detailPath",
                                headers = webHeaders,
                                referer = webSpaRef,
                                timeout = 20L
                            ).text
                        }.getOrDefault("")
                        val webPlayData = (tryParseJson<Map<String, Any?>>(webPlayRaw)?.get("data") as? Map<*, *>)
                        if (webPlayData != null) {
                            val streams = (webPlayData["streams"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
                                .map { it to ExtractorLinkType.VIDEO }
                            val hls = (webPlayData["hls"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
                                .map { it to ExtractorLinkType.M3U8 }
                            val dash = (webPlayData["dash"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
                                .map { it to ExtractorLinkType.DASH }
                            val allWeb = streams + hls + dash
                            if (allWeb.isNotEmpty()) {
                                emitItems(
                                    allWeb,
                                    webHeaders,
                                    streamRefererHost,
                                    fromWebApi = true,
                                    sourceApiHost = playHost,
                                    sourceReferer = webSpaRef
                                )
                            }
                        }
                        if (dubFound) break
                    }
                    if (dubFound) break
                }

                // 2) Cadangan: 4 mirror /wefeed-h5api-bff/subject/download bila jalur web kosong
                if (!dubFound) {
                    val spaReferer = "$mainUrl/spa/videoPlayPage/movies/$detailPath?id=$dubId&type=/movie/detail&detailSe=$curSe&detailEp=$curEp&lang=en"
                    val headers = mapOf(
                        "Accept" to "application/json",
                        "User-Agent" to USER_AGENT,
                        "X-Client-Info" to "{\"timezone\":\"Asia/Jakarta\"}",
                        "X-Request-Lang" to "en",
                        "X-Vip-Restrict" to "0",
                        "Referer" to spaReferer
                    )
                    val dlRaw = runCatching {
                        fetchWithFallback(
                            "/wefeed-h5api-bff/subject/download?subjectId=$dubId&se=$curSe&ep=$curEp&detailPath=$detailPath",
                            headers = headers,
                            referer = spaReferer,
                            timeout = 20L
                        )
                    }.getOrDefault("")
                    val dlData = (tryParseJson<Map<String, Any?>>(dlRaw)?.get("data") as? Map<*, *>)
                    if (dlData != null) {
                        val downloads = (dlData["downloads"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
                            .map { it to ExtractorLinkType.VIDEO }
                        if (downloads.isNotEmpty()) emitItems(downloads, headers, streamRefererHost, fromWebApi = false)
                        val inlineCaps = (dlData["captions"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
                        if (inlineCaps.isNotEmpty()) emitCaptions(inlineCaps)
                    }
                }

                if (dubFound) break
            }

            val capStreamId = captionStreamId
            if (dubFound && !inlineCaptionsAdded && capStreamId != null) {
                try {
                    val capRaw = if (captionFromWebApi) {
                        val capHosts = listOfNotNull(captionApiHost) + playApiHosts.filterNot { it == captionApiHost }
                        var got = ""
                        for (cHost in capHosts) {
                            got = runCatching {
                                app.get(
                                    "$cHost/wefeed-h5-bff/web/subject/caption?format=MP4&id=$capStreamId&subjectId=$dubId&detail_path=$detailPath",
                                    headers = captionHeaders ?: baseHeaders,
                                    referer = captionReferer,
                                    timeout = 15L
                                ).text
                            }.getOrDefault("")
                            if (got.contains("\"captions\"")) break
                        }
                        got
                    } else {
                        fetchWithFallback(
                            "/wefeed-h5api-bff/subject/caption?format=MP4&id=$capStreamId&subjectId=$dubId&detailPath=$detailPath",
                            headers = captionHeaders ?: baseHeaders,
                            timeout = 15L
                        )
                    }
                    val capRoot = tryParseJson<Map<String, Any?>>(capRaw)
                    val capData = capRoot?.get("data") as? Map<*, *>
                    val captions = (capData?.get("captions") as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
                    if (captions.isNotEmpty()) emitCaptions(captions)
                } catch (_: Exception) {
                    // Caption gagal tidak boleh menggagalkan link yang sudah dapat.
                }
            }
        }

        return found
    }
}
