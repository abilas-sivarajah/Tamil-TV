package com.tvclient.app.data.remote

import android.annotation.SuppressLint
import com.tvclient.app.BuildConfig
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Gemeinsame HTTP-Infrastruktur der App:
 * - [okHttp]: fuer Scraper und Media3/ExoPlayer, mit aufgeweitetem Host-Limit und IPv4-Vorrang.
 * - [imageHttp]: eigener Dispatcher + Disk-Cache fuer Coil-Thumbnails, damit dutzende
 *   Poster-Downloads auf derselben Domain niemals die Seitennavigation oder den Player blockieren.
 */
object ApiClient {

    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private const val IMAGE_HTTP_CACHE_BYTES = 40L * 1024L * 1024L

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private val trustAllCerts = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /**
     * Bevorzugt IPv4 vor IPv6 (behaelt IPv6 aber als Fallback):
     * OkHttp 4 besitzt kein Happy Eyeballs; an Dual-Stack-/DS-Lite-Routern haengen Verbindungen
     * zu Cloudflare-Domains (tamildhool, tamilgun, playallu) sonst pro AAAA-Eintrag im Timeout.
     */
    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
    }

    val okHttp: OkHttpClient by lazy {
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAllCerts), SecureRandom())
        }
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }

        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .dns(ipv4FirstDns)
            .sslSocketFactory(sslContext.socketFactory, trustAllCerts)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                val req = chain.request()
                val builder = req.newBuilder()
                if (req.header("User-Agent") == null) {
                    builder.header("User-Agent", DESKTOP_USER_AGENT)
                }
                chain.proceed(builder.build())
            }
            .apply {
                if (BuildConfig.DEBUG) {
                    addInterceptor(
                        HttpLoggingInterceptor().setLevel(HttpLoggingInterceptor.Level.BASIC)
                    )
                }
            }
            .build()
    }

    /** Eigener Dispatcher (aber gemeinsamer Connection-Pool/TLS) fuer Poster-Downloads. */
    fun imageHttp(cacheDir: File): OkHttpClient {
        val imageDispatcher = Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 8
        }
        return okHttp.newBuilder()
            .dispatcher(imageDispatcher)
            .readTimeout(15, TimeUnit.SECONDS)
            .cache(Cache(File(cacheDir, "http_images"), IMAGE_HTTP_CACHE_BYTES))
            .build()
    }

    val service: ApiService by lazy {
        Retrofit.Builder()
            .baseUrl(normalizeBaseUrl(BuildConfig.API_BASE_URL))
            .client(okHttp)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ApiService::class.java)
    }

    private fun normalizeBaseUrl(raw: String): String =
        if (raw.endsWith("/")) raw else "$raw/"
}
