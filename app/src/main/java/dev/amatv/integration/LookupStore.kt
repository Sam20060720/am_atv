package dev.amatv.integration

import android.content.Context

/** Small answers that a start would otherwise wait for on the network. Never holds a user credential. */
internal interface LookupStore {
    fun read(key: String): String?
    /** Null removes the answer. */
    fun write(key: String, value: String?)

    companion object {
        const val WEB_PLAYER_TOKEN = "web-player-token"
        const val STOREFRONT = "account-storefront"
        const val SONG_IDS = "song-ids"
    }
}

/** Follows the cache switch in Settings: nothing is read or written while storage is off or being cleared. */
internal class PreferencesLookupStore(context: Context, private val enabled: () -> Boolean) : LookupStore {
    private val preferences = context.getSharedPreferences("apple-lookups-v1", Context.MODE_PRIVATE)

    override fun read(key: String): String? = if (enabled()) preferences.getString(key, null) else null

    override fun write(key: String, value: String?) {
        if (value == null) preferences.edit().remove(key).apply()
        else if (enabled()) preferences.edit().putString(key, value).apply()
    }

    fun clear() = preferences.edit().clear().apply()
}

/**
 * Keystore decryption is a call into the secure hardware, and one request reads the token several times.
 * A stored ciphertext always has the same plaintext, so a changed or removed one drops the old answer.
 */
internal class DecryptionMemo(private val decrypt: (String) -> String) {
    private val answers = HashMap<String, Pair<String, String>>()

    @Synchronized
    fun read(key: String, ciphertext: String?): String? {
        if (ciphertext == null) {
            answers.remove(key)
            return null
        }
        answers[key]?.takeIf { it.first == ciphertext }?.let { return it.second }
        answers.remove(key)
        return decrypt(ciphertext).also { answers[key] = ciphertext to it }
    }
}
