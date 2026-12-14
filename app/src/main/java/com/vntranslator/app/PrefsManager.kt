package com.vntranslator.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Rect
import kotlin.math.roundToInt

/**
 * 本地配置持久化管理类（基于 SharedPreferences）
 */
class PrefsManager(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    var apiUrl: String
        get() = prefs.getString(KEY_API_URL, DEFAULT_API_URL).orEmpty()
        set(value) {
            prefs.edit().putString(KEY_API_URL, value.trim()).apply()
        }

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_API_KEY, value.trim()).apply()
        }

    var modelName: String
        get() = prefs.getString(KEY_MODEL_NAME, DEFAULT_MODEL_NAME).orEmpty()
        set(value) {
            prefs.edit().putString(KEY_MODEL_NAME, value.trim()).apply()
        }

    var scanIntervalSec: Float
        get() = prefs.getFloat(KEY_SCAN_INTERVAL, DEFAULT_SCAN_INTERVAL_SEC)
            .coerceAtLeast(MIN_SCAN_INTERVAL_SEC)
        set(value) {
            val safeValue = value.coerceAtLeast(MIN_SCAN_INTERVAL_SEC)
            prefs.edit().putFloat(KEY_SCAN_INTERVAL, safeValue).apply()
        }

    var isOfflineMode: Boolean
        get() = prefs.getBoolean(KEY_IS_OFFLINE_MODE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_IS_OFFLINE_MODE, value).apply()
        }

    fun registerChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    fun hasCustomRect(): Boolean {
        return prefs.getBoolean(KEY_HAS_RECT, false)
    }

    /**
     * 保存用户手动框选的屏幕绝对坐标区域及框选时的屏幕尺寸
     */
    fun saveCaptureRect(rect: Rect, screenWidth: Int, screenHeight: Int) {
        prefs.edit()
            .putBoolean(KEY_HAS_RECT, true)
            .putInt(KEY_RECT_LEFT, rect.left)
            .putInt(KEY_RECT_TOP, rect.top)
            .putInt(KEY_RECT_RIGHT, rect.right)
            .putInt(KEY_RECT_BOTTOM, rect.bottom)
            .putInt(KEY_RECT_SCREEN_W, screenWidth)
            .putInt(KEY_RECT_SCREEN_H, screenHeight)
            .apply()
    }

    /**
     * 获取当前屏幕对应的截取区域 Rect：
     * - 未框选时默认截取屏幕底部 30% 区域
     * - 若屏幕发生横竖屏旋转，按比例安全映射并裁剪在合法边界内
     */
    fun getCaptureRect(currentScreenW: Int, currentScreenH: Int): Rect {
        val safeW = currentScreenW.coerceAtLeast(1)
        val safeH = currentScreenH.coerceAtLeast(1)

        if (!hasCustomRect()) {
            return defaultBottomRect(safeW, safeH)
        }

        val savedLeft = prefs.getInt(KEY_RECT_LEFT, 0)
        val savedTop = prefs.getInt(KEY_RECT_TOP, 0)
        val savedRight = prefs.getInt(KEY_RECT_RIGHT, safeW)
        val savedBottom = prefs.getInt(KEY_RECT_BOTTOM, safeH)
        val savedW = prefs.getInt(KEY_RECT_SCREEN_W, safeW).coerceAtLeast(1)
        val savedH = prefs.getInt(KEY_RECT_SCREEN_H, safeH).coerceAtLeast(1)

        val mappedRect = if (savedW == safeW && savedH == safeH) {
            Rect(savedLeft, savedTop, savedRight, savedBottom)
        } else {
            val scaleX = safeW.toFloat() / savedW.toFloat()
            val scaleY = safeH.toFloat() / savedH.toFloat()
            Rect(
                (savedLeft * scaleX).roundToInt(),
                (savedTop * scaleY).roundToInt(),
                (savedRight * scaleX).roundToInt(),
                (savedBottom * scaleY).roundToInt()
            )
        }

        val left = mappedRect.left.coerceIn(0, safeW - 1)
        val top = mappedRect.top.coerceIn(0, safeH - 1)
        val right = mappedRect.right.coerceIn(left + 1, safeW)
        val bottom = mappedRect.bottom.coerceIn(top + 1, safeH)

        return if (right - left < 20 || bottom - top < 20) {
            defaultBottomRect(safeW, safeH)
        } else {
            Rect(left, top, right, bottom)
        }
    }

    fun getCaptureRectDescription(): String {
        if (!hasCustomRect()) {
            return "默认区域（屏幕底部 30%）"
        }
        val l = prefs.getInt(KEY_RECT_LEFT, 0)
        val t = prefs.getInt(KEY_RECT_TOP, 0)
        val r = prefs.getInt(KEY_RECT_RIGHT, 0)
        val b = prefs.getInt(KEY_RECT_BOTTOM, 0)
        return "已框选 ($l, $t) - ($r, $b)"
    }

    private fun defaultBottomRect(screenW: Int, screenH: Int): Rect {
        val top = (screenH * 0.70f).roundToInt().coerceIn(0, screenH - 1)
        return Rect(0, top, screenW, screenH)
    }

    companion object {
        private const val PREFS_NAME = "vn_translator_prefs"

        private const val KEY_API_URL = "api_url"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL_NAME = "model_name"
        private const val KEY_SCAN_INTERVAL = "scan_interval_sec"
        const val KEY_IS_OFFLINE_MODE = "is_offline_mode"

        private const val KEY_HAS_RECT = "has_capture_rect"
        private const val KEY_RECT_LEFT = "rect_left"
        private const val KEY_RECT_TOP = "rect_top"
        private const val KEY_RECT_RIGHT = "rect_right"
        private const val KEY_RECT_BOTTOM = "rect_bottom"
        private const val KEY_RECT_SCREEN_W = "rect_screen_w"
        private const val KEY_RECT_SCREEN_H = "rect_screen_h"

        const val DEFAULT_API_URL = "https://api.siliconflow.cn/v1/chat/completions"
        const val DEFAULT_MODEL_NAME = "Qwen/Qwen2.5-7B-Instruct"
        const val DEFAULT_SCAN_INTERVAL_SEC = 1.2f
        const val MIN_SCAN_INTERVAL_SEC = 0.3f
    }
}
