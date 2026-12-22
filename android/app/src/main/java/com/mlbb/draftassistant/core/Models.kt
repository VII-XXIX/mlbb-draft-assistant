package com.mlbb.draftassistant.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class Lane(val code: String, val label: String, val shortLabel: String) {
    @SerialName("jungle") JUNGLE("jungle", "Hyper", "JNG"),
    @SerialName("gold") GOLD("gold", "Gold", "GLD"),
    @SerialName("mid") MID("mid", "Mid", "MID"),
    @SerialName("exp") EXP("exp", "EXP", "EXP"),
    @SerialName("roam") ROAM("roam", "Roam", "ROM");

    companion object {
        val ALL = listOf(JUNGLE, GOLD, MID, EXP, ROAM)
        fun fromCode(raw: String): Lane = entries.firstOrNull { it.code.equals(raw, ignoreCase = true) } ?: EXP
    }
}

@Serializable
enum class RankTier(val key: String, val label: String) {
    ALL("all", "All"),
    EPIC("epic", "Epic"),
    LEGEND("legend", "Legend"),
    MYTHIC("mythic", "Mythic"),
    HONOR("honor", "Honor"),
    GLORY("glory", "Glory+");
}

@Serializable
enum class QueueType(val label: String) {
    SOLO("Solo"),
    DUO_TRIO("Duo/Trio"),
    FIVE_MAN("5-Man");
}

@Serializable
enum class DraftFormat(val label: String, val bansPerTeam: Int) {
    BAN_6("6-Ban", 3),
    BAN_10("10-Ban", 5);
}

@Serializable
data class HeroStats(
    @SerialName("win_rate") val winRate: Double = 0.5,
    @SerialName("pick_rate") val pickRate: Double = 0.0,
    @SerialName("ban_rate") val banRate: Double = 0.0,
    @SerialName("trend_wr_delta") val trendWrDelta: Double = 0.0,
    @SerialName("trend_br_delta") val trendBrDelta: Double = 0.0,
)

@Serializable
data class MatchupEdge(
    @SerialName("hero_id") val heroId: Int,
    @SerialName("increase_win_rate") val increaseWinRate: Double = 0.0,
    @SerialName("appearance_rate") val appearanceRate: Double = 0.0,
    @SerialName("hero_win_rate") val heroWinRate: Double = 0.5,
    @SerialName("early_wr") val earlyWr: Double = 0.5,
    @SerialName("mid_wr") val midWr: Double = 0.5,
    @SerialName("late_wr") val lateWr: Double = 0.5,
)

@Serializable
data class HeroRecord(
    val id: Int,
    val name: String,
    @SerialName("head_url") val headUrl: String = "",
    @SerialName("square_head_url") val squareHeadUrl: String = "",
    val roles: List<String> = emptyList(),
    val lanes: List<Lane> = emptyList(),
    val specialities: List<String> = emptyList(),
    val durability: Int = 50,
    val offense: Int = 50,
    val control: Int = 50,
    val difficulty: Int = 50,
    @SerialName("damage_type") val damageType: String = "physical",
    val tags: List<String> = emptyList(),
    @SerialName("power_phase") val powerPhase: String = "balanced",
    @SerialName("skin_count") val skinCount: Int = 1,
    @SerialName("patch_status") val patchStatus: String = "neutral",
    @SerialName("stats_by_rank") val statsByRank: Map<String, HeroStats> = emptyMap(),
    @SerialName("strong_against") val strongAgainst: Map<String, List<MatchupEdge>> = emptyMap(),
    @SerialName("weak_against") val weakAgainst: Map<String, List<MatchupEdge>> = emptyMap(),
    @SerialName("synergy_with") val synergyWith: Map<String, List<MatchupEdge>> = emptyMap(),
    @SerialName("anti_synergy_with") val antiSynergyWith: Map<String, List<MatchupEdge>> = emptyMap(),
    @SerialName("assist_desc") val assistDesc: String = "",
    @SerialName("strong_desc") val strongDesc: String = "",
    @SerialName("weak_desc") val weakDesc: String = "",
) {
    val initials: String
        get() = name.trim().split(Regex("\\s+")).take(2).mapNotNull { it.firstOrNull()?.uppercaseChar() }.joinToString("")

    fun statsFor(rank: RankTier): HeroStats =
        statsByRank[rank.key] ?: statsByRank[RankTier.ALL.key] ?: HeroStats()
}

