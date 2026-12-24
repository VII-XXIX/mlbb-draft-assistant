package com.mlbb.draftassistant.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WatcherStatus(
    val running: Boolean = false,
    val overlayVisible: Boolean = false,
    val lifecycleLabel: String = "Stopped",
    val detectedFormat: String = "-",
    val gateConfidence: Float = 0f,
    val blueRedSplit: Float = 0f,
    val frameSize: String = "-",
    val frameCount: Int = 0,
    val allyCount: Int = 0,
    val enemyCount: Int = 0,
    val banCount: Int = 0,
    val uncertainCount: Int = 0,
    val lastLatencyMs: Long = 0L,
    val error: String = "",
)

/** Shared live status bus between DraftWatchService and SetupScreen UI. */
object WatcherBus {
    private val _status = MutableStateFlow(WatcherStatus())
    val status: StateFlow<WatcherStatus> = _status.asStateFlow()

    fun update(next: WatcherStatus) {
        _status.value = next
    }

    fun reset() {
        _status.value = WatcherStatus()
    }
}
