package com.soundbridge.data

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.soundbridge.core.Identity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.dataStore by preferencesDataStore("soundbridge")

/** [isReceiver] is true when the remembered device is a receiver (so this phone was the sender). */
data class PairedDevice(
    val deviceId: String,
    val name: String,
    val isReceiver: Boolean,
    val key: ByteArray,
    val host: String = "",
    val port: Int = 0,
)

data class Settings(
    val deviceId: String = "",
    val deviceName: String = Build.MODEL,
    val bitrate: Int = 128_000,
    val silenceSender: Boolean = true,
    val autoReconnect: Boolean = true,
    val paired: List<PairedDevice> = emptyList(),
) {
    val identity get() = Identity(deviceId, deviceName)
}

class SettingsRepository(private val context: Context) {
    private object Keys {
        val id = stringPreferencesKey("id")
        val name = stringPreferencesKey("name")
        val bitrate = intPreferencesKey("bitrate")
        val silence = booleanPreferencesKey("silence")
        val reconnect = booleanPreferencesKey("reconnect")
        val paired = stringPreferencesKey("paired")
    }

    val settings = context.dataStore.data.map { p ->
        Settings(
            deviceId = p[Keys.id].orEmpty(),
            deviceName = p[Keys.name] ?: Build.MODEL,
            bitrate = p[Keys.bitrate] ?: 128_000,
            silenceSender = p[Keys.silence] ?: true,
            autoReconnect = p[Keys.reconnect] ?: true,
            paired = decode(p[Keys.paired]),
        )
    }

    suspend fun current(): Settings {
        context.dataStore.edit { if (it[Keys.id] == null) it[Keys.id] = UUID.randomUUID().toString() }
        return settings.first()
    }

    suspend fun setName(value: String) = put(Keys.name, value.take(40))
    suspend fun setBitrate(value: Int) = put(Keys.bitrate, value)
    suspend fun setSilenceSender(value: Boolean) = put(Keys.silence, value)
    suspend fun setAutoReconnect(value: Boolean) = put(Keys.reconnect, value)

    suspend fun savePaired(device: PairedDevice) {
        context.dataStore.edit { p ->
            val others = decode(p[Keys.paired]).filterNot { it.deviceId == device.deviceId && it.isReceiver == device.isReceiver }
            p[Keys.paired] = encode(listOf(device) + others)
        }
    }

    suspend fun unpair(device: PairedDevice) {
        context.dataStore.edit { p ->
            p[Keys.paired] = encode(decode(p[Keys.paired]).filterNot { it.deviceId == device.deviceId && it.isReceiver == device.isReceiver })
        }
    }

    private suspend fun <T> put(key: Preferences.Key<T>, value: T) {
        context.dataStore.edit { it[key] = value }
    }

    private fun encode(list: List<PairedDevice>) = JSONArray(list.map {
        JSONObject().put("id", it.deviceId).put("name", it.name).put("receiver", it.isReceiver)
            .put("key", KeyVault.wrap(it.key)).put("host", it.host).put("port", it.port)
    }).toString()

    private fun decode(text: String?): List<PairedDevice> {
        if (text == null) return emptyList()
        val array = JSONArray(text)
        return (0 until array.length()).mapNotNull { i ->
            val o = array.getJSONObject(i)
            // A key that can no longer be unwrapped just means "pair again".
            val key = runCatching { KeyVault.unwrap(o.getString("key")) }.getOrNull() ?: return@mapNotNull null
            PairedDevice(o.getString("id"), o.getString("name"), o.getBoolean("receiver"), key, o.optString("host"), o.optInt("port"))
        }
    }
}

/** Pairing keys are stored encrypted by a key that never leaves the Android Keystore. */
private object KeyVault {
    private const val ALIAS = "soundbridge-pairing"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun wrap(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(plain), Base64.NO_WRAP)
    }

    fun unwrap(text: String): ByteArray {
        val bytes = Base64.decode(text, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }
}
