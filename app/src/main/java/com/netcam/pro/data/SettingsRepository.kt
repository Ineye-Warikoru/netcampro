package com.netcam.pro.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-256/GCM encryption with a non-exportable AndroidKeyStore key. Used for the stream password. */
class SecureStore {
    private val alias = "netcam_credentials_v1"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray())
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    fun decrypt(blob: String): String? = try {
        val (iv, ct) = blob.split(":").let { Base64.decode(it[0], Base64.NO_WRAP) to Base64.decode(it[1], Base64.NO_WRAP) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(c.doFinal(ct))
    } catch (e: Exception) {
        null
    }
}

class SettingsRepository(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("netcam_settings", Context.MODE_PRIVATE)
    private val secure = SecureStore()
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<StreamSettings> = _settings.asStateFlow()

    /** Stable device identity used for ONVIF endpoint reference / serial number. */
    val deviceUuid: String = prefs.getString("device_uuid", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("device_uuid", it).apply()
    }

    private fun load(): StreamSettings {
        val d = StreamSettings()
        var pw = prefs.getString("password_enc", null)?.let { secure.decrypt(it) }
        if (pw.isNullOrEmpty()) {
            pw = randomPassword()
            prefs.edit().putString("password_enc", secure.encrypt(pw)).apply()
        }
        return StreamSettings(
            cameraName = prefs.getString("cameraName", d.cameraName)!!,
            rtspPort = prefs.getInt("rtspPort", d.rtspPort),
            onvifPort = prefs.getInt("onvifPort", d.onvifPort),
            rtspPath = prefs.getString("rtspPath", d.rtspPath)!!,
            width = prefs.getInt("width", d.width),
            height = prefs.getInt("height", d.height),
            fps = prefs.getInt("fps", d.fps),
            bitrateKbps = prefs.getInt("bitrateKbps", d.bitrateKbps),
            codec = runCatching { VideoCodec.valueOf(prefs.getString("codec", "H264")!!) }.getOrDefault(VideoCodec.H264),
            keyFrameIntervalSec = prefs.getInt("kfi", d.keyFrameIntervalSec),
            audioEnabled = prefs.getBoolean("audio", d.audioEnabled),
            authEnabled = prefs.getBoolean("auth", d.authEnabled),
            username = prefs.getString("username", d.username)!!,
            password = pw,
            ipAllowList = prefs.getString("ipAllow", "")!!,
            onvifEnabled = prefs.getBoolean("onvif", true),
            lensKey = prefs.getString("lensKey", "")!!,
            autoStartStreaming = prefs.getBoolean("autostart", false),
            thermalProtection = prefs.getBoolean("thermal", true)
        )
    }

    fun update(block: (StreamSettings) -> StreamSettings) {
        val s = block(_settings.value)
        _settings.value = s
        prefs.edit()
            .putString("cameraName", s.cameraName)
            .putInt("rtspPort", s.rtspPort)
            .putInt("onvifPort", s.onvifPort)
            .putString("rtspPath", s.rtspPath)
            .putInt("width", s.width)
            .putInt("height", s.height)
            .putInt("fps", s.fps)
            .putInt("bitrateKbps", s.bitrateKbps)
            .putString("codec", s.codec.name)
            .putInt("kfi", s.keyFrameIntervalSec)
            .putBoolean("audio", s.audioEnabled)
            .putBoolean("auth", s.authEnabled)
            .putString("username", s.username)
            .putString("password_enc", secure.encrypt(s.password))
            .putString("ipAllow", s.ipAllowList)
            .putBoolean("onvif", s.onvifEnabled)
            .putString("lensKey", s.lensKey)
            .putBoolean("autostart", s.autoStartStreaming)
            .putBoolean("thermal", s.thermalProtection)
            .apply()
    }

    companion object {
        fun randomPassword(len: Int = 10): String {
            val chars = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            val r = SecureRandom()
            return (1..len).map { chars[r.nextInt(chars.length)] }.joinToString("")
        }
    }
}
