package com.neubofy.veto.family.net

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

object PeerClient {
    data class Res(val code: Int, val body: ByteArray)

    fun post(
        baseUrl: String, path: String, body: ByteArray,
        contentType: String = "application/json; charset=utf-8",
        connectTimeoutMs: Int = 3500, readTimeoutMs: Int = 15000,
        headers: Map<String, String> = emptyMap()
    ): Res? {
        var conn: HttpURLConnection? = null
        return try {
            val u = URL(baseUrl.trimEnd('/') + path)
            conn = u.openConnection() as HttpURLConnection
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", contentType)
            conn.setRequestProperty("Connection", "close")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.outputStream.use { it.write(body); it.flush() }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val bytes = stream?.use { s ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0L
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 48L * 1024 * 1024) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: ByteArray(0)
            Res(code, bytes)
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun get(
        baseUrl: String, path: String,
        connectTimeoutMs: Int = 3000, readTimeoutMs: Int = 8000
    ): Res? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("Connection", "close")
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            Res(code, bytes)
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** Query public IP via multiple domestic-friendly HTTPS echo endpoints concurrently. */
    fun fetchPublicIpConcurrent(): String {
        val urls = listOf(
            "https://4.ipw.cn",
            "https://api-ipv4.ip.sb/ip",
            "https://myip.ipip.net",
            "https://ifconfig.me/ip"
        )
        val pool = java.util.concurrent.Executors.newFixedThreadPool(urls.size)
        try {
            val futures = urls.map { u ->
                pool.submit<String?> {
                    try {
                        val r = getRawUrl(u, 3000) ?: return@submit null
                        val m = Regex("\\b(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})\\b").find(r)
                        val ip = m?.groupValues?.get(1)
                        if (ip != null && ip.split(".").all { p -> p.toIntOrNull() in 0..255 }) ip else null
                    } catch (_: Exception) { null }
                }
            }
            // Take first non-null within 4.5 seconds total
            val deadline = System.currentTimeMillis() + 4500
            for (f in futures) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) break
                try {
                    val v = f.get(remain, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (!v.isNullOrBlank()) return v
                } catch (_: Exception) {}
            }
            return ""
        } finally {
            pool.shutdownNow()
        }
    }

    private fun getRawUrl(u: String, timeout: Int): String? {
        var c: HttpURLConnection? = null
        return try {
            c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = timeout
            c.readTimeout = timeout
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            val r = c.inputStream.bufferedReader().readText()
            r.trim().take(120)
        } catch (_: Exception) { null } finally { try { c?.disconnect() } catch (_: Exception) {} }
    }
}
