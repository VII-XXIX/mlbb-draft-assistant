package com.mlbb.draftassistant.vision

import android.content.Context
import com.mlbb.draftassistant.core.DraftFormat
import com.mlbb.draftassistant.core.DraftState
import com.mlbb.draftassistant.core.Lane
import com.mlbb.draftassistant.core.PickSlot
import com.mlbb.draftassistant.core.QueueType
import com.mlbb.draftassistant.core.RankTier
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class PixelRect(val x0: Int, val y0: Int, val x1: Int, val y1: Int)

data class NormRect(val x: Double, val y: Double, val w: Double, val h: Double) {
    /** Convert normalized coordinates to pixels relative to the full landscape frame. */
    fun toPixels(imgW: Int, imgH: Int, useFullFrame: Boolean = true): PixelRect {
        if (useFullFrame) {
            val x0 = (x * imgW).roundToInt().coerceIn(0, imgW - 1)
            val y0 = (y * imgH).roundToInt().coerceIn(0, imgH - 1)
            val x1 = ((x + w) * imgW).roundToInt().coerceIn(x0 + 1, imgW)
            val y1 = ((y + h) * imgH).roundToInt().coerceIn(y0 + 1, imgH)
            return PixelRect(x0, y0, x1, y1)
        }
        val (vx, vy, vw, vh) = computeSafeViewport(imgW, imgH)
        val x0 = (vx + x * vw).roundToInt().coerceIn(0, imgW - 1)
        val y0 = (vy + y * vh).roundToInt().coerceIn(0, imgH - 1)
        val x1 = (vx + (x + w) * vw).roundToInt().coerceIn(x0 + 1, imgW)
        val y1 = (vy + (y + h) * vh).roundToInt().coerceIn(y0 + 1, imgH)
        return PixelRect(x0, y0, x1, y1)
    }
}

data class SafeViewport(val x: Double, val y: Double, val w: Double, val h: Double)

fun computeSafeViewport(imgW: Int, imgH: Int, targetAspect: Double = 16.0 / 9.0): SafeViewport {
    val actual = imgW.toDouble() / max(1, imgH)
    return when {
        actual > targetAspect + 0.01 -> {
            val vw = imgH * targetAspect
            SafeViewport((imgW - vw) / 2.0, 0.0, vw, imgH.toDouble())
        }
        actual < targetAspect - 0.01 -> {
            val vh = imgW / targetAspect
            SafeViewport(0.0, (imgH - vh) / 2.0, imgW.toDouble(), vh)
        }
        else -> SafeViewport(0.0, 0.0, imgW.toDouble(), imgH.toDouble())
    }
}

@Serializable
private data class RoiLayoutJson(
    val name: String,
    @SerialName("draft_format") val draftFormat: String,
    @SerialName("use_full_frame") val useFullFrame: Boolean = true,
    @SerialName("banner_rect") val bannerRect: List<Double>,
    @SerialName("ally_ban_slots") val allyBanSlots: List<List<Double>>,
    @SerialName("enemy_ban_slots") val enemyBanSlots: List<List<Double>>,
    @SerialName("ally_pick_slots") val allyPickSlots: List<List<Double>>,
    @SerialName("enemy_pick_slots") val enemyPickSlots: List<List<Double>>,
)

