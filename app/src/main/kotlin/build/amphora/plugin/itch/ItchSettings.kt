package build.amphora.plugin.itch

import android.content.Context

/**
 * Private plugin configuration (never backed up to cloud; zero tokens leave this UID).
 *
 * A non-blank API key marks the plugin `STATE_READY`; clearing it returns to `STATE_NEEDS_SETUP`.
 * [apiBaseUrl] defaults to `https://api.itch.io` and may be pointed at a loopback server for tests.
 */
internal class ItchSettings(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var apiKey: String?
        get() = prefs.getString(KEY_API_KEY, null)?.trim()?.ifEmpty { null }
        set(value) {
            val clean = value?.trim()?.ifEmpty { null }
            prefs.edit().putString(KEY_API_KEY, clean).apply()
        }

    var accountName: String?
        get() = prefs.getString(KEY_ACCOUNT_NAME, null)?.trim()?.ifEmpty { null }
        set(value) {
            prefs.edit().putString(KEY_ACCOUNT_NAME, value?.trim()?.ifEmpty { null }).apply()
        }

    var apiBaseUrl: String
        get() = prefs.getString(KEY_API_BASE_URL, null)?.trim()?.ifEmpty { null } ?: DEFAULT_API_BASE_URL
        set(value) {
            val clean = value.trim().trimEnd('/').ifEmpty { DEFAULT_API_BASE_URL }
            prefs.edit().putString(KEY_API_BASE_URL, clean).apply()
        }

    val isConfigured: Boolean
        get() = apiKey != null

    fun saveAccount(key: String, account: String, baseUrl: String) {
        val cleanBase = baseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_API_BASE_URL }
        prefs.edit()
            .putString(KEY_API_KEY, key.trim())
            .putString(KEY_ACCOUNT_NAME, account.trim().ifEmpty { null })
            .putString(KEY_API_BASE_URL, cleanBase)
            .apply()
    }

    fun signOut() {
        prefs.edit()
            .remove(KEY_API_KEY)
            .remove(KEY_ACCOUNT_NAME)
            .apply()
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.itch.io"
        const val API_KEYS_WEB_URL = "https://itch.io/user/settings/api-keys"

        private const val PREFS_NAME = "itch_plugin"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_ACCOUNT_NAME = "account_name"
        private const val KEY_API_BASE_URL = "api_base_url"
    }
}
