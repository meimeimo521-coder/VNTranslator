package com.vntranslator.app

import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * OpenAI 兼容聊天补全接口翻译客户端（基于全局复用 OkHttpClient + SSE 流式解析 + Qwen3 防思考适配）
 */
class OpenAiTranslator {

    private val callLock = Any()
    private var activeCall: Call? = null

    /**
     * 立即取消当前尚未完成的网络请求，防止快速翻页时请求堆积
     */
    fun cancelActiveCall() {
        val callToCancel = synchronized(callLock) {
            val current = activeCall
            activeCall = null
            current
        }
        callToCancel?.cancel()
    }

    /**
     * 异步发起流式翻译请求：
     * - 支持 `/v1` 或 `/v1/` 结尾 URL 自动补全为 `/v1/chat/completions`
     * - 针对 Qwen3 系列模型自动追加 `\n/no_think` 软开关并过滤 `<think>...</think>` 思考块
     * - 支持 SSE `data: ` 逐帧实时回调 `onStreamUpdate`，并兼容非流式普通 JSON 响应兜底
     */
    fun translateAsync(
        apiUrl: String,
        apiKey: String,
        model: String,
        englishText: String,
        onStreamUpdate: ((String) -> Unit)? = null,
        onResult: (Result<String>) -> Unit
    ): Call? {
        val normalizedUrl = normalizeEndpointUrl(apiUrl)
        val cleanKey = apiKey.trim()
        val cleanModel = model.trim()

        if (normalizedUrl.isEmpty()) {
            onResult(Result.failure(IllegalArgumentException("请先在主界面配置 API Base URL")))
            return null
        }
        if (cleanKey.isEmpty()) {
            onResult(Result.failure(IllegalArgumentException("请先在主界面填写 API Key")))
            return null
        }
        if (cleanModel.isEmpty()) {
            onResult(Result.failure(IllegalArgumentException("请先在主界面填写 Model 名称")))
            return null
        }

        // 若模型名称包含 qwen3（忽略大小写），通过 user 末尾软开关关闭深度思考以大幅降低首字延迟
        val userContent = if (cleanModel.contains("qwen3", ignoreCase = true)) {
            "$englishText\n/no_think"
        } else {
            englishText
        }

        val payload = try {
            val systemMsg = JSONObject()
                .put("role", "system")
                .put("content", SYSTEM_PROMPT)
            val userMsg = JSONObject()
                .put("role", "user")
                .put("content", userContent)
            val messages = JSONArray()
                .put(systemMsg)
                .put(userMsg)

            JSONObject()
                .put("model", cleanModel)
                .put("stream", true)
                .put("temperature", 0.3)
                .put("max_tokens", 256)
                .put("messages", messages)
                .toString()
        } catch (e: Exception) {
            onResult(Result.failure(IllegalStateException("构造请求 JSON 失败：${e.message}")))
            return null
        }

        val request = try {
            Request.Builder()
                .url(normalizedUrl)
                .addHeader("Authorization", "Bearer $cleanKey")
                .addHeader("Content-Type", "application/json; charset=utf-8")
                .addHeader("Accept", "text/event-stream, application/json")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: Exception) {
            onResult(Result.failure(IllegalArgumentException("API URL 格式无效：${e.message}")))
            return null
        }

        // 新请求触发时立即取消上一个未完成的请求
        cancelActiveCall()

        val call = sharedClient.newCall(request)
        synchronized(callLock) {
            activeCall = call
        }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                clearCallIfCurrent(call)
                if (call.isCanceled()) return
                val reason = e.message?.take(100) ?: e.javaClass.simpleName
                onResult(Result.failure(IOException("网络请求失败：$reason", e)))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { resp ->
                        if (!resp.isSuccessful) {
                            val errBody = try {
                                resp.body?.string().orEmpty()
                            } catch (_: Exception) {
                                ""
                            }
                            if (call.isCanceled()) return
                            val apiError = extractErrorMessage(errBody)
                            val shortMsg = if (apiError.isNotEmpty()) {
                                "HTTP ${resp.code}: $apiError"
                            } else {
                                "HTTP ${resp.code}: ${resp.message.ifBlank { "接口返回错误" }}"
                            }
                            onResult(Result.failure(IOException(shortMsg.take(140))))
                            return
                        }

                        val responseBody = resp.body
                        if (responseBody == null) {
                            if (!call.isCanceled()) {
                                onResult(Result.failure(IOException("接口响应体为空")))
                            }
                            return
                        }

                        var sawSseDataLine = false
                        val rawStreamContent = StringBuilder()
                        val fallbackJsonBody = StringBuilder()
                        var lastEmittedVisible = ""

                        BufferedReader(
                            InputStreamReader(responseBody.byteStream(), Charsets.UTF_8)
                        ).use { reader ->
                            while (true) {
                                if (call.isCanceled()) return
                                val line = reader.readLine() ?: break
                                val trimmed = line.trim()

                                if (trimmed.isEmpty() || trimmed.startsWith(":")) {
                                    continue
                                }

                                if (trimmed.startsWith("data:")) {
                                    sawSseDataLine = true
                                    val dataPayload = trimmed.removePrefix("data:").trim()
                                    if (dataPayload == "[DONE]") {
                                        break
                                    }
                                    if (dataPayload.isEmpty()) {
                                        continue
                                    }

                                    try {
                                        val chunkJson = JSONObject(dataPayload)
                                        // 兼容部分网关在 HTTP 200 SSE 帧内返回 error 对象
                                        if (chunkJson.has("error") && !chunkJson.isNull("error") && rawStreamContent.isEmpty()) {
                                            val streamErr = extractErrorMessage(dataPayload)
                                            onResult(
                                                Result.failure(
                                                    IOException(streamErr.ifBlank { "流式接口返回错误" }.take(140))
                                                )
                                            )
                                            return
                                        }

                                        val piece = extractDeltaOrMessagePiece(chunkJson)
                                        if (piece.isNotEmpty()) {
                                            rawStreamContent.append(piece)
                                            val visible = sanitizeThinkContent(
                                                raw = rawStreamContent.toString(),
                                                isStreaming = true
                                            )
                                            if (visible.isNotEmpty() && visible != lastEmittedVisible) {
                                                lastEmittedVisible = visible
                                                onStreamUpdate?.invoke(visible)
                                            }
                                        }
                                    } catch (_: Exception) {
                                        // 忽略个别非标准心跳/元数据帧，继续解析后续 SSE 帧
                                    }
                                } else if (!sawSseDataLine) {
                                    fallbackJsonBody.append(line).append('\n')
                                }
                            }
                        }

                        if (call.isCanceled()) return

                        if (sawSseDataLine) {
                            val finalText = sanitizeThinkContent(
                                raw = rawStreamContent.toString(),
                                isStreaming = false
                            )
                            if (finalText.isEmpty()) {
                                onResult(Result.failure(IllegalStateException("接口返回译文为空")))
                            } else {
                                onResult(Result.success(finalText))
                            }
                        } else {
                            // 服务端未按 SSE 返回时，自动回退按普通完整 JSON 响应解析
                            parseNonStreamingFallback(fallbackJsonBody.toString(), onResult)
                        }
                    }
                } catch (e: IOException) {
                    if (call.isCanceled()) return
                    val reason = e.message?.take(100) ?: e.javaClass.simpleName
                    onResult(Result.failure(IOException("读取流式响应中断：$reason", e)))
                } catch (e: Exception) {
                    if (call.isCanceled()) return
                    onResult(Result.failure(IllegalStateException("处理响应异常：${e.message?.take(80)}")))
                } finally {
                    clearCallIfCurrent(call)
                }
            }
        })
        return call
    }

    private fun clearCallIfCurrent(call: Call) {
        synchronized(callLock) {
            if (activeCall === call) {
                activeCall = null
            }
        }
    }

    /**
     * 提取单个 SSE JSON 帧中的 choices[0].delta.content（忽略 reasoning_content 与 null 值）
     */
    private fun extractDeltaOrMessagePiece(chunkJson: JSONObject): String {
        val choices = chunkJson.optJSONArray("choices") ?: return ""
        if (choices.length() == 0) return ""
        val firstChoice = choices.optJSONObject(0) ?: return ""

        val deltaObj = firstChoice.optJSONObject("delta")
        if (deltaObj != null && !deltaObj.isNull("content")) {
            return deltaObj.optString("content", "")
        }

        // 兼容少数服务端在 data 帧中直接塞 message.content
        val messageObj = firstChoice.optJSONObject("message")
        if (messageObj != null && !messageObj.isNull("content")) {
            return messageObj.optString("content", "")
        }
        return ""
    }

    /**
     * 非流式普通 JSON 兜底解析（提取 choices[0].message.content 并同样过滤思考标签）
     */
    private fun parseNonStreamingFallback(
        bodyText: String,
        onResult: (Result<String>) -> Unit
    ) {
        val trimmedBody = bodyText.trim()
        if (trimmedBody.isEmpty()) {
            onResult(Result.failure(IllegalStateException("接口返回内容为空")))
            return
        }

        try {
            val json = JSONObject(trimmedBody)
            if (json.has("error") && !json.isNull("error")) {
                val err = extractErrorMessage(trimmedBody)
                onResult(Result.failure(IOException(err.ifBlank { "接口返回错误" }.take(140))))
                return
            }

            val choices = json.optJSONArray("choices")
            if (choices == null || choices.length() == 0) {
                onResult(Result.failure(IllegalStateException("接口未返回 choices 数据")))
                return
            }
            val firstChoice = choices.getJSONObject(0)
            val messageObj = firstChoice.optJSONObject("message")
            val rawContent = if (messageObj != null && !messageObj.isNull("content")) {
                messageObj.optString("content", "")
            } else {
                ""
            }
            val cleanContent = sanitizeThinkContent(rawContent, isStreaming = false)
            if (cleanContent.isEmpty()) {
                onResult(Result.failure(IllegalStateException("接口返回译文为空")))
            } else {
                onResult(Result.success(cleanContent))
            }
        } catch (e: Exception) {
            onResult(Result.failure(IllegalStateException("解析响应 JSON 失败：${e.message?.take(80)}")))
        }
    }

    /**
     * 过滤 Qwen3 / R1 等推理模型可能输出的 `<think>...</think>` 思考过程：
     * - 若流式接收中遇到尚未闭合的 `<think>` 块，则暂不上屏后续思考内容，直至 `</think>` 闭合
     */
    private fun sanitizeThinkContent(raw: String, isStreaming: Boolean): String {
        if (raw.isEmpty()) return ""

        // 1. 移除所有已闭合的 <think>...</think> 块
        var cleaned = raw.replace(CLOSED_THINK_REGEX, "")

        // 2. 兼容部分推理框架将 <think> 放在模板前缀、流中仅输出 "... </think>正文" 的场景
        val orphanCloseIdx = cleaned.lastIndexOf(THINK_CLOSE_TAG, ignoreCase = true)
        if (orphanCloseIdx >= 0) {
            cleaned = cleaned.substring(orphanCloseIdx + THINK_CLOSE_TAG.length)
        }

        // 3. 若仍存在未闭合的 <think>，截断其后正在生成的思考内容暂不显示
        val openIdx = cleaned.indexOf(THINK_OPEN_TAG, ignoreCase = true)
        if (openIdx >= 0) {
            cleaned = cleaned.substring(0, openIdx)
        } else if (isStreaming) {
            // 流式首帧若恰好收到 "<think>" 的半截前缀（如 "<"、"<th"），暂缓上屏防止标签闪烁
            val leading = cleaned.trimStart()
            if (leading.isNotEmpty() &&
                leading.length < THINK_OPEN_TAG.length &&
                THINK_OPEN_TAG.startsWith(leading, ignoreCase = true)
            ) {
                return ""
            }
        }

        return cleaned.trim()
    }

    /**
     * 智能补全 Base URL：去除首尾空白，若以 `/v1` 或 `/v1/` 结尾则自动补全为 `/v1/chat/completions`
     */
    private fun normalizeEndpointUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        return when {
            trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/chat/completions"
            trimmed.endsWith("/v1/", ignoreCase = true) -> "${trimmed}chat/completions"
            else -> trimmed
        }
    }

    private fun extractErrorMessage(bodyText: String): String {
        if (bodyText.isBlank()) return ""
        return try {
            val root = JSONObject(bodyText)
            val errorObj = root.optJSONObject("error")
            when {
                errorObj != null -> errorObj.optString("message", "").ifBlank {
                    errorObj.optString("code", "")
                }
                root.has("message") -> root.optString("message", "")
                else -> bodyText.take(100)
            }
        } catch (_: Exception) {
            bodyText.take(100)
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        // 39 字精简提示词，显著减少首 Token 预处理开销
        private const val SYSTEM_PROMPT =
            "你是视觉小说译者。将英文台词自然译为中文口语，保留语气，只输出译文，不要解释。"

        private const val THINK_OPEN_TAG = "<think>"
        private const val THINK_CLOSE_TAG = "</think>"
        private val CLOSED_THINK_REGEX = Regex("(?is)<think>.*?</think>")

        // 全局复用单例 OkHttpClient 与长连接池（最多 5 个空闲连接，保持 5 分钟），省去重复握手耗时
        private val sharedClient: OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
