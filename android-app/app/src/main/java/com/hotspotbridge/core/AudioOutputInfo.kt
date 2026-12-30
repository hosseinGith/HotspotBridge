package com.hotspotbridge.core

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * Formats the active media output route so the user can confirm audio is going to
 * Bluetooth A2DP headphones, wired headset, or the phone speaker.
 */
object AudioOutputInfo {
    fun describeOutput(context: Context, routedDevice: AudioDeviceInfo? = null): String {
        if (routedDevice != null) {
            return formatDevice(routedDevice)
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "Default output"
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

        val bt = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
        }
        if (bt != null) return formatDevice(bt)

        val wired = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
        if (wired != null) return formatDevice(wired)

        return "Phone speaker"
    }

    fun isBluetoothOutput(context: Context, routedDevice: AudioDeviceInfo? = null): Boolean {
        val device = routedDevice ?: run {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return false
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.firstOrNull { isBluetoothType(it.type) }
        }
        return device != null && isBluetoothType(device.type)
    }

    private fun isBluetoothType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER

    private fun formatDevice(device: AudioDeviceInfo): String {
        val label = device.productName?.toString()?.trim().orEmpty()
        val typeName = when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE Headset"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE Speaker"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset"
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone Speaker"
            else -> "Audio Output"
        }
        return if (label.isNotEmpty() && device.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
            "$typeName ($label)"
        } else {
            typeName
        }
    }
}

