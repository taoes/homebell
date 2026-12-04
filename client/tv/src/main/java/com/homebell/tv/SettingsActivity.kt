package com.homebell.tv

import android.content.Intent
import android.os.Bundle
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.homebell.core.config.AppSettings
import com.homebell.core.config.FeatureFlags
import com.homebell.core.signaling.ConnectionState
import com.homebell.core.signaling.SignalingClient
import com.homebell.tv.databinding.ActivitySettingsBinding
import kotlinx.coroutines.launch

/**
 * TV SettingsActivity — D-Pad 遥控器可操作。
 * 所有 EditText/Spinner/Button 都 focusable=true。
 * 遥控器 OK → 确认输入 / 展开 Spinner；Back → 关闭 Activity。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.backButton.setOnClickListener { finish() }

        // 实时展示信令服务连接状态
        lifecycleScope.launch {
            SignalingClient.sharedState.collect { state ->
                val (text, colorRes) = when (state) {
                    ConnectionState.CONNECTED -> "已连接" to R.color.tv_online
                    ConnectionState.CONNECTING,
                    ConnectionState.RECONNECTING,
                    ConnectionState.NETWORK_LOSS -> "连接中" to R.color.tv_unknown
                    ConnectionState.FAILED -> "连接失败" to R.color.tv_offline
                    else -> "未连接" to R.color.tv_text_secondary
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
        binding.mediaBridgeSwitch.isChecked = AppSettings.isMediaBridgeEnabled(this)
        binding.deviceIdText.text = FeatureFlags.DEVICE_ID_TV

        // Spinner 预设（D-Pad 遥控器可展开选择）
        val presets = listOf("自定义") + AppSettings.LAN_PRESETS
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, presets)
        binding.presetSpinner.adapter = adapter
        binding.presetSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (position > 0) binding.signalingUrlEdit.setText(AppSettings.LAN_PRESETS[position - 1])
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        })

        // Switch 保存
        binding.mediaBridgeSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setMediaBridgeEnabled(this, checked)
        }

        // 测试连接
        binding.testConnectionButton.setOnClickListener {
            val url = binding.signalingUrlEdit.text.toString().trim()
            if (url.isBlank()) return@setOnClickListener
            AppSettings.setSignalingUrl(this, url)
            binding.testResultText.visibility = android.view.View.VISIBLE
            binding.testResultText.text = "测试中…"
            AppSettings.testSignalingConnection(this, url)
        }

        // 观察测试结果
        lifecycleScope.launch {
            AppSettings.connectionTestResult.collect { result ->
                result ?: return@collect
                runOnUiThread {
                    when (result) {
                        is AppSettings.ConnectionTestResult.Testing -> {
                            binding.testResultText.text = "测试中…"
                            binding.testResultText.setTextColor(getColor(R.color.tv_text_secondary))
                        }
                        is AppSettings.ConnectionTestResult.Success -> {
                            binding.testResultText.text = "连接成功 · 延迟 ${result.latencyMs} ms"
                            binding.testResultText.setTextColor(getColor(R.color.tv_online))
                        }
                        is AppSettings.ConnectionTestResult.Fail -> {
                            binding.testResultText.text = "连接失败：${result.reason}"
                            binding.testResultText.setTextColor(getColor(R.color.tv_offline))
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        val url = binding.signalingUrlEdit.text.toString().trim()
        if (url.isNotBlank()) AppSettings.setSignalingUrl(this, url)
    }

    override fun onBackPressed() {
        // TV 遥控器 Back → 返回主界面（不是 Android 返回栈）
        startActivity(Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
        super.onBackPressed()
    }
}
