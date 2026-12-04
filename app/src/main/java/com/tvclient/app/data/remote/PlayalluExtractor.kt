package com.tvclient.app.data.remote

import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Loest Playallu-/PlayHQ-Player-Links (Tamilgun) direkt per HTTP + AES-256-CBC auf,
 * komplett ohne Android-WebView, ohne 4 externe JS-Bibliotheken und ohne das in der
 * Player-Seite eingebaute 1000-ms-setTimeout.
 *
 * Spart auf dem Fire TV Stick ~6 bis 12 Sekunden Ladezeit pro Filmstart sowie den
 * gesamten Chromium-WebView-Speicherbedarf. Aendert der Hoster kuenftig seine Schluessel,
 * gibt [tryExtract] sauber null zurueck und [WebViewStreamExtractor] uebernimmt automatisch.
 */
internal object PlayalluExtractor {

    private const val KEY_ID_FILE = "jcLycoRJT6OWjoWspgLMOZwS3aSS0lEn"
    private const val KEY_ID_USER = "PZZ3J3LDbLT0GY7qSA5wW5vchqgpO36O"
    private const val KEY_REQ_PAYLOAD = "vlVbUQhkOhoSfyteyzGeeDzU0BHoeTyZ"
    private const val KEY_REQ_SIG_SALT = "KRWN3AdgmxEMcd2vLN1ju9qKe8Feco5h"
    private val RESPONSE_KEYS = listOf(
        "oJwmvmVBajMaRCTklxbfjavpQO7SZpsL",
        "PZZ3J3LDbLT0GY7qSA5wW5vchqgpO36O"
    )

    private val idFileRegex = Regex("""idfile_enc\s*=\s*["']([0-9a-fA-F]+)["']""")
    private val idUserRegex = Regex("""idUser_enc\s*=\s*["']([0-9a-fA-F]+)["']""")
    private val domainApiRegex = Regex("""DOMAIN_API\s*=\s*["']([^"']+)["']""")

    private val OPENSSL_MAGIC = "Salted__".toByteArray(Charsets.US_ASCII)
    private val secureRandom = SecureRandom()

    data class DirectPlayalluResult(
        val streamUrl: String,
        val origin: String
    )

    fun isSupportedUrl(playerUrl: String): Boolean {
        val lower = playerUrl.lowercase()
        return lower.contains("playallu") || lower.contains("/play/v1/")
    }

    fun tryExtract(playerUrl: String, pageReferer: String = "https://tamilgun.now/"): DirectPlayalluResult? =
        runCatching {
            val parsedPlayer = playerUrl.toHttpUrlOrNull() ?: return null
            val playerOrigin = "${parsedPlayer.scheme}://${parsedPlayer.host}" +
                if (parsedPlayer.port != 80 && parsedPlayer.port != 443) ":${parsedPlayer.port}" else ""

            val htmlReq = Request.Builder()
                .url(playerUrl)
                .header("User-Agent", ApiClient.DESKTOP_USER_AGENT)
                .header("Referer", pageReferer)
                .build()

            val html = ApiClient.okHttp.newCall(htmlReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string().orEmpty()
            }

            val idFileEnc = idFileRegex.find(html)?.groupValues?.get(1) ?: return null
            val idUserEnc = idUserRegex.find(html)?.groupValues?.get(1) ?: return null
            val domainApi = domainApiRegex.find(html)?.groupValues?.get(1)?.trimEnd('/') ?: return null

            val idFile = opensslDecryptHex(idFileEnc, KEY_ID_FILE)
            val idUser = opensslDecryptHex(idUserEnc, KEY_ID_USER)
            val domainPlay = pageReferer.trimEnd('/')

            val payloadJson = JSONObject()
                .put("idfile", idFile)
                .put("iduser", idUser)
                .put("domain_play", domainPlay)
                .put("platform", "Win32")
                .put("hlsSupport", true)
                .put("jwplayer", "8.20.1")
                .toString()

            val encryptedHex = opensslEncryptToHex(payloadJson, KEY_REQ_PAYLOAD)
            val signature = md5Hex(encryptedHex + KEY_REQ_SIG_SALT)

            val form = FormBody.Builder()
                .add("data", "$encryptedHex|$signature")
                .build()

            val apiReq = Request.Builder()
                .url("$domainApi/playiframe")
                .post(form)
                .header("User-Agent", ApiClient.DESKTOP_USER_AGENT)
                .header("Referer", "$playerOrigin/")
                .header("Origin", playerOrigin)
                .build()

            val apiBody = ApiClient.okHttp.newCall(apiReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string().orEmpty()
            }

            val respJson = JSONObject(apiBody)
            val encData = respJson.optString("data").trim()
            if (encData.isEmpty()) return null

            for (respKey in RESPONSE_KEYS) {
                val url = runCatching { opensslDecryptHex(encData, respKey).trim() }.getOrNull()
                if (!url.isNullOrBlank() && url.startsWith("http")) {
                    return DirectPlayalluResult(streamUrl = url, origin = playerOrigin)
                }
            }
            null
        }.getOrNull()