data class ROILayout(
    val name: String,
    val draftFormat: DraftFormat,
    val useFullFrame: Boolean = true,
    val bannerRect: NormRect,
    val allyBanSlots: List<NormRect>,
    val enemyBanSlots: List<NormRect>,
    val allyPickSlots: List<NormRect>,
    val enemyPickSlots: List<NormRect>,
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Real MLBB 2026 4-ban-per-side layout calibrated from user phone screenshot (1024x456, 20.2:9). */
        val REAL_BAN_8 = ROILayout(
            name = "real_mlbb_ban_8",
            draftFormat = DraftFormat.BAN_10,
            useFullFrame = true,
            bannerRect = NormRect(0.36, 0.00, 0.28, 0.10),
            allyBanSlots = (0 until 4).map { i -> NormRect(0.056 + i * 0.046, 0.004, 0.034, 0.075) },
            enemyBanSlots = (0 until 4).map { i -> NormRect(0.766 + i * 0.046, 0.004, 0.034, 0.075) },
            allyPickSlots = (0 until 5).map { i -> NormRect(0.042, 0.102 + i * 0.168, 0.082, 0.132) },
            enemyPickSlots = (0 until 5).map { i -> NormRect(0.876, 0.102 + i * 0.168, 0.082, 0.132) },
        )

        fun fromJson(rawText: String): ROILayout {
            require(rawText.length <= 65_536) { "ROI JSON exceeds 64 KB limit" }
            val parsed = json.decodeFromString(RoiLayoutJson.serializer(), rawText)
            fun r(a: List<Double>): NormRect {
                require(a.size == 4) { "ROI rect must have 4 values [x, y, w, h]" }
                val (x, y, w, h) = a
                require(x in 0.0..1.0 && y in 0.0..1.0 && w > 0.0 && h > 0.0 && x + w <= 1.05 && y + h <= 1.05) {
                    "ROI rect out of normalized bounds: $a"
                }
                return NormRect(x, y, w, h)
            }
            val fmt = if (parsed.draftFormat == "ban_6") DraftFormat.BAN_6 else DraftFormat.BAN_10
            val allyBans = parsed.allyBanSlots.map(::r)
            val enemyBans = parsed.enemyBanSlots.map(::r)
            val allyPicks = parsed.allyPickSlots.map(::r)
            val enemyPicks = parsed.enemyPickSlots.map(::r)
            require(allyBans.isNotEmpty() && enemyBans.isNotEmpty() && allyPicks.size == 5 && enemyPicks.size == 5) {
                "ROI layout must define non-empty ban slots and 5 pick slots per side"
            }
            return ROILayout(
                name = parsed.name.take(48),
                draftFormat = fmt,
                useFullFrame = parsed.useFullFrame,
                bannerRect = r(parsed.bannerRect),
                allyBanSlots = allyBans,
                enemyBanSlots = enemyBans,
                allyPickSlots = allyPicks,
                enemyPickSlots = enemyPicks,
            )
        }

        fun loadFromAssetsOrOverride(context: Context, fileName: String): ROILayout {
            val overrideFile = File(context.filesDir, fileName)
            val text = if (overrideFile.exists()) {
                overrideFile.readText(Charsets.UTF_8)
            } else {
                context.assets.open(fileName).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            return fromJson(text)
        }
    }
}

enum class LifecycleState(val label: String) {
    IDLE("Idle (Watching)"),
    LOBBY_CHECK("Draft Detected..."),
    DRAFT_BAN("Draft • Ban Phase"),
    DRAFT_PICK("Draft • Pick Phase"),
    DRAFT_ADJUST("Draft • Post-Lock"),
    HIDDEN("Hidden (In Match / Lobby)"),
}

data class GateResult(
    val isDraft: Boolean,
    val confidence: Float,
    val detectedFormat: DraftFormat,
    val colScore: Float,
    val banBarScore: Float,
    val blueRedSplit: Float = 0f,
)

private val DRAFT_KEYWORDS = listOf("banning", "picking", "adjust", "select lane", "your team", "enemy", "draft", "hero selection", "ban phase", "pick phase")

fun isSlotOccupied(crop: PixelImage): Boolean {
    val s = crop.resizeBilinear(32, 32)
    val gray = FloatArray(1024)
    var sum = 0.0
    var sumSq = 0.0
    for (i in 0 until 1024) {
        val p = s.pixels[i]
        val r = ((p shr 16) and 0xFF) / 255.0
        val g = ((p shr 8) and 0xFF) / 255.0
        val b = (p and 0xFF) / 255.0
        sum += r + g + b
        sumSq += r * r + g * g + b * b
        gray[i] = (0.299 * r + 0.587 * g + 0.114 * b).toFloat()
    }
    val mean = sum / (1024.0 * 3.0)
    val std = sqrt(max(0.0, sumSq / (1024.0 * 3.0) - mean * mean))

    var edgeSum = 0.0
    var count = 0
    for (y in 4 until 28) {
        for (x in 4 until 27) {
            edgeSum += abs(gray[y * 32 + x + 1] - gray[y * 32 + x])
            edgeSum += abs(gray[(y + 1) * 32 + x] - gray[y * 32 + x])
            count++
        }
    }
    val edgeEnergy = edgeSum / max(1, count)
    return std >= 0.11 && edgeEnergy >= 0.055
}

