package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import java.io.IOException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/** Developer API only. The caller supplies its own project key on every request.
 * No access to Studio sessions, account routing, generation history or replay. */
internal class WindowsDecisionChannel(private val client: OkHttpClient) {
    constructor(proxy: Proxy?) : this(clientFor(proxy))

    companion object {
        private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/decisions"
        private val models = setOf("gemini-decision-1", "gemini-decision-2")
        private val googleKey = Regex("""(?:AIza|AQ\.)[A-Za-z0-9._~-]{24,1024}""")

        fun key(header: String?, localKey: String): String {
            val supplied = header?.trim().orEmpty()
            if (!googleKey.matches(supplied) || LocalApiKey.matches(localKey, supplied))
                throw GatewayFailure(401, "评分需要单独的 Google Gemini API Key。请在数据库的决策模型设置里填写，不能使用本地聊天密钥。")
            return supplied
        }

        private fun clientFor(proxy: Proxy?) = OkHttpClient.Builder()
            .proxy(proxy ?: Proxy.NO_PROXY)
            .cookieJar(CookieJar.NO_COOKIES)
            .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(65, TimeUnit.SECONDS).build()

        private fun networkFailure(error: IOException) = if (error is SocketTimeoutException)
            GatewayFailure(504, "Google 评分超时，未重试。") else GatewayFailure(502, "Google 评分连接失败，未重试。")

        private fun rejected(status: Int): Nothing {
            val reason = when (status) {
                400 -> "请检查题目、输入长度和评分档位。"
                401, 403 -> "请检查 Gemini API Key、所属项目和 API 授权。"
                404 -> "请确认该项目可调用所选 Decision 模型。"
                429 -> "该项目的评分额度或请求频率已达上限。"
                else -> "评分服务暂不可用。"
            }
            throw GatewayFailure(status.takeIf { it in 400..599 } ?: 502, "Google 评分 HTTP $status。$reason")
        }
    }

    suspend fun score(key: String, input: JsonObject): JsonObject {
        val model = input["model"].text?.removePrefix("models/")?.takeIf { it in models }
            ?: throw GatewayFailure(400, "评分仅支持 gemini-decision-2 和 gemini-decision-1。")
        val text = input["input"].text?.takeIf { it.isNotBlank() }
            ?: throw GatewayFailure(400, "评分需要文本 input。")
        val questions = (input["questions"] as? JsonObject)?.takeIf { it.isNotEmpty() }
            ?: throw GatewayFailure(400, "评分需要非空 questions。")
        val clean = questions.mapValues { (id, q) ->
            val levels = q["criteria"].items
            if (id.isBlank() || q["type"].text != "score" || q["instructions"].text.isNullOrBlank() ||
                levels.size !in 2..255 || levels.any { it.text.isNullOrBlank() })
                throw GatewayFailure(400, "请使用 score 题目，需要 instructions 和 2 到 255 个评分档位。")
            objectOf("type" to value("score"), "instructions" to q["instructions"], "criteria" to q["criteria"])
        }
        val bytes = objectOf("model" to value(model), "input" to value(text), "questions" to JsonObject(clean)).toString().toByteArray()
        val post = object : RequestBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        }
        val call = client.newCall(Request.Builder().url(ENDPOINT).header("x-goog-api-key", key).post(post).build())
        return suspendCancellableCoroutine { result ->
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = result.resumeWith(Result.failure(networkFailure(e)))
                override fun onResponse(call: Call, response: Response) {
                    result.resumeWith(runCatching {
                        response.use {
                            if (!it.isSuccessful) rejected(it.code)
                            val raw = try { it.body?.byteStream()?.use { stream -> readBounded(stream, 4 * 1024 * 1024) } }
                            catch (e: IOException) { throw networkFailure(e) }
                            validate(raw.orEmpty(), questions)
                        }
                    })
                }
            })
        }
    }

    private fun validate(raw: String, questions: JsonObject): JsonObject {
        fun invalid(): Nothing = throw GatewayFailure(502, "Google 未返回完整有效的评分，已放弃整批结果。")
        val data = try { parseJson(raw) } catch (_: IllegalArgumentException) { invalid() }
        val answers = data["answers"] as? JsonObject ?: invalid()
        if (data["error"].present != null || answers.keys != questions.keys) invalid()
        val scores = answers.mapValues { (id, answer) ->
            val score = answer["score"].number ?: invalid()
            if (answer["error"].present != null || answer["refusal"].present != null ||
                answer["type"].text != "score" || score < 0 || score > questions[id]["criteria"].items.lastIndex) invalid()
            objectOf("type" to value("score"), "score" to value(score),
                "confidence" to value(answer["confidence"].number?.takeIf { it in 0.0..1.0 }))
        }
        val usage = buildJsonObject {
            for (field in listOf("total_input_tokens", "total_output_tokens", "total_tokens"))
                data["usage"][field].integer?.let { put(field, it) }
        }
        return objectOf("answers" to JsonObject(scores), "usage" to usage.takeIf { it.isNotEmpty() })
    }

    fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}
