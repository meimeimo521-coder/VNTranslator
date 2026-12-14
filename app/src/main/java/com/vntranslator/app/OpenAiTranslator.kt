package com.vntranslator.app

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * OpenAI 兼容聊天补全接口翻译客户端（基于 OkHttp + 安卓内置 org.json）
 */
class OpenAiTranslator {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    /**
     * 异步发起翻译请求，返回 OkHttp Call 以便外部按需取消
     */
    fun translateAsync(
        apiUrl: String,
        apiKey: String,
        model: String,
        englishText: String,
        onResult: (Result<String>) -> Unit
    ): Call? {
        val cleanUrl = apiUrl.trim()
        val cleanKey = apiKey.trim()
        val cleanModel = model.trim()

        if (cleanUrl.isEmpty()) {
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

        val payload = try {
            val systemMsg = JSONObject()
                .put("role", "system")
                .put("content", SYSTEM_PROMPT)
            val userMsg = JSONObject()
                .put("role", "user")
                .put("content", englishText)
            val messages = JSONArray()
                .put(systemMsg)
                .put(userMsg)

            JSONObject()
                .put("model", cleanModel)
                .put("temperature", 0.3)
                .put("messages", messages)
                .toString()
        } catch (e: Exception) {
            onResult(Result.failure(IllegalStateException("构造请求 JSON 失败：${e.message}")))
            return null
        }

        val request = try {
            Request.Builder()
                .url(cleanUrl)
                .addHeader("Authorization", "Bearer $cleanKey")
                .addHeader("Content-Type", "application/json; charset=utf-8")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: Exception) {
            onResult(Result.failure(IllegalArgumentException("API URL 格式无效：${e.message}")))
            return null
        }

        val call = client.newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (call.isCanceled()) return
                val reason = e.message?.take(100) ?: e.javaClass.simpleName
                onResult(Result.failure(IOException("网络请求失败：$reason", e)))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    val bodyText = try {
                        resp.body?.string().orEmpty()
                    } catch (e: Exception) {
                        onResult(Result.failure(IOException("读取响应失败：${e.message}")))
                        return
                    }

                    if (!resp.isSuccessful) {
                        val apiError = extractErrorMessage(bodyText)
                        val shortMsg = if (apiError.isNotEmpty()) {
                            "HTTP ${resp.code}: $apiError"
                        } else {
                            "HTTP ${resp.code}: ${resp.message.ifBlank { "接口返回错误" }}"
                        }
                        onResult(Result.failure(IOException(shortMsg.take(140))))
                        return
                    }

                    try {
                        val json = JSONObject(bodyText)
                        val choices = json.optJSONArray("choices")
                        if (choices == null || choices.length() == 0) {
                            onResult(Result.failure(IllegalStateException("接口未返回 choices 数据")))
                            return
                        }
                        val firstChoice = choices.getJSONObject(0)
                        val messageObj = firstChoice.optJSONObject("message")
                        val content = messageObj?.optString("content", "").orEmpty().trim()
                        if (content.isEmpty()) {
                            onResult(Result.failure(IllegalStateException("接口返回译文为空")))
                        } else {
                            onResult(Result.success(content))
                        }
                    } catch (e: Exception) {
                        onResult(Result.failure(IllegalStateException("解析响应 JSON 失败：${e.message?.take(80)}")))
                    }
                }
            }
        })
        return call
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
        private const val SYSTEM_PROMPT =
            "你是视觉小说专业本地化译者，请将以下英文台词翻译为自然流畅、口语化的简体中文，保留角色语气与俚语感，只输出中文译文，不要任何解释。"
    }
}
