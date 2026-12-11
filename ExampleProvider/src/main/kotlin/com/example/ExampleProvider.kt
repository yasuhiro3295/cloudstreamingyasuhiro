package com.example

import android.os.SystemClock
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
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
    override var name = "Example provider"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "en"
    override val hasMainPage = true

    private val domainPage = "https://telegra.ph/Link-Aggiornato-StreamingCommunity-09-29"
    private val domainPattern = Regex("streamingcommunity[a-z0-9-]*\\.[a-z]{2,}", RegexOption.IGNORE_CASE)
    private val catalogMapper = ObjectMapper()
    private val slugPattern = Regex("[a-zA-Z0-9_-]+")
    private val imageNamePattern = Regex("[a-zA-Z0-9_.-]+[.][a-zA-Z0-9]+")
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
