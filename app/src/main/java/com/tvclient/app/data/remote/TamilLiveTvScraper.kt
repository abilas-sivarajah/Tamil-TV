package com.tvclient.app.data.remote

import com.tvclient.app.data.model.Category
import com.tvclient.app.data.model.Movie
import com.tvclient.app.data.model.MovieListResponse
import com.tvclient.app.data.model.StreamResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Liefert Tamil Live-TV-Sender als direkte HLS-/DASH-Streams:
 * - Kuratierte Senderliste mit mehreren Backup-Mirrors pro Sender
 * - Dynamischer Hintergrund-Abgleich mit den oeffentlichen iptv-org-Listen (tam.m3u & in.m3u),
 *   sodass aktualisierte Stream-URLs (z. B. fuer Sun TV, Zee Tamil, Raj TV) automatisch greifen
 * - Zweistufiger Erreichbarkeits-Check (Master-Playlist UND erste Child-Chunklist), damit
 *   scheinbar erreichbare, aber kaputte Playlists (200 auf Master, 404 auf Chunklist) sofort
 *   erkannt und uebersprungen werden.
 */
object TamilLiveTvScraper {

    const val CATEGORY_LIVE_TV = "live_tv"
    const val PREFIX_LIVE_TV = "live_tv:"

    private val REMOTE_M3U_SOURCES = listOf(
        "https://iptv-org.github.io/iptv/languages/tam.m3u",
        "https://iptv-org.github.io/iptv/countries/in.m3u"
    )

    private const val M3U_SYNC_TTL_MS = 30 * 60 * 1000L
    private const val STREAM_CHECK_TTL_MS = 10 * 60 * 1000L

    private data class LiveChannelDef(
        val key: String,
        val title: String,
        val subtitle: String,
        val streamUrls: List<String>,
        val logoUrl: String,
        val tvgIdPrefix: String? = null,
        val matchKeywords: List<String> = emptyList(),
        val hasSeriesCatchup: Boolean = false
    )

