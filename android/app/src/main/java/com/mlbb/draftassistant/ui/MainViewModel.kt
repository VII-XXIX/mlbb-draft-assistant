package com.mlbb.draftassistant.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.mlbb.draftassistant.core.DraftFormat
import com.mlbb.draftassistant.core.DraftReport
import com.mlbb.draftassistant.core.DraftScoringEngine
import com.mlbb.draftassistant.core.DraftState
import com.mlbb.draftassistant.core.HeroBundle
import com.mlbb.draftassistant.core.Lane
import com.mlbb.draftassistant.core.PickSlot
import com.mlbb.draftassistant.core.PreferencesStore
import com.mlbb.draftassistant.core.QueueType
import com.mlbb.draftassistant.core.RankTier
import com.mlbb.draftassistant.core.UserPreferences
import com.mlbb.draftassistant.core.HeroBundleRepository
import com.mlbb.draftassistant.sync.BundleSyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class InputMode(val label: String) {
    ALLY_BAN("Ally Ban"),
    ENEMY_BAN("Enemy Ban"),
    ALLY_PICK("Ally Pick"),
    ENEMY_PICK("Enemy Pick"),
    ALLY_HOVER("Ally Hover"),
}

data class AppUpdateState(
    val checking: Boolean = false,
    val available: com.mlbb.draftassistant.sync.AppReleaseInfo? = null,
    val downloading: Boolean = false,
    val downloadProgress: Int = 0,
    val downloadedApkPath: String? = null,
    val needsInstallPermission: Boolean = false,
    val statusText: String = "Checks GitHub automatically on open",
    val error: String = "",
    val dismissed: Boolean = false,
)

