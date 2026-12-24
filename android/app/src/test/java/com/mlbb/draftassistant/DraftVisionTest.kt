package com.mlbb.draftassistant

import com.mlbb.draftassistant.core.DraftFormat
import com.mlbb.draftassistant.vision.DraftLifecycleTracker
import com.mlbb.draftassistant.vision.DraftScreenGate
import com.mlbb.draftassistant.vision.LifecycleState
import com.mlbb.draftassistant.vision.MultiCuePortraitEmbedder
import com.mlbb.draftassistant.vision.PixelImage
import com.mlbb.draftassistant.vision.PortraitIndex
import com.mlbb.draftassistant.vision.ROILayout
import com.mlbb.draftassistant.vision.computeSafeViewport
import com.mlbb.draftassistant.vision.isSlotOccupied
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

class DraftVisionTest {

    private fun makeSharpPortrait(seed: Int, size: Int = 64): PixelImage {
        val rng = Random(seed)
        val grid = 8
        val palette = IntArray(grid * grid) {
            val r = rng.nextInt(30, 235)
            val g = rng.nextInt(30, 235)
            val b = rng.nextInt(30, 235)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            val sy = (y * grid) / size
            for (x in 0 until size) {
                val sx = (x * grid) / size
                pixels[y * size + x] = palette[sy * grid + sx]
            }
        }
        return PixelImage(size, size, pixels)
    }

    private fun drawRect(buf: IntArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int, fill: Int, border: Int? = null, bw: Int = 3) {
        val cx0 = x0.coerceIn(0, w)
        val cy0 = y0.coerceIn(0, h)
        val cx1 = x1.coerceIn(0, w)
        val cy1 = y1.coerceIn(0, h)
        for (y in cy0 until cy1) {
            for (x in cx0 until cx1) {
                val isBorder = border != null && (x - cx0 < bw || cx1 - 1 - x < bw || y - cy0 < bw || cy1 - 1 - y < bw)
                buf[y * w + x] = if (isBorder) border!! else fill
            }
        }
    }

    private fun pasteImage(dst: IntArray, dw: Int, dh: Int, src: PixelImage, x0: Int, y0: Int) {
        for (y in 0 until src.height) {
            val dy = y0 + y
            if (dy !in 0 until dh) continue
            for (x in 0 until src.width) {
                val dx = x0 + x
                if (dx !in 0 until dw) continue
                dst[dy * dw + dx] = src.pixels[y * src.width + x]
            }
        }
    }

    @Test
    fun loadsRealExportedFloat16VisionAssets() {
        val manifest = File("src/main/assets/vision_manifest.json").readText()
        val emb = File("src/main/assets/hero_embeddings_f16.bin").readBytes()
        val ids = File("src/main/assets/hero_ids_i32.bin").readBytes()

        val index = PortraitIndex.fromRawBytes(manifest, emb, ids)
        assertEquals(592, index.dim)
        assertEquals(804, index.vectorCount)
        assertEquals(134, index.heroNames.size)

        // Verify first vector is finite and approximately unit L2 norm
        var normSq = 0.0
        for (c in 0 until index.dim) {
            val v = index.embeddings[c]
            assertTrue("Embedding value must be finite", v.isFinite())
            normSq += v * v
        }
        assertTrue("Expected unit norm, got ${sqrt(normSq)}", abs(sqrt(normSq) - 1.0) < 0.02)
    }

    @Test
    fun embedderDistinguishesDifferentPortraits() {
        val embedder = MultiCuePortraitEmbedder()
        val p1 = makeSharpPortrait(1)
        val p2 = makeSharpPortrait(2)
        val v1 = embedder.embed(p1)
        val v2 = embedder.embed(p2)
        assertEquals(592, v1.size)

        val idx = PortraitIndex(
            embeddings = v1 + v2,
            heroIds = intArrayOf(10, 20),
            variants = listOf("default", "default"),
            heroNames = mapOf(10 to "Alpha", 20 to "Beta"),
            dim = 592,
        )
        val matches = idx.matchImage(p2, embedder, topK = 2)
        assertEquals(20, matches.first().heroId)
        assertTrue(matches.first().confident)
    }

    @Test
    fun safeViewportAndSlotOccupancyWork() {
        val wide = computeSafeViewport(2400, 1080)
        assertEquals(0.0, wide.y, 0.5)
        assertEquals(1920.0, wide.w, 1.0)
        assertEquals(240.0, wide.x, 1.0)

        val empty = PixelImage(64, 64, IntArray(64 * 64) { 0xFF202E4E.toInt() })
        assertFalse(isSlotOccupied(empty))
        assertTrue(isSlotOccupied(makeSharpPortrait(5)))
    }

