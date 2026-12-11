package com.example

import android.os.SystemClock
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

class ExampleProvider : MainAPI() {
    override var mainUrl = "https://streamingcommunityz.place"
    override var name = "streaming yasuhiro"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "ja"
    override val hasMainPage = true

    private val domainPage = "https://telegra.ph/Link-Aggiornato-StreamingCommunity-09-29"
    private val domainPattern = Regex("streamingcommunity[a-z0-9-]*\\.[a-z]{2,}", RegexOption.IGNORE_CASE)
    private val catalogMapper = ObjectMapper()
    private val slugPattern = Regex("[a-zA-Z0-9_-]+")
    private val imageNamePattern = Regex("[a-zA-Z0-9_.-]+[.][a-zA-Z0-9]+")
    private val titlePathPattern = Regex("/it/titles/[0-9]+-[a-zA-Z0-9_-]+")
    private var nextDomainCheck = 0L

    @Synchronized
    private fun startDomainCheck(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < nextDomainCheck) return false
        nextDomainCheck = now + 30 * 60 * 1000L
        return true
    }

    private suspend fun refreshDomain() {
        if (!startDomainCheck()) return

        val document = try {
            app.get(domainPage).document
        } catch (_: IOException) {
            return
        }
        val origin = document.select("article a[href]").firstNotNullOfOrNull { link ->
            val uri = runCatching { URI(link.absUrl("href")) }.getOrNull()
            val host = uri?.host
            if (uri?.scheme != "https" || host == null || !domainPattern.matches(host) ||
                uri.userInfo != null || uri.port != -1
            ) {
                null
            } else {
                "https://" + host.lowercase()
            }
        }
        if (origin != null) mainUrl = origin
    }

    override val mainPage = mainPageOf("/" to "Catalogo")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        refreshDomain()
        val origin = mainUrl
        val document = app.get(origin + request.data).document
        val payload = document.selectFirst("#app[data-page]")?.attr("data-page")
            ?: throw IOException("Il catalogo non è disponibile nella pagina")
        val props = catalogMapper.readTree(payload).path("props")
        val cdnUrl = props.path("cdn_url").asText().trimEnd('/')
        val rows = props.path("sliders").mapNotNull { slider ->
            val label = slider.path("label").asText()
            val titles = slider.path("titles").mapNotNull { title ->
                toCatalogCard(title, origin, cdnUrl)
            }.distinctBy { it.url }
            if (label.isBlank() || titles.isEmpty()) null else HomePageList(label, titles)
        }.distinctBy { it.name }
        if (rows.isEmpty()) throw IOException("Nessun titolo trovato nel catalogo")
        return newHomePageResponse(rows, hasNext = false)
    }

    private fun toCatalogCard(title: JsonNode, origin: String, cdnUrl: String): SearchResponse? {
        val id = title.path("id").asLong()
        val slug = title.path("slug").asText()
        val titleName = title.path("name").asText()
        if (id <= 0 || !slugPattern.matches(slug) || titleName.isBlank()) return null

        val url = "$origin/it/titles/$id-$slug"
        val images = title.path("images")
        val image = images.firstOrNull { it.path("type").asText() == "poster" }
            ?: images.firstOrNull { it.path("type").asText() == "cover" }
        val filename = image?.path("filename")?.asText().orEmpty()
        val poster = if (cdnUrl.startsWith("https://") && imageNamePattern.matches(filename)) {
            "$cdnUrl/images/$filename"
        } else {
            null
        }
        return when (title.path("type").asText()) {
            "movie" -> newMovieSearchResponse(titleName, url) { posterUrl = poster }
            "tv" -> newTvSeriesSearchResponse(titleName, url) { posterUrl = poster }
            else -> null
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val path = URI(url).path
        if (!titlePathPattern.matches(path)) throw IOException("Indirizzo del titolo non valido")
        refreshDomain()
        val titleUrl = mainUrl + path
        val props = readPageProps(titleUrl)
        val title = props.path("title")
        val name = title.path("name").asText()
        if (name.isBlank()) throw IOException("Scheda del titolo non disponibile")
        val cdnUrl = props.path("cdn_url").asText().trimEnd('/')
        return when (title.path("type").asText()) {
            "movie" -> newMovieLoadResponse(name, titleUrl, TvType.Movie, titleUrl) {
                setTitleDetails(title, cdnUrl)
                duration = title.path("runtime").asInt().takeIf { it > 0 }
            }
            "tv" -> {
                val episodes = loadEpisodes(titleUrl, props, title)
                newTvSeriesLoadResponse(name, titleUrl, TvType.TvSeries, episodes) {
                    setTitleDetails(title, cdnUrl)
                }
            }
            else -> throw IOException("Tipo di titolo non supportato")
        }
    }

    private fun LoadResponse.setTitleDetails(title: JsonNode, cdnUrl: String) {
        val images = title.path("images")
        posterUrl = imageUrl(images, cdnUrl, "poster") ?: imageUrl(images, cdnUrl, "cover")
        backgroundPosterUrl = imageUrl(images, cdnUrl, "background")
        plot = title.path("plot").asText().takeIf { it.isNotBlank() }
        year = title.path("release_date").asText().substringBefore('-').toIntOrNull()
        tags = title.path("genres").mapNotNull { genre ->
            genre.path("name").asText().takeIf { it.isNotBlank() }
        }
    }

    private fun imageUrl(images: JsonNode, cdnUrl: String, type: String): String? {
        val image = images.firstOrNull { it.path("type").asText() == type }
        val filename = image?.path("filename")?.asText().orEmpty()
        return if (cdnUrl.startsWith("https://") && imageNamePattern.matches(filename)) {
            "$cdnUrl/images/$filename"
        } else {
            null
        }
    }

    private suspend fun loadEpisodes(titleUrl: String, props: JsonNode, title: JsonNode): List<Episode> {
        val loadedSeason = props.path("loadedSeason")
        val cdnUrl = props.path("cdn_url").asText().trimEnd('/')
        return title.path("seasons").flatMap { season ->
            val number = season.path("number").asInt(-1)
            if (number < 0) return@flatMap emptyList()
            val seasonUrl = "$titleUrl/season-$number"
            val episodes = if (loadedSeason.path("id").asLong(-1) == season.path("id").asLong(-2) &&
                loadedSeason.path("episodes").isArray
            ) {
                loadedSeason.path("episodes")
            } else {
                readPageProps(seasonUrl).path("loadedSeason").path("episodes")
            }
            episodes.mapNotNull { entry ->
                val episodeId = entry.path("id").asLong()
                if (episodeId <= 0) return@mapNotNull null
                newEpisode("$seasonUrl#episode-$episodeId") {
                    this.season = number
                    episode = entry.path("number").asInt().takeIf { it > 0 }
                    name = entry.path("name").asText().takeIf { it.isNotBlank() }
                    description = entry.path("plot").asText().takeIf { it.isNotBlank() }
                    posterUrl = imageUrl(entry.path("images"), cdnUrl, "cover")
                    runTime = entry.path("duration").asInt().takeIf { it > 0 }
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val entry = runCatching { URI(data) }.getOrNull() ?: return false
        val titlePath = entry.path?.substringBefore("/season-") ?: return false
        if (!titlePathPattern.matches(titlePath)) return false
        val titleId = titlePath.substringAfterLast('/').substringBefore('-')
        val episodeId = entry.fragment?.removePrefix("episode-")?.toLongOrNull()
        if (entry.path != titlePath && (episodeId == null || episodeId <= 0)) return false

        refreshDomain()
        val origin = mainUrl
        val titleUrl = origin + titlePath
        val frameUrl = "$origin/it/iframe/$titleId" +
            if (episodeId == null) "" else "?episode_id=$episodeId"
        val frame = app.get(frameUrl, referer = titleUrl).document
        val embed = frame.select("iframe[src]").map { it.absUrl("src") }.firstOrNull { url ->
            val uri = runCatching { URI(url) }.getOrNull()
            uri?.scheme == "https" && uri.host == "vixcloud.cc" &&
                uri.userInfo == null && uri.path.startsWith("/embed/")
        } ?: return false

        val player = app.get(embed, referer = frameUrl).document
        val script = player.select("script").map { it.data() }
            .firstOrNull { "window.masterPlaylist" in it } ?: return false
        val playlist = script.substringAfter("window.masterPlaylist").substringBefore("window.")
        val playlistUrl = playerValue(playlist, "url")?.replace("?b:1", "?b=1") ?: return false
        val parsed = runCatching { URI(playlistUrl) }.getOrNull() ?: return false
        if (parsed.scheme != "https" || parsed.host.isNullOrBlank() || parsed.userInfo != null ||
            parsed.fragment != null
        ) return false

        val params = listOf("token", "expires", "asn").mapNotNull { key ->
            playerValue(playlist, key)?.takeIf { it.isNotBlank() }?.let { value ->
                "$key=" + URLEncoder.encode(value, "UTF-8")
            }
        }
        val separator = if (parsed.rawQuery.isNullOrEmpty()) "?" else "&"
        val stream = if (params.isEmpty()) playlistUrl else playlistUrl + separator + params.joinToString("&")
        callback(newExtractorLink(name, "VixCloud", stream, ExtractorLinkType.M3U8) {
            referer = embed
        })
        return true
    }

    private fun playerValue(script: String, key: String): String? {
        val keyPattern = Regex.escape(key)
        return Regex("""(?:^|[\s,{])['"]?$keyPattern['"]?\s*:\s*(['"])(.*?)\1""")
            .find(script)?.groupValues?.get(2)
    }

    private suspend fun readPageProps(url: String): JsonNode {
        val document = app.get(url).document
        val payload = document.selectFirst("#app[data-page]")?.attr("data-page")
            ?: throw IOException("Dati della pagina non disponibili")
        return catalogMapper.readTree(payload).path("props")
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.length < 2) return emptyList()
        refreshDomain()
        val origin = mainUrl
        val encoded = URLEncoder.encode(term, "UTF-8")
        val document = app.get("$origin/it/search?q=$encoded").document
        val payload = document.selectFirst("#app[data-page]")?.attr("data-page")
            ?: throw IOException("Ricerca non disponibile nella pagina")
        val props = catalogMapper.readTree(payload).path("props")
        val cdnUrl = props.path("cdn_url").asText().trimEnd('/')
        val results = props.path("titles")
        val titles = if (results.isArray) results else results.path("data")
        if (!titles.isArray) throw IOException("Risultati di ricerca non disponibili")
        return titles.mapNotNull { toCatalogCard(it, origin, cdnUrl) }.distinctBy { it.url }
    }
}