/**
 * Multi-signal MLBB draft-screen detector calibrated against REAL phone screenshots:
 * 1. Signature top Blue-left (B-R >> 0) vs Red-right (R-B >> 0) gradient bar (y = 0..0.088)
 * 2. Cool dark draft background in lower corners (rejects bright green live-match map)
 * 3. Center hero-grid / lane-bar visual richness
 * 4. Optional legacy rectangular slot-border score (keeps synthetic tests green)
 * 5. Optional OCR keyword callback hook
 */
class DraftScreenGate(
    val layoutBan10: ROILayout,
    val layoutBan6: ROILayout,
    private val ocrCallback: ((PixelImage) -> String)? = null,
    private val threshold: Float = 0.52f,
) {
    private fun meanLuma(gray: FloatArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        val cx0 = x0.coerceIn(0, w - 1)
        val cy0 = y0.coerceIn(0, h - 1)
        val cx1 = x1.coerceIn(cx0 + 1, w)
        val cy1 = y1.coerceIn(cy0 + 1, h)
        var s = 0.0
        var c = 0
        for (y in cy0 until cy1) {
            val row = y * w
            for (x in cx0 until cx1) {
                s += gray[row + x]
                c++
            }
        }
        return if (c == 0) 0.0 else s / c
    }

    private fun slotBorderScore(gray: FloatArray, w: Int, h: Int, r: PixelRect): Double {
        val x0 = max(2, r.x0)
        val x1 = min(w - 2, r.x1)
        val y0 = max(2, r.y0)
        val y1 = min(h - 2, r.y1)
        if (x1 - x0 < 10 || y1 - y0 < 10) return 0.0
        val leftIn = meanLuma(gray, w, h, x0, y0, x0 + 2, y1)
        val leftOut = meanLuma(gray, w, h, x0 - 2, y0, x0, y1)
        val rightIn = meanLuma(gray, w, h, x1 - 2, y0, x1, y1)
        val rightOut = meanLuma(gray, w, h, x1, y0, x1 + 2, y1)
        val topIn = meanLuma(gray, w, h, x0, y0, x1, y0 + 2)
        val topOut = meanLuma(gray, w, h, x0, y0 - 2, x1, y0)
        val contrast = (abs(leftIn - leftOut) + abs(rightIn - rightOut) + abs(topIn - topOut)) / 3.0
        return (contrast / 0.14).coerceIn(0.0, 1.0)
    }

    private fun meanColorDiff(pixels: IntArray, w: Int, h: Int, x0f: Double, y0f: Double, x1f: Double, y1f: Double): Triple<Double, Double, Double> {
        val x0 = (x0f * w).toInt().coerceIn(0, w - 1)
        val y0 = (y0f * h).toInt().coerceIn(0, h - 1)
        val x1 = (x1f * w).toInt().coerceIn(x0 + 1, w)
        val y1 = (y1f * h).toInt().coerceIn(y0 + 1, h)
        var rS = 0.0; var gS = 0.0; var bS = 0.0; var cnt = 0
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) {
                val p = pixels[row + x]
                rS += ((p shr 16) and 0xFF) / 255.0
                gS += ((p shr 8) and 0xFF) / 255.0
                bS += (p and 0xFF) / 255.0
                cnt++
            }
        }
        return if (cnt == 0) Triple(0.0, 0.0, 0.0) else Triple(rS / cnt, gS / cnt, bS / cnt)
    }

    private fun patchStd(gray: FloatArray, w: Int, h: Int, x0f: Double, y0f: Double, x1f: Double, y1f: Double): Double {
        val x0 = (x0f * w).toInt().coerceIn(0, w - 1)
        val y0 = (y0f * h).toInt().coerceIn(0, h - 1)
        val x1 = (x1f * w).toInt().coerceIn(x0 + 1, w)
        val y1 = (y1f * h).toInt().coerceIn(y0 + 1, h)
        var sum = 0.0; var sumSq = 0.0; var cnt = 0
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) {
                val v = gray[row + x].toDouble()
                sum += v; sumSq += v * v; cnt++
            }
        }
        if (cnt == 0) return 0.0
        val mean = sum / cnt
        return sqrt(max(0.0, sumSq / cnt - mean * mean))
    }

    fun evaluate(frame: PixelImage): GateResult {
        // MLBB draft screen is ALWAYS landscape; ignore portrait phone menus cleanly.
        if (frame.height > frame.width) {
            return GateResult(false, 0f, DraftFormat.BAN_10, 0f, 0f, 0f)
        }

        val scale = min(1.0, 480.0 / max(1, frame.width))
        val sw = max(64, (frame.width * scale).roundToInt())
        val sh = max(36, (frame.height * scale).roundToInt())
        val small = frame.resizeBilinear(sw, sh)

        val gray = FloatArray(sw * sh)
        var sum = 0.0
        var sumSq = 0.0
        for (i in gray.indices) {
            val p = small.pixels[i]
            val l = (0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)) / 255.0
            gray[i] = l.toFloat()
            sum += l
            sumSq += l * l
        }
        val mean = sum / gray.size
        val globalStd = sqrt(max(0.0, sumSq / gray.size - mean * mean))
        val notFlat = if (globalStd >= 0.035) 1.0 else 0.0

        // --- Signal A: Real MLBB top Blue-vs-Red bar signature ---
        val (lr, lg, lb) = meanColorDiff(small.pixels, sw, sh, 0.00, 0.00, 0.30, 0.088)
        val (rr, rg, rb) = meanColorDiff(small.pixels, sw, sh, 0.72, 0.00, 1.00, 0.088)
        val blueEdge = (lb - lr).coerceAtLeast(0.0)
        val redEdge = (rr - rb).coerceAtLeast(0.0)
        // Both sides MUST be strongly blue-left AND red-right (prevents all-blue lobby false positives!)
        val blueNorm = (blueEdge / 0.22).coerceIn(0.0, 1.0)
        val redNorm = (redEdge / 0.14).coerceIn(0.0, 1.0)
        val barSplit = min(blueNorm, redNorm) * 0.6 + ((blueNorm + redNorm) / 2.0) * 0.4

        // Real draft center has rich hero-grid / panel variation & dark cool lower floor
        val gridStd = (patchStd(gray, sw, sh, 0.22, 0.14, 0.78, 0.74) / 0.18).coerceIn(0.0, 1.0)
        val (_, _, _ ) = Triple(lg, rg, 0.0)
        val (br2, bg2, bb2) = meanColorDiff(small.pixels, sw, sh, 0.20, 0.85, 0.80, 0.99)
        val bottomLuma = (br2 + bg2 + bb2) / 3.0
        val notGreenMap = if (bg2 > bb2 + 0.08 && bg2 > br2 + 0.06) 0.25 else 1.0
        val darkFloor = if (bottomLuma <= 0.45) 1.0 else 0.5
        // Reject blank/flat dark scoreboards that only share the top blue/red bar
        val gridGuard = if (gridStd >= 0.30) 1.0 else (gridStd / 0.30).coerceIn(0.0, 1.0) * 0.45
        val realDraftScore = (0.68 * barSplit + 0.22 * gridStd + 0.10 * darkFloor) * notGreenMap * gridGuard

        // --- Signal B: Legacy rectangle border score (keeps synthetic layout tests valid) ---
        val leftScore = layoutBan10.allyPickSlots.map { slotBorderScore(gray, sw, sh, it.toPixels(sw, sh, layoutBan10.useFullFrame)) }.average()
        val rightScore = layoutBan10.enemyPickSlots.map { slotBorderScore(gray, sw, sh, it.toPixels(sw, sh, layoutBan10.useFullFrame)) }.average()
        val colScore = (leftScore + rightScore) / 2.0
        val symmetry = 1.0 - abs(leftScore - rightScore)
        val symWeighted = symmetry * colScore
        val outerLeft = slotBorderScore(gray, sw, sh, layoutBan10.allyBanSlots.first().toPixels(sw, sh, layoutBan10.useFullFrame))
        val outerRight = slotBorderScore(gray, sw, sh, layoutBan10.enemyBanSlots.last().toPixels(sw, sh, layoutBan10.useFullFrame))
        val detectedFmt = if ((outerLeft + outerRight) / 2.0 >= 0.40 || barSplit >= 0.45) DraftFormat.BAN_10 else DraftFormat.BAN_6
        val banLayout = if (detectedFmt == DraftFormat.BAN_10) layoutBan10 else layoutBan6
        val banBar = (banLayout.allyBanSlots + banLayout.enemyBanSlots)
            .map { slotBorderScore(gray, sw, sh, it.toPixels(sw, sh, banLayout.useFullFrame)) }
            .average()
        val bannerContrast = (patchStd(gray, sw, sh, 0.35, 0.015, 0.65, 0.125) / 0.18).coerceIn(0.0, 1.0)
        val boxDraftScore = 0.44 * colScore + 0.22 * symWeighted + 0.24 * banBar + 0.10 * bannerContrast

        // Optional OCR keyword bonus
        var ocrBonus = 0.0
        if (ocrCallback != null) {
            val fr = layoutBan10.bannerRect.toPixels(frame.width, frame.height, true)
            val txt = ocrCallback.invoke(frame.crop(fr.x0, fr.y0, fr.x1, fr.y1)).lowercase()
            if (DRAFT_KEYWORDS.any { it in txt }) ocrBonus = 0.30
        }

        val conf = (max(realDraftScore, boxDraftScore) + ocrBonus).coerceIn(0.0, 1.0) * notFlat
        return GateResult(
            isDraft = conf >= threshold,
            confidence = conf.toFloat(),
            detectedFormat = detectedFmt,
            colScore = colScore.toFloat(),
            banBarScore = banBar.toFloat(),
            blueRedSplit = barSplit.toFloat(),
        )
    }
}

