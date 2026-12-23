package dev.agentic.core.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Android Keystore-backed Secret Storage (ADR-02).
 * API keys and device credentials are encrypted using hardware master keys.
 * Zero credentials are baked into the APK.
 */
class KeystoreSecretStorage(context: Context) {
    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val sharedPreferences = EncryptedSharedPreferences.create(
        context,
        "agentic_secure_secrets",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun saveApiKey(providerId: String, apiKey: String) {
        sharedPreferences.edit().putString("key_$providerId", apiKey).apply()
    }

    fun getApiKey(providerId: String): String? {
        return sharedPreferences.getString("key_$providerId", null)
    }

    fun hasApiKey(providerId: String): Boolean {
        return !getApiKey(providerId).isNullOrBlank()
    }

    fun clearApiKey(providerId: String) {
        sharedPreferences.edit().remove("key_$providerId").apply()
    }

    fun saveGitPat(token: String) {
        sharedPreferences.edit().putString("git_pat", token.trim()).apply()
    }

    fun getGitPat(): String? = sharedPreferences.getString("git_pat", null)?.takeIf { it.isNotBlank() }

    fun clearGitPat() {
        sharedPreferences.edit().remove("git_pat").apply()
    }

    fun saveSshPrivateKey(pem: String) {
        sharedPreferences.edit().putString("git_ssh_key", pem.trim()).apply()
    }

    fun getSshPrivateKey(): String? = sharedPreferences.getString("git_ssh_key", null)?.takeIf { it.isNotBlank() }

    fun clearSshPrivateKey() {
        sharedPreferences.edit().remove("git_ssh_key").apply()
    }

    fun saveGitUserIdentity(name: String, email: String) {
        sharedPreferences.edit()
            .putString("git_user_name", name.trim())
            .putString("git_user_email", email.trim())
            .apply()
    }

    fun getGitUserName(): String? = sharedPreferences.getString("git_user_name", null)?.takeIf { it.isNotBlank() }

    fun getGitUserEmail(): String? = sharedPreferences.getString("git_user_email", null)?.takeIf { it.isNotBlank() }

    fun saveDesktopHubToken(token: String) {
        sharedPreferences.edit().putString("desktop_hub_token", token.trim()).apply()
    }

    fun getDesktopHubToken(): String? = sharedPreferences.getString("desktop_hub_token", null)?.takeIf { it.isNotBlank() }

    fun clearDesktopHubToken() {
        sharedPreferences.edit().remove("desktop_hub_token").apply()
    }
}
