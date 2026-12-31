package com.neubofy.veto.family.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NetworkIntegrationTest {

    private fun http(method: String, urlStr: String, body: ByteArray? = null, ct: String = "application/json"): Pair<Int, ByteArray> {
        val c = URL(urlStr).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 3000
        c.readTimeout = 8000
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", ct)
            c.outputStream.use { it.write(body) }
        }
        val code = c.responseCode
        val s = if (code in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
        val b = s.use { it?.readBytes() ?: ByteArray(0) }
        c.disconnect()
        return Pair(code, b)
    }

    @Test
    fun real_local_http_server_handles_json_binary_and_concurrency() {
        val server = FamilyHttpServer(0) { method, uri, query, headers, body ->
            when (uri) {
                "/ping" -> HttpReply.json(200, "{\"ok\":true,\"memberId\":\"M1\"}")
                "/echo" -> HttpReply(200, body, "application/octet-stream")
                "/q" -> HttpReply.json(200, JSONObject().put("k", query["k"] ?: "").toString())
                "/err" -> throw IllegalStateException("模拟内部异常")
                else -> HttpReply.json(404, "{\"error\":\"404\"}")
            }
        }
        val port = server.start()
        try {
            assertTrue(port > 0)
            val base = "http://127.0.0.1:$port"

            val (c1, b1) = http("GET", "$base/ping")
            assertEquals(200, c1)
            assertTrue(JSONObject(String(b1)).optBoolean("ok"))

            // 1.5MB binary payload round-trip
            val payload = ByteArray(1_500_000) { (it % 251).toByte() }
            val (c2, b2) = http("POST", "$base/echo", payload, "application/octet-stream")
            assertEquals(200, c2)
            assertArrayEquals(payload, b2)

            // URL query param encoding (Chinese + special chars)
            val (c3, b3) = http("GET", "$base/q?k=%E4%B8%AD%E6%96%87A")
            assertEquals(200, c3)
            assertEquals("中文A", JSONObject(String(b3)).optString("k"))

            // Exception inside handler caught -> 500 JSON not crash
            val (c4, _) = http("GET", "$base/err")
            assertEquals(500, c4)

            // Concurrency: 32 parallel requests
            val pool = Executors.newFixedThreadPool(8)
            val latch = CountDownLatch(32)
            val successes = java.util.concurrent.atomic.AtomicInteger(0)
            repeat(32) {
                pool.execute {
                    try {
                        val (code, b) = http("POST", "$base/echo", "msg-$it".toByteArray())
                        if (code == 200 && String(b) == "msg-$it") successes.incrementAndGet()
                    } catch (_: Exception) {
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(15, TimeUnit.SECONDS))
            pool.shutdown()
            assertEquals(32, successes.get())
        } finally {
            server.stop()
        }
    }
}
