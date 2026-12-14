package com.vntranslator.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.textfield.TextInputEditText

/**
 * 主配置与启动界面：
 * 持久化管理在线 API 与离线 ML Kit 双模配置，支持下载离线模型及申请悬浮窗、通知、录屏权限
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefsManager: PrefsManager
    private lateinit var offlineTranslator: OfflineTranslator

    private lateinit var tvStatus: TextView
    private lateinit var etApiUrl: TextInputEditText
    private lateinit var etApiKey: TextInputEditText
    private lateinit var etModel: TextInputEditText
    private lateinit var etInterval: TextInputEditText

    private lateinit var tvOfflineModelStatus: TextView
    private lateinit var btnDownloadOfflineModel: MaterialButton
    private lateinit var cbOfflineMode: MaterialCheckBox

    private lateinit var btnOverlayPermission: MaterialButton
    private lateinit var btnStartService: MaterialButton
    private lateinit var btnStopService: MaterialButton

    private var isDownloadingModel = false
    private var isSyncingOfflineCheckbox = false

    // 监听悬浮窗实时切换离线/在线模式，保持主界面复选框与顶部状态同步
    private val prefsChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == PrefsManager.KEY_IS_OFFLINE_MODE) {
                runOnUiThread {
                    syncOfflineCheckboxFromPrefs()
                    refreshStatusText()
                }
            }
        }

    // Android 13+ 通知权限申请回调
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "未授予通知权限，前台服务通知可能不显示（仍可继续申请录屏）",
                Toast.LENGTH_SHORT
            ).show()
        }
        requestMediaProjectionPermission()
    }

    // MediaProjection 录屏权限申请回调
    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, FloatingTranslateService::class.java).apply {
                putExtra(FloatingTranslateService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(FloatingTranslateService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            tvStatus.postDelayed({ refreshStatusText() }, 400)
        } else {
            Toast.makeText(this, "已取消录屏授权，未能启动悬浮翻译", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefsManager = PrefsManager(this)
        offlineTranslator = OfflineTranslator()

        bindViews()
        loadSavedSettings()
        setupListeners()
        checkOfflineModelStatus()
        refreshStatusText()
    }

    override fun onResume() {
        super.onResume()
        prefsManager.registerChangeListener(prefsChangeListener)
        syncOfflineCheckboxFromPrefs()
        if (!isDownloadingModel) {
            checkOfflineModelStatus()
        }
        refreshStatusText()
    }

    override fun onPause() {
        prefsManager.unregisterChangeListener(prefsChangeListener)
        saveCurrentSettings()
        super.onPause()
    }

    override fun onDestroy() {
        offlineTranslator.close()
        super.onDestroy()
    }

    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        etApiUrl = findViewById(R.id.etApiUrl)
        etApiKey = findViewById(R.id.etApiKey)
        etModel = findViewById(R.id.etModel)
        etInterval = findViewById(R.id.etInterval)

        tvOfflineModelStatus = findViewById(R.id.tvOfflineModelStatus)
        btnDownloadOfflineModel = findViewById(R.id.btnDownloadOfflineModel)
        cbOfflineMode = findViewById(R.id.cbOfflineMode)

        btnOverlayPermission = findViewById(R.id.btnOverlayPermission)
        btnStartService = findViewById(R.id.btnStartService)
        btnStopService = findViewById(R.id.btnStopService)
    }

    private fun loadSavedSettings() {
        etApiUrl.setText(prefsManager.apiUrl.ifBlank { PrefsManager.DEFAULT_API_URL })
        etApiKey.setText(prefsManager.apiKey)
        etModel.setText(prefsManager.modelName.ifBlank { PrefsManager.DEFAULT_MODEL_NAME })
        etInterval.setText(prefsManager.scanIntervalSec.toString())
        syncOfflineCheckboxFromPrefs()
    }

    private fun syncOfflineCheckboxFromPrefs() {
        isSyncingOfflineCheckbox = true
        cbOfflineMode.isChecked = prefsManager.isOfflineMode
        isSyncingOfflineCheckbox = false
    }

    private fun saveCurrentSettings() {
        val url = etApiUrl.text?.toString()?.trim().orEmpty()
        val key = etApiKey.text?.toString()?.trim().orEmpty()
        val model = etModel.text?.toString()?.trim().orEmpty()
        val intervalText = etInterval.text?.toString()?.trim().orEmpty()

        prefsManager.apiUrl = url.ifEmpty { PrefsManager.DEFAULT_API_URL }
        prefsManager.apiKey = key
        prefsManager.modelName = model.ifEmpty { PrefsManager.DEFAULT_MODEL_NAME }

        val parsedInterval = intervalText.toFloatOrNull() ?: PrefsManager.DEFAULT_SCAN_INTERVAL_SEC
        val clampedInterval = parsedInterval.coerceAtLeast(PrefsManager.MIN_SCAN_INTERVAL_SEC)
        prefsManager.scanIntervalSec = clampedInterval
    }

    private fun checkOfflineModelStatus() {
        offlineTranslator.isModelDownloaded { downloaded ->
            if (isFinishing || isDestroyed || isDownloadingModel) return@isModelDownloaded
            if (downloaded) {
                tvOfflineModelStatus.text = getString(R.string.offline_status_ready)
                tvOfflineModelStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.color_secondary)
                )
            } else {
                tvOfflineModelStatus.text = getString(R.string.offline_status_not_downloaded)
                tvOfflineModelStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.color_text_secondary)
                )
            }
        }
    }

    private fun startOfflineModelDownload() {
        if (isDownloadingModel) return
        isDownloadingModel = true
        btnDownloadOfflineModel.isEnabled = false
        tvOfflineModelStatus.text = getString(R.string.offline_status_downloading)
        tvOfflineModelStatus.setTextColor(ContextCompat.getColor(this, R.color.color_primary))

        offlineTranslator.downloadModel(
            onSuccess = {
                if (isFinishing || isDestroyed) return@downloadModel
                isDownloadingModel = false
                btnDownloadOfflineModel.isEnabled = true
                tvOfflineModelStatus.text = getString(R.string.offline_status_ready)
                tvOfflineModelStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.color_secondary)
                )
                Toast.makeText(this, "离线翻译模型已就绪", Toast.LENGTH_SHORT).show()
            },
            onError = { reason ->
                if (isFinishing || isDestroyed) return@downloadModel
                isDownloadingModel = false
                btnDownloadOfflineModel.isEnabled = true
                tvOfflineModelStatus.text = "离线模型：下载失败（$reason）"
                tvOfflineModelStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.color_danger)
                )
                Toast.makeText(this, "模型下载失败：$reason", Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun setupListeners() {
        btnDownloadOfflineModel.setOnClickListener {
            startOfflineModelDownload()
        }

        cbOfflineMode.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingOfflineCheckbox) return@setOnCheckedChangeListener
            prefsManager.isOfflineMode = isChecked
            refreshStatusText()
        }

        btnOverlayPermission.setOnClickListener {
            saveCurrentSettings()
            if (Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "悬浮窗权限已授予", Toast.LENGTH_SHORT).show()
                refreshStatusText()
            } else {
                openOverlayPermissionSettings()
            }
        }

        btnStartService.setOnClickListener {
            saveCurrentSettings()

            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予「显示在其他应用上层」悬浮窗权限", Toast.LENGTH_LONG).show()
                openOverlayPermissionSettings()
                return@setOnClickListener
            }

            if (!prefsManager.isOfflineMode && prefsManager.apiKey.isBlank()) {
                Toast.makeText(this, "提示：在线模式尚未填写 API Key，也可在悬浮条随时切为离线", Toast.LENGTH_SHORT).show()
            }

            // Android 13+ 先检查并申请通知权限，再发起 MediaProjection 录屏授权
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val hasNotifyPerm = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasNotifyPerm) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    return@setOnClickListener
                }
            }

            requestMediaProjectionPermission()
        }

        btnStopService.setOnClickListener {
            stopService(Intent(this, FloatingTranslateService::class.java))
            Toast.makeText(this, "已发送停止服务指令", Toast.LENGTH_SHORT).show()
            tvStatus.postDelayed({ refreshStatusText() }, 250)
        }
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun requestMediaProjectionPermission() {
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun refreshStatusText() {
        val overlayState = if (Settings.canDrawOverlays(this)) "已授权" else "未授权"
        val serviceState = if (FloatingTranslateService.isRunning) "运行中" else "未启动"
        val modeState = if (prefsManager.isOfflineMode) "离线极速" else "在线 API"
        val regionDesc = prefsManager.getCaptureRectDescription()
        tvStatus.text = "悬浮窗：$overlayState  |  服务：$serviceState  |  模式：$modeState\n识别区域：$regionDesc"
    }
}
