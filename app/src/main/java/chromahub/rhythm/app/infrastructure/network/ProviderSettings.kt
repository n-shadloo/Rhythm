package chromahub.rhythm.app.network

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.core.content.edit
import chromahub.rhythm.app.features.streaming.data.provider.KeystoreSecretBox
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Outside the portable library generation. Old library switches and restored preferences
// are never taken as a grant on this installation.
internal class ProviderSettings(private val context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("provider_access_v1", Context.MODE_PRIVATE)
    private val box = KeystoreSecretBox("rhythm_provider_credentials_v1")
    private val options = MutableStateFlow(prefs.getStringSet("options", emptySet()).orEmpty())
    val choices = options.asStateFlow()

    fun set(option: String, enabled: Boolean) {
        val next = if (enabled) options.value + option else options.value - option
        prefs.edit { putStringSet("options", next) }
        options.value = next
        NetworkClient.permissionsChanged()
    }

    fun credential(name: String): String {
        val stored = prefs.getString(name, null) ?: return ""
        return if (box.isEncrypted(stored)) box.decrypt(stored) else ""
    }

    fun saveCredential(name: String, secret: String): Boolean {
        val editor = prefs.edit()
        if (secret.isEmpty()) editor.remove(name) else {
            if (secret.length > 4096 || secret.any { it.code !in 33..126 }) return false
            val encrypted = box.encrypt(secret)
            if (encrypted == secret || !box.isEncrypted(encrypted) || box.decrypt(encrypted) != secret) return false
            editor.putString(name, encrypted)
        }
        val saved = editor.commit()
        NetworkClient.permissionsChanged()
        return saved
    }

    fun connection(bulk: Boolean, wifiOnly: Boolean): Block? {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return Block.OFFLINE
        return Connection(
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            context.getSystemService(BatteryManager::class.java).isCharging
        ).block(bulk, wifiOnly || MOBILE !in choices.value, CHARGING in choices.value)
    }

    companion object {
        const val BULK = "background_lookups"
        const val MOBILE = "metered"
        const val CHARGING = "charging"
        const val ITUNES = "itunes_lyrics"
        const val NOTES = "apple_notes"
        const val MUSICBRAINZ = "musicbrainz_review"
        const val COVER = "archive_front"
        const val ACOUSTID = "acoustid_lookup"
        const val ACOUSTID_APP = "acoustid_app_key"
        const val ACOUSTID_USER = "acoustid_user_key"
        const val APPLE_KEY = "apple_token"
        const val YOUTUBE_KEY = "youtube_key"
    }
}