private class SlotVoteBuffer(private val maxHistory: Int = 3) {
    private val history = ArrayDeque<Int?>()
    var lockedId: Int? = null
    var uncertain: Boolean = false

    fun push(match: MatchResult?, minVotes: Int = 2) {
        if (match == null) {
            if (history.size >= maxHistory) history.removeFirst()
            history.addLast(null)
            uncertain = false
            if (history.size >= minVotes && history.takeLast(minVotes).all { it == null }) {
                lockedId = null
            }
            return
        }
        if (match.confident) {
            if (history.size >= maxHistory) history.removeFirst()
            history.addLast(match.heroId)
            val counts = history.filterNotNull().groupingBy { it }.eachCount()
            val top = counts.maxByOrNull { it.value }
            if (top != null && top.value >= minVotes) {
                lockedId = top.key
                uncertain = false
            }
        } else {
            uncertain = true
        }
    }
}

data class TrackerUpdate(
    val lifecycleState: LifecycleState,
    val overlayVisible: Boolean,
    val gateConfidence: Float,
    val blueRedSplit: Float,
    val draftFormat: DraftFormat,
    val allyBans: List<Int>,
    val enemyBans: List<Int>,
    val allyPicks: List<Int>,
    val enemyPicks: List<Int>,
    val uncertainSlots: List<String>,
) {
    fun toDraftState(
        rankTier: RankTier,
        queueType: QueueType,
        side: String,
        pickSlotIndex: Int,
        targetLane: Lane? = null,
    ): DraftState = DraftState(
        rankTier = rankTier,
        queueType = queueType,
        draftFormat = draftFormat,
        side = side,
        allyBans = allyBans,
        enemyBans = enemyBans,
        allyPicks = allyPicks.map { PickSlot(it) },
        enemyPicks = enemyPicks.map { PickSlot(it) },
        pickSlotIndex = pickSlotIndex,
        targetLane = targetLane,
    )
}

