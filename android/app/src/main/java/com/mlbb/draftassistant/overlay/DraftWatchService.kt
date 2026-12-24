package com.mlbb.draftassistant.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.mlbb.draftassistant.MainActivity
import com.mlbb.draftassistant.core.DraftScoringEngine
import com.mlbb.draftassistant.core.HeroBundle
import com.mlbb.draftassistant.core.HeroBundleRepository
import com.mlbb.draftassistant.core.PreferencesStore
import com.mlbb.draftassistant.vision.DraftLifecycleTracker
import com.mlbb.draftassistant.vision.DraftScreenGate
import com.mlbb.draftassistant.vision.MultiCuePortraitEmbedder
import com.mlbb.draftassistant.vision.PixelImage
import com.mlbb.draftassistant.vision.PixelRect
import com.mlbb.draftassistant.vision.PortraitIndex
import com.mlbb.draftassistant.vision.ROILayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Android 14–16 compliant MediaProjection foreground service with dynamic
 * portrait <-> landscape VirtualDisplay resizing (fixes letterboxing when
 * started in portrait mode before launching landscape Mobile Legends!).
 */
class DraftWatchService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var mediaProjection: MediaProjection? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var imageReader: ImageReader? = null
    private val surfaceLock = Any()

    private var watchJob: Job? = null
    private var overlay: DraftOverlayView? = null

    @Volatile private var captureW = 0
    @Volatile private var captureH = 0
    @Volatile private var rawDisplayW = 1
    @Volatile private var rawDisplayH = 1
    @Volatile private var hasCapturedResizeCallback = false
    private var screenDpi = 320
    private var maxCaptureSide = 1280f

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopWatchingAndSelf()
        }

        // Android 14+ official resize hook when Single-App capture rotates portrait <-> landscape!
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width > 0 && height > 0) {
                hasCapturedResizeCallback = true
                rawDisplayW = width
                rawDisplayH = height
                resizeCaptureSurface(width, height)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (mediaProjection != null && virtualDisplay != null && !hasCapturedResizeCallback) {
            val (w, h) = currentRealDisplaySize()
            rawDisplayW = w
            rawDisplayH = h
            resizeCaptureSurface(w, h)
        }
    }

    private fun currentRealDisplaySize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width().coerceAtLeast(1) to b.height().coerceAtLeast(1)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
        }
    }

    private fun computeCaptureDims(srcW: Int, srcH: Int): Pair<Int, Int> {
        val scale = (maxCaptureSide / maxOf(srcW, srcH)).coerceAtMost(1.0f)
        val w = (srcW * scale).toInt().coerceAtLeast(320)
        val h = (srcH * scale).toInt().coerceAtLeast(180)
        return w to h
    }

    private fun resizeCaptureSurface(srcW: Int, srcH: Int) {
        val vd = virtualDisplay ?: return
        val (newW, newH) = computeCaptureDims(srcW, srcH)
        if (newW == captureW && newH == captureH) return
        synchronized(surfaceLock) {
            val oldReader = imageReader
            val newReader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 2)
            captureW = newW
            captureH = newH
            imageReader = newReader
            try {
                vd.resize(newW, newH, screenDpi)
                vd.setSurface(newReader.surface)
            } catch (e: Exception) {
                WatcherBus.update(WatcherBus.status.value.copy(error = "Capture resize failed: ${e.message}"))
            } finally {
                oldReader?.close()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopWatchingAndSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    WatcherBus.update(WatcherStatus(running = false, lifecycleLabel = "Permission cancelled", error = "Screen capture consent denied"))
                    stopSelf()
                    return START_NOT_STICKY
                }
                try {
                    startForegroundWithProjectionType()
                    beginWatching(resultCode, resultData)
                } catch (e: Exception) {
                    WatcherBus.update(WatcherStatus(running = false, lifecycleLabel = "Error", error = "Watcher failed to start: ${e.message}"))
                    stopCaptureResources()
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithProjectionType() {
        ensureNotificationChannel()
        val notification = buildNotification("Watching for MLBB draft pick...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun beginWatching(resultCode: Int, resultData: Intent) {
        stopCaptureResources()
        hasCapturedResizeCallback = false

        val (initW, initH) = currentRealDisplaySize()
        rawDisplayW = initW
        rawDisplayH = initH
        val initialLowPower = PreferencesStore(applicationContext).load().lowPowerMode
        maxCaptureSide = if (initialLowPower) 960f else 1280f
        val (cw, ch) = computeCaptureDims(initW, initH)
        captureW = cw
        captureH = ch
        screenDpi = resources.displayMetrics.densityDpi

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            WatcherBus.update(WatcherStatus(running = false, lifecycleLabel = "Error", error = "Failed to acquire MediaProjection"))
            stopSelf()
            return
        }
        projection.registerCallback(projectionCallback, mainHandler)
        mediaProjection = projection

        val reader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "MLBB_Draft_Watch",
            captureW,
            captureH,
            screenDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler,
        )

        WatcherBus.update(
            WatcherStatus(
                running = true,
                lifecycleLabel = "Waiting for MLBB frame...",
                frameSize = "${captureW}×${captureH}",
            )
        )

        overlay = DraftOverlayView(
            context = this,
            onStopRequested = { stopWatchingAndSelf() },
            onOverlayError = { err ->
                WatcherBus.update(WatcherBus.status.value.copy(error = err))
            },
        )

        watchJob = scope.launch {
            var frameCount = 0
            try {
                val repo = HeroBundleRepository(applicationContext)
                val prefsStore = PreferencesStore(applicationContext)
                val bundle: HeroBundle = repo.loadBundle()
                val index = PortraitIndex.loadFromAssetsOrSynced(applicationContext)
                val embedder = MultiCuePortraitEmbedder()
                val roi10 = ROILayout.loadFromAssetsOrOverride(applicationContext, "roi_ban_10.json")
                val roi6 = ROILayout.loadFromAssetsOrOverride(applicationContext, "roi_ban_6.json")
                val tracker = DraftLifecycleTracker(
                    index = index,
                    embedder = embedder,
                    gate = DraftScreenGate(layoutBan10 = roi10, layoutBan6 = roi6),
                    showDebounceFrames = 2,
                    hideDebounceFrames = 3,
                    confidenceThreshold = 0.68f,
                    voteFrames = 2,
                )

                while (isActive) {
                    val t0 = System.currentTimeMillis()

                    // On Android 12/13 (or before Android 14+ sends onCapturedContentResize),
                    // keep VirtualDisplay synced with current display orientation.
                    if (!hasCapturedResizeCallback) {
                        val (liveW, liveH) = currentRealDisplaySize()
                        if (liveW != rawDisplayW || liveH != rawDisplayH) {
                            rawDisplayW = liveW
                            rawDisplayH = liveH
                            withContext(Dispatchers.Main) { resizeCaptureSurface(liveW, liveH) }
                        }
                    }

                    val frame = acquirePixelImage()
                    if (frame != null) {
                        frameCount++
                        val sx = frame.width.toFloat() / maxOf(1, rawDisplayW)
                        val sy = frame.height.toFloat() / maxOf(1, rawDisplayH)
                        val maskRect = withContext(Dispatchers.Main) {
                            overlay?.currentScreenRect()?.let { r ->
                                PixelRect(
                                    (r.x0 * sx).toInt(),
                                    (r.y0 * sy).toInt(),
                                    (r.x1 * sx).toInt(),
                                    (r.y1 * sy).toInt(),
                                )
                            }
                        }
                        val update = tracker.processFrame(frame, overlayMaskRect = maskRect)
                        val prefs = prefsStore.load(bundle)
                        val draftState = update.toDraftState(
                            rankTier = prefs.rankTier,
                            queueType = prefs.queueType,
                            side = prefs.side,
                            pickSlotIndex = prefs.pickSlotIndex,
                        )
                        val report = if (update.overlayVisible) {
                            DraftScoringEngine.evaluateDraft(
                                bundle = bundle,
                                state = draftState,
                                pool = prefs.heroPool,
                                poolOnly = prefs.poolOnly,
                            )
                        } else {
                            null
                        }

                        withContext(Dispatchers.Main) {
                            if (update.overlayVisible && report != null) {
                                overlay?.render(update, report)
                            } else {
                                overlay?.hide()
                            }
                        }

                        val elapsed = System.currentTimeMillis() - t0
                        WatcherBus.update(
                            WatcherStatus(
                                running = true,
                                overlayVisible = update.overlayVisible,
                                lifecycleLabel = update.lifecycleState.label,
                                detectedFormat = update.draftFormat.label,
                                gateConfidence = update.gateConfidence,
                                blueRedSplit = update.blueRedSplit,
                                frameSize = "${frame.width}×${frame.height}",
                                frameCount = frameCount,
                                allyCount = update.allyPicks.size,
                                enemyCount = update.enemyPicks.size,
                                banCount = update.allyBans.size + update.enemyBans.size,
                                uncertainCount = update.uncertainSlots.size,
                                lastLatencyMs = elapsed,
                            )
                        )
                        val activeMs = if (prefs.lowPowerMode) LOW_POWER_ACTIVE_POLL_MS else ACTIVE_POLL_MS
                        val idleMs = if (prefs.lowPowerMode) LOW_POWER_IDLE_POLL_MS else IDLE_POLL_MS
                        delay(if (update.overlayVisible) activeMs else idleMs)
                    } else {
                        delay(IDLE_POLL_MS)
                    }
                }
            } catch (e: Exception) {
                WatcherBus.update(WatcherStatus(running = false, lifecycleLabel = "Error", error = e.message ?: "Watcher failed"))
                mainHandler.post { stopWatchingAndSelf() }
            }
        }
    }

    private fun acquirePixelImage(): PixelImage? {
        synchronized(surfaceLock) {
            val reader = imageReader ?: return null
            var img: Image? = null
            return try {
                img = reader.acquireLatestImage() ?: return null
                val plane = img.planes[0]
                val buf = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val w = img.width
                val h = img.height
                val out = IntArray(w * h)
                val rowBytes = ByteArray(rowStride)
                buf.rewind()
                for (y in 0 until h) {
                    val remaining = buf.remaining()
                    val toRead = minOf(rowStride, remaining)
                    if (toRead <= 0) break
                    buf.get(rowBytes, 0, toRead)
                    val rowOff = y * w
                    for (x in 0 until w) {
                        val i = x * pixelStride
                        if (i + 3 >= toRead) break
                        val r = rowBytes[i].toInt() and 0xFF
                        val g = rowBytes[i + 1].toInt() and 0xFF
                        val b = rowBytes[i + 2].toInt() and 0xFF
                        val a = rowBytes[i + 3].toInt() and 0xFF
                        out[rowOff + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                PixelImage(w, h, out)
            } catch (_: Exception) {
                null
            } finally {
                img?.close()
            }
        }
    }

    private fun stopWatchingAndSelf() {
        watchJob?.cancel()
        watchJob = null
        mainHandler.post { overlay?.hide() }
        stopCaptureResources()
        WatcherBus.reset()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopCaptureResources() {
        synchronized(surfaceLock) {
            virtualDisplay?.release()
            virtualDisplay = null
            imageReader?.close()
            imageReader = null
        }
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null
    }

    override fun onDestroy() {
        stopCaptureResources()
        overlay?.hide()
        scope.cancel()
        WatcherBus.reset()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "MLBB Draft Watcher",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active while passively watching for Mobile Legends draft pick"
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DraftWatchService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MLBB Draft Coach")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.mlbb.draftassistant.action.START_WATCH"
        const val ACTION_STOP = "com.mlbb.draftassistant.action.STOP_WATCH"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val CHANNEL_ID = "mlbb_draft_watcher"
        private const val NOTIF_ID = 4042
        private const val ACTIVE_POLL_MS = 800L
        private const val IDLE_POLL_MS = 1800L
        private const val LOW_POWER_ACTIVE_POLL_MS = 1500L
        private const val LOW_POWER_IDLE_POLL_MS = 3000L

        fun buildStartIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, DraftWatchService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }

        fun buildStopIntent(context: Context): Intent =
            Intent(context, DraftWatchService::class.java).apply { action = ACTION_STOP }
    }
}
