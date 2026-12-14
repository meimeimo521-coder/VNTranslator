package com.vntranslator.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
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
import com.google.android.material.textfield.TextInputEditText

/**
 * 主配置与启动界面：
 * 持久化管理 API URL、API Key、Model 与扫描间隔，并负责申请悬浮窗、通知及录屏权限
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefsManager: PrefsManager

    private lateinit var tvStatus: TextView
    private lateinit var etApiUrl: TextInputEditText
    private lateinit var etApiKey: TextInputEditText
    private lateinit var etModel: TextInputEditText
    private lateinit var etInterval: TextInputEditText

    private lateinit var btnOverlayPermission: MaterialButton
    private lateinit var btnStartService: MaterialButton
    private lateinit var btnStopService: MaterialButton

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
        bindViews()
        loadSavedSettings()
        setupListeners()
        refreshStatusText()
    }

    override fun onResume() {
        super.onResume()
        refreshStatusText()
    }

    override fun onPause() {
        super.onPause()
        saveCurrentSettings()
    }

    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        etApiUrl = findViewById(R.id.etApiUrl)
        etApiKey = findViewById(R.id.etApiKey)
        etModel = findViewById(R.id.etModel)
        etInterval = findViewById(R.id.etInterval)

        btnOverlayPermission = findViewById(R.id.btnOverlayPermission)
        btnStartService = findViewById(R.id.btnStartService)
        btnStopService = findViewById(R.id.btnStopService)
    }

    private fun loadSavedSettings() {
        etApiUrl.setText(prefsManager.apiUrl.ifBlank { PrefsManager.DEFAULT_API_URL })
        etApiKey.setText(prefsManager.apiKey)
        etModel.setText(prefsManager.modelName.ifBlank { PrefsManager.DEFAULT_MODEL_NAME })
        etInterval.setText(prefsManager.scanIntervalSec.toString())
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

    private fun setupListeners() {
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

            if (prefsManager.apiKey.isBlank()) {
                Toast.makeText(this, "提示：尚未填写 API Key，翻译时会报错提醒", Toast.LENGTH_SHORT).show()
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
        val regionDesc = prefsManager.getCaptureRectDescription()
        tvStatus.text = "悬浮窗：$overlayState  |  服务：$serviceState\n识别区域：$regionDesc"
    }
}
