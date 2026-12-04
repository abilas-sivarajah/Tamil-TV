package com.tvclient.app.data.remote

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.tvclient.app.TvApp
import com.tvclient.app.data.model.StreamResponse
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Loest verschluesselte Film-Player (Tamilgun) auf:
 * 1. Schnellpfad: [PlayalluExtractor] entschluesst Playallu-Streams direkt per HTTP (~0,3 s,
 *    0 MB WebView-RAM).
 * 2. Fallback: Unsichtbare Hintergrund-WebView fuer andere Hoster oder falls Playallu seine
 *    Verschluesselung aendert. Sobald die Stream-URL gefunden wurde, wird die WebView sofort
 *    komplett zerstört (destroy()).
 */
object WebViewStreamExtractor {

    private const val STREAM_CACHE_TTL_MS = 2 * 60 * 60 * 1000L // 2 Stunden
    private const val EXTRACT_TIMEOUT_MS = 10_000L

    private val streamCache = ConcurrentHashMap<String, Pair<Long, StreamResponse>>()
    private val inFlight = ConcurrentHashMap<String, Deferred<StreamResponse>>()

    private val JS_STREAM_HOOK = """
        (function() {
            if (window.__tgJwHooked) return;
            window.__tgJwHooked = true;

            function notifyUrl(u) {
                try {
                    if (u && typeof u === 'string') {
                        var s = u.trim();
                        if (s.indexOf('//') === 0) s = 'https:' + s;
                        if (s.indexOf('http') === 0) AndroidBridge.onStreamFound(s);
                    }
                } catch (e) {}
            }

            // Kuenstliche 1000-ms-Verzoegerung im Playallu-Skript ueberspringen
            var origSetTimeout = window.setTimeout;
            window.setTimeout = function(fn, delay) {
                if (typeof delay === 'number' && delay >= 800 && delay <= 1500) {
                    return origSetTimeout.call(window, fn, 10);
                }
                return origSetTimeout.apply(this, arguments);
            };

            var origJw = window.jwplayer;
            function wrapJw(val) {
                if (typeof val !== 'function') return val;
                var fn = function() {
                    var inst = val.apply(this, arguments);
                    if (inst && inst.setup && !inst.__tgSetupHooked) {
                        var origSetup = inst.setup;
                        inst.setup = function(cfg) {
                            try {
                                if (cfg && cfg.sources && cfg.sources.length) {
                                    for (var i = 0; i < cfg.sources.length; i++) {
                                        if (cfg.sources[i] && cfg.sources[i].file) {
                                            notifyUrl(cfg.sources[i].file);
                                        }
                                    }
                                }
                                if (cfg && cfg.file) {
                                    notifyUrl(cfg.file);
                                }
                            } catch (e) {}
                            return origSetup.apply(this, arguments);
                        };
                        inst.__tgSetupHooked = true;
                    }
                    return inst;
                };
                for (var k in val) {
                    try { fn[k] = val[k]; } catch (e) {}
                }
                return fn;
            }
            if (origJw) {
                window.jwplayer = wrapJw(origJw);
            } else {
                try {
                    Object.defineProperty(window, 'jwplayer', {
                        get: function() { return origJw; },
                        set: function(val) { origJw = wrapJw(val); },
                        configurable: true
                    });
                } catch (e) {}
            }
        })();
    """.trimIndent()

    fun invalidate(movieId: String) {
        streamCache.remove(movieId)
        TamilgunScraper.invalidateMoviePage(movieId)
    }

    suspend fun resolveStream(movieId: String): StreamResponse = coroutineScope {
        val now = System.currentTimeMillis()
        streamCache[movieId]?.let { (ts, cached) ->
            if (now - ts < STREAM_CACHE_TTL_MS) return@coroutineScope cached
        }

        val existing = inFlight[movieId]
        if (existing != null && existing.isActive) {
            return@coroutineScope existing.await()
        }

        val deferred = async {
            try {
                resolveStreamInternal(movieId)
            } finally {
                inFlight.remove(movieId)
            }
        }
        inFlight[movieId] = deferred
        deferred.await()
    }

    private suspend fun resolveStreamInternal(movieId: String): StreamResponse {
        val pageInfo = withContext(Dispatchers.IO) {
            TamilgunScraper.fetchMoviePageInfo(movieId)
        }

        if (pageInfo.playerUrls.isEmpty()) {
            throw IllegalStateException("Kein Video-Player auf der Filmseite gefunden")
        }

        // 1. Schnellpfad: Direkte HTTP-Entschluesselung fuer Playallu ohne WebView (~0,3 s)
        for (playerUrl in pageInfo.playerUrls) {
            if (PlayalluExtractor.isSupportedUrl(playerUrl)) {
                val direct = withContext(Dispatchers.IO) {
                    PlayalluExtractor.tryExtract(playerUrl)
                }
                if (direct != null) {
                    val response = buildStreamResponse(
                        streamUrl = direct.streamUrl,
                        referer = "${direct.origin}/",
                        origin = direct.origin,
                        title = pageInfo.title
                    )
                    streamCache[movieId] = System.currentTimeMillis() to response
                    return response
                }
            }
        }

        // 2. Fallback: Hintergrund-WebView (falls ein anderer Hoster genutzt wird)
        for (playerUrl in pageInfo.playerUrls) {
            val streamUrl = extractFromPlayerUrl(playerUrl)
            if (!streamUrl.isNullOrBlank()) {
                val isPlayallu = playerUrl.contains("playallu", ignoreCase = true)
                val origin = if (isPlayallu) "https://play.playallu.xyz" else null
                val referer = if (isPlayallu) "https://play.playallu.xyz/" else "https://tamilgun.now/"
                val response = buildStreamResponse(streamUrl, referer, origin, pageInfo.title)
                streamCache[movieId] = System.currentTimeMillis() to response
                return response
            }
        }

        throw IllegalStateException("Stream-URL konnte nicht aus dem Player extrahiert werden")
    }

