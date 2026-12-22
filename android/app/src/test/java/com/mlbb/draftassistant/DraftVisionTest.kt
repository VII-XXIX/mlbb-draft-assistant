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
        val h = 720
        val draftBuf = IntArray(w * h) { 0xFF10182A.toInt() }
        drawRect(draftBuf, w, h, 0, 0, w, (h * 0.14).toInt(), 0xFF1A2642.toInt())
        val borderCol = 0xFF8CB9FF.toInt()
        (roi10.allyBanSlots + roi10.enemyBanSlots + roi10.allyPickSlots + roi10.enemyPickSlots).forEach { r ->
            val p = r.toPixels(w, h)
            drawRect(draftBuf, w, h, p.x0, p.y0, p.x1, p.y1, 0xFF233252.toInt(), borderCol, 3)
        }
        val slot0 = roi10.allyPickSlots.first().toPixels(w, h)
        val resized = heroImg.resizeBilinear(slot0.x1 - slot0.x0 - 4, slot0.y1 - slot0.y0 - 4)
        pasteImage(draftBuf, w, h, resized, slot0.x0 + 2, slot0.y0 + 2)
        val draftFrame = PixelImage(w, h, draftBuf)
        val darkFrame = PixelImage(w, h, IntArray(w * h) { 0xFF0A0C12.toInt() })

        val gate = DraftScreenGate(layoutBan10 = roi10, layoutBan6 = roi6)
        val gPos = gate.evaluate(draftFrame)
        assertTrue("Expected draft detected, got conf=${gPos.confidence}", gPos.isDraft)
        assertEquals(DraftFormat.BAN_10, gPos.detectedFormat)
        assertFalse(gate.evaluate(darkFrame).isDraft)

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
