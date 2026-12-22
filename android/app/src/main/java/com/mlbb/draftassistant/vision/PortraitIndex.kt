package com.mlbb.draftassistant.vision

import android.content.Context
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

@Serializable
data class VisionManifest(
    @SerialName("embed_version") val embedVersion: String = "1.0.0",
    @SerialName("embed_dim") val embedDim: Int = 592,
    @SerialName("patch_version") val patchVersion: String = "unknown",
    @SerialName("vector_count") val vectorCount: Int = 0,
    @SerialName("hero_count") val heroCount: Int = 0,
    @SerialName("binary_embeddings_file") val binaryEmbeddingsFile: String = "hero_embeddings_f16.bin",
    @SerialName("binary_ids_file") val binaryIdsFile: String = "hero_ids_i32.bin",
    val variants: List<String> = emptyList(),
    @SerialName("hero_names") val heroNames: Map<String, String> = emptyMap(),
)

data class MatchResult(
    val heroId: Int,
    val heroName: String,
    val score: Float,
    val variant: String,
    val margin: Float,
    val confident: Boolean,
)

/**
 * Loads the compact little-endian float16 embedding matrix exported by Phase 2
 * and performs fast cosine-similarity lookup across all 134 heroes (536 vectors).
 */
class PortraitIndex(
    val embeddings: FloatArray, // Flattened [vectorCount * dim]
    val heroIds: IntArray,
    val variants: List<String>,
    val heroNames: Map<Int, String>,
    val dim: Int,
    val patchVersion: String = "unknown",
) {
    val vectorCount: Int get() = heroIds.size

    fun matchEmbedding(
        query: FloatArray,
        topK: Int = 3,
        confidenceThreshold: Float = 0.70f,
        excludeIds: Set<Int> = emptySet(),
    ): List<MatchResult> {
        val q = query.copyOf()
        MultiCuePortraitEmbedder.normalizeInPlace(q, 1.0f)

        val bestPerHero = HashMap<Int, Pair<Float, String>>(heroNames.size)
        for (row in 0 until vectorCount) {
            val hid = heroIds[row]
            if (hid in excludeIds) continue
            val off = row * dim
            var dot = 0f
            for (c in 0 until dim) dot += embeddings[off + c] * q[c]
            val prev = bestPerHero[hid]
            if (prev == null || dot > prev.first) {
                bestPerHero[hid] = dot to (variants.getOrNull(row) ?: "default")
            }
        }

        val ranked = bestPerHero.entries.sortedByDescending { it.value.first }
        return ranked.take(topK).mapIndexed { rankIdx, entry ->
            val sc = entry.value.first
            val nextSc = ranked.getOrNull(rankIdx + 1)?.value?.first ?: 0f
            val margin = sc - nextSc
            val confident = sc >= confidenceThreshold && (if (rankIdx == 0) margin >= 0.03f else true)
            MatchResult(
                heroId = entry.key,
                heroName = heroNames[entry.key] ?: "Hero#${entry.key}",
                score = sc,
                variant = entry.value.second,
                margin = margin,
                confident = confident,
            )
        }
    }

    fun matchImage(
        crop: PixelImage,
        embedder: MultiCuePortraitEmbedder,
        topK: Int = 2,
        confidenceThreshold: Float = 0.70f,
        excludeIds: Set<Int> = emptySet(),
    ): List<MatchResult> = matchEmbedding(
        query = embedder.embed(crop),
        topK = topK,
        confidenceThreshold = confidenceThreshold,
        excludeIds = excludeIds,
    )

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** IEEE 754 binary16 (little-endian short) -> Float32 decoder. */
        fun halfToFloat(bits: Int): Float {
            val sign = (bits ushr 15) and 0x1
            val exp = (bits ushr 10) and 0x1F
            val mant = bits and 0x3FF
            val value = when (exp) {
                0 -> if (mant == 0) 0.0 else mant * 2.0.pow(-24.0)
                31 -> if (mant == 0) Double.POSITIVE_INFINITY else Double.NaN
                else -> (1.0 + mant / 1024.0) * 2.0.pow(exp - 15)
            }
            return (if (sign == 1) -value else value).toFloat()
        }

        fun fromRawBytes(
            manifestJson: String,
            embeddingsF16Bytes: ByteArray,
            heroIdsI32Bytes: ByteArray,
        ): PortraitIndex {
            val manifest = json.decodeFromString(VisionManifest.serializer(), manifestJson)
            val dim = manifest.embedDim
            val count = manifest.vectorCount
            require(embeddingsF16Bytes.size == count * dim * 2) {
                "Expected ${count * dim * 2} embedding bytes, got ${embeddingsF16Bytes.size}"
            }
            require(heroIdsI32Bytes.size == count * 4) {
                "Expected ${count * 4} hero ID bytes, got ${heroIdsI32Bytes.size}"
            }

            val embBuf = ByteBuffer.wrap(embeddingsF16Bytes).order(ByteOrder.LITTLE_ENDIAN)
            val floats = FloatArray(count * dim)
            for (i in floats.indices) {
                floats[i] = halfToFloat(embBuf.short.toInt() and 0xFFFF)
            }
            val idBuf = ByteBuffer.wrap(heroIdsI32Bytes).order(ByteOrder.LITTLE_ENDIAN)
            val ids = IntArray(count) { idBuf.int }
            val names = manifest.heroNames.mapKeys { it.key.toInt() }

            return PortraitIndex(
                embeddings = floats,
                heroIds = ids,
                variants = manifest.variants,
                heroNames = names,
                dim = dim,
                patchVersion = manifest.patchVersion,
            )
        }

        fun loadFromAssets(context: Context): PortraitIndex {
            val manifestText = context.assets.open("vision_manifest.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val manifest = json.decodeFromString(VisionManifest.serializer(), manifestText)
            val embBytes = context.assets.open(manifest.binaryEmbeddingsFile).use { it.readBytes() }
            val idBytes = context.assets.open(manifest.binaryIdsFile).use { it.readBytes() }
            return fromRawBytes(manifestText, embBytes, idBytes)
        }

        fun loadFromAssetsOrSynced(context: Context): PortraitIndex {
            val dir = context.filesDir
            val manFile = java.io.File(dir, "vision_manifest.json")
            val embFile = java.io.File(dir, "hero_embeddings_f16.bin")
            val idFile = java.io.File(dir, "hero_ids_i32.bin")
            if (manFile.exists() && embFile.exists() && idFile.exists()) {
                runCatching {
                    return fromRawBytes(
                        manFile.readText(Charsets.UTF_8),
                        embFile.readBytes(),
                        idFile.readBytes(),
                    )
                }
            }
            return loadFromAssets(context)
        }

        fun saveSyncedVisionPack(
            context: Context,
            manifestJson: String,
            embeddingsF16Bytes: ByteArray,
            heroIdsI32Bytes: ByteArray,
        ): Result<PortraitIndex> = runCatching {
            val parsed = fromRawBytes(manifestJson, embeddingsF16Bytes, heroIdsI32Bytes)
            val dir = context.filesDir
            val tmpMan = java.io.File(dir, "vision_manifest.tmp")
            val tmpEmb = java.io.File(dir, "hero_embeddings_f16.tmp")
            val tmpIds = java.io.File(dir, "hero_ids_i32.tmp")
            tmpMan.writeText(manifestJson, Charsets.UTF_8)
            tmpEmb.writeBytes(embeddingsF16Bytes)
            tmpIds.writeBytes(heroIdsI32Bytes)
            check(tmpEmb.renameTo(java.io.File(dir, "hero_embeddings_f16.bin"))) { "Failed to replace embeddings" }
            check(tmpIds.renameTo(java.io.File(dir, "hero_ids_i32.bin"))) { "Failed to replace hero IDs" }
            check(tmpMan.renameTo(java.io.File(dir, "vision_manifest.json"))) { "Failed to replace vision manifest" }
            parsed
        }
    }
}
