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
    // Gambar anichin.moe hanya bisa diakses dengan Referer + browser UA (hotlink protection)
    private val imgHeaders = mapOf(
        "Referer" to "https://anichin.moe/",
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0 Safari/537.36"
    )

    // Cloudflare anichin.moe mem-filter UA: request non-browser (curl/okhttp) dapat
    // halaman "Attention Required" tanpa konten. Pakai browser UA + Referer utk semua fetch HTML.
    private val pageHeaders = mapOf(
        "Referer" to "https://anichin.moe/",
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0 Safari/537.36"
    )

    override var mainUrl = "https://anichin.moe"
    override var name = "Anichin"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "$mainUrl/anime?order=update" to "Terbaru",
        "$mainUrl/anime?order=latest" to "Baru Ditambahkan",
        "$mainUrl/anime?order=popular" to "Populer",
        "$mainUrl/anime?order=rating" to "Rating Tertinggi",
        "$mainUrl/anime?status=ongoing" to "Ongoing",
        "$mainUrl/anime?status=completed" to "Tamat",
        "$mainUrl/anime?type=movie" to "Movie"
    )

    // ---------- List & Search ----------

    private fun parseCards(doc: Document): List<SearchResponse> {
        val seen = HashSet<String>()
        val out = mutableListOf<SearchResponse>()

        doc.select("div.listupd article.bs").forEach { item ->
            val a = item.selectFirst(".bsx > a") ?: item.selectFirst("a[itemprop=url]")
                ?: return@forEach
            val url = fixUrl(a.attr("href")).trim()
            if (url.isEmpty() || !seen.add(url)) return@forEach

            val t1 = a.attr("title").trim()
            val title = if (t1.isNotEmpty()) t1 else (item.selectFirst(".tt")?.ownText()?.trim() ?: "")
            if (title.isEmpty()) return@forEach

            var poster: String? = null
            val img = item.selectFirst(".limit img")
            if (img != null) {
                val srcAttr = img.attr("src")
                val finalSrc = if (srcAttr.isNotEmpty()) srcAttr else img.attr("data-src")
                if (finalSrc.isNotEmpty()) poster = fixUrl(finalSrc.trim())
            }

            val typeText = item.selectFirst(".typez")?.text()?.trim()
            val tvType = if (typeText.equals("Movie", true)) TvType.AnimeMovie else TvType.Anime

            out += newAnimeSearchResponse(title, url, tvType) {
                this.posterUrl = poster
                this.posterHeaders = imgHeaders
            }
        }
        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // KMP MainPageRequest: url ada di `data`. Paginasi pakai query param ?page=N.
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
        val doc = app.get("$mainUrl/?s=${java.net.URLEncoder.encode(query, "UTF-8")}", headers = pageHeaders).document
        return parseCards(doc)
    }

    // ---------- Load (series / episode page) ----------

    private fun parseEpisodes(doc: Document): List<Episode> {
        val out = mutableListOf<Episode>()
        doc.select(".eplister ul li a").forEach { a ->
            val href = fixUrl(a.attr("href")).trim()
            if (href.isEmpty()) return@forEach
            val numText = a.selectFirst(".epl-num")?.text()?.trim() ?: ""
            val titleText = a.selectFirst(".epl-title")?.text()?.trim() ?: ""
            val dateText = a.selectFirst(".epl-date")?.text()?.trim()
            val num = numText.toIntOrNull()
            val cleanTitle = titleText.replace(Regex("Subtitle Indonesia\\b"), "").trim()

            // Situs sesekali salah ketik epl-num (mis. episode 12 diberi label "06");
            // angka di judul lebih tepercaya bila bertentangan. Angka desimal
            // (mis. 8.5) tak muat di field Int, jadi tetap episode 0 agar id
            // dedup V5 tidak bertabrakan, dan namanya diberi label eksplisit.
            val titleNum = Regex("""Episode\s*(\d+(?:\.\d+)?)""").find(cleanTitle)
                ?.groupValues?.getOrNull(1)
            val finalNum = titleNum?.takeIf { it.toIntOrNull() != num }?.toIntOrNull() ?: num

            out += newEpisode(href) {
                this.episode = finalNum ?: 0
                this.name = when {
                    finalNum != null -> "Episode $finalNum"
                    titleNum != null -> "Episode $titleNum"
                    cleanTitle.isNotEmpty() -> cleanTitle
                    numText.isNotEmpty() -> numText
                    else -> "Special"
                }
                if (!dateText.isNullOrBlank()) addDate(dateText, "MMMM d, yyyy")
            }
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse {
        val fullUrl = fixUrl(url)
        val doc = app.get(fullUrl, headers = pageHeaders).document

        // Episode pages link back to the series ("Semua Episode")
        val seriesHref = doc.selectFirst(".naveps a[aria-label='Semua Episode']")
            ?.attr("href")?.let { fixUrl(it) }
        val seriesDoc = if (seriesHref != null && seriesHref != fullUrl) {
            runCatching { app.get(seriesHref, headers = pageHeaders).document }.getOrNull() ?: doc
        } else doc

        val t1 = seriesDoc.selectFirst(".infox h1.entry-title")?.text()?.trim()
        val t2 = doc.selectFirst(".infolimit h2[itemprop='partOfSeries']")?.text()?.trim()
        val t3 = doc.selectFirst("h1.entry-title")?.text()?.trim()
        val title = if (!t1.isNullOrEmpty()) t1 else if (!t2.isNullOrEmpty()) t2 else t3
            ?: throw ErrorLoadingException("Title tidak ditemukan")

        var poster: String? = null
        val img = seriesDoc.selectFirst(".thumbook img, .thumb img")
        if (img != null) {
            val srcAttr = img.attr("src")
            val finalSrc = if (srcAttr.isNotEmpty()) srcAttr else img.attr("data-src")
            if (finalSrc.isNotEmpty()) poster = fixUrl(finalSrc.trim())
        }
        if (poster == null) {
            poster = seriesDoc.selectFirst("meta[property='og:image']")?.attr("content")
                ?.let { fixUrl(it) }
        }

        val s1 = seriesDoc.selectFirst(".bixbox.synp .entry-content")?.text()?.trim()
        val s2 = seriesDoc.selectFirst(".entry-content")?.text()?.trim()
        val synopsis = if (!s1.isNullOrEmpty()) s1 else s2?.takeIf { it.isNotEmpty() }

        val tags = seriesDoc.select(".genxed a")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }
            .distinct()

        val statusText = seriesDoc.selectFirst(".spe span:contains(Status)")?.text()?.trim() ?: ""
        val status = when {
            statusText.contains("Ongoing", true) -> ShowStatus.Ongoing
            statusText.contains("Completed", true) -> ShowStatus.Completed
            else -> null
        }

        val yearText = seriesDoc.selectFirst(".spe span:contains(Tanggal rilis)")?.text() ?: ""
        val year = Regex("""\b(19|20)\d{2}\b""").find(yearText)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()

        val studioRaw = seriesDoc.selectFirst(".spe span:contains(Studio)")?.ownText()
        val studio = studioRaw?.replace("Studio:", "")?.trim()?.takeIf { it.isNotEmpty() }

        val typeRaw = seriesDoc.selectFirst(".spe span:contains(Tipe)")?.ownText()
        val typeText = typeRaw?.replace("Tipe:", "")?.trim()
        val tvType = if (typeText?.contains("Movie", true) == true) TvType.AnimeMovie else TvType.Anime

        // Site lists episodes newest-first; reverse to chronological
        val episodes = parseEpisodes(seriesDoc).reversed()

        val allTags = if (studio != null) tags + studio else tags

        return newAnimeLoadResponse(title, fullUrl, tvType) {
            this.posterUrl = poster
            this.posterHeaders = imgHeaders
            plot = synopsis
            showStatus = status
            this.year = year
            this.tags = allTags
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
            val m = Regex("""src=["']?([^"'>\s]+)""", RegexOption.IGNORE_CASE).find(decoded)
                ?: Regex("""https?://[^\s"'<>]+""").find(decoded)
            m?.groupValues?.getOrNull(1)?.trim() ?: m?.value
        } catch (_: Exception) { null }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(fixUrl(data), headers = pageHeaders).document
        val sources = mutableListOf<String>()

        doc.select("#pembed iframe[src], .player-embed iframe[src], #embed_holder iframe[src]")
            .forEach { iframe ->
                val src = iframe.attr("src").trim()
                if (src.isNotEmpty()) sources += src
            }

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
    ): Boolean {
        return try {
            when {
                src.contains("rumble.com/embed") || src.contains("rumble.com/#!/") ->
                    extractRumble(src, callback)

                src.contains("ok.ru") ->
                    extractOkru(src, callback)

                src.contains("morencius.com") || src.contains("vidhide") ||
                src.contains("minochinos.com") || src.contains("bingezove.com") ||
                src.contains("vidara.to") ->
                    extractPackedVidHide(src, callback)

                src.contains("streamruby") || src.contains("nuvorel") ||
                src.contains("rubyvidhub") || src.contains("streamwish") ->
                    extractStreamruby(src, callback)

                src.contains("player.nunadrama.sbs") || src.contains("geo.dailymotion.com") -> {
                    val videoId = Regex("""video=([a-zA-Z0-9]+)""").find(src)
                        ?.groupValues?.getOrNull(1)
                    if (videoId == null) false
                    else extractDailymotion(videoId, callback)
                }

                else -> {
                    loadExtractor(src, data, subtitleCallback, callback)
                    true
                }
            }
        } catch (_: Exception) {
            false
        }
    }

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
            // u3 bisa flat ({"720": [url]}) atau per-tier ({"tar": {"720": {"url": ...}}});
            // tier "audio" di-skip karena hanya stream audio, bukan video.
            ua.forEach { (tierKey, tierVal) ->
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
                        newExtractorLink("Rumble", "Rumble ${qInt?.let { "$it p" } ?: qKey}", streamUrl) {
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
                    referer = "https://rumble.com/").text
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
                        callback(newExtractorLink("Rumble", "Rumble (hls)", m3u8) {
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
     * sumber, player menurunkan kualitas otomatis saat jaringan lambat — varian
     * mp4 individual kadang hanya rendition "mobile" yang bisa diakses.
     * Varian mp4 progresif (metadata.videos) dipakai sebagai fallback.
     */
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
                        newExtractorLink("Okru", "Okru ${qualityName}", videoUrl) {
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
     * Streamruby-family mirrors (nuvorel, rubyvidhub, streamwish, streamruby):
     * m3u8 tertanam di halaman embed; CDN-nya memblokir IP datacenter (403),
     * tapi dari IP residensial biasanya bisa.
     */
    private suspend fun extractStreamruby(url: String, callback: (ExtractorLink) -> Unit): Boolean {
        return try {
            val html = app.get(url, referer = mainUrl).text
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
                callback(newExtractorLink("Streamruby", "Streamruby", m3u8) {
                    this.type = ExtractorLinkType.M3U8
                    this.referer = url
                    this.headers = mapOf("Referer" to url)
                })
            }
            true
        } catch (_: Exception) { false }
    }

    /** VidHide-family mirrors: unpack packed/eval JS then find m3u8 */
    private suspend fun extractPackedVidHide(url: String, callback: (ExtractorLink) -> Unit): Boolean {
        try {
            val html = app.get(url, referer = mainUrl).text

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

    /**
     * Dailymotion mirror (via nunadrama/geo.dailymotion alias). API lama
     * api.dailymotion.com?fields=url_720 sudah mati; sekarang pakai metadata player
     * (master playlist m3u8 di cdndirector) yang di-load langsung oleh player.
     */
    private suspend fun extractDailymotion(videoId: String, callback: (ExtractorLink) -> Unit): Boolean {
        return try {
            val json = tryParseJson<Map<String, Any?>>(app.get(
                "https://www.dailymotion.com/player/metadata/video/$videoId",
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0 Safari/537.36",
                    "Referer" to "https://www.dailymotion.com/"
                )).text
            ) ?: return false
            val qualities = json["qualities"] as? Map<*, *> ?: return false
            var found = false
            qualities.values.forEach { rawList ->
                val list = rawList as? List<*> ?: return@forEach
                list.forEach { item ->
                    val m = item as? Map<*, *> ?: return@forEach
                    val streamUrl = m["url"]?.toString()?.trim()
                    if (streamUrl.isNullOrEmpty() || !streamUrl.startsWith("http")) return@forEach
                    callback(newExtractorLink("Dailymotion", "Dailymotion", streamUrl) {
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
