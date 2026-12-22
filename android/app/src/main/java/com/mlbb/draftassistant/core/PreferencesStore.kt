package com.mlbb.draftassistant.core

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Persists user draft preferences and personal hero pool ratings locally. */
class PreferencesStore(context: Context) {

    private val prefs = context.getSharedPreferences("mlbb_draft_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(bundle: HeroBundle? = null): UserPreferences {
        val raw = prefs.getString(KEY_PREFS, null)
        if (raw != null) {
            runCatching { return json.decodeFromString(UserPreferences.serializer(), raw) }
        }
        // Seed a helpful starter pool on first launch if empty
        val starter = mutableMapOf<Int, Int>()
        if (bundle != null) {
            listOf("Xavier" to 5, "Hayabusa" to 5, "Ling" to 4, "Granger" to 4).forEach { (name, stars) ->
                bundle.byName(name)?.let { starter[it.id] = stars }
            }
        }
        return UserPreferences(
            heroPool = UserHeroPool(
                mastery = starter,
                mainLanes = listOf(Lane.JUNGLE, Lane.MID),
            )
        )
    }

    fun save(preferences: UserPreferences) {
        prefs.edit().putString(KEY_PREFS, json.encodeToString(preferences)).apply()
    }

    fun lastSyncMessage(): String = prefs.getString(KEY_SYNC_MSG, "Using bundled Patch snapshot") ?: ""

    fun saveSyncMessage(message: String) {
        prefs.edit().putString(KEY_SYNC_MSG, message).apply()
    }

    companion object {
        private const val KEY_PREFS = "user_prefs_json"
        private const val KEY_SYNC_MSG = "last_sync_msg"
    }
}
