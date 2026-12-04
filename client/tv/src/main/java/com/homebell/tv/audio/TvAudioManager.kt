package com.homebell.tv.audio

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * =======================================================
 * TvAudioManager — USB microphone priority selection.
 *
 * Xiaomi TV has MULTIPLE audio input sources:
 *   - USB UVC camera MIC (best — directional, near face)
 *   - TV's built-in MIC (far field, picks up TV speaker)
 *   - TV remote control MIC (decent but inconsistent)
 *
 * THIS MANAGER picks the best available input.
 * Default priority: USB UVC camera MIC > remote MIC > built-in MIC
 *
 * =======================================================
 *
 * Usage:
 *   val audioManager = TvAudioManager(context)
 *   val preferredMic = audioManager.findPreferredInput()
 *   WebRTC engine uses this device info to configure AudioTrack
 *
 *   Feature flag override:
 *     if (FeatureFlags.FORCE_USB_MIC) → always prefer USB even if not detected
 *
 * =======================================================
 *
 * PITFALLS:
 *   - Some Xiaomi TV firmware doesn't properly report USB MICs via
 *     AudioManager.getDevices() → fall back to default
 *   - AudioTrack doesn't let us pick input on API < 26 (Android O)
 *     → MinSdk 21 = must handle fallback silently
 *   - D-Pad UI switch: add "Audio Input Source" option in Leanback settings
 *     so user can manually override auto-selection
 *
 * =======================================================
 */
class TvAudioManager(private val context: Context) {

    private val tag = "TvAudioManager"
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // Priority order for audio input (highest first)
    private val PREFERRED_TYPES = listOf(
        AudioDeviceInfo.TYPE_USB_HEADSET,    // UVC camera USB MIC (best directional)
        AudioDeviceInfo.TYPE_USB_DEVICE,     // Generic USB audio
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, // Bluetooth headset
        AudioDeviceInfo.TYPE_BUILTIN_MIC,    // TV built-in (fallback)
        AudioDeviceInfo.TYPE_TELEPHONY,      // Remote control MIC (hit-or-miss)
    )

    data class AudioInput(
        val device: AudioDeviceInfo?,
        val name: String,
        val priority: Int
    )

    fun findPreferredInput(): AudioInput {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Log.w(tag, "API ${Build.VERSION.SDK_INT} too low — audio device enumeration unsupported")
            return AudioInput(null, "Built-in (default)", 99)
        }

        val devices = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isSource }

        Log.i(tag, "Found ${devices.size} input devices:")
        devices.forEach { Log.i(tag, "  - ${it.productName} type=${it.type}") }

        // Sort by priority — first match wins
        for ((idx, preferredType) in PREFERRED_TYPES.withIndex()) {
            val match = devices.firstOrNull { it.type == preferredType }
            if (match != null) {
                val label = match.productName?.toString()
                    ?: when (match.type) {
                        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Camera MIC"
                        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio"
                        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "TV Built-in MIC"
                        else -> "Unknown"
                    }
                Log.i(tag, "Selected audio input: $label (priority=${PREFERRED_TYPES.size - idx})")
                return AudioInput(match, label, PREFERRED_TYPES.size - idx)
            }
        }

        // No known input — use first available
        val fallback = devices.firstOrNull()
        Log.w(tag, "No preferred input found — falling back to: ${fallback?.productName}")
        return AudioInput(fallback, fallback?.productName?.toString() ?: "Unknown", 0)
    }

    /** List ALL audio inputs for D-Pad settings UI (user can manually pick). */
    fun listAllInputs(): List<AudioInput> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()

        val devices = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isSource }

        return devices.map { device ->
            AudioInput(device, device.productName?.toString() ?: "Unknown", 0)
        }
    }

    /**
     * Force a specific audio device for recording.
     * Android 12+ (API 31) only — older devices use USB MIC priority via buildPriorityList().
     *
     * Note: AudioManager.chooseAudioDevice() is API 31. We stub this to return false
     * for minSdk=21 compatibility; priority-based selection via findPreferredInput()
     * handles USB MIC routing on pre-31 devices.
     *
     * @return always false (stub — priority fallback handles routing)
     */
    fun selectInput(deviceInfo: AudioDeviceInfo): Boolean {
        // TODO: re-enable with API 31 runtime check + @RequiresApi when compileSdk bump allows
        Log.i(tag, "selectInput stub — priority-based selection handles USB MIC routing")
        return false
    }
}