    /** CryptoJS-/OpenSSL-kompatible Entschluesselung ("Salted__" + 8 Byte Salt + AES-256-CBC). */
    private fun opensslDecryptHex(hex: String, passphrase: String): String {
        val raw = hexToBytes(hex)
        require(raw.size > 16) { "Ciphertext zu kurz" }
        for (i in OPENSSL_MAGIC.indices) {
            require(raw[i] == OPENSSL_MAGIC[i]) { "Kein Salted__-Header" }
        }
        val salt = raw.copyOfRange(8, 16)
        val ciphertext = raw.copyOfRange(16, raw.size)
        val (key, iv) = evpBytesToKey(passphrase.toByteArray(Charsets.UTF_8), salt)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    private fun opensslEncryptToHex(plainText: String, passphrase: String): String {
        val salt = ByteArray(8).also { secureRandom.nextBytes(it) }
        val (key, iv) = evpBytesToKey(passphrase.toByteArray(Charsets.UTF_8), salt)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

        val out = ByteArray(OPENSSL_MAGIC.size + salt.size + encrypted.size)
        System.arraycopy(OPENSSL_MAGIC, 0, out, 0, OPENSSL_MAGIC.size)
        System.arraycopy(salt, 0, out, OPENSSL_MAGIC.size, salt.size)
        System.arraycopy(encrypted, 0, out, OPENSSL_MAGIC.size + salt.size, encrypted.size)
        return bytesToHex(out)
    }

    /** OpenSSL EVP_BytesToKey mit MD5 fuer 32-Byte-AES-Key + 16-Byte-IV. */
    private fun evpBytesToKey(password: ByteArray, salt: ByteArray): Pair<ByteArray, ByteArray> {
        val md5 = MessageDigest.getInstance("MD5")
        val derived = ByteArray(48)
        var filled = 0
        var prev = ByteArray(0)
        while (filled < 48) {
            md5.reset()
            if (prev.isNotEmpty()) md5.update(prev)
            md5.update(password)
            md5.update(salt)
            prev = md5.digest()
            val copyLen = minOf(prev.size, 48 - filled)
            System.arraycopy(prev, 0, derived, filled, copyLen)
            filled += copyLen
        }
        return derived.copyOfRange(0, 32) to derived.copyOfRange(32, 48)
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return bytesToHex(digest)
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Ungerade Hex-Laenge" }
        return ByteArray(hex.length / 2) { i ->
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Ungueltiges Hex-Zeichen" }
            ((hi shl 4) or lo).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hexDigits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hexDigits[v ushr 4]
            chars[i * 2 + 1] = hexDigits[v and 0x0F]
        }
        return String(chars)
    }
}
