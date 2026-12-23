package com.mlbb.draftassistant.sync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mlbb.draftassistant.BuildConfig
import com.mlbb.draftassistant.core.BundleManifest
import com.mlbb.draftassistant.core.HeroBundleRepository
import com.mlbb.draftassistant.core.ManifestVerifier
import com.mlbb.draftassistant.core.PreferencesStore
import com.mlbb.draftassistant.vision.PortraitIndex
import com.mlbb.draftassistant.vision.VisionManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Hardened daily background sync worker:
 * - Enforces HTTPS on initial URL AND every redirect hop
 * - Enforces strict response byte limits to prevent OOM
 * - Verifies SHA-256 checksum of mlbb_bundle.json before atomic swap
 * - Enforces ECDSA P-256 manifest signature when BuildConfig.MANIFEST_PUBLIC_KEY is pinned
 */
class BundleSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefsStore = PreferencesStore(applicationContext)
        val repo = HeroBundleRepository(applicationContext)
        val manifestUrl = prefsStore.load().syncManifestUrl.trim()
        if (manifestUrl.isBlank()) {
            prefsStore.saveSyncMessage("Local snapshot active (set HTTPS sync URL for daily updates)")
            return@withContext Result.success()
        }
        return@withContext try {
            ManifestVerifier.requireHttpsUrl(manifestUrl)
            val manifestBytes = httpGetBytes(manifestUrl, ManifestVerifier.MAX_MANIFEST_BYTES)
            val pinnedKey = BuildConfig.MANIFEST_PUBLIC_KEY.trim()
            val sigTag = if (pinnedKey.isNotEmpty()) {
                val sigBytes = httpGetBytes("$manifestUrl.sig", ManifestVerifier.MAX_SIG_BYTES)
                val valid = ManifestVerifier.verifyEcdsaSignature(
                    payload = manifestBytes,
                    signatureBase64 = String(sigBytes, Charsets.UTF_8),
                    publicKeyBase64OrPem = pinnedKey,
                )
                require(valid) { "Manifest ECDSA signature verification failed!" }
                "Signed+SHA256"
            } else {
                "SHA256"
            }

            val manifestText = String(manifestBytes, Charsets.UTF_8)
            val manifest = json.decodeFromString(BundleManifest.serializer(), manifestText)
            val current = repo.loadBundle()
            if (manifest.patchVersion == current.patchVersion && manifest.updatedAtIso <= current.updatedAtIso) {
                prefsStore.saveSyncMessage("Up to date • Patch ${current.patchVersion} ($sigTag)")
                return@withContext Result.success()
            }

            val base = manifestUrl.substringBeforeLast('/')
            val bundleUrl = if (manifest.bundleFile.startsWith("https://")) manifest.bundleFile else "$base/${manifest.bundleFile}"
            ManifestVerifier.requireHttpsUrl(bundleUrl)
            val bundleText = String(httpGetBytes(bundleUrl, ManifestVerifier.MAX_BUNDLE_BYTES), Charsets.UTF_8)
            require(manifest.sha256.isNotBlank()) { "Manifest missing required SHA-256 digest" }
            val saved = repo.saveSyncedBundle(bundleText, manifest.sha256).getOrThrow()

            val visionStatus = runCatching {
                val vManUrl = "$base/vision_manifest.json"
                val vManText = String(httpGetBytes(vManUrl, ManifestVerifier.MAX_MANIFEST_BYTES), Charsets.UTF_8)
                val vMan = json.decodeFromString(VisionManifest.serializer(), vManText)
                val embBytes = httpGetBytes("$base/${vMan.binaryEmbeddingsFile}", ManifestVerifier.MAX_VISION_BYTES)
                val idBytes = httpGetBytes("$base/${vMan.binaryIdsFile}", ManifestVerifier.MAX_MANIFEST_BYTES)
                val vIdx = PortraitIndex.saveSyncedVisionPack(applicationContext, vManText, embBytes, idBytes).getOrThrow()
                " • Vision ${vIdx.vectorCount} vec"
            }.getOrDefault("")

            prefsStore.saveSyncMessage(
                "Synced Patch ${saved.patchVersion} [$sigTag] (${saved.heroCount} heroes$visionStatus) at ${Instant.now()}"
            )

            if (saved.patchVersion != current.patchVersion) {
                notifyPatchUpdated(saved.patchVersion, saved.heroCount)
            }
            Result.success()
        } catch (e: Exception) {
            prefsStore.saveSyncMessage("Sync rejected/failed (kept local snapshot): ${e.message}")
            Result.retry()
        }
    }

    private fun notifyPatchUpdated(patch: String, heroCount: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(PATCH_CHANNEL_ID, "MLBB Patch Updates", NotificationManager.IMPORTANCE_DEFAULT)
            nm.createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(applicationContext, PATCH_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("MLBB Patch $patch Synced")
            .setContentText("Updated meta, counters & vision index ($heroCount heroes).")
            .setAutoCancel(true)
            .build()
        nm.notify(PATCH_NOTIF_ID, notif)
    }

    /** HTTPS-only GET with manual redirect validation and strict max byte limit. */
    private fun httpGetBytes(initialUrl: String, maxBytes: Int, maxRedirects: Int = 5): ByteArray {
        var currentUrl = ManifestVerifier.requireHttpsUrl(initialUrl)
        repeat(maxRedirects + 1) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 25_000
                requestMethod = "GET"
                instanceFollowRedirects = false
            }
            try {
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location") ?: error("Redirect missing Location header")
                    val resolved = URL(currentUrl, loc).toString()
                    currentUrl = ManifestVerifier.requireHttpsUrl(resolved)
                } else {
                    require(code in 200..299) { "HTTP $code from ${currentUrl.host}" }
                    return conn.inputStream.use { ManifestVerifier.readBoundedBytes(it, maxBytes) }
                }
            } finally {
                conn.disconnect()
            }
        }
        error("Too many redirects fetching ${initialUrl.substringBefore('?')}")
    }

    companion object {
        private const val WORK_NAME = "mlbb_daily_bundle_sync"
        private const val PATCH_CHANNEL_ID = "mlbb_patch_updates"
        private const val PATCH_NOTIF_ID = 4043

        fun scheduleDaily(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<BundleSyncWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req,
            )
        }
    }
}
