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
import com.mlbb.draftassistant.core.BundleManifest
import com.mlbb.draftassistant.core.HeroBundleRepository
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
 * Daily background sync worker that pulls versioned manifest.json + mlbb_bundle.json
 * AND hot-updates the on-device vision embeddings pack when available.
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
            prefsStore.saveSyncMessage("Local snapshot active (set sync URL for daily updates)")
            return@withContext Result.success()
        }
        return@withContext try {
            val manifestText = httpGetText(manifestUrl)
            val manifest = json.decodeFromString(BundleManifest.serializer(), manifestText)
            val current = repo.loadBundle()
            if (manifest.patchVersion == current.patchVersion && manifest.updatedAtIso <= current.updatedAtIso) {
                prefsStore.saveSyncMessage("Up to date • Patch ${current.patchVersion}")
                return@withContext Result.success()
            }

            val base = manifestUrl.substringBeforeLast('/')
            val bundleUrl = if (manifest.bundleFile.startsWith("http")) manifest.bundleFile else "$base/${manifest.bundleFile}"
            val bundleText = httpGetText(bundleUrl)
            val saved = repo.saveSyncedBundle(bundleText, manifest.sha256.ifBlank { null }).getOrThrow()

            // Best-effort hot-sync of updated portrait embeddings (new/revamped heroes)
            val visionStatus = runCatching {
                val vManText = httpGetText("$base/vision_manifest.json")
                val vMan = json.decodeFromString(VisionManifest.serializer(), vManText)
                val embBytes = httpGetBytes("$base/${vMan.binaryEmbeddingsFile}")
                val idBytes = httpGetBytes("$base/${vMan.binaryIdsFile}")
                val vIdx = PortraitIndex.saveSyncedVisionPack(applicationContext, vManText, embBytes, idBytes).getOrThrow()
                " • Vision ${vIdx.vectorCount} vec"
            }.getOrDefault("")

            prefsStore.saveSyncMessage(
                "Synced Patch ${saved.patchVersion} (${saved.heroCount} heroes$visionStatus) at ${Instant.now()}"
            )

            if (saved.patchVersion != current.patchVersion) {
                notifyPatchUpdated(saved.patchVersion, saved.heroCount)
            }
            Result.success()
        } catch (e: Exception) {
            prefsStore.saveSyncMessage("Sync failed (kept local snapshot): ${e.message}")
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

    private fun httpGetText(urlStr: String): String = String(httpGetBytes(urlStr), Charsets.UTF_8)

    private fun httpGetBytes(urlStr: String): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 25_000
            requestMethod = "GET"
        }
        return try {
            val code = conn.responseCode
            require(code in 200..299) { "HTTP $code from $urlStr" }
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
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
