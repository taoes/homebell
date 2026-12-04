package com.homebell.mobile

import android.content.Intent
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.homebell.core.config.AppSettings
import com.homebell.core.config.FeatureFlags
import com.homebell.core.signaling.ConnectionState
import com.homebell.core.signaling.SignalingClient
import com.homebell.mobile.databinding.ActivitySettingsBinding
import kotlinx.coroutines.launch

/**
 * SettingsActivity — 可配置信令地址 / SFU 开关 / 摄像头权限。
 *
 * 所有设置通过 AppSettings 写 SharedPreferences，立即可被 SignalingClient/FeatureFlags 读取。
 * 测试连接按钮异步检测 WebSocket 可达性，结果写到 connectionTestResult StateFlow。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 回退
        binding.backButton.setOnClickListener { finish() }

        // 实时展示信令服务连接状态
        lifecycleScope.launch {
            SignalingClient.sharedState.collect { state ->
                val (text, colorRes) = when (state) {
                    ConnectionState.CONNECTED -> "已连接" to R.color.homebell_online
                    ConnectionState.CONNECTING,
                    ConnectionState.RECONNECTING,
                    ConnectionState.NETWORK_LOSS -> "连接中" to R.color.homebell_unknown
                    ConnectionState.FAILED -> "连接失败" to R.color.homebell_offline
                    else -> "未连接" to R.color.homebell_text_secondary
                }
                runOnUiThread {
                    binding.serviceStatusText.text = text
                    binding.serviceStatusText.setTextColor(getColor(colorRes))
                    binding.serviceStatusDot.backgroundTintList =
                        android.content.res.ColorStateList.valueOf(getColor(colorRes))
                }
            }
        }

        // 加载当前值
        binding.signalingUrlEdit.setText(AppSettings.getSignalingUrl(this))
        binding.apiTokenEdit.setText(AppSettings.getApiToken(this))
        binding.mediaBridgeSwitch.isChecked = AppSettings.isMediaBridgeEnabled(this)
        binding.cameraSwitch.isChecked = AppSettings.isCameraAllowed(this)
        binding.keepAliveSwitch.isChecked = AppSettings.isKeepAliveEnabled(this)
        binding.deviceIdText.text = if (FeatureFlags.DEVICE_ID_PHONE == "phone")
            getString(R.string.card_device_id_phone) else FeatureFlags.DEVICE_ID_PHONE

        // 预设下拉（LAN 常用地址）
        val presets = listOf(getString(R.string.preset_custom)) + AppSettings.LAN_PRESETS
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, presets)
        binding.presetSpinner.adapter = adapter
        binding.presetSpinner.setSelection(0)
        binding.presetSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (position > 0) {
                    binding.signalingUrlEdit.setText(AppSettings.LAN_PRESETS[position - 1])
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        })

        // 自动保存（退出 onPause 时）
        binding.mediaBridgeSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setMediaBridgeEnabled(this, checked)
        }
        binding.cameraSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setCameraAllowed(this, checked)
        }
        binding.keepAliveSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setKeepAliveEnabled(this, checked)
            if (checked) {
                com.homebell.mobile.service.SignalingService.start(this)
            } else {
                com.homebell.mobile.service.SignalingService.stop(this)
            }
        }

        // 忽略电池优化 — 跳转系统设置（部分 ROM 直接弹本 App 白名单对话框）
        binding.batteryRow.setOnClickListener {
            try {
                val pm = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M &&
                    !pm.isIgnoringBatteryOptimizations(packageName)
                ) {
                    @Suppress("BatteryLife")
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                } else {
                    startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            } catch (t: Throwable) {
                // 个别 ROM 不支持定向请求 → 退回电池优化总列表
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Throwable) {
                    Toast.makeText(this, "无法打开电池优化设置", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // 测试连接
        binding.testConnectionButton.setOnClickListener {
            val url = binding.signalingUrlEdit.text.toString().trim()
            if (url.isBlank()) {
                Toast.makeText(this, "请先填写信令地址", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // 先保存当前输入
            AppSettings.setSignalingUrl(this, url)
            binding.testResultText.visibility = android.view.View.VISIBLE
            binding.testResultText.text = getString(R.string.card_signaling_testing)
            AppSettings.testSignalingConnection(this, url)
        }

        // 观察测试结果
        lifecycleScope.launch {
            AppSettings.connectionTestResult.collect { result ->
                result ?: return@collect
                runOnUiThread {
                    when (result) {
                        is AppSettings.ConnectionTestResult.Testing -> {
                            binding.testResultText.text = getString(R.string.card_signaling_testing)
                            binding.testResultText.setTextColor(getColor(R.color.homebell_text_secondary))
                        }
                        is AppSettings.ConnectionTestResult.Success -> {
                            binding.testResultText.text = getString(R.string.card_signaling_latency, result.latencyMs)
                            binding.testResultText.setTextColor(getColor(R.color.homebell_online))
                        }
                        is AppSettings.ConnectionTestResult.Fail -> {
                            binding.testResultText.text = getString(R.string.card_signaling_fail, result.reason)
                            binding.testResultText.setTextColor(getColor(R.color.homebell_offline))
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // 保存信令 URL（用户没点测试也会存）
        val url = binding.signalingUrlEdit.text.toString().trim()
        if (url.isNotBlank()) {
            AppSettings.setSignalingUrl(this, url)
        }
        AppSettings.setApiToken(this, binding.apiTokenEdit.text.toString())
    }
}