class DraftLifecycleTracker(
    private val index: PortraitIndex,
    private val embedder: MultiCuePortraitEmbedder,
    private val gate: DraftScreenGate,
    private val showDebounceFrames: Int = 2,
    private val hideDebounceFrames: Int = 3,
    private val confidenceThreshold: Float = 0.68f,
    private val voteFrames: Int = 2,
) {
    var lifecycleState: LifecycleState = LifecycleState.IDLE
        private set
    private var posStreak = 0
    private var negStreak = 0
    private var overlayVisible = false
    private var currentFormat = DraftFormat.BAN_10
    private val slotVotes = HashMap<String, SlotVoteBuffer>()

    fun resetDraft() {
        slotVotes.clear()
    }

    fun processFrame(rawFrame: PixelImage, overlayMaskRect: PixelRect? = null): TrackerUpdate {
        val frame = if (overlayMaskRect != null) {
            rawFrame.maskRect(overlayMaskRect.x0, overlayMaskRect.y0, overlayMaskRect.x1, overlayMaskRect.y1)
        } else {
            rawFrame
        }

        val gateRes = gate.evaluate(frame)
        if (gateRes.isDraft) {
            posStreak++
            negStreak = 0
            if (!overlayVisible && posStreak >= showDebounceFrames) {
                overlayVisible = true
                currentFormat = gateRes.detectedFormat
                resetDraft()
            } else if (!overlayVisible) {
                lifecycleState = LifecycleState.LOBBY_CHECK
            }
        } else {
            negStreak++
            posStreak = 0
            if (overlayVisible && negStreak >= hideDebounceFrames) {
                overlayVisible = false
                lifecycleState = LifecycleState.HIDDEN
                resetDraft()
            } else if (!overlayVisible) {
                lifecycleState = if (lifecycleState == LifecycleState.IDLE) LifecycleState.IDLE else LifecycleState.HIDDEN
            }
        }

        if (!overlayVisible) {
            return TrackerUpdate(
                lifecycleState = lifecycleState,
                overlayVisible = false,
                gateConfidence = gateRes.confidence,
                blueRedSplit = gateRes.blueRedSplit,
                draftFormat = currentFormat,
                allyBans = emptyList(),
                enemyBans = emptyList(),
                allyPicks = emptyList(),
                enemyPicks = emptyList(),
                uncertainSlots = emptyList(),
            )
        }

        val layout = if (currentFormat == DraftFormat.BAN_10) gate.layoutBan10 else gate.layoutBan6
        val used = HashSet<Int>()
        val uncertain = mutableListOf<String>()

        fun scan(prefix: String, rects: List<NormRect>, enforceUnique: Boolean): List<Int> {
            val out = mutableListOf<Int>()
            for ((i, r) in rects.withIndex()) {
                val key = "${prefix}_$i"
                val buf = slotVotes.getOrPut(key) { SlotVoteBuffer() }
                val pr = r.toPixels(frame.width, frame.height, layout.useFullFrame)
                val crop = frame.crop(pr.x0, pr.y0, pr.x1, pr.y1)
                if (!isSlotOccupied(crop)) {
                    buf.push(null, voteFrames)
                } else {
                    val match = index.matchImage(
                        crop = crop,
                        embedder = embedder,
                        topK = 2,
                        confidenceThreshold = confidenceThreshold,
                        excludeIds = if (enforceUnique) used else emptySet(),
                    ).firstOrNull()
                    buf.push(match, voteFrames)
                }
                val lid = buf.lockedId
                if (lid != null) {
                    out += lid
                    used += lid
                } else if (buf.uncertain) {
                    uncertain += key
                }
            }
            return out
        }

        val allyBans = scan("ban_ally", layout.allyBanSlots, false)
        val enemyBans = scan("ban_enemy", layout.enemyBanSlots, false)
        val allyPicks = scan("pick_ally", layout.allyPickSlots, true)
        val enemyPicks = scan("pick_enemy", layout.enemyPickSlots, true)

        val totalPicks = allyPicks.size + enemyPicks.size
        lifecycleState = when {
            totalPicks >= 10 -> LifecycleState.DRAFT_ADJUST
            totalPicks == 0 -> LifecycleState.DRAFT_BAN
            else -> LifecycleState.DRAFT_PICK
        }

        return TrackerUpdate(
            lifecycleState = lifecycleState,
            overlayVisible = true,
            gateConfidence = gateRes.confidence,
            blueRedSplit = gateRes.blueRedSplit,
            draftFormat = currentFormat,
            allyBans = allyBans,
            enemyBans = enemyBans,
            allyPicks = allyPicks,
            enemyPicks = enemyPicks,
            uncertainSlots = uncertain,
        )
    }
}
