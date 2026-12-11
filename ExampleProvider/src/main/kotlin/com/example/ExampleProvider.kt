package com.example

import android.os.SystemClock
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import java.io.IOException
import java.net.URI

class ExampleProvider : MainAPI() {
    override var mainUrl = "https://streamingcommunityz.place"
    override var name = "Example provider"
    override val supportedTypes = setOf(TvType.Movie)
    override var lang = "en"
    override val hasMainPage = true

    private val domainPage = "https://telegra.ph/Link-Aggiornato-StreamingCommunity-09-29"
    private val domainPattern = Regex("streamingcommunity[a-z0-9-]*\\.[a-z]{2,}", RegexOption.IGNORE_CASE)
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

    override suspend fun search(query: String): List<SearchResponse> {
        refreshDomain()
        return emptyList()
    }
}
