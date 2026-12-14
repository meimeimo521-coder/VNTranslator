package com.vntranslator.app

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions

/**
 * Google ML Kit 纯离线英译中翻译引擎封装
 */
class OfflineTranslator {

    private val translator: Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.CHINESE)
            .build()
    )

    private val chineseModel: TranslateRemoteModel =
        TranslateRemoteModel.Builder(TranslateLanguage.CHINESE).build()

    /**
     * 检查中文离线翻译模型是否已下载至本机
     */
    fun isModelDownloaded(onResult: (Boolean) -> Unit) {
        RemoteModelManager.getInstance()
            .isModelDownloaded(chineseModel)
            .addOnSuccessListener { downloaded ->
                onResult(downloaded == true)
            }
            .addOnFailureListener {
                onResult(false)
            }
    }

    /**
     * 按需下载英译中离线模型（不限制仅 Wi-Fi，支持移动网络下载）
     */
    fun downloadModel(onSuccess: () -> Unit, onError: (String) -> Unit) {
        val conditions = DownloadConditions.Builder().build()
        translator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener {
                onSuccess()
            }
            .addOnFailureListener { e ->
                val reason = e.message?.take(100) ?: e.javaClass.simpleName
                onError(reason)
            }
    }

    /**
     * 执行纯本地英译中翻译，调用前先确认模型已下载
     */
    fun translate(
        text: String,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        isModelDownloaded { downloaded ->
            if (!downloaded) {
                onError("离线模型未下载，请先回主界面开代理下载")
                return@isModelDownloaded
            }

            translator.translate(text)
                .addOnSuccessListener { translatedText ->
                    val clean = translatedText?.trim().orEmpty()
                    if (clean.isEmpty()) {
                        onError("离线翻译返回结果为空")
                    } else {
                        onSuccess(clean)
                    }
                }
                .addOnFailureListener { e ->
                    val reason = e.message?.take(100) ?: e.javaClass.simpleName
                    onError("离线翻译失败：$reason")
                }
        }
    }

    /**
     * 释放底层翻译器资源，防止内存泄漏
     */
    fun close() {
        try {
            translator.close()
        } catch (_: Exception) {
        }
    }
}