data class MainUiState(
    val loading: Boolean = true,
    val bundle: HeroBundle? = null,
    val prefs: UserPreferences = UserPreferences(),
    val draftState: DraftState = DraftState(),
    val report: DraftReport? = null,
    val inputMode: InputMode = InputMode.ALLY_PICK,
    val syncStatus: String = "",
    val visionVectorsInfo: String = "536 vectors • 134 heroes • float16 ready",
    val update: AppUpdateState = AppUpdateState(),
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = HeroBundleRepository(application)
    private val prefsStore = PreferencesStore(application)

    private val _ui = MutableStateFlow(MainUiState())
    val ui: StateFlow<MainUiState> = _ui.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            com.mlbb.draftassistant.sync.AppUpdater.cleanupStaleApks(application)
            val bundle = repo.loadBundle()
            val prefs = prefsStore.load(bundle)
            val vInfo = runCatching {
                val idx = com.mlbb.draftassistant.vision.PortraitIndex.loadFromAssetsOrSynced(application)
                "${idx.vectorCount} vectors • ${idx.heroNames.size} heroes • Patch ${idx.patchVersion} • float16 ready"
            }.getOrDefault("Vision index ready (float16)")
            val seededState = buildSeedDraft(bundle, prefs)
            val report = DraftScoringEngine.evaluateDraft(
                bundle = bundle,
                state = seededState,
                pool = prefs.heroPool,
                poolOnly = prefs.poolOnly,
            )
            _ui.value = MainUiState(
                loading = false,
                bundle = bundle,
                prefs = prefs,
                draftState = seededState,
                report = report,
                syncStatus = prefsStore.lastSyncMessage(),
                visionVectorsInfo = vInfo,
            )

            // Auto-sync live patch/vision data silently when app opens
            if (prefs.syncManifestUrl.isNotBlank()) {
                val req = OneTimeWorkRequestBuilder<BundleSyncWorker>().build()
                WorkManager.getInstance(application).enqueue(req)
            }

            // Auto-check GitHub Releases for newer signed APK on app open
            checkForAppUpdate(manual = false)
        }
    }

    private fun buildSeedDraft(bundle: HeroBundle, prefs: UserPreferences): DraftState {
        fun id(n: String) = bundle.byName(n)?.id
        return DraftState(
            rankTier = prefs.rankTier,
            queueType = prefs.queueType,
            draftFormat = prefs.draftFormat,
            side = prefs.side,
            pickSlotIndex = prefs.pickSlotIndex,
            allyBans = listOfNotNull(id("Marcel")),
            enemyBans = listOfNotNull(id("Kalea")),
            allyPicks = listOfNotNull(
                id("Argus")?.let { PickSlot(it, Lane.EXP) },
                id("Floryn")?.let { PickSlot(it, Lane.ROAM) },
            ),
            enemyPicks = listOfNotNull(
                id("Hirara")?.let { PickSlot(it, Lane.JUNGLE) },
                id("Belerick")?.let { PickSlot(it, Lane.ROAM) },
                id("Obsidia")?.let { PickSlot(it, Lane.GOLD) },
            ),
        )
    }

    private fun recompute(
        bundle: HeroBundle? = _ui.value.bundle,
        prefs: UserPreferences = _ui.value.prefs,
        draft: DraftState = _ui.value.draftState,
        mode: InputMode = _ui.value.inputMode,
    ) {
        val resolvedBundle = bundle ?: return
        val syncedDraft = draft.copy(
            rankTier = prefs.rankTier,
            queueType = prefs.queueType,
            draftFormat = prefs.draftFormat,
            side = prefs.side,
            pickSlotIndex = prefs.pickSlotIndex,
        )
        val report = DraftScoringEngine.evaluateDraft(
            bundle = resolvedBundle,
            state = syncedDraft,
            pool = prefs.heroPool,
            poolOnly = prefs.poolOnly,
        )
        _ui.value = _ui.value.copy(
            prefs = prefs,
            draftState = syncedDraft,
            report = report,
            inputMode = mode,
        )
    }

    fun setInputMode(mode: InputMode) {
        _ui.value = _ui.value.copy(inputMode = mode)
    }

    fun updateRank(rank: RankTier) {
        val next = _ui.value.prefs.copy(rankTier = rank)
        prefsStore.save(next)
        recompute(prefs = next)
    }

    fun updateQueue(queue: QueueType) {
        val next = _ui.value.prefs.copy(queueType = queue)
        prefsStore.save(next)
        recompute(prefs = next)
    }

    fun updateFormat(fmt: DraftFormat) {
        val next = _ui.value.prefs.copy(draftFormat = fmt)
        prefsStore.save(next)
        val cap = fmt.bansPerTeam
        val d = _ui.value.draftState.copy(
            allyBans = _ui.value.draftState.allyBans.take(cap),
            enemyBans = _ui.value.draftState.enemyBans.take(cap),
        )
        recompute(prefs = next, draft = d)
    }

    fun togglePoolOnly() {
        val next = _ui.value.prefs.copy(poolOnly = !_ui.value.prefs.poolOnly)
        prefsStore.save(next)
        recompute(prefs = next)
    }

    fun toggleLowPowerMode() {
        val next = _ui.value.prefs.copy(lowPowerMode = !_ui.value.prefs.lowPowerMode)
        prefsStore.save(next)
        _ui.value = _ui.value.copy(prefs = next)
    }

    fun importRoiJson(rawText: String): Result<String> = runCatching {
        val parsed = com.mlbb.draftassistant.vision.ROILayout.fromJson(rawText)
        val fileName = if (parsed.draftFormat == DraftFormat.BAN_6) "roi_ban_6.json" else "roi_ban_10.json"
        java.io.File(getApplication<Application>().filesDir, fileName).writeText(rawText, Charsets.UTF_8)
        "Imported ${parsed.name} (${parsed.draftFormat.label})"
    }

    fun resetRoiOverrides(): String {
        val dir = getApplication<Application>().filesDir
        java.io.File(dir, "roi_ban_10.json").delete()
        java.io.File(dir, "roi_ban_6.json").delete()
        return "Reset ROI profiles to defaults"
    }

    fun updateSyncUrl(url: String) {
        val next = _ui.value.prefs.copy(syncManifestUrl = url.trim())
        prefsStore.save(next)
        _ui.value = _ui.value.copy(prefs = next)
    }

    fun triggerSyncNow() {
        val req = OneTimeWorkRequestBuilder<BundleSyncWorker>().build()
        WorkManager.getInstance(getApplication()).enqueue(req)
        val msg = "Sync requested • ${if (_ui.value.prefs.syncManifestUrl.isBlank()) "set remote manifest URL to update online" else "checking updates..."}"
        prefsStore.saveSyncMessage(msg)
        _ui.value = _ui.value.copy(syncStatus = msg)
    }

    fun checkForAppUpdate(manual: Boolean = false) {
        if (_ui.value.update.checking || _ui.value.update.downloading) return
        _ui.value = _ui.value.copy(
            update = _ui.value.update.copy(
                checking = true,
                error = "",
                statusText = "Checking GitHub Releases…",
            )
        )
        viewModelScope.launch(Dispatchers.IO) {
            val res = com.mlbb.draftassistant.sync.AppUpdater.checkForUpdate()
            res.fold(
                onSuccess = { info ->
                    if (info != null) {
                        _ui.value = _ui.value.copy(
                            update = _ui.value.update.copy(
                                checking = false,
                                available = info,
                                dismissed = false,
                                error = "",
                                statusText = "Update available: ${info.tagName}",
                            )
                        )
                    } else {
                        _ui.value = _ui.value.copy(
                            update = _ui.value.update.copy(
                                checking = false,
                                available = null,
                                error = "",
                                statusText = if (manual) "You are on the latest version" else "Up to date",
                            )
                        )
                    }
                },
                onFailure = { err ->
                    _ui.value = _ui.value.copy(
                        update = _ui.value.update.copy(
                            checking = false,
                            error = if (manual) "Update check failed: ${err.message}" else "",
                            statusText = if (manual) "Check failed" else "Offline • will retry on next open",
                        )
                    )
                },
            )
        }
    }

    fun dismissUpdateBanner() {
        _ui.value = _ui.value.copy(update = _ui.value.update.copy(dismissed = true))
    }

    fun downloadAndInstallUpdate() {
        val upd = _ui.value.update
        val info = upd.available ?: return
        if (upd.downloading) return
        val app = getApplication<Application>()

        // If already downloaded and SHA-256 verified, proceed directly to install/permission flow
        upd.downloadedApkPath?.let { path ->
            val existing = java.io.File(path)
            if (existing.exists()) {
                launchOrRequestInstallPermission(app, existing)
                return
            }
        }

        _ui.value = _ui.value.copy(
            update = upd.copy(
                downloading = true,
                downloadProgress = 0,
                error = "",
                statusText = "Downloading ${info.tagName}…",
            )
        )
        viewModelScope.launch(Dispatchers.IO) {
            val res = com.mlbb.draftassistant.sync.AppUpdater.downloadAndVerifyApk(
                context = app,
                info = info,
                onProgress = { pct ->
                    _ui.value = _ui.value.copy(
                        update = _ui.value.update.copy(downloadProgress = pct)
                    )
                },
            )
            res.fold(
                onSuccess = { apkFile ->
                    _ui.value = _ui.value.copy(
                        update = _ui.value.update.copy(
                            downloading = false,
                            downloadProgress = 100,
                            downloadedApkPath = apkFile.absolutePath,
                            statusText = "Verified SHA-256 • Installing ${info.tagName}",
                            error = "",
                        )
                    )
                    launchOrRequestInstallPermission(app, apkFile)
                },
                onFailure = { err ->
                    _ui.value = _ui.value.copy(
                        update = _ui.value.update.copy(
                            downloading = false,
                            error = err.message ?: "Download failed",
                            statusText = "Download failed",
                        )
                    )
                },
            )
        }
    }

    fun resumePendingInstallIfAllowed() {
        val upd = _ui.value.update
        if (!upd.needsInstallPermission) return
        val path = upd.downloadedApkPath ?: return
        val app = getApplication<Application>()
        if (com.mlbb.draftassistant.sync.AppUpdater.canInstallPackages(app)) {
            val file = java.io.File(path)
            if (file.exists()) {
                _ui.value = _ui.value.copy(update = upd.copy(needsInstallPermission = false))
                com.mlbb.draftassistant.sync.AppUpdater.launchApkInstaller(app, file)
                    .onFailure { err ->
                        _ui.value = _ui.value.copy(update = _ui.value.update.copy(error = "Installer error: ${err.message}"))
                    }
            }
        }
    }

    private fun launchOrRequestInstallPermission(app: Application, apkFile: java.io.File) {
        if (!com.mlbb.draftassistant.sync.AppUpdater.canInstallPackages(app)) {
            _ui.value = _ui.value.copy(
                update = _ui.value.update.copy(
                    needsInstallPermission = true,
                    statusText = "Enable 'Install unknown apps' to complete update",
                    error = "",
                )
            )
            runCatching { app.startActivity(com.mlbb.draftassistant.sync.AppUpdater.buildUnknownSourcesIntent(app)) }
                .onFailure { err ->
                    _ui.value = _ui.value.copy(
                        update = _ui.value.update.copy(error = "Open Settings → Install unknown apps manually: ${err.message}")
                    )
                }
            return
        }
        _ui.value = _ui.value.copy(update = _ui.value.update.copy(needsInstallPermission = false))
        com.mlbb.draftassistant.sync.AppUpdater.launchApkInstaller(app, apkFile)
            .onFailure { err ->
                _ui.value = _ui.value.copy(
                    update = _ui.value.update.copy(error = "Could not launch installer: ${err.message}")
                )
            }
    }

    fun setHeroMastery(heroId: Int, stars: Int) {
        val map = _ui.value.prefs.heroPool.mastery.toMutableMap()
        if (stars <= 0) map.remove(heroId) else map[heroId] = stars.coerceIn(1, 5)
        val next = _ui.value.prefs.copy(heroPool = _ui.value.prefs.heroPool.copy(mastery = map))
        prefsStore.save(next)
        recompute(prefs = next)
    }

    fun toggleMainLane(lane: Lane) {
        val cur = _ui.value.prefs.heroPool.mainLanes.toMutableList()
        if (lane in cur) cur.remove(lane) else cur.add(lane)
        val next = _ui.value.prefs.copy(heroPool = _ui.value.prefs.heroPool.copy(mainLanes = cur))
        prefsStore.save(next)
        recompute(prefs = next)
    }

    fun applyHero(heroId: Int, overrideMode: InputMode? = null) {
        val bundle = _ui.value.bundle ?: return
        val hero = bundle.heroesById[heroId] ?: return
        val d = _ui.value.draftState
        val mode = overrideMode ?: _ui.value.inputMode

        val banned = (d.allyBans + d.enemyBans).toSet()
        val picked = (d.allyPicks.map { it.heroId } + d.enemyPicks.map { it.heroId }).toSet()

        val next = when (mode) {
            InputMode.ALLY_HOVER -> {
                if (heroId in d.allyHovers) d.copy(allyHovers = d.allyHovers - heroId)
                else if (heroId !in banned && heroId !in picked) d.copy(allyHovers = d.allyHovers + heroId)
                else d
            }
            InputMode.ALLY_BAN -> {
                if (heroId !in banned && heroId !in picked && d.allyBans.size < d.draftFormat.bansPerTeam) {
                    d.copy(allyBans = d.allyBans + heroId, allyHovers = d.allyHovers - heroId)
                } else d
            }
            InputMode.ENEMY_BAN -> {
                if (heroId !in banned && heroId !in picked && d.enemyBans.size < d.draftFormat.bansPerTeam) {
                    d.copy(enemyBans = d.enemyBans + heroId)
                } else d
            }
            InputMode.ALLY_PICK -> {
                if (heroId !in banned && heroId !in picked && d.allyPicks.size < 5) {
                    val open = DraftScoringEngine.analyzeComp(bundle, d.allyPicks).openLanes
                    val lane = hero.lanes.firstOrNull { it in open } ?: hero.lanes.firstOrNull() ?: Lane.EXP
                    d.copy(allyPicks = d.allyPicks + PickSlot(heroId, lane), allyHovers = d.allyHovers - heroId)
                } else d
            }
            InputMode.ENEMY_PICK -> {
                if (heroId !in banned && heroId !in picked && d.enemyPicks.size < 5) {
                    val open = DraftScoringEngine.analyzeComp(bundle, d.enemyPicks).openLanes
                    val lane = hero.lanes.firstOrNull { it in open } ?: hero.lanes.firstOrNull() ?: Lane.EXP
                    d.copy(enemyPicks = d.enemyPicks + PickSlot(heroId, lane))
                } else d
            }
        }
        recompute(draft = next)
    }

    fun removeAllyBan(id: Int) = recompute(draft = _ui.value.draftState.copy(allyBans = _ui.value.draftState.allyBans - id))
    fun removeEnemyBan(id: Int) = recompute(draft = _ui.value.draftState.copy(enemyBans = _ui.value.draftState.enemyBans - id))
    fun removeAllyPick(id: Int) = recompute(draft = _ui.value.draftState.copy(allyPicks = _ui.value.draftState.allyPicks.filterNot { it.heroId == id }))
    fun removeEnemyPick(id: Int) = recompute(draft = _ui.value.draftState.copy(enemyPicks = _ui.value.draftState.enemyPicks.filterNot { it.heroId == id }))
    fun resetDraft() = recompute(
        draft = DraftState(
            rankTier = _ui.value.prefs.rankTier,
            queueType = _ui.value.prefs.queueType,
            draftFormat = _ui.value.prefs.draftFormat,
            side = _ui.value.prefs.side,
            pickSlotIndex = _ui.value.prefs.pickSlotIndex,
        )
    )
}