@Serializable
data class HeroBundleRaw(
    @SerialName("schema_version") val schemaVersion: String,
    @SerialName("patch_version") val patchVersion: String,
    @SerialName("updated_at_iso") val updatedAtIso: String,
    val source: String,
    @SerialName("hero_count") val heroCount: Int = 0,
    val heroes: List<HeroRecord>,
)

data class HeroBundle(
    val schemaVersion: String,
    val patchVersion: String,
    val updatedAtIso: String,
    val source: String,
    val heroesById: Map<Int, HeroRecord>,
) {
    val heroList: List<HeroRecord> = heroesById.values.sortedBy { it.name }
    val heroCount: Int get() = heroesById.size

    fun byName(name: String): HeroRecord? =
        heroList.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

    companion object {
        fun fromRaw(raw: HeroBundleRaw): HeroBundle = HeroBundle(
            schemaVersion = raw.schemaVersion,
            patchVersion = raw.patchVersion,
            updatedAtIso = raw.updatedAtIso,
            source = raw.source,
            heroesById = raw.heroes.associateBy { it.id },
        )
    }
}

@Serializable
data class BundleManifest(
    @SerialName("schema_version") val schemaVersion: String = "1.0.0",
    @SerialName("patch_version") val patchVersion: String = "unknown",
    @SerialName("updated_at_iso") val updatedAtIso: String = "",
    @SerialName("bundle_file") val bundleFile: String = "mlbb_bundle.json",
    val sha256: String = "",
    @SerialName("hero_count") val heroCount: Int = 0,
)

@Serializable
data class UserHeroPool(
    val mastery: Map<Int, Int> = emptyMap(), // heroId -> 1..5 stars
    val mainLanes: List<Lane> = emptyList(),
    val excludeUnlisted: Boolean = false,
)

@Serializable
data class UserPreferences(
    val rankTier: RankTier = RankTier.MYTHIC,
    val queueType: QueueType = QueueType.SOLO,
    val draftFormat: DraftFormat = DraftFormat.BAN_10,
    val side: String = "blue",
    val pickSlotIndex: Int = 4,
    val poolOnly: Boolean = false,
    val lowPowerMode: Boolean = false,
    val syncManifestUrl: String = "",
    val heroPool: UserHeroPool = UserHeroPool(),
)

data class PickSlot(
    val heroId: Int,
    val lane: Lane? = null,
)

data class DraftState(
    val rankTier: RankTier = RankTier.MYTHIC,
    val queueType: QueueType = QueueType.SOLO,
    val draftFormat: DraftFormat = DraftFormat.BAN_10,
    val side: String = "blue",
    val allyBans: List<Int> = emptyList(),
    val enemyBans: List<Int> = emptyList(),
    val allyPicks: List<PickSlot> = emptyList(),
    val enemyPicks: List<PickSlot> = emptyList(),
    val allyHovers: List<Int> = emptyList(),
    val enemyHovers: List<Int> = emptyList(),
    val pickSlotIndex: Int = 4,
    val targetLane: Lane? = null,
)

data class BanRecommendation(
    val heroId: Int,
    val heroName: String,
    val score: Double,
    val banType: String,
    val reasons: List<String>,
    val winRate: Double,
    val banRate: Double,
    val warning: String = "",
)

data class PickRecommendation(
    val heroId: Int,
    val heroName: String,
    val lane: Lane,
    val score: Double,
    val breakdown: Map<String, Double>,
    val reasons: List<String>,
    val winRate: Double,
    val banRate: Double,
    val inPool: Boolean,
    val mastery: Int,
)

data class CompAnalysis(
    val physicalCount: Int,
    val magicCount: Int,
    val trueMixedCount: Int,
    val frontlineScore: Double,
    val ccScore: Double,
    val waveClearScore: Double,
    val mobilityScore: Double,
    val sustainScore: Double,
    val earlyPower: Double,
    val latePower: Double,
    val filledLanes: List<Lane>,
    val openLanes: List<Lane>,
    val warnings: List<String>,
)

data class CounterItemTip(
    val itemName: String,
    val reason: String,
    val targetHeroes: List<String>,
)

data class PostLockTips(
    val battleSpells: List<String>,
    val counterItems: List<CounterItemTip>,
    val emblemTip: String,
    val winCondition: String,
)

data class DraftReport(
    val phase: String, // "ban" | "pick" | "adjust"
    val patchVersion: String,
    val rankTier: RankTier,
    val bans: List<BanRecommendation>,
    val picksByLane: Map<Lane, List<PickRecommendation>>,
    val topOverall: List<PickRecommendation>,
    val allyComp: CompAnalysis,
    val enemyComp: CompAnalysis,
    val postLockTips: PostLockTips,
)
