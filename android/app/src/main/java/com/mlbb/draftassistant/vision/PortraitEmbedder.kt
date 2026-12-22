package com.mlbb.draftassistant.vision

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin ARGB frame buffer so all vision logic runs identically on Android
 * (via Bitmap.getPixels) and inside JVM unit tests with zero Robolectric dependency.
 */
class PixelImage(
    val width: Int,
    val height: Int,
    val pixels: IntArray, // Packed 0xAARRGGBB
) {
    init {
        require(width > 0 && height > 0 && pixels.size >= width * height) {
            "Invalid PixelImage dimensions ${width}x$height (buffer ${pixels.size})"
        }
    }

    fun crop(x0: Int, y0: Int, x1: Int, y1: Int): PixelImage {
        val cx0 = x0.coerceIn(0, width - 1)
        val cy0 = y0.coerceIn(0, height - 1)
        val cx1 = x1.coerceIn(cx0 + 1, width)
        val cy1 = y1.coerceIn(cy0 + 1, height)
        val cw = cx1 - cx0
        val ch = cy1 - cy0
        val out = IntArray(cw * ch)
        for (y in 0 until ch) {
            System.arraycopy(pixels, (cy0 + y) * width + cx0, out, y * cw, cw)
        }
        return PixelImage(cw, ch, out)
    }

    fun resizeBilinear(dstW: Int, dstH: Int): PixelImage {
        if (width == dstW && height == dstH) return this
        val out = IntArray(dstW * dstH)
        val xScale = width.toDouble() / dstW
        val yScale = height.toDouble() / dstH
        for (dy in 0 until dstH) {
            val sy = (dy + 0.5) * yScale - 0.5
            val y0 = floor(sy).toInt().coerceIn(0, height - 1)
            val y1 = min(height - 1, y0 + 1)
            val fy = (sy - y0).coerceIn(0.0, 1.0)
            val ify = 1.0 - fy
            for (dx in 0 until dstW) {
                val sx = (dx + 0.5) * xScale - 0.5
                val x0 = floor(sx).toInt().coerceIn(0, width - 1)
                val x1 = min(width - 1, x0 + 1)
                val fx = (sx - x0).coerceIn(0.0, 1.0)
                val ifx = 1.0 - fx

                val p00 = pixels[y0 * width + x0]
                val p01 = pixels[y0 * width + x1]
                val p10 = pixels[y1 * width + x0]
                val p11 = pixels[y1 * width + x1]

                val w00 = ifx * ify
                val w01 = fx * ify
                val w10 = ifx * fy
                val w11 = fx * fy

                val r = (((p00 shr 16) and 0xFF) * w00 + ((p01 shr 16) and 0xFF) * w01 + ((p10 shr 16) and 0xFF) * w10 + ((p11 shr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val g = (((p00 shr 8) and 0xFF) * w00 + ((p01 shr 8) and 0xFF) * w01 + ((p10 shr 8) and 0xFF) * w10 + ((p11 shr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val b = ((p00 and 0xFF) * w00 + (p01 and 0xFF) * w01 + (p10 and 0xFF) * w10 + (p11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                out[dy * dstW + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return PixelImage(dstW, dstH, out)
    }

    fun maskRect(x0: Int, y0: Int, x1: Int, y1: Int, argb: Int = 0xFF000000.toInt()): PixelImage {
        val copy = pixels.copyOf()
        val cx0 = x0.coerceIn(0, width)
        val cy0 = y0.coerceIn(0, height)
        val cx1 = x1.coerceIn(0, width)
        val cy1 = y1.coerceIn(0, height)
        for (y in cy0 until cy1) {
            val rowOff = y * width
            for (x in cx0 until cx1) {
                copy[rowOff + x] = argb
            }
        }
        return PixelImage(width, height, copy)
    }
}

/**
 * Kotlin port of Python's MultiCuePortraitEmbedder (592-dim L2-normalized descriptor):
 * - 12x12 circularly weighted zero-mean RGB layout (432)
 * - 4x4 spatial grid x 8 unsigned Sobel orientation bins (128)
 * - HSV histogram: 16 hue (S*V weighted) + 8 saturation + 8 value (32)
 */
class MultiCuePortraitEmbedder(
    private val innerCrop: Double = 0.78,
) {
    val dim: Int = 432 + 128 + 32
    private val mask12: FloatArray = buildCircularMask(12)

    fun embed(image: PixelImage): FloatArray {
        val side = max(1, (min(image.width, image.height) * innerCrop).roundToInt())
        val left = max(0, (image.width - side) / 2)
        val top = max(0, (image.height - side) / 2)
        val crop = image.crop(left, top, left + side, top + side)

        // 1. Spatial RGB layout (12x12 with light 3x3 box smoothing approximation)
        val rgb12 = crop.resizeBilinear(12, 12)
        val rgbFeat = FloatArray(432)
        var mean = 0f
        var idx = 0
        for (i in 0 until 144) {
            val p = rgb12.pixels[i]
            val m = mask12[i]
            val r = ((p shr 16) and 0xFF) / 255f * m
            val g = ((p shr 8) and 0xFF) / 255f * m
            val b = (p and 0xFF) / 255f * m
            rgbFeat[idx++] = r
            rgbFeat[idx++] = g
            rgbFeat[idx++] = b
            mean += r + g + b
        }
        mean /= 432f
        for (i in 0 until 432) rgbFeat[i] -= mean
        normalizeInPlace(rgbFeat, 1.15f)

        // 2. Gradient orientation histogram (32x32 -> 4x4 x 8 bins)
        val img32 = crop.resizeBilinear(32, 32)
        val gray = FloatArray(32 * 32)
        for (i in 0 until 1024) {
            val p = img32.pixels[i]
            val r = ((p shr 16) and 0xFF) / 255f
            val g = ((p shr 8) and 0xFF) / 255f
            val b = (p and 0xFF) / 255f
            gray[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }
        val hogFeat = FloatArray(128)
        for (y in 0 until 32) {
            val ry = y / 8
            for (x in 0 until 32) {
                val rx = x / 8
                val gx = if (x in 1..30) gray[y * 32 + (x + 1)] - gray[y * 32 + (x - 1)] else 0f
                val gy = if (y in 1..30) gray[(y + 1) * 32 + x] - gray[(y - 1) * 32 + x] else 0f
                val mag = sqrt(gx * gx + gy * gy)
                if (mag > 0f) {
                    var ang = atan2(gy.toDouble(), gx.toDouble()) + PI
                    if (ang >= PI) ang -= PI
                    val bin = ((ang / PI) * 8.0).toInt().coerceIn(0, 7)
                    hogFeat[(ry * 4 + rx) * 8 + bin] += mag
                }
            }
        }
        normalizeInPlace(hogFeat, 1.05f)

        // 3. Compact HSV histogram
        val colorFeat = FloatArray(32)
        for (i in 0 until 1024) {
            val p = img32.pixels[i]
            val r = ((p shr 16) and 0xFF) / 255f
            val g = ((p shr 8) and 0xFF) / 255f
            val b = (p and 0xFF) / 255f
            val cMax = max(r, max(g, b))
            val cMin = min(r, min(g, b))
            val delta = cMax - cMin
            val v = cMax
            val s = if (cMax <= 1e-6f) 0f else delta / cMax
            val h = if (delta <= 1e-6f) {
                0f
            } else {
                val raw = when (cMax) {
                    r -> ((g - b) / delta) % 6f
                    g -> ((b - r) / delta) + 2f
                    else -> ((r - g) / delta) + 4f
                }
                val norm = raw / 6f
                if (norm < 0f) norm + 1f else norm
            }
            val hBin = (h * 16f).toInt().coerceIn(0, 15)
            val sBin = (s * 8f).toInt().coerceIn(0, 7)
            val vBin = (v * 8f).toInt().coerceIn(0, 7)
            colorFeat[hBin] += s * v
            colorFeat[16 + sBin] += 0.5f
            colorFeat[24 + vBin] += 0.4f
        }
        normalizeInPlace(colorFeat, 0.85f)

        val out = FloatArray(dim)
        System.arraycopy(rgbFeat, 0, out, 0, 432)
        System.arraycopy(hogFeat, 0, out, 432, 128)
        System.arraycopy(colorFeat, 0, out, 560, 32)
        normalizeInPlace(out, 1.0f)
        return out
    }

    companion object {
        fun normalizeInPlace(vec: FloatArray, scale: Float = 1.0f) {
            var sumSq = 0.0
            for (v in vec) sumSq += v * v
            val norm = sqrt(sumSq)
            if (norm < 1e-8) {
                vec.fill(0f)
                return
            }
            val inv = (scale / norm).toFloat()
            for (i in vec.indices) vec[i] *= inv
        }

        private fun buildCircularMask(size: Int): FloatArray {
            val out = FloatArray(size * size)
            val c = (size - 1) / 2.0
            val r = size / 2.0
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val dist = sqrt((x - c) * (x - c) + (y - c) * (y - c)) / r
                    out[y * size + x] = (1.0 - max(0.0, dist - 0.68) / 0.32).coerceIn(0.0, 1.0).toFloat()
                }
            }
            return out
        }
    }
}
