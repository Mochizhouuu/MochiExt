package dev.agnes

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document

class AnichinMoe : MainAPI() {
    override var mainUrl = "https://anichin.moe"
    override var name = "Anichin"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)
    override val iconsUrl = "https://anichin.moe/favicon.ico"

    override val mainPage = mainPageOf(
        "$mainUrl/anime?order=latest" to "Donghua Terbaru",
        "$mainUrl/anime?order=popular" to "Donghua Populer",
        "$mainUrl/anime?order=rating" to "Donghua Teratas",
        "$mainUrl/anime?type=donghua&status=ongoing" to "Ongoing",
        "$mainUrl/anime?type=donghua&status=completed" to "Tamat"
    )

    // ---------- List & Search ----------

    private fun parseCards(doc: Document): List<SearchResponse> {
        return doc.select("div.listupd article.bs").mapNotNull { item ->
            val a = item.selectFirst(".bsx > a") ?: item.selectFirst("a[itemprop=url]")
                ?: return@mapNotNull null
            val url = fixUrl(a.attr("href")).trim().ifBlank { return@mapNotNull null }
            val title = a.attr("title").trim()
                .ifBlank { item.selectFirst(".tt")?.ownText()?.trim() ?: "" }
                .ifBlank { return@mapNotNull null }

            val poster = item.selectFirst(".limit img")?.let { img ->
                (img.attr("src").ifBlank { img.attr("data-src") }).trim().ifBlank { null }
            }?.let { fixUrl(it) }

            val typeText = item.selectFirst(".typez")?.text()?.trim()
            val tvType = if (typeText.equals("Movie", true)) TvType.AnimeMovie else TvType.Anime

            val statusText = item.selectFirst(".bt .epx")?.text()?.trim()
                ?: item.selectFirst(".limit .status")?.text()?.trim()
            val status = when {
                statusText?.contains("Ongoing", true) == true -> ShowStatus.Ongoing
                statusText?.contains("Completed", true) == true -> ShowStatus.Completed
                else -> null
            }

            newAnimeSearchResponse(title, url, tvType) {
                this.posterUrl = poster
                this.status = status
            }
        }.distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page > 1) {
            val parts = request.url.split("?")
            val base = parts[0].removeSuffix("/")
            val query = if (parts.size > 1) parts[1] else ""
            val q = if (query.isEmpty()) "" else "?$query"
            "$base/page/$page/$q"
        } else request.url

        val doc = app.get(url).document
        return newHomePageResponse(request.name, parseCards(doc))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get("$mainUrl/?s=${urlencode(query)}").document
        return parseCards(doc)
    }

    // ---------- Load (series / episode page) ----------

    private fun parseEpisodes(doc: Document): List<Episode> {
        return doc.select(".eplister ul li a").mapNotNull { a ->
            val href = fixUrl(a.attr("href")).trim().ifBlank { return@mapNotNull null }
            val numText = a.selectFirst(".epl-num")?.text()?.trim() ?: ""
            val titleText = a.selectFirst(".epl-title")?.text()?.trim() ?: ""
            val dateText = a.selectFirst(".epl-date")?.text()?.trim()
            val epNum = numText.toIntOrNull()

            newEpisode(href) {
                episode = epNum
                name = if (epNum != null) {
                    "Episode $epNum"
                } else {
                    titleText.replace(Regex("Subtitle Indonesia\\b"), "").trim().ifBlank {
                        numText.ifBlank { "Special" }
                    }
                }
                if (dateText.isNotEmpty()) this.releaseDate = dateText
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val fullUrl = fixUrl(url)
        val doc = app.get(fullUrl).document

        // Episode pages link back to the series ("Semua Episode")
        val seriesHref = doc.selectFirst(".naveps a[aria-label='Semua Episode']")
            ?.attr("href")?.let { fixUrl(it) }
        val seriesDoc = if (seriesHref != null && seriesHref != fullUrl) {
            runCatching { app.get(seriesHref).document }.getOrNull() ?: doc
        } else doc

        val title = seriesDoc.selectFirst(".infox h1.entry-title")?.text()?.trim()
            ?: doc.selectFirst(".infolimit h2[itemprop='partOfSeries']")?.text()?.trim()
            ?: doc.selectFirst("h1.entry-title")?.text()?.trim()
            ?: throw ErrorLoadingException("Title tidak ditemukan")

        val poster = seriesDoc.selectFirst(".thumbook img, .thumb img")?.let { img ->
            (img.attr("src").ifBlank { img.attr("data-src") }).trim().ifBlank { null }
        }?.let { fixUrl(it) }
            ?: seriesDoc.selectFirst("meta[property='og:image']")?.attr("content")?.let { fixUrl(it) }

        val synopsis = seriesDoc.selectFirst(".bixbox.synp .entry-content")?.text()?.trim()
            ?.ifBlank { null }
            ?: seriesDoc.selectFirst(".entry-content")?.text()?.trim()?.ifBlank { null }

        val tags = seriesDoc.select(".genxed a").mapNotNull {
            it.text().trim().takeIf { t -> t.isNotEmpty() }
        }.distinct()

        val statusText = seriesDoc.selectFirst(".spe span:contains(Status)")?.text()?.trim()
            ?: ""
        val status = when {
            statusText.contains("Ongoing", true) -> ShowStatus.Ongoing
            statusText.contains("Completed", true) -> ShowStatus.Completed
            else -> null
        }

        val year = Regex("""\b(19|20)\d{2}\b""")
            .find(seriesDoc.selectFirst(".spe span:contains(Tanggal rilis)")?.text() ?: "")
            ?.groupValues?.getOrNull(1)?.toIntOrNull()

        val studio = seriesDoc.selectFirst(".spe span:contains(Studio)")?.ownText()
            ?.replace("Studio:", "").trim().ifBlank { null }

        val typeText = seriesDoc.selectFirst(".spe span:contains(Tipe)")?.ownText()
            ?.replace("Tipe:", "").trim()
        val tvType = if (typeText?.contains("Movie", true) == true) TvType.AnimeMovie
        else TvType.Anime

        // Site lists episodes newest-first; reverse to chronological
        val episodes = parseEpisodes(seriesDoc).reversed()

        // Fallback when there is no episode list yet (upcoming / tanpa episodelist)
        return newAnimeLoadResponse(title, fullUrl, tvType) {
            this.posterUrl = poster
            plot = synopsis
            showStatus = status
            this.year = year
            this.tags = tags
            if (!studio.isNullOrEmpty()) this.tags.add(studio)
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    // ---------- Stream extraction ----------

    private fun decodeMirrorOption(option: org.jsoup.nodes.Element): String? {
        val enc = option.attr("value").trim()
        if (enc.length < 10) return null
        if (enc.startsWith("http")) return enc
        return try {
            val decoded = String(android.util.Base64.decode(enc, android.util.Base64.DEFAULT)).trim()
            Regex("""src=["']?([^"'>\s]+)""", RegexOption.IGNORE_CASE).find(decoded)?.groupValues?.getOrNull(1)?.trim()
                ?: Regex("""https?://[^\s"'<>]+""").find(decoded)?.value
        } catch (_: Exception) { null }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(fixUrl(data)).document
        val sources = mutableListOf<String>()

        doc.select("#pembed iframe[src], .player-embed iframe[src], #embed_holder iframe[src]")
            .forEach { s -> val src = it.attr("src").trim(); if (src.isNotEmpty()) sources += src }

        doc.select("select.mirror option").forEach { opt ->
            val src = decodeMirrorOption(opt)
            if (!src.isNullOrBlank()) sources += src
        }

        var found = false
        sources.distinct().forEach { src ->
            found = resolveStream(src, data, subtitleCallback, callback) || found
        }
        return found
    }

    private suspend fun resolveStream(
        src: String,
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = try {
        when {
            src.contains("rumble.com/embed") || src.contains("rumble.com/#!/") ->
                extractRumble(src, callback)

            src.contains("ok.ru") ->
                extractOkru(src, callback)

            src.contains("morencius.com") || src.contains("vidhide") ||
            src.contains("minochinos.com") || src.contains("bingezove.com") ||
            src.contains("vidara.to") ->
                extractPackedVidHide(src, callback)

            src.contains("player.nunadrama.sbs") || src.contains("geo.dailymotion.com") -> {
                val videoId = Regex("""video=([a-zA-Z0-9]+)""").find(src)
                    ?.groupValues?.getOrNull(1)
                    ?: return@try false
                extractDailymotion(videoId, callback)
            }

            else -> {
                loadExtractor(src, data, subtitleCallback, callback)
                true
            }
        }
    } catch (_: Exception) { false }

    /** Rumble mirror: multi-quality via embedJS API, fallback hls-vod playlist */
    private suspend fun extractRumble(url: String, callback: (ExtractorLink) -> Unit): Boolean {
        val id = Regex("""rumble\.com/(?:embed/|#!/)([a-zA-Z0-9]+)""")
            .find(url)?.groupValues?.getOrNull(1) ?: return false

        var found = false
        try {
            val text = app.get("https://rumble.com/embedJS/u3/?request=video&v=$id",
                referer = "https://rumble.com/").text
            val json = tryParseJson<Map<String, Any?>>(text) ?: throw ErrorLoadingException("bad json")
            val ua = json["ua"] as? Map<*, *> ?: throw ErrorLoadingException("no ua")
            ua.forEach { (qKey, v) ->
                val q = qKey.toString().toIntOrNull() ?: return@forEach
                val streamUrl = (v as? List<*>)?.firstOrNull()?.toString()
                    ?: (v as? String)?.trim()
                if (streamUrl.isNullOrBlank()) return@forEach
                val quality = when (q) {
                    1080 -> Qualities.P1080
                    720 -> Qualities.P720
                    480 -> Qualities.P480
                    360 -> Qualities.P360
                    240 -> Qualities.P240
                    else -> Qualities.Unknown
                }
                callback(
                    newExtractorLink("Rumble", "Rumble ${qKey}p".trim(), streamUrl) {
                        this.quality = quality.value
                        this.type = if (streamUrl.endsWith(".m3u8")) ExtractorLinkType.M3U8
                        else ExtractorLinkType.VIDEO
                        this.headers = mapOf("Referer" to "https://rumble.com/")
                    }
                )
                found = true
            }
        } catch (_: Exception) { }

        if (!found) {
            try {
                val html = app.get("https://rumble.com/embed/$id/",
                    referer = "https://rumble.com/").text
                val m3u8 = Regex("""https:\\/?/?rumble\.com\\/?/hls-vod\\/?/[a-zA-Z0-9-]+\\/?/playlist\.m3u8""")
                    .find(html)?.value
                    ?.replace("\\/", "/")
                if (!m3u8.isNullOrBlank()) {
                    val links = M3u8Helper.generateM3u8("Rumble", m3u8, null,
                        mapOf("Referer" to "https://rumble.com/"))
                    if (links.isNotEmpty()) {
                        links.forEach { callback(it) }
                        found = true
                    } else {
                        callback(newExtractorLink("Rumble", "Rumble (hls)", m3u8) {
                            this.type = ExtractorLinkType.M3U8
                            this.headers = mapOf("Referer" to "https://rumble.com/")
                        })
                        found = true
                    }
                }
            } catch (_: Exception) { }
        }
        return found
    }

    /** Ok.ru mirror: parse data-options JSON (flashvars.metadata.videos) */
    private suspend fun extractOkru(url: String, callback: (ExtractorLink) -> Unit): Boolean {
        try {
            val html = app.get(url, referer = mainUrl).text
            val opts = Regex("""data-options=["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
                ?: return false
            val jsonStr = opts.replace("&quot;", "\"")
            val root = tryParseJson<Map<String, Any?>>(jsonStr) ?: return false
            val flashvars = root["flashvars"] as? Map<*, *> ?: return false
            val metadataRaw = flashvars["metadata"]
            val metadata = (metadataRaw as? Map<*, *>)
                ?: (metadataRaw as? String)?.let { tryParseJson<Map<String, Any?>>(it) }
                ?: return false
            val videos = metadata["videos"] as? List<*> ?: return false
            var found = false
            videos.forEach { v ->
                val map = v as? Map<*, *> ?: return@forEach
                val videoUrl = map["url"]?.toString() ?: return@forEach
                if (!videoUrl.startsWith("http")) return@forEach
                val qualityName = map["name"]?.toString() ?: "SD"
                val quality = when (qualityName.lowercase()) {
                    "full" -> Qualities.P1080.value
                    "hd" -> Qualities.P720.value
                    "sd" -> Qualities.P480.value
                    "low" -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                callback(
                    newExtractorLink("Okru", "Okru ${qualityName}", videoUrl) {
                        this.quality = quality
                        this.type = ExtractorLinkType.VIDEO
                        this.referer = url
                    }
                )
                found = true
            }
            return found
        } catch (_: Exception) { return false }
    }

    /** VidHide-family mirrors: unpack packed/eval JS then find m3u8 */
    private suspend fun extractPackedVidHide(url: String, callback: (ExtractorLink) -> Unit): Boolean {
        try {
            val html = app.get(url, referer = mainUrl).text

            // Direct m3u8 in raw page first
            var m3u8Url = Regex("""['"]file['"]\s*:\s*['"]((?:[^'"]|\\.)*+)['"]""")
                .find(html)?.groupValues?.getOrNull(1)
                ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(html)?.value

            if (m3u8Url.isNullOrBlank()) {
                val packed = Regex(
                    """eval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*d\s*\)\s*\{[\s\S]*?\}\s*\(\s*'((?:[^'\\]|\\.)*+)'\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*'([^']+)'\s*\.split\s*\(\s*'\|\s*'\s*\)\s*\)""",
                    RegexOption.IGNORE_CASE
                ).find(html) ?: return false

                val encoded = packed.groupValues[1]
                val radix = packed.groupValues[2].toIntOrNull() ?: return false
                val count = packed.groupValues[3].toIntOrNull() ?: return false
                val dictionary = packed.groupValues[4].split("|")

                var result = encoded
                for (i in (count - 1) downTo 0) {
                    val replacement = dictionary.getOrNull(i)
                    if (!replacement.isNullOrEmpty()) {
                        val word = i.toString(radix)
                        result = result.replace(Regex("\\b" + Regex.escape(word) + "\\b"), replacement)
                    }
                }
                m3u8Url = Regex("""['"]file['"]\s*:\s*['"]((?:[^'"]|\\.)*+)['"]""")
                    .find(result)?.groupValues?.getOrNull(1)
                    ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(result)?.value
            }
            if (m3u8Url.isNullOrBlank()) return false

            val links = M3u8Helper.generateM3u8(
                source = "VidHide",
                streamUrl = m3u8Url,
                referer = url,
                headers = mapOf("Referer" to url)
            )
            if (links.isNotEmpty()) {
                links.forEach { callback(it) }
            } else {
                callback(newExtractorLink("VidHide", "VidHide", m3u8Url) {
                    this.referer = url
                    this.type = ExtractorLinkType.M3U8
                })
            }
            return true
        } catch (_: Exception) { return false }
    }

    /** Dailymotion mirror (via nunadrama/geo.dailymotion alias) */
    private suspend fun extractDailymotion(videoId: String, callback: (ExtractorLink) -> Unit): Boolean {
        try {
            val json = tryParseJson<Map<String, Any?>>(app.get(
                "https://api.dailymotion.com/video/$videoId?fields=title,id&limit=1",
                referer = mainUrl).text) ?: throw ErrorLoadingException("dm json")
            val realId = json["id"]?.toString()?.ifBlank { videoId } ?: videoId

            var found = false
            listOf("720" to Qualities.P720, "480" to Qualities.P480).forEach { (q, quality) ->
                val qJson = tryParseJson<Map<String, Any?>>(app.get(
                    "https://api.dailymotion.com/video/$realId?url=$q&fields=url_$q",
                    referer = mainUrl).text) ?: return@forEach
                val streamUrl = qJson["url_$q"]?.toString()?.trim()
                if (streamUrl.isNullOrBlank()) return@forEach
                callback(
                    newExtractorLink("Dailymotion", "Dailymotion ${q}p", streamUrl) {
                        this.quality = quality.value
                        this.type = if (streamUrl.endsWith(".m3u8")) ExtractorLinkType.M3U8
                        else ExtractorLinkType.VIDEO
                        this.headers = mapOf("Referer" to "https://www.dailymotion.com/")
                    }
                )
                found = true
            }
            return found
        } catch (_: Exception) { return false }
    }
}