    private val curatedChannels = listOf(
        LiveChannelDef(
            key = "sun_tv_hd",
            title = "Sun TV HD",
            subtitle = "LIVE • 1080p",
            streamUrls = listOf(
                "https://d2px1d6ssc60fw.cloudfront.net/SunTV/SunTV-HDR10-IN-index.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/GNLZZGG002Z0M0Y.png?lock=720x540",
            tvgIdPrefix = "SunTV.in",
            matchKeywords = listOf("sun tv"),
            hasSeriesCatchup = true
        ),
        LiveChannelDef(
            key = "star_vijay",
            title = "Star Vijay",
            subtitle = "LIVE • Entertainment",
            streamUrls = listOf(
                "https://da86m1sqpm3o0.cloudfront.net/28072023/smil:starvijayuk.smil/playlist.m3u8"
            ),
            logoUrl = "https://i.imgur.com/dZtJHAe.png",
            tvgIdPrefix = "StarVijay",
            matchKeywords = listOf("star vijay", "vijay tv"),
            hasSeriesCatchup = true
        ),
        LiveChannelDef(
            key = "zee_tamil_hd",
            title = "Zee Tamil HD",
            subtitle = "LIVE • 720p",
            streamUrls = listOf(
                "https://da86m1sqpm3o0.cloudfront.net/28072023/smil:zeetamil1.smil/playlist.m3u8",
                "https://d2o8pibksxtln6.cloudfront.net/live/media/Zee_Tamil_HD/hls/Zee_Tamil_HD.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/GNLZZGG00233WCL.png?lock=720x540",
            tvgIdPrefix = "ZeeTamil.in",
            matchKeywords = listOf("zee tamil"),
            hasSeriesCatchup = true
        ),
        LiveChannelDef(
            key = "colors_tamil_hd",
            title = "Colors Tamil HD",
            subtitle = "LIVE • 720p",
            streamUrls = listOf(
                "https://da86m1sqpm3o0.cloudfront.net/28072023/smil:colorstamilhd11.smil/playlist.m3u8"
            ),
            logoUrl = "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_COLORS_TAMIL/images/LOGO_HD/image.png",
            tvgIdPrefix = "ColorsTamil.in",
            matchKeywords = listOf("colors tamil")
        ),
        LiveChannelDef(
            key = "kalaignar_tv",
            title = "Kalaignar TV",
            subtitle = "LIVE • Entertainment",
            streamUrls = listOf(
                "https://segment.yuppcdn.net/240122/kalaignartv/playlist.m3u8"
            ),
            logoUrl = "https://ltsk-cdn.s3.eu-west-1.amazonaws.com/jumpstart/Temp_Live/cdn/HLS/Channel/transparentImages/Kalaignar%20TV.png",
            tvgIdPrefix = "KalaignarTV.in",
            matchKeywords = listOf("kalaignar tv")
        ),
        LiveChannelDef(
            key = "polimer_tv_hd",
            title = "Polimer TV HD",
            subtitle = "LIVE • 720p",
            streamUrls = listOf(
                "https://cdn.pishow.tv/ott/live/1241/master.m3u8",
                "https://mumt04.tangotv.in/m18aqlK4POLIMERTV/index.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/s143665_ld_h15_aa.png?lock=720x540",
            tvgIdPrefix = "PolimerTV.in",
            matchKeywords = listOf("polimer tv")
        ),
        LiveChannelDef(
            key = "kalaignar_murasu",
            title = "Kalaignar Murasu",
            subtitle = "LIVE • Filme",
            streamUrls = listOf(
                "https://yuppmedtaorire.akamaized.net/v1/master/a0d007312bfd99c47f76b77ae26b1ccdaae76cb1/murasu_nim_https/050522/murasu/playlist.m3u8",
                "https://segment.yuppcdn.net/050522/murasu/playlist.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/s143561_ld_h15_aa.png?lock=720x540",
            tvgIdPrefix = "KalaignarMurasu.in",
            matchKeywords = listOf("murasu")
        ),
        LiveChannelDef(
            key = "raj_digital_plus",
            title = "Raj Digital Plus",
            subtitle = "LIVE • Filme 1080p",
            streamUrls = listOf(
                "https://livestream.rajtv.tv/hlslive/Admin/px08241087/live/RajTV_Digital_plus/master_1.m3u8"
            ),
            logoUrl = "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_RAJ_DIGITAL_PLUS/images/LOGO_HD/image.png",
            tvgIdPrefix = "RajDigitalPlus.in",
            matchKeywords = listOf("raj digital plus")
        ),
        LiveChannelDef(
            key = "raj_tv_hd",
            title = "Raj TV HD",
            subtitle = "LIVE • 1080p",
            streamUrls = listOf(
                "https://livestream.rajtv.tv/hlslive/Admin/px08241087/live/RAJTV/master_1.m3u8",
                "https://d3qs3d2rkhfqrt.cloudfront.net/out/v1/2839e3d1e0f84a2e821c1708d5fdfdf0/index.m3u8"
            ),
            logoUrl = "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_RAJ_TV/images/LOGO_HD/image.png",
            tvgIdPrefix = "RajTV.in",
            matchKeywords = listOf("raj tv")
        ),
        LiveChannelDef(
            key = "sirippoli_tv",
            title = "Sirippoli TV",
            subtitle = "LIVE • Comedy",
            streamUrls = listOf(
                "https://segment.yuppcdn.net/240122/siripoli/playlist.m3u8",
                "https://yuppmedtaorire.akamaized.net/v1/master/a0d007312bfd99c47f76b77ae26b1ccdaae76cb1/siripoli_nim_https/240122/siripoli/playlist.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/s143791_ld_h9_aa.png?lock=720x540",
            tvgIdPrefix = "SirippoliTV.in",
            matchKeywords = listOf("sirippoli")
        ),
        LiveChannelDef(
            key = "vijay_takkar",
            title = "Star Vijay Takkar",
            subtitle = "LIVE • Musik 1080p",
            streamUrls = listOf(
                "https://tglmp01.akamaized.net/out/v1/c1071012b73f4f189b202e1529e8f802/manifest.mpd"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/s144068_ld_h15_aa.png?lock=720x540",
            tvgIdPrefix = "VijayTakkar",
            matchKeywords = listOf("vijay takkar", "takkar")
        ),
        LiveChannelDef(
            key = "isai_aruvi",
            title = "Isai Aruvi",
            subtitle = "LIVE • Musik",
            streamUrls = listOf(
                "https://segment.yuppcdn.net/140622/isaiaruvi/playlist.m3u8",
                "https://yuppmedtaorire.akamaized.net/v1/master/a0d007312bfd99c47f76b77ae26b1ccdaae76cb1/isaiaruvi_nim_https/140622/isaiaruvi/playlist.m3u8"
            ),
            logoUrl = "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_ISAI_ARUVI/images/LOGO_HD/image.png",
            tvgIdPrefix = "IsaiAruvi.in",
            matchKeywords = listOf("isai aruvi", "isaiaruvi")
        ),
        LiveChannelDef(
            key = "raj_musix",
            title = "Raj Musix Tamil",
            subtitle = "LIVE • Musik 1080p",
            streamUrls = listOf(
                "https://livestream.rajtv.tv/hlslive/Admin/px08241087/live/Raj_Musix/master_1.m3u8"
            ),
            logoUrl = "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_RAJ_MUSIX_TAMIL/images/LOGO_HD/image.png",
            tvgIdPrefix = "RajMusixTamil.in",
            matchKeywords = listOf("raj musix")
        ),
        LiveChannelDef(
            key = "7s_music",
            title = "7S Music",
            subtitle = "LIVE • Musik",
            streamUrls = listOf(
                "https://cdn.pishow.tv/ott/live/1257/master.m3u8"
            ),
            logoUrl = "https://i.imgur.com/zDiIhdN.png",
            tvgIdPrefix = "7SMusic.in",
            matchKeywords = listOf("7s music")
        ),
        LiveChannelDef(
            key = "thanthi_one",
            title = "Thanthi One",
            subtitle = "LIVE • Entertainment",
            streamUrls = listOf(
                "https://mumt07.tangotv.in/zHjX9OFlTHANTHIONE/index.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/s158791_ld_h15_aa.png?lock=720x540",
            tvgIdPrefix = "ThanthiOne.in",
            matchKeywords = listOf("thanthi one")
        ),
        LiveChannelDef(
            key = "vendhar_tv",
            title = "Vendhar TV",
            subtitle = "LIVE • Entertainment",
            streamUrls = listOf(
                "https://mumt04.tangotv.in/m18aqlK4VENDHARTV/index.m3u8"
            ),
            logoUrl = "https://jiotvimages.cdn.jio.com/dare_images/images/Vendhar_TV.png",
            tvgIdPrefix = "VendharTV.in",
            matchKeywords = listOf("vendhar tv")
        ),
        LiveChannelDef(
            key = "vasanth_tv",
            title = "Vasanth TV",
            subtitle = "LIVE • Entertainment",
            streamUrls = listOf(
                "https://mumt04.tangotv.in/m18aqlK4VASANTHTV/index.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/s144068_ld_h15_aa.png?lock=720x540",
            tvgIdPrefix = "VasanthTV.in",
            matchKeywords = listOf("vasanth tv")
        ),
        LiveChannelDef(
            key = "makkal_tv",
            title = "Makkal TV",
            subtitle = "LIVE • Entertainment",
            streamUrls = listOf(
                "https://5k8q87azdy4v-hls-live.wmncdn.net/MAKKAL/271ddf829afeece44d8732757fba1a66.sdp/playlist.m3u8",
                "https://mumt01.tangotv.in/O5aw8Zn3MAKKALTV/index.m3u8"
            ),
            logoUrl = "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_MAKKAL_TV/images/LOGO_HD/image.png",
            tvgIdPrefix = "MakkalTV.in",
            matchKeywords = listOf("makkal tv")
        ),
        LiveChannelDef(
            key = "puthuyugam_tv",
            title = "Puthuyugam TV",
            subtitle = "LIVE • Entertainment",
            streamUrls = listOf(
                "https://mumt04.tangotv.in/m18aqlK4PUTHUYUGAMTV/index.m3u8"
            ),
            logoUrl = "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_PUTHUYUGAM/images/LOGO_HD/image.png",
            tvgIdPrefix = "PuthuyugamTV.in",
            matchKeywords = listOf("puthuyugam")
        ),
        LiveChannelDef(
            key = "peppers_tv",
            title = "Peppers TV",
            subtitle = "LIVE • Entertainment",
            streamUrls = listOf(
                "https://cdn.pishow.tv/ott/live/1383/master.m3u8",
                "https://mumt07.tangotv.in/zHjX9OFlPEPPERS/index.m3u8"
            ),
            logoUrl = "https://jiotvimages.cdn.jio.com/dare_images/images/Peppers_TV.png",
            tvgIdPrefix = "PeppersTV.in",
            matchKeywords = listOf("peppers tv")
        ),
        LiveChannelDef(
            key = "ibc_tamil",
            title = "IBC Tamil HD",
            subtitle = "LIVE • 1080p",
            streamUrls = listOf(
                "https://ibc.massstream.net/IBC/index.m3u8"
            ),
            logoUrl = "https://i.imgur.com/uVt9vBa.png",
            tvgIdPrefix = "IBCTamil",
            matchKeywords = listOf("ibc tamil")
        ),
        LiveChannelDef(
            key = "dd_tamil",
            title = "DD Tamil HD",
            subtitle = "LIVE • 1080p",
            streamUrls = listOf(
                "https://cdn.pishow.tv/ott/live/1737/master.m3u8"
            ),
            logoUrl = "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_DD_TAMIL/images/LOGO_HD/image.png",
            tvgIdPrefix = "DDTamil.in",
            matchKeywords = listOf("dd tamil")
        ),
        LiveChannelDef(
            key = "zee_tamil_news",
            title = "Zee Tamil News",
            subtitle = "LIVE • News 720p",
            streamUrls = listOf(
                "https://dpkvdnzbeen1l.cloudfront.net/index_4.m3u8",
                "https://duw35ict5q7th.cloudfront.net/index_3.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/GNLZZGG00233WCL.png?lock=720x540",
            tvgIdPrefix = "ZeeTamilNews.in",
            matchKeywords = listOf("zee tamil news")
        ),
        LiveChannelDef(
            key = "thanthi_tv",
            title = "Thanthi TV",
            subtitle = "LIVE • News",
            streamUrls = listOf(
                "https://streams.tangotv.in/THANTHITV/ORIGIN/index.m3u8",
                "https://mumt03.tangotv.in/Dsly5z3HTHANTHITV/index.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/s144000_ld_h15_aa.png?lock=720x540",
            tvgIdPrefix = "ThanthiTV.in",
            matchKeywords = listOf("thanthi tv")
        ),
        LiveChannelDef(
            key = "polimer_news",
            title = "Polimer News",
            subtitle = "LIVE • News",
            streamUrls = listOf(
                "https://segment.yuppcdn.net/110322/polimernews/playlist.m3u8",
                "https://cdn.pishow.tv/ott/live/1245/master.m3u8",
                "https://streams.tangotv.in/POLIMERNEWS/ORIGIN/index.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/s143664_ld_h9_aa.png?lock=720x540",
            tvgIdPrefix = "PolimerNews.in",
            matchKeywords = listOf("polimer news")
        ),
        LiveChannelDef(
            key = "puthiya_thalaimurai",
            title = "Puthiya Thalaimurai",
            subtitle = "LIVE • News",
            streamUrls = listOf(
                "https://mumt07.tangotv.in/zHjX9OFlPUTHIYATHALAIMURAI/index.m3u8",
                "https://cdn.pishow.tv/ott/live/1261/master.m3u8",
                "https://segment.yuppcdn.net/240122/puthiya/playlist.m3u8",
                "https://mumt07.tangotv.in/zHjX9OFlPUTHIYAEXPRESS/index.m3u8"
            ),
            logoUrl = "https://dtil.tmsimg.com/assets/s143692_ld_h15_aa.png?lock=720x540",
            tvgIdPrefix = "PuthiyaThalaimurai.in",
            matchKeywords = listOf("puthiya thalaimurai")
        ),
        LiveChannelDef(
            key = "news7_tamil",
            title = "News 7 Tamil",
            subtitle = "LIVE • News",
            streamUrls = listOf(
                "https://segment.yuppcdn.net/240122/news7/playlist.m3u8",
                "https://cdn.pishow.tv/ott/live/1498/master.m3u8",
                "https://streams.tangotv.in/NEWS7TAMIL/ORIGIN/index.m3u8"
            ),
            logoUrl = "https://jiotvimages.cdn.jio.com/dare_images/images/News7_Tamil.png",
            tvgIdPrefix = "News7Tamil.in",
            matchKeywords = listOf("news 7 tamil", "news7 tamil")
        ),
        LiveChannelDef(
            key = "news18_tamil",
            title = "News18 Tamil Nadu",
            subtitle = "LIVE • News 1080p",
            streamUrls = listOf(
                "https://n18syndication.akamaized.net/bpk-tv/News18_Tamil_Nadu_NW18_MOB/output01/master.m3u8"
            ),
            logoUrl = "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_NEWS18_TAMIL_NADU/images/LOGO_HD/image.png",
            tvgIdPrefix = "News18TamilNadu.in",
            matchKeywords = listOf("news18 tamil")
        ),
        LiveChannelDef(
            key = "news_tamil_24x7",
            title = "News Tamil 24x7",
            subtitle = "LIVE • News",
            streamUrls = listOf(
                "https://cdn.pishow.tv/ott/live/1433/master.m3u8",
                "https://streams.tangotv.in/NEWSTAMIL24X7/ORIGIN/index.m3u8"
            ),
            logoUrl = "https://xstreamcp-assets-msp.streamready.in/assets/LIVETV/LIVECHANNEL/LIVETV_LIVETVCHANNEL_NEWS_TAMIL_24X7/images/LOGO_HD/image.png",
            tvgIdPrefix = "NewsTamil24x7.in",
            matchKeywords = listOf("news tamil 24x7")
        )
    )

    private data class M3uEntry(
        val tvgId: String?,
        val name: String,
        val logo: String?,
        val url: String,
        val headers: Map<String, String>
    )

    private val tvgIdRegex = Regex("""tvg-id="([^"]*)"""", RegexOption.IGNORE_CASE)
    private val logoRegex = Regex("""tvg-logo="([^"]+)"""", RegexOption.IGNORE_CASE)

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastM3uSyncAt = AtomicLong(0L)
    @Volatile private var remoteEntries: List<M3uEntry> = emptyList()

    private val resolvedCache = ConcurrentHashMap<String, Pair<Long, StreamResponse>>()

    /** Schneller Client mit kurzem Timeout fuer Stream-Pruefungen beim Zappen. */
    private val probeHttp by lazy {
        ApiClient.okHttp.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    fun getCategories(): List<Category> = listOf(
        Category(CATEGORY_LIVE_TV, "Live TV")
    )

    fun isLiveTvCategory(categoryId: String): Boolean = categoryId == CATEGORY_LIVE_TV

    fun getLiveChannels(page: Int = 1): MovieListResponse {
        if (page > 1) return MovieListResponse(emptyList(), page, hasMore = false)
        syncRemoteM3uInBackground()
        val movies = curatedChannels.map { it.toMovie() }
        return MovieListResponse(
            items = movies,
            page = 1,
            hasMore = false
        )
    }

    fun search(query: String): List<Movie> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return curatedChannels
            .filter {
                it.title.lowercase().contains(q) ||
                    it.subtitle.lowercase().contains(q) ||
                    it.matchKeywords.any { kw -> kw.contains(q) }
            }
            .map { it.toMovie() }
    }

    fun invalidateStream(movieId: String) {
        resolvedCache.remove(movieId.removePrefix(PREFIX_LIVE_TV))
    }

    fun clearCache() {
        resolvedCache.clear()
        lastM3uSyncAt.set(0L)
    }

    /**
     * Ermittelt den besten funktionierenden Stream fuer einen Live-TV-Sender:
     * kombiniert kuratierte Mirrors mit aktuellen iptv-org-Eintraegen und prueft vorab,
     * ob Master- und Child-Playlist wirklich erreichbar sind.
     */
    fun resolveLiveStream(movieId: String): StreamResponse {
        val key = movieId.removePrefix(PREFIX_LIVE_TV)
        val now = System.currentTimeMillis()
        resolvedCache[key]?.let { (ts, cached) ->
            if (now - ts < STREAM_CHECK_TTL_MS) return cached
        }

        val def = curatedChannels.find { it.key == key }
            ?: throw IllegalStateException("Unbekannter Live-TV-Sender ($key)")

        if (remoteEntries.isEmpty()) {
            refreshRemoteEntriesSync()
        }

        val defaultHeaders = mapOf("User-Agent" to ApiClient.DESKTOP_USER_AGENT)
        val dynamicCandidates = findMatchingRemoteEntries(def).map { entry ->
            buildCandidateStream(def.title, entry.url, defaultHeaders + entry.headers)
        }
        val staticCandidates = def.streamUrls.map { url ->
            buildCandidateStream(def.title, url, defaultHeaders)
        }

        // Dedupliziert nach URL, kuratierte Mirrors zuerst, ergaenzt um dynamische iptv-org-URLs
        val allCandidates = (staticCandidates + dynamicCandidates)
            .distinctBy { it.url }

        val working = mutableListOf<StreamResponse>()
        for (candidate in allCandidates) {
            if (isStreamPlayable(candidate)) {
                working += candidate
                // Sobald wir einen primaeren + 1 Backup-Stream verifiziert haben, sofort starten!
                if (working.size >= 2) break
            }
        }

        if (working.isNotEmpty()) {
            val remainingUnchecked = allCandidates.filter { cand -> working.none { it.url == cand.url } }
            val fallbacks = (working.drop(1) + remainingUnchecked).takeIf { it.isNotEmpty() }
            val result = working.first().copy(fallbackStreams = fallbacks)
            resolvedCache[key] = System.currentTimeMillis() to result
            return result
        }

        val hint = if (def.hasSeriesCatchup) {
            "\nAktuelle Serien & Shows von ${def.title.removeSuffix(" HD")} findest du im Bereich „Serien“."
        } else {
            ""
        }
        throw IllegalStateException(
            "${def.title} bietet aktuell keinen freien öffentlichen Live-Stream (DRM / Quelle offline).$hint"
        )
    }

    private fun buildCandidateStream(
        channelTitle: String,
        url: String,
        headers: Map<String, String>
    ): StreamResponse {
        val cleanPath = url.substringBefore('?').substringBefore('#').lowercase()
        val type = when {
            cleanPath.endsWith(".mpd") -> "dash"
            else -> "hls"
        }
        return StreamResponse(
            url = url,
            type = type,
            title = "$channelTitle (LIVE)",
            headers = headers
        )
    }

    /**
     * Prueft Master-Manifest UND (bei Multi-Variant-HLS) die erste Child-Chunklist.
     * Verhindert das haeufige IPTV-Problem, bei dem playlist.m3u8 HTTP 200 liefert,
     * aber alle eingebetteten chunklist_*.m3u8 mit HTTP 404 fehlschlagen.
     */
    private fun isStreamPlayable(candidate: StreamResponse): Boolean = runCatching {
        val reqBuilder = Request.Builder().url(candidate.url)
        candidate.headers?.forEach { (k, v) -> reqBuilder.header(k, v) }

        val (finalUrl, body) = probeHttp.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) return false
            resp.request.url to resp.body?.string().orEmpty()
        }

        if (candidate.type == "dash") {
            return body.contains("<MPD", ignoreCase = true) &&
                !body.contains("ContentProtection", ignoreCase = true)
        }

        if (!body.contains("#EXTM3U")) return false
        if (body.contains("SAMPLE-AES", ignoreCase = true) || body.contains("KEYFORMAT", ignoreCase = true)) {
            return false
        }

        val entries = body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (entries.isEmpty()) return false

        val firstEntry = entries.first()
        val isChildPlaylist = body.contains("#EXT-X-STREAM-INF") ||
            firstEntry.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

        if (!isChildPlaylist) {
            return true
        }

        val childUrl = finalUrl.resolve(firstEntry) ?: return false
        val childReq = Request.Builder().url(childUrl)
        candidate.headers?.forEach { (k, v) -> childReq.header(k, v) }
        probeHttp.newCall(childReq.build()).execute().use { childResp ->
            if (!childResp.isSuccessful) return false
            val childBody = childResp.body?.string().orEmpty()
            childBody.contains("#EXTM3U") &&
                !childBody.contains("SAMPLE-AES", ignoreCase = true)
        }
    }.getOrDefault(false)

    private fun LiveChannelDef.toMovie(): Movie =
        Movie(
            id = "$PREFIX_LIVE_TV$key",
            title = title,
            thumbnail = logoUrl,
            description = "Tamil Live TV – $title ($subtitle)",
            year = subtitle,
            stream = null
        )

    private fun findMatchingRemoteEntries(def: LiveChannelDef): List<M3uEntry> {
        val prefix = def.tvgIdPrefix?.lowercase()
        return remoteEntries.filter { entry ->
            val idMatch = prefix != null && entry.tvgId?.lowercase()?.startsWith(prefix) == true
            val exactName = entry.name.lowercase()
                .replace(Regex("""\([^)]*\)"""), "")
                .replace(Regex("""\[[^\]]*]"""), "")
                .trim()
            val nameMatch = def.matchKeywords.any { kw -> exactName == kw || exactName == "$kw hd" }
            idMatch || nameMatch
        }
    }

    private fun syncRemoteM3uInBackground() {
        val now = System.currentTimeMillis()
        val prev = lastM3uSyncAt.get()
        if (now - prev < M3U_SYNC_TTL_MS || !lastM3uSyncAt.compareAndSet(prev, now)) return
        bgScope.launch { refreshRemoteEntriesSync() }
    }

    private fun refreshRemoteEntriesSync() {
        val combined = REMOTE_M3U_SOURCES.flatMap { fetchRemoteM3uEntries(it) }
        if (combined.isNotEmpty()) {
            remoteEntries = combined
            lastM3uSyncAt.set(System.currentTimeMillis())
        }
    }

    private fun fetchRemoteM3uEntries(playlistUrl: String): List<M3uEntry> = runCatching {
        val req = Request.Builder()
            .url(playlistUrl)
            .header("User-Agent", ApiClient.DESKTOP_USER_AGENT)
            .build()
        val body = probeHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        val lines = body.lines()
        val entries = mutableListOf<M3uEntry>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                val name = line.substringAfterLast(',').trim()
                val tvgId = tvgIdRegex.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                val logo = logoRegex.find(line)?.groupValues?.getOrNull(1)
                val vlcHeaders = mutableMapOf<String, String>()
                var j = i + 1
                while (j < lines.size && lines[j].trim().startsWith("#")) {
                    val optLine = lines[j].trim()
                    if (optLine.startsWith("#EXTVLCOPT:", ignoreCase = true)) {
                        val kv = optLine.substringAfter(':')
                        val k = kv.substringBefore('=').trim().lowercase()
                        val v = kv.substringAfter('=', "").trim().trim('"')
                        if (v.isNotEmpty()) {
                            when (k) {
                                "http-user-agent" -> vlcHeaders["User-Agent"] = v
                                "http-referrer", "http-referer" -> vlcHeaders["Referer"] = v
                                "http-origin" -> vlcHeaders["Origin"] = v
                            }
                        }
                    }
                    j++
                }
                val url = lines.getOrNull(j)?.trim()?.substringBefore('|')?.trim().orEmpty()
                if (url.toHttpUrlOrNull() != null) {
                    entries.add(M3uEntry(tvgId, name, logo, url, vlcHeaders))
                }
                i = j + 1
            } else {
                i++
            }
        }
        entries
    }.getOrDefault(emptyList())
}
