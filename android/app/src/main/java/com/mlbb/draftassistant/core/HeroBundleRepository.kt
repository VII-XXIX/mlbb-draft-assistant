package com.mlbb.draftassistant.core

import android.content.Context
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * Offline-first repository for the synced MLBB hero bundle.
 * Prefers the latest validated bundle saved in filesDir, falling back to the APK asset snapshot.
 */
class HeroBundleRepository(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }
    private val syncedBundleFile: File get() = File(context.filesDir, "mlbb_bundle.json")

    fun loadBundle(): HeroBundle {
        if (syncedBundleFile.exists()) {
            runCatching {
                val text = syncedBundleFile.readText(Charsets.UTF_8)
                val parsed = HeroBundle.fromRaw(json.decodeFromString(HeroBundleRaw.serializer(), text))
                if (parsed.heroCount >= 100) return parsed
            }
        }
        val assetText = context.assets.open("mlbb_bundle.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        return HeroBundle.fromRaw(json.decodeFromString(HeroBundleRaw.serializer(), assetText))
    }

    fun loadAssetManifest(): BundleManifest? = runCatching {
        val text = context.assets.open("manifest.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        json.decodeFromString(BundleManifest.serializer(), text)
    }.getOrNull()

    fun saveSyncedBundle(rawJson: String, expectedSha256: String? = null): Result<HeroBundle> = runCatching {
        if (!expectedSha256.isNullOrBlank()) {
            val actual = sha256Hex(rawJson.toByteArray(Charsets.UTF_8))
            require(actual.equals(expectedSha256, ignoreCase = true)) {
                "Checksum mismatch for synced bundle"
            }
        }
        val parsed = HeroBundle.fromRaw(json.decodeFromString(HeroBundleRaw.serializer(), rawJson))
        require(parsed.heroCount >= 100) { "Refusing suspiciously small hero bundle (${parsed.heroCount})" }

        val tmp = File(context.filesDir, "mlbb_bundle.tmp")
        tmp.writeText(rawJson, Charsets.UTF_8)
        check(tmp.renameTo(syncedBundleFile)) { "Failed to atomically replace synced bundle" }
        parsed
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
