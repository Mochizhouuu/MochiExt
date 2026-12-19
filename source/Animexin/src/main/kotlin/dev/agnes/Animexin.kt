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

/**
 * Ekstensi CloudStream 3 untuk AnimeXin (app.animexin.ch) - donghua/anime China Sub Indo.
 * Server per episode dipilih via query param `?s=N` (Dailymotion, Rumble, Ok.ru, dst).
 */
class Animexin : MainAPI() {
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0 Safari/537.36"
    private val pageHeaders = mapOf("User-Agent" to ua)

    override var mainUrl = "https://app.animexin.ch"
    override var name = "AnimeXin"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "$mainUrl/donghua?sort=latest" to "Donghua Terbaru",
        "$mainUrl/donghua?sort=popular" to "Donghua Populer",
        "$mainUrl/donghua?sort=rating" to "Rating Tertinggi",
        "$mainUrl/donghua?type=Movie" to "Movie",
        "$mainUrl/jadwal" to "Jadwal"
    )

    // ---------- List & Search ----------

    private fun parseCards(doc: Document): List<SearchResponse> {
        val seen = HashSet<String>()
        val out = mutableListOf<SearchResponse>()

        doc.select("article.ax-card").forEach { card ->
            val a = card.selectFirst("a.ax-poster") ?: return@forEach
            val url = fixUrl(a.attr("href")).trim()
            if (url.isEmpty() || !seen.add(url)) return@forEach

            val title = card.selectFirst("h3.ax-poster-title a")?.text()?.trim()
                ?.ifEmpty { a.attr("aria-label").substringBefore(",").trim() } ?: ""
            if (title.isEmpty()) return@forEach

            var poster: String? = null
            val img = card.selectFirst(".ax-poster img")
            if (img != null) {
                val src = img.attr("src")
                if (src.isNotEmpty()) poster = fixUrl(src)
            }

            val typeBadge = card.selectFirst(".ax-poster__badges--top .ax-badge")?.text()?.trim()
            val tvType = if (typeBadge.equals("Movie", true)) TvType.AnimeMovie else TvType.Anime

            out += newAnimeSearchResponse(title, url, tvType) {
                this.posterUrl = poster
            }
        }
        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data
        val url = if (page > 1) {
            val i = base.indexOf('?')
            val path = if (i == -1) base else base.substring(0, i)
            val query = if (i == -1) "" else base.substring(i + 1)
            val q = if (query.isEmpty()) "page=$page" else "$query&page=$page"
            "$path?$q"
        } else base

        val doc = app.get(url, headers = pageHeaders).document
        return newHomePageResponse(request.name, parseCards(doc))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get(
            "$mainUrl/search?q=${java.net.URLEncoder.encode(query, "UTF-8")}",
            headers = pageHeaders
        ).document
        return parseCards(doc)
    }

    // ---------- Load (halaman detail /donghua/<slug>) ----------

    override suspend fun load(url: String): LoadResponse {
        val fullUrl = fixUrl(url)
        val doc = app.get(fullUrl, headers = pageHeaders).document

        val ld = doc.select("script[type='application/ld+json']").mapNotNull { script ->
            runCatching { tryParseJson<Map<String, Any?>>(script.data()) }.getOrNull()
        }.firstOrNull {
            it["numberOfEpisodes"] != null || it["@type"]?.toString() == "TVSeries"
        }

        val title = ld?.get("name")?.toString()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("h1.ax-h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Title tidak ditemukan")

        var poster = ld?.get("image")?.toString()?.takeIf { it.startsWith("http") }
        if (poster == null) {
            poster = doc.selectFirst("meta[property='og:image']")?.attr("content")
                ?.let { fixUrl(it) }
        }

        val epCount = (ld?.get("numberOfEpisodes") as? Number)?.toInt()
        val year = Regex("""\b(19|20)\d{2}\b""").find(ld?.get("startDate")?.toString() ?: "")
            ?.value?.toIntOrNull()

        val status = when {
            doc.selectFirst(".ax-facts .ax-badge--status-ongoing") != null -> ShowStatus.Ongoing
            doc.selectFirst(".ax-facts .ax-badge--status-completed") != null -> ShowStatus.Completed
            else -> null
        }

        val ratingVal = Regex("""([0-9]+(?:[.,][0-9]+)?)""")
            .find(doc.selectFirst(".ax-rating")?.text() ?: "")
            ?.value?.replace(',', '.')?.toDoubleOrNull()

        val synopsis = doc.selectFirst("header")?.select("p")
            ?.map { it.text().trim() }
            ?.filter { it.length > 60 }
            ?.maxByOrNull { it.length }
            ?: ld?.get("description")?.toString()

        val tags = doc.select(".ax-chips a")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }
            .distinct()

        // Daftar episode (a.ax-ep) dikelompokkan per range di HTML; datanya flat.
        var episodes = doc.select("a.ax-ep").mapNotNull { a ->
            val href = fixUrl(a.attr("href")).trim()
            if (href.isEmpty()) return@mapNotNull null
            val epRaw = a.attr("data-ep").trim()
            val epNum = epRaw.toIntOrNull()
            newEpisode(href) {
                // 0 utk entry tanpa data-ep / desimal: hindari tabrakan id dedup di CloudStream V5
                this.episode = epNum ?: 0
                this.name = when {
                    epCount == 1 -> "Movie"
                    epNum != null -> "Episode $epNum"
                    epRaw.isNotEmpty() -> "Episode $epRaw"
                    else -> "Episode"
                }
            }
        }.sortedBy { it.episode }

        // Fallback: sintesis dari data-base + jumlah episode (untuk kasus daftar kosong)
        if (episodes.isEmpty() && epCount != null && epCount > 0) {
            val base = doc.selectFirst("#axWatchNow")?.attr("data-base")
            if (base != null) {
                episodes = (1..epCount).map { n ->
                    newEpisode("$base$n") {
                        this.episode = n
                        this.name = if (epCount == 1) "Movie" else "Episode $n"
                    }
                }
            }
        }

        val tvType = if (epCount == 1) TvType.AnimeMovie else TvType.Anime

        return newAnimeLoadResponse(title, fullUrl, tvType) {
            this.posterUrl = poster
            plot = synopsis
            showStatus = status
            this.year = year
            this.score = ratingVal?.let { Score.from10(it) }
            this.tags = tags
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    // ---------- Stream extraction ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val base = fixUrl(data).substringBefore('?')
        val doc0 = app.get(base, headers = pageHeaders).document

        // Chip server: <a class="ax-chip-btn" href="?s=N&lang=id#player">Label</a>
        val chips = doc0.select("a.ax-chip-btn")
            .mapNotNull { a ->
                val m = Regex("""s=(\d+)""").find(a.attr("href")) ?: return@mapNotNull null
                m.groupValues[1] to a.text().trim()
            }
            .distinctBy { it.first }

        val currentS = doc0.selectFirst("a.ax-chip-btn.is-current")
            ?.let { Regex("""s=(\d+)""").find(it.attr("href"))?.groupValues?.getOrNull(1) }

        var found = false
        val seenSrc = HashSet<String>()

        // Server default = iframe di halaman dasar
        doc0.selectFirst(".ax-player iframe[src]")?.attr("src")?.trim()?.let { src ->
            if (src.isNotEmpty() && seenSrc.add(src)) {
                val label = chips.firstOrNull { it.first == currentS }?.second ?: "Server Default"
                found = resolveStream(src, label.ifEmpty { "Server Default" }, base, subtitleCallback, callback) || found
            }
        }

        // Server lain lewat ?s=N
        for ((s, labelText) in chips) {
            if (s == currentS) continue
            val label = labelText.ifEmpty { "Server $s" }
            runCatching {
                val docS = app.get("$base?s=$s", headers = pageHeaders).document
                docS.selectFirst(".ax-player iframe[src]")?.attr("src")?.trim()?.let { src ->
                    if (src.isNotEmpty() && seenSrc.add(src)) {
                        found = resolveStream(src, label, base, subtitleCallback, callback) || found
                    }
                }
            }
        }
        return found
    }

    private suspend fun resolveStream(
        src: String,
        label: String,
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            when {
                src.contains("rumble.com/embed") || src.contains("rumble.com/#!/") ->
                    extractRumble(src, label, callback)

                src.contains("dailymotion.com") ->
                    extractDailymotion(src, label, callback)

                src.contains("ok.ru") ->
                    extractOkru(src, label, callback)

                src.contains("streamruby") || src.contains("nuvorel") ||
                src.contains("rubyvidhub") || src.contains("streamwish") ->
                    extractStreamruby(src, label, callback)

                else -> {
                    // Server "Dood" (my3cloud) & lainnya: serahkan ke extractor bawaan CS3
                    loadExtractor(src, data, subtitleCallback, callback)
                    true
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Rumble: multi-quality via embedJS API, fallback hls-vod playlist */
    private suspend fun extractRumble(url: String, label: String, callback: (ExtractorLink) -> Unit): Boolean {
        val id = Regex("""rumble\.com/(?:embed/|#!/)([a-zA-Z0-9]+)""")
            .find(url)?.groupValues?.getOrNull(1) ?: return false

        var found = false
        try {
            val text = app.get("https://rumble.com/embedJS/u3/?request=video&v=$id",
                headers = mapOf("User-Agent" to ua, "Referer" to "https://rumble.com/")).text
            val json = tryParseJson<Map<String, Any?>>(text) ?: throw ErrorLoadingException("bad json")
            val uaMap = json["ua"] as? Map<*, *> ?: throw ErrorLoadingException("no ua")
            // u3 bisa flat ({"720": [url]}) atau per-tier ({"tar": {"720": {"url": ...}}});
            // tier "audio" di-skip karena hanya stream audio, bukan video.
            uaMap.forEach { (tierKey, tierVal) ->
                if (tierKey.toString().equals("audio", ignoreCase = true)) return@forEach
                val entries = when (tierVal) {
                    is Map<*, *> -> tierVal
                    else -> mapOf(tierKey to tierVal)
                }
                entries.forEach { (qKey, qVal) ->
                    val streamUrl = when (qVal) {
                        is List<*> -> qVal.firstOrNull()?.toString()
                        is Map<*, *> -> qVal["url"]?.toString()
                        else -> qVal?.toString()
                    }?.takeIf { it.isNotBlank() } ?: return@forEach
                    val qInt = qKey.toString().toIntOrNull()
                    val qual = when (qInt) {
                        1080 -> Qualities.P1080
                        720 -> Qualities.P720
                        480 -> Qualities.P480
                        360 -> Qualities.P360
                        240 -> Qualities.P240
                        else -> Qualities.Unknown
                    }
                    callback(
                        newExtractorLink("Rumble", "$label ${qInt?.let { "$it p" } ?: qKey}", streamUrl) {
                            this.quality = qual.value
                            this.type = if (streamUrl.endsWith(".m3u8")) ExtractorLinkType.M3U8
                            else ExtractorLinkType.VIDEO
                            this.headers = mapOf("Referer" to "https://rumble.com/")
                        }
                    )
                    found = true
                }
            }
        } catch (_: Exception) { }

        if (!found) {
            try {
                val html = app.get("https://rumble.com/embed/$id/",
                    headers = mapOf("User-Agent" to ua, "Referer" to "https://rumble.com/")).text
                // Rumble kini menyajikan URL hls-vod ganda-escaped di halamannya
                // (bukan lagi bentuk tunggal), jadi cukup ambil id vod alfanumeriknya
                // lalu susun URL playlist kanonik.
                val vodId = Regex("""hls-vod[\\/]+([a-zA-Z0-9-]+)""")
                    .find(html)?.groupValues?.getOrNull(1)
                val m3u8 = vodId?.let { "https://rumble.com/hls-vod/$it/playlist.m3u8" }
                if (!m3u8.isNullOrBlank()) {
                    val links = M3u8Helper.generateM3u8(
                        source = "Rumble",
                        streamUrl = m3u8,
                        referer = "https://rumble.com/",
                        headers = mapOf("Referer" to "https://rumble.com/")
                    )
                    if (links.isNotEmpty()) {
                        links.forEach { callback(it) }
                    } else {
                        callback(newExtractorLink("Rumble", "$label (hls)", m3u8) {
                            this.type = ExtractorLinkType.M3U8
                            this.headers = mapOf("Referer" to "https://rumble.com/")
                        })
                    }
                    found = true
                }
            } catch (_: Exception) { }
        }
        return found
    }

    /**
     * Ok.ru mirror: parse data-options JSON (flashvars.metadata).
     * Utamakan manifest HLS adaptif (hlsManifestUrl): semua kualitas dalam satu
     * sumber, player menurunkan kualitas otomatis saat jaringan lambat.
     * Varian mp4 progresif (metadata.videos) dipakai sebagai fallback.
     */
    private suspend fun extractOkru(url: String, label: String, callback: (ExtractorLink) -> Unit): Boolean {
        try {
            val html = app.get(url, headers = mapOf("User-Agent" to ua, "Referer" to "https://app.animexin.ch/")).text
            val opts = Regex("""data-options=["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
                ?: return false
            val root = tryParseJson<Map<String, Any?>>(opts.replace("&quot;", "\"")) ?: return false
            val flashvars = root["flashvars"] as? Map<*, *> ?: return false
            val metadataRaw = flashvars["metadata"]
            val metadata = (metadataRaw as? Map<*, *>)
                ?: (metadataRaw as? String)?.let { tryParseJson<Map<String, Any?>>(it) }
                ?: return false

            var found = false
            val hlsUrl = metadata["hlsManifestUrl"]?.toString()?.takeIf { it.startsWith("http") }
            if (!hlsUrl.isNullOrBlank()) {
                val links = M3u8Helper.generateM3u8(
                    source = "Okru",
                    streamUrl = hlsUrl,
                    referer = url,
                    headers = mapOf("Referer" to url)
                )
                if (links.isNotEmpty()) {
                    links.forEach { callback(it) }
                    found = true
                }
            }

            // Fallback: varian mp4 progresif dari metadata.videos
            if (!found) {
                val videos = metadata["videos"] as? List<*>
                videos?.forEach { v ->
                    val map = v as? Map<*, *> ?: return@forEach
                    val videoUrl = map["url"]?.toString() ?: return@forEach
                    if (!videoUrl.startsWith("http")) return@forEach
                    val qualityName = map["name"]?.toString() ?: "SD"
                    val quality = when (qualityName.lowercase()) {
                        "full" -> Qualities.P1080.value
                        "hd" -> Qualities.P720.value
                        "sd" -> Qualities.P480.value
                        "low" -> Qualities.P360.value
                        "lowest", "mobile" -> Qualities.P240.value
                        else -> Qualities.Unknown.value
                    }
                    callback(
                        newExtractorLink("Okru", "$label ($qualityName)", videoUrl) {
                            this.quality = quality
                            this.type = ExtractorLinkType.VIDEO
                            this.referer = url
                        }
                    )
                    found = true
                }
            }
            return found
        } catch (_: Exception) { return false }
    }

    /**
     * Streamruby-family mirrors (streamwish, nuvorel, rubyvidhub, streamruby):
     * m3u8 tertanam di halaman embed; CDN-nya memblokir IP datacenter (403),
     * tapi dari IP residensial biasanya bisa.
     */
    private suspend fun extractStreamruby(url: String, label: String, callback: (ExtractorLink) -> Unit): Boolean {
        return try {
            val html = app.get(url, headers = mapOf("User-Agent" to ua, "Referer" to "https://app.animexin.ch/")).text
            val m3u8 = Regex("""https?://[^"'\s<>]+?\.m3u8[^"'\s<>]*""").find(html)?.value
                ?: return false
            val links = M3u8Helper.generateM3u8(
                source = "Streamruby",
                streamUrl = m3u8,
                referer = url,
                headers = mapOf("Referer" to url)
            )
            if (links.isNotEmpty()) {
                links.forEach { callback(it) }
            } else {
                callback(newExtractorLink("Streamruby", "$label (hls)", m3u8) {
                    this.type = ExtractorLinkType.M3U8
                    this.referer = url
                    this.headers = mapOf("Referer" to url)
                })
            }
            true
        } catch (_: Exception) { false }
    }

    /**
     * Dailymotion: ambil video id dari URL iframe (geo.dailymotion?video=ID atau
     * www.dailymotion.com/embed/video/ID), lalu ambil metadata player yang berisi
     * master playlist m3u8 di cdndirector. Playlist master multi-kualitas di-load
     * langsung oleh player (tanpa M3u8Helper) agar tidak gagal saat prefetch.
     */
    private suspend fun extractDailymotion(iframeUrl: String, label: String, callback: (ExtractorLink) -> Unit): Boolean {
        val vid = Regex("""video=([A-Za-z0-9]+)""").find(iframeUrl)?.groupValues?.getOrNull(1)
            ?: Regex("""/embed/video/([A-Za-z0-9]+)""").find(iframeUrl)?.groupValues?.getOrNull(1)
            ?: Regex("""/video/([A-Za-z0-9]+)""").find(iframeUrl)?.groupValues?.getOrNull(1)
            ?: return false
        return try {
            val json = tryParseJson<Map<String, Any?>>(app.get(
                "https://www.dailymotion.com/player/metadata/video/$vid",
                headers = mapOf("User-Agent" to ua, "Referer" to "https://www.dailymotion.com/")).text
            ) ?: return false
            val qualities = json["qualities"] as? Map<*, *> ?: return false
            var found = false
            qualities.values.forEach { rawList ->
                val list = rawList as? List<*> ?: return@forEach
                list.forEach { item ->
                    val m = item as? Map<*, *> ?: return@forEach
                    val streamUrl = m["url"]?.toString()?.trim()
                    if (streamUrl.isNullOrEmpty() || !streamUrl.startsWith("http")) return@forEach
                    callback(newExtractorLink("Dailymotion", label, streamUrl) {
                        this.type = ExtractorLinkType.M3U8
                        this.referer = "https://www.dailymotion.com/"
                        this.headers = mapOf("Referer" to "https://www.dailymotion.com/")
                    })
                    found = true
                }
            }
            found
        } catch (_: Exception) {
            false
        }
    }
}