    @Test
    fun draftGateAndLifecycleTrackerAutoShowHide() {
        val roi10 = ROILayout.fromJson(File("src/main/assets/roi_ban_10.json").readText())
        val roi6 = ROILayout.fromJson(File("src/main/assets/roi_ban_6.json").readText())
        val embedder = MultiCuePortraitEmbedder()
        val heroImg = makeSharpPortrait(77, 128)
        val heroVec = embedder.embed(heroImg)
        val index = PortraitIndex(
            embeddings = heroVec,
            heroIds = intArrayOf(777),
            variants = listOf("default"),
            heroNames = mapOf(777 to "MockHero"),
            dim = 592,
        )

        val w = 1280
        val h = 570
        // Simulate REAL MLBB Blue-left / Red-right top bar + dark floor + center hero grid
        val draftBuf = IntArray(w * h) { 0xFF10182A.toInt() }
        drawRect(draftBuf, w, h, 0, 0, (w * 0.36).toInt(), (h * 0.088).toInt(), 0xFF1A4470.toInt())
        drawRect(draftBuf, w, h, (w * 0.68).toInt(), 0, w, (h * 0.088).toInt(), 0xFF6A232D.toInt())
        // High-variance center hero grid patch
        val gridSample = makeSharpPortrait(33, (w * 0.50).toInt()).resizeBilinear((w * 0.54).toInt(), (h * 0.55).toInt())
        pasteImage(draftBuf, w, h, gridSample, (w * 0.23).toInt(), (h * 0.16).toInt())
        // Paste hero into ally pick slot 0
        val slot0 = roi10.allyPickSlots.first().toPixels(w, h, roi10.useFullFrame)
        val resized = heroImg.resizeBilinear(slot0.x1 - slot0.x0 - 2, slot0.y1 - slot0.y0 - 2)
        pasteImage(draftBuf, w, h, resized, slot0.x0 + 1, slot0.y0 + 1)

        val draftFrame = PixelImage(w, h, draftBuf)
        val darkFrame = PixelImage(w, h, IntArray(w * h) { 0xFF0A0C12.toInt() })
        val portraitFrame = PixelImage(570, 1280, IntArray(570 * 1280) { 0xFF1A4470.toInt() })
        val scoreboardBuf = IntArray(w * h) { 0xFF181E2C.toInt() }
        drawRect(scoreboardBuf, w, h, 0, 0, 400, 50, 0xFF1E64BE.toInt())
        drawRect(scoreboardBuf, w, h, 880, 0, w, 50, 0xFFB93237.toInt())
        val blankScoreboardFrame = PixelImage(w, h, scoreboardBuf)

        val gate = DraftScreenGate(layoutBan10 = roi10, layoutBan6 = roi6)
        val gPos = gate.evaluate(draftFrame)
        assertTrue("Expected real Blue/Red draft detected, got conf=${gPos.confidence}", gPos.isDraft)
        assertTrue("Expected strong blueRedSplit, got ${gPos.blueRedSplit}", gPos.blueRedSplit >= 0.7f)
        assertFalse(gate.evaluate(darkFrame).isDraft)
        assertFalse("Portrait frame must be ignored", gate.evaluate(portraitFrame).isDraft)
        val gScore = gate.evaluate(blankScoreboardFrame)
        assertFalse("Blank dark scoreboard with top bar must be rejected, got conf=${gScore.confidence}", gScore.isDraft)

        val tracker = DraftLifecycleTracker(index, embedder, gate, showDebounceFrames = 2, hideDebounceFrames = 2, voteFrames = 2)
        assertFalse(tracker.processFrame(draftFrame).overlayVisible)
        assertTrue(tracker.processFrame(draftFrame).overlayVisible)
        val pickUpd = tracker.processFrame(draftFrame)
        assertEquals(LifecycleState.DRAFT_PICK, pickUpd.lifecycleState)
        assertTrue(777 in pickUpd.allyPicks)

        assertTrue(tracker.processFrame(darkFrame).overlayVisible)
        val hiddenUpd = tracker.processFrame(darkFrame)
        assertFalse(hiddenUpd.overlayVisible)
        assertEquals(LifecycleState.HIDDEN, hiddenUpd.lifecycleState)
    }
}
