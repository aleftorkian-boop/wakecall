package com.alef.wakecall

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/** Route audio like a real phone call (speaker, or headset if connected) so hardware echo cancelling works. */
object AudioRoute {
    fun enterCall(c: Context) {
        try {
            val am = c.getSystemService(AudioManager::class.java)
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31) {
                val d = am.availableCommunicationDevices
                val headset = d.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                val speaker = d.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                (headset ?: speaker)?.let { am.setCommunicationDevice(it) }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
        } catch (_: Exception) { }
    }

    /** Speaker on/off like a phone call. Off = headset if connected, otherwise the earpiece. */
    fun setSpeaker(c: Context, on: Boolean) {
        try {
            val am = c.getSystemService(AudioManager::class.java)
            if (Build.VERSION.SDK_INT >= 31) {
                val d = am.availableCommunicationDevices
                val headset = d.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                val target = if (on) d.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    else headset ?: d.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                target?.let { am.setCommunicationDevice(it) }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = on
            }
        } catch (_: Exception) { }
    }

    fun hasHeadset(c: Context): Boolean = try {
        val am = c.getSystemService(AudioManager::class.java)
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    } catch (_: Exception) { false }

    fun leaveCall(c: Context) {
        try {
            val am = c.getSystemService(AudioManager::class.java)
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) { }
    }

    fun maxCallVolume(c: Context) {
        try {
            val am = c.getSystemService(AudioManager::class.java)
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL), 0)
        } catch (_: Exception) { }
    }
}
