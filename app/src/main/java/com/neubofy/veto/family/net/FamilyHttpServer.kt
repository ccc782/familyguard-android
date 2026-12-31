package com.neubofy.veto.family.net

import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

data class HttpReply(
    val code: Int,
    val body: ByteArray,
    val contentType: String = "application/json; charset=utf-8"
) {
    companion object {
        fun json(code: Int, json: String) = HttpReply(code, json.toByteArray(Charsets.UTF_8))
    }
}

fun interface FamilyHttpHandler {
    fun handle(method: String, uri: String, query: Map<String, String>, headers: Map<String, String>, body: ByteArray): HttpReply
}

class FamilyHttpServer(
    private val port: Int,
    private val handler: FamilyHttpHandler
) {
    private var server: NanoHTTPD? = null
    @Volatile var boundPort: Int = port
        private set

    fun start(): Int {
        val nh = object : NanoHTTPD(port) {
            private val pool = ThreadPoolExecutor(
                4, 24, 60L, TimeUnit.SECONDS, LinkedBlockingQueue(128)
            )

            override fun serve(session: IHTTPSession): Response {
                val method = session.method.name
                val uri = session.uri ?: "/"
                val headers = HashMap<String, String>()
                session.headers?.forEach { (k, v) -> headers[k.lowercase()] = v }
                val query = HashMap<String, String>()
                val qs = session.queryParameterString
                if (!qs.isNullOrBlank()) {
                    qs.split("&").forEach { part ->
                        val idx = part.indexOf('=')
                        if (idx >= 0) {
                            val k = URLDecoder.decode(part.substring(0, idx), "UTF-8")
                            val v = URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                            query[k] = v
                        } else if (part.isNotEmpty()) {
                            query[URLDecoder.decode(part, "UTF-8")] = ""
                        }
                    }
                }

                val body = readBodySafe(session, headers)
                val reply = try {
                    handler.handle(method, uri, query, headers, body)
                } catch (e: Exception) {
                    HttpReply.json(500, "{\"error\":\"internal\",\"msg\":" + org.json.JSONObject.quote(e.message ?: "err") + "}")
                }
                val r = newFixedLengthResponse(
                    Response.Status.values().firstOrNull { it.requestStatus == reply.code } ?: Response.Status.OK,
                    reply.contentType,
                    java.io.ByteArrayInputStream(reply.body),
                    reply.body.size.toLong()
                )
                r.addHeader("Connection", "close")
                return r
            }

            private fun readBodySafe(session: IHTTPSession, headers: Map<String, String>): ByteArray {
                val lenStr = headers["content-length"] ?: return ByteArray(0)
                val len = lenStr.toLongOrNull() ?: return ByteArray(0)
                if (len <= 0L || len > 40L * 1024L * 1024L) return ByteArray(0)
                val input = session.inputStream
                val out = ByteArrayOutputStream(minOf(len.toInt(), 65536))
                val buf = ByteArray(8192)
                var remaining = len
                try {
                    while (remaining > 0) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n < 0) break
                        out.write(buf, 0, n)
                        remaining -= n
                    }
                } catch (_: IOException) {}
                return out.toByteArray()
            }
        }
        nh.start(5000, false)
        server = nh
        boundPort = nh.listeningPort
        return boundPort
    }

    fun stop() {
        try { server?.stop() } catch (_: Exception) {}
        server = null
    }
}
