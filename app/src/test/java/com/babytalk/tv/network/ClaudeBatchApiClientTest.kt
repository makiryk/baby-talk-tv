package com.babytalk.tv.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class ClaudeBatchApiClientTest {

    /** 1回だけ応答するローカルの HTTP サーバーに対して block を実行し、届いたリクエストの行を返す */
    private fun <T> withServer(status: String, body: String, block: (String) -> T): Pair<T, List<String>> {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10_000
            val request = mutableListOf<String>()
            val worker = thread {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        request.add(line)
                    }
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes)
                        flush()
                    }
                }
            }
            val result = block("http://127.0.0.1:${server.localPort}/batches")
            worker.join(10_000)
            return result to request
        }
    }

    @Test
    fun resultsAreFetchedWithApiKeyAndThinkingBlockIsSkipped() {
        val jsonl = """{"custom_id":"a","result":{"type":"succeeded","message":{"content":[{"type":"thinking","thinking":"","signature":"x"},{"type":"text","text":"[{\"category\":\"IDLE_AUTONOMOUS\",\"tone\":\"GENTLE\",\"text\":\"ぽかぽかだねぇ\"}]"}]}}}""" + "\n"
        val (phrases, request) = withServer("200 OK", jsonl) {
            ClaudeBatchApiClient("test-key", it).fetchAndParseResults("batch_1")
        }
        assertEquals(listOf("ぽかぽかだねぇ"), phrases?.map { it.text })
        assertTrue(request.first().startsWith("GET /batches/batch_1/results "))
        assertTrue("API キーを付けること", request.any { it.equals("x-api-key: test-key", ignoreCase = true) })
        assertTrue(request.any { it.startsWith("anthropic-version:", ignoreCase = true) })
    }

    @Test
    fun failedFetchIsNullSoThatItCanBeRetried() {
        val (phrases, _) = withServer("401 Unauthorized", "{}") {
            ClaudeBatchApiClient("test-key", it).fetchAndParseResults("batch_1")
        }
        assertNull(phrases)
    }

    @Test
    fun testBlockedWordsFilter() {
        val client = ClaudeBatchApiClient("test-key")

        // 反射を使って parseJsonlLine をテスト
        val method = ClaudeBatchApiClient::class.java.getDeclaredMethod("parseJsonlLine", String::class.java)
        method.isAccessible = true

        // 正常なJSONL行
        val validJsonl = """
            {"custom_id": "test_1", "result": {"type": "succeeded", "message": {"content": [{"text": "[{\"category\":\"REACTIVE\",\"tone\":\"COOING_HAPPY\",\"text\":\"たのしいねぇ！\"}]"}]}}}
        """.trimIndent()

        @Suppress("UNCHECKED_CAST")
        val validResult = method.invoke(client, validJsonl) as List<*>
        assertEquals(1, validResult.size)

        // ネガティブワード（"こわい"）を含むJSONL行
        val blockedJsonl = """
            {"custom_id": "test_2", "result": {"type": "succeeded", "message": {"content": [{"text": "[{\"category\":\"REACTIVE\",\"tone\":\"FUSS_WHINE\",\"text\":\"こわいねぇ\"}]"}]}}}
        """.trimIndent()

        @Suppress("UNCHECKED_CAST")
        val blockedResult = method.invoke(client, blockedJsonl) as List<*>
        assertEquals("ネガティブワードを含むフレーズは除外されること", 0, blockedResult.size)
    }

    @Test
    fun testLengthFilter() {
        val client = ClaudeBatchApiClient("test-key")

        val method = ClaudeBatchApiClient::class.java.getDeclaredMethod("parseJsonlLine", String::class.java)
        method.isAccessible = true

        // 40文字を超える長すぎる文（赤ちゃん向けには不適切）
        val tooLongText = "あ".repeat(50)
        val tooLongJsonl = """
            {"custom_id": "test_3", "result": {"type": "succeeded", "message": {"content": [{"text": "[{\"category\":\"IDLE_AUTONOMOUS\",\"tone\":\"GENTLE\",\"text\":\"$tooLongText\"}]"}]}}}
        """.trimIndent()

        @Suppress("UNCHECKED_CAST")
        val result = method.invoke(client, tooLongJsonl) as List<*>
        assertEquals("40文字を超える長文は除外されること", 0, result.size)
    }
}
