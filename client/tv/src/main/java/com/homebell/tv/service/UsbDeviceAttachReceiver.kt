package com.homebell.tv.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log

/**
 * =======================================================
 * UsbDeviceAttachReceiver — reacts to USB device hotplug.
 *
 * Intent-filter registered in AndroidManifest.xml with
 * class=14 (USB Video) → ONLY fires for UVC camera devices.
 *
 * WHAT IT DOES:
 *   1. On ATTACHED: logs device → starts SignalingService →
 *      (if call active) UvcCameraSource.onDeviceAttached()
 *   2. On DETACHED: logs → (if call active) trigger hangup
 *
 * WHY SEPARATE from MainActivity intent-filter?
 *   On Xiaomi TV, the Activity intent-filter doesn't reliably fire
 *   when the app is in background. A standalone BroadcastReceiver
 *   with exported=true catches it regardless of app state.
 *
 * PITFALLS:
 *   - Some TV ROMs suppress USB_DEVICE_ATTACHED broadcasts
 *     when no Activity is visible → Best-effort, documented boundary
 *   - Permission dialog may not auto-fire for detached→attached cycle
 *     → app must still handle "camera not working" gracefully
 *
 * =======================================================
 */
class UsbDeviceAttachReceiver : BroadcastReceiver() {

    private val tag = "UsbAttach"

    // MinSdk 21 compatible video device check (UsbDevice.interfaceList is API 24+)
    private fun UsbDevice.isVideoDevice(): Boolean {
        for (i in 0 until interfaceCount) {
            if (getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) return true
        }
        return false
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        if (device == null) {
            Log.w(tag, "ACTION=$action but no EXTRA_DEVICE")
            return
        }

        // Filter: only care about USB Video Class devices
        val isUvc = device.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
                device.isVideoDevice()

        if (!isUvc) {
            Log.d(tag, "Ignoring non-UVC USB device: ${device.productName} (class=${device.deviceClass})")
            return
        }

        when (action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                Log.i(tag, "UVC ATTACHED: ${device.productName} (${device.vendorId}:${device.productId})")
                // Best-effort: ensure SignalingService is running
                SignalingService.start(context)
                // Camera permission request + capture start happens when user enters call
            }
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                Log.w(tag, "UVC DETACHED: ${device.productName}")
                // If camera was active during call, UvcCameraSource handles the cleanup
                // Call state machine should transition to HANGING_UP → IDLE
            }
            else -> Log.d(tag, "Unrelated action: $action")
        }
    }
}
