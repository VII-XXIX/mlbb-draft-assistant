package com.mlbb.draftassistant

import com.mlbb.draftassistant.core.DraftFormat
import com.mlbb.draftassistant.core.DraftScoringEngine
import com.mlbb.draftassistant.core.DraftState
import com.mlbb.draftassistant.core.HeroBundle
import com.mlbb.draftassistant.core.HeroBundleRaw
import com.mlbb.draftassistant.core.HeroRecord
import com.mlbb.draftassistant.core.HeroStats
import com.mlbb.draftassistant.core.Lane
import com.mlbb.draftassistant.core.MatchupEdge
import com.mlbb.draftassistant.core.PickSlot
import com.mlbb.draftassistant.core.QueueType
import com.mlbb.draftassistant.core.RankTier
import com.mlbb.draftassistant.core.UserHeroPool
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DraftScoringEngineTest {

    private fun sampleBundle(): HeroBundle {
        fun h(
            id: Int,
            name: String,
            roles: List<String>,
            lanes: List<Lane>,
            dmg: String,
            tags: List<String>,
            wr: Double,
            br: Double,
            dur: Int = 50,
            ctrl: Int = 50,
            strong: List<MatchupEdge> = emptyList(),
            syn: List<MatchupEdge> = emptyList(),
        ) = HeroRecord(
            id = id,
            name = name,
            roles = roles,
            lanes = lanes,
            durability = dur,
            control = ctrl,
            damageType = dmg,
            tags = tags,
            statsByRank = mapOf(
                RankTier.MYTHIC.key to HeroStats(winRate = wr, pickRate = 0.015, banRate = br),
                RankTier.ALL.key to HeroStats(winRate = wr, pickRate = 0.015, banRate = br),
            ),
            strongAgainst = mapOf(RankTier.MYTHIC.key to strong),
            synergyWith = mapOf(RankTier.MYTHIC.key to syn),
        )

        val heroes = listOf(
            h(1, "MetaAss", listOf("Assassin"), listOf(Lane.JUNGLE), "physical", listOf("mobility", "dive", "burst"), 0.56, 0.72, 35, 30),
            h(2, "SuppressTank", listOf("Tank"), listOf(Lane.ROAM), "magic", listOf("frontline", "hard_cc", "suppress", "anti_dash"), 0.51, 0.05, 85, 90, strong = listOf(MatchupEdge(1, 0.05))),
            h(3, "HealerSup", listOf("Support"), listOf(Lane.ROAM), "magic", listOf("support", "sustain_heal", "shield"), 0.54, 0.30, 45, 40),
            h(4, "PokeMage", listOf("Mage"), listOf(Lane.MID), "magic", listOf("poke", "wave_clear", "burst"), 0.52, 0.04, 30, 55, syn = listOf(MatchupEdge(2, 0.04))),
            h(5, "CritMM", listOf("Marksman"), listOf(Lane.GOLD), "physical", listOf("dps", "push", "wave_clear"), 0.52, 0.06, 25, 20),
            h(6, "MainExp", listOf("Fighter"), listOf(Lane.EXP, Lane.JUNGLE), "physical", listOf("frontline", "sustain_heal", "hard_cc"), 0.50, 0.02, 75, 65),
            h(7, "AltExp", listOf("Fighter"), listOf(Lane.EXP), "physical", listOf("dps"), 0.50, 0.02, 60, 30),
        )
        return HeroBundle("1.0.0", "2.2.38", "2026-12-22T00:00:00Z", "test", heroes.associateBy { it.id })
    }

    @Test
    fun bansProtectAllyHover() {
        val bundle = sampleBundle()
        val defaultBans = DraftScoringEngine.recommendBans(bundle, DraftState(side = "blue"), limit = 3)
        assertEquals("MetaAss", defaultBans.first().heroName)

        val hoverState = DraftState(side = "blue", allyHovers = listOf(1))
        val hoverBans = DraftScoringEngine.recommendBans(bundle, hoverState, limit = 8)
        assertNotEquals("MetaAss", hoverBans.first().heroName)
        assertTrue(hoverBans.first { it.heroId == 1 }.warning.contains("first-pick", ignoreCase = true))
    }

    @Test
    fun countersAndSynergyBoostPicks() {
        val bundle = sampleBundle()
        val state = DraftState(
            allyPicks = listOf(PickSlot(4, Lane.MID)),
            enemyPicks = listOf(PickSlot(1, Lane.JUNGLE)),
            pickSlotIndex = 4,
        )
        val roam = DraftScoringEngine.recommendPicks(bundle, state, lane = Lane.ROAM, limit = 3)
        assertEquals("SuppressTank", roam.first().heroName)
        assertTrue((roam.first().breakdown["counter"] ?: 0.0) > 0.0)
        assertTrue((roam.first().breakdown["synergy"] ?: 0.0) > 0.0)
    }

    @Test
    fun personalPoolBoostsAndFilters() {
        val bundle = sampleBundle()
        val pool = UserHeroPool(mastery = mapOf(6 to 5), mainLanes = listOf(Lane.EXP))
        val picks = DraftScoringEngine.recommendPicks(bundle, DraftState(pickSlotIndex = 2), pool = pool, lane = Lane.EXP)
        assertEquals("MainExp", picks.first().heroName)
        assertTrue("Your Main" in picks.first().reasons)

        val only = DraftScoringEngine.recommendPicks(bundle, DraftState(), pool = pool, lane = Lane.EXP, poolOnly = true)
        assertEquals(listOf(6), only.map { it.heroId })
    }

    @Test
    fun compWarningsAndPostLockTipsWork() {
        val bundle = sampleBundle()
        val state = DraftState(
            queueType = QueueType.FIVE_MAN,
            draftFormat = DraftFormat.BAN_10,
            allyPicks = listOf(PickSlot(1, Lane.JUNGLE), PickSlot(5, Lane.GOLD), PickSlot(7, Lane.EXP)),
            enemyPicks = listOf(PickSlot(2, Lane.ROAM), PickSlot(3, Lane.ROAM), PickSlot(5, Lane.GOLD)),
        )
        val comp = DraftScoringEngine.analyzeComp(bundle, state.allyPicks)
        assertTrue(comp.warnings.any { it.contains("magic", ignoreCase = true) })
        assertTrue(comp.warnings.any { it.contains("frontline", ignoreCase = true) })

        val tips = DraftScoringEngine.buildPostLockTips(bundle, state)
        assertTrue(tips.counterItems.any { it.itemName.contains("Dominance Ice") })
        assertTrue(tips.counterItems.any { it.itemName.contains("Blade Armor") })
        assertTrue(tips.battleSpells.any { it.contains("Suppress") })
    }

    @Test
    fun parsesRealExportedBundleAsset() {
        val assetFile = File("src/main/assets/mlbb_bundle.json")
        assertTrue("Exported asset bundle should exist", assetFile.exists())
        val json = Json { ignoreUnknownKeys = true }
        val bundle = HeroBundle.fromRaw(json.decodeFromString(HeroBundleRaw.serializer(), assetFile.readText()))
        assertEquals(134, bundle.heroCount)
        assertEquals("2.2.38", bundle.patchVersion)
        val rep = DraftScoringEngine.evaluateDraft(
            bundle = bundle,
            state = DraftState(
                enemyPicks = listOfNotNull(bundle.byName("Hirara")?.let { PickSlot(it.id, Lane.JUNGLE) }),
            ),
        )
        assertTrue(rep.bans.isNotEmpty())
        assertTrue(rep.picksByLane.getValue(Lane.MID).isNotEmpty())
    }
}