    private fun buildStreamResponse(
        streamUrl: String,
        referer: String,
        origin: String?,
        title: String
    ): StreamResponse {
        val isHls = streamUrl.contains(".m3u8", ignoreCase = true) ||
            streamUrl.contains("/m3u8/", ignoreCase = true)
        val headers = buildMap {
            put("User-Agent", ApiClient.DESKTOP_USER_AGENT)
            put("Referer", referer)
            if (origin != null) put("Origin", origin)
        }
        return StreamResponse(
            url = streamUrl,
            type = if (isHls) "hls" else "mp4",
            headers = headers,
            title = title,
            startPositionMs = 0L,
            subtitles = emptyList()
        )
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private suspend fun extractFromPlayerUrl(playerUrl: String): String? =
        withContext(Dispatchers.Main) {
            var webView: WebView? = null
            try {
                withTimeoutOrNull(EXTRACT_TIMEOUT_MS) {
                    suspendCancellableCoroutine { cont ->
                        val completed = AtomicBoolean(false)
                        val mainHandler = Handler(Looper.getMainLooper())

                        fun finishWith(url: String?) {
                            if (completed.compareAndSet(false, true)) {
                                mainHandler.post {
                                    try {
                                        webView?.stopLoading()
                                        webView?.loadUrl("about:blank")
                                        webView?.destroy()
                                        webView = null
                                    } catch (_: Throwable) {}
                                }
                                if (cont.isActive) {
                                    cont.resume(url)
                                }
                            }
                        }

                        val wv = WebView(TvApp.instance).apply {
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                mediaPlaybackRequiresUserGesture = false
                                blockNetworkImage = true
                                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                                cacheMode = WebSettings.LOAD_DEFAULT
                                userAgentString = ApiClient.DESKTOP_USER_AGENT
                            }

                            addJavascriptInterface(
                                object {
                                    @JavascriptInterface
                                    fun onStreamFound(url: String?) {
                                        if (!url.isNullOrBlank() && url.startsWith("http")) {
                                            finishWith(url.trim())
                                        }
                                    }
                                },
                                "AndroidBridge"
                            )

                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    view?.evaluateJavascript(JS_STREAM_HOOK, null)
                                }

                                override fun onLoadResource(view: WebView?, url: String?) {
                                    super.onLoadResource(view, url)
                                    view?.evaluateJavascript(JS_STREAM_HOOK, null)
                                    if (url != null && isDirectStreamUrl(url)) {
                                        finishWith(url)
                                    }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    view?.evaluateJavascript(JS_STREAM_HOOK, null)
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    super.onReceivedError(view, request, error)
                                    // Totes Haupt-iFrame sofort ueberspringen statt volles Timeout abzuwarten
                                    if (request?.isForMainFrame == true) {
                                        finishWith(null)
                                    }
                                }

                                override fun onReceivedHttpError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    errorResponse: WebResourceResponse?
                                ) {
                                    super.onReceivedHttpError(view, request, errorResponse)
                                    if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 200) >= 400) {
                                        finishWith(null)
                                    }
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): WebResourceResponse? {
                                    val reqUrl = request?.url?.toString() ?: return null

                                    if (isDirectStreamUrl(reqUrl)) {
                                        finishWith(reqUrl)
                                        return emptyResponse()
                                    }

                                    if (shouldBlockResource(reqUrl)) {
                                        return emptyResponse()
                                    }

                                    return super.shouldInterceptRequest(view, request)
                                }

                                @SuppressLint("WebViewClientOnReceivedSslError")
                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: SslErrorHandler?,
                                    error: SslError?
                                ) {
                                    handler?.proceed()
                                }
                            }
                        }

                        webView = wv

                        cont.invokeOnCancellation {
                            mainHandler.post {
                                try {
                                    webView?.stopLoading()
                                    webView?.loadUrl("about:blank")
                                    webView?.destroy()
                                    webView = null
                                } catch (_: Throwable) {}
                            }
                        }

                        val headers = mapOf("Referer" to "https://tamilgun.now/")
                        wv.loadUrl(playerUrl, headers)
                    }
                }
            } finally {
                try {
                    webView?.stopLoading()
                    webView?.loadUrl("about:blank")
                    webView?.destroy()
                } catch (_: Throwable) {}
                webView = null
            }
        }

    private fun isDirectStreamUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8") ||
            lower.contains("/m3u8/") ||
            (lower.contains(".mp4") && !lower.contains("sample"))
    }

    private fun shouldBlockResource(url: String): Boolean {
        val lower = url.substringBefore('?').lowercase()
        return lower.endsWith(".jpg") ||
            lower.endsWith(".jpeg") ||
            lower.endsWith(".png") ||
            lower.endsWith(".gif") ||
            lower.endsWith(".webp") ||
            lower.endsWith(".avif") ||
            lower.endsWith(".woff") ||
            lower.endsWith(".woff2") ||
            lower.endsWith(".ttf") ||
            lower.contains("google-analytics") ||
            lower.contains("googletagmanager") ||
            lower.contains("doubleclick") ||
            lower.contains("googlesyndication")
    }

    private fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
}
