package com.karunadheera.e46nav

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Fetches the latest dashboard firmware from cnest.io: latest.json (version, size, SHA-256
 * and address of the .eamfw file), then the file itself into the app's cache. The only
 * thing the app downloads; nothing is sent. Blocking calls - run them off the main thread.
 */
object FirmwareDownloader {
    const val LATEST_URL = "https://cnest.io/firmware/latest.json"
    private const val ALLOWED_PREFIX = "https://cnest.io/firmware/"

    data class Latest(val version: String, val number: Long, val bytes: Long, val sha256: String, val url: String)

    fun fetchLatest(): Latest {
        val json = JSONObject(String(get(LATEST_URL, 64 * 1024), Charsets.UTF_8))
        val latest = Latest(
            version = json.getString("version"),
            number = json.getLong("versionNumber"),
            bytes = json.getLong("bytes"),
            sha256 = json.getString("sha256").lowercase(),
            url = json.getString("url"),
        )
        require(latest.url.startsWith(ALLOWED_PREFIX)) { "Unexpected download address" }
        return latest
    }

    /** Downloads [latest] (or reuses an earlier download of it) and checks its SHA-256. */
    fun download(context: Context, latest: Latest, progress: (Int) -> Unit): File {
        val file = File(context.cacheDir, "eam-firmware-${latest.version}.eamfw")
        if (file.exists() && file.length() == latest.bytes && sha256(file.readBytes()) == latest.sha256) return file
        context.cacheDir.listFiles { f -> f.name.endsWith(".eamfw") }?.forEach { it.delete() }
        val data = get(latest.url, latest.bytes + 1, progress)
        require(data.size.toLong() == latest.bytes && sha256(data) == latest.sha256) {
            "Download damaged - try again"
        }
        file.writeBytes(data)
        return file
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun get(url: String, maxBytes: Long, progress: ((Int) -> Unit)? = null): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Cache-Control", "no-cache")
            val code = conn.responseCode
            require(code == 200) { "cnest.io answered $code" }
            val total = conn.contentLengthLong
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(32 * 1024)
            conn.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    require(out.size() <= maxBytes) { "Download larger than expected" }
                    if (progress != null && total > 0) progress((out.size() * 100L / total).toInt())
                }
            }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }
}
