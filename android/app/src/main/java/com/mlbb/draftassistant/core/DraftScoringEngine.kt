package com.mlbb.draftassistant.core

import kotlin.math.max
import kotlin.math.min

/**
 * Pure, offline-first Kotlin port of the Python Phase 1 scoring engine.
 * Zero Android dependencies so it runs cleanly in JVM unit tests and overlay workers.
 */
object DraftScoringEngine {

    private data class WeightProfile(
        val meta: Double,
        val counter: Double,
        val synergy: Double,
        val compFit: Double,
        val pool: Double,
        val slotSafety: Double,
    )

    private val weightProfiles = mapOf(
        QueueType.SOLO to WeightProfile(1.15, 1.35, 0.70, 1.00, 1.25, 0.65),
        QueueType.DUO_TRIO to WeightProfile(1.05, 1.35, 1.05, 1.15, 1.05, 0.75),
        QueueType.FIVE_MAN to WeightProfile(0.95, 1.40, 1.35, 1.30, 0.75, 0.90),
    )

    private fun clamp(v: Double, lo: Double, hi: Double): Double = max(lo, min(hi, v))

    private fun matchupEdge(source: HeroRecord, targetId: Int, rank: RankTier, kind: String): Double {
        val rankKey = rank.key
        val fallbackKey = RankTier.ALL.key
        val pos = if (kind == "counter") {
            source.strongAgainst[rankKey] ?: source.strongAgainst[fallbackKey]
        } else {
            source.synergyWith[rankKey] ?: source.synergyWith[fallbackKey]
        } ?: emptyList()
        val neg = if (kind == "counter") {
            source.weakAgainst[rankKey] ?: source.weakAgainst[fallbackKey]
        } else {
            source.antiSynergyWith[rankKey] ?: source.antiSynergyWith[fallbackKey]
        } ?: emptyList()

        pos.firstOrNull { it.heroId == targetId }?.let { return it.increaseWinRate }
        neg.firstOrNull { it.heroId == targetId }?.let { return it.increaseWinRate }
        return 0.0
    }

    private fun bidirectionalCounter(candidate: HeroRecord, enemy: HeroRecord, rank: RankTier): Double {
        val d = matchupEdge(candidate, enemy.id, rank, "counter")
        val r = -matchupEdge(enemy, candidate.id, rank, "counter")
        return when {
            d != 0.0 && r != 0.0 -> (d + r) / 2.0
            d != 0.0 -> d
            else -> r
        }
    }

    private fun bidirectionalSynergy(candidate: HeroRecord, ally: HeroRecord, rank: RankTier): Double {
        val d = matchupEdge(candidate, ally.id, rank, "synergy")
        val r = matchupEdge(ally, candidate.id, rank, "synergy")
        return when {
            d != 0.0 && r != 0.0 -> (d + r) / 2.0
            d != 0.0 -> d
            else -> r
        }
    }

    private fun metaScore(hero: HeroRecord, rank: RankTier): Double {
        val st = hero.statsFor(rank)
        val wr = (st.winRate - 0.50) * 140.0
        val br = min(st.banRate, 0.90) * 14.0
        val pr = min(st.pickRate, 0.04) * 90.0
        val tr = clamp(st.trendWrDelta * 180.0, -5.0, 5.0) + clamp(st.trendBrDelta * 20.0, -3.0, 3.0)
        val patchPrior = when (hero.patchStatus) {
            "buff" -> 2.5
            "nerf" -> -2.5
            "adjust" -> 0.4
            "new" -> 1.2
            else -> 0.0
        }
        return wr + br + pr + tr + patchPrior
    }

    private fun mechanicCounter(candidate: HeroRecord, enemies: List<HeroRecord>): Pair<Double, List<String>> {
        var score = 0.0
        val reasons = mutableListOf<String>()
        val ctags = candidate.tags.toSet()

        val mobile = enemies.filter { "mobility" in it.tags || "dive" in it.tags }
        val healers = enemies.filter { "sustain_heal" in it.tags }
        val tanks = enemies.filter { "frontline" in it.tags }
        val ccHeavy = enemies.filter { "hard_cc" in it.tags }
        val squishies = enemies.filter { it.durability < 40 && ("dps" in it.tags || "poke" in it.tags) }

        if (mobile.isNotEmpty() && ("suppress" in ctags || "anti_dash" in ctags)) {
            score += 4.5 + min(mobile.size, 2) * 1.2
            reasons += "Shuts down ${mobile.first().name}'s mobility"
        } else if (mobile.isNotEmpty() && "hard_cc" in ctags && candidate.control >= 65) {
            score += 2.2
            reasons += "Strong CC vs dive/mobility"
        }
        if (tanks.size >= 2 && "tank_melter" in ctags) {
            score += 4.0
            reasons += "Melts enemy frontline"
        }
        if (healers.isNotEmpty() && "burst" in ctags) {
            score += 1.6
            if (reasons.size < 2) reasons += "Burst pressures sustain comps"
        }
        if (ccHeavy.size >= 2 && "cc_immune" in ctags) {
            score += 3.0
            reasons += "CC immune vs enemy control"
        }
        if (squishies.size >= 2 && "dive" in ctags) {
            score += 2.2
            if (reasons.size < 2) reasons += "Punishes squishy backline"
        }
        return score to reasons
    }

    private fun resolveLanes(bundle: HeroBundle, picks: List<PickSlot>): Pair<List<Lane>, List<Lane>> {
        val filled = mutableListOf<Lane>()
        val unassigned = mutableListOf<HeroRecord>()
        for (slot in picks) {
            if (slot.lane != null) {
                if (slot.lane !in filled) filled += slot.lane
            } else {
                bundle.heroesById[slot.heroId]?.let { unassigned += it }
            }
        }
        for (hero in unassigned) {
            hero.lanes.firstOrNull { it !in filled }?.let { filled += it }
        }
        val open = Lane.ALL.filter { it !in filled }
        return filled to open
    }

    fun analyzeComp(bundle: HeroBundle, picks: List<PickSlot>): CompAnalysis {
        val heroes = picks.mapNotNull { bundle.heroesById[it.heroId] }
        val phys = heroes.count { it.damageType == "physical" }
        val magic = heroes.count { it.damageType == "magic" }
        val tm = heroes.count { it.damageType == "true" || it.damageType == "mixed" }
        val frontline = heroes.count { "frontline" in it.tags || it.durability >= 70 }.toDouble()
        val cc = heroes.sumOf { it.control / 100.0 }
        val wave = heroes.count { "wave_clear" in it.tags }.toDouble()
        val mob = heroes.count { "mobility" in it.tags }.toDouble()
        val sustain = heroes.count { "sustain_heal" in it.tags || "shield" in it.tags }.toDouble()
        val early = heroes.sumOf {
            when (it.powerPhase) {
                "early" -> 1.0
                "mid" -> 0.5
                else -> 0.25
            }
        }
        val late = heroes.sumOf {
            when (it.powerPhase) {
                "late" -> 1.0
                "mid" -> 0.5
                else -> 0.25
            }
        }
        val (filled, open) = resolveLanes(bundle, picks)
        val warnings = mutableListOf<String>()
        if (heroes.size >= 3) {
            if (magic == 0 && tm == 0) warnings += "All physical damage — add magic damage"
            else if (phys == 0 && tm == 0) warnings += "All magic damage — add physical DPS"
            if (frontline < 1.0) warnings += "No true frontline — risk getting zoned"
            if (cc < 1.2) warnings += "Low hard CC — vulnerable to fast dives"
        }
        if (heroes.size >= 4) {
            if (wave < 1.5) warnings += "Weak wave clear — tough defense when behind"
            if (late < 1.6 && early >= 2.5) warnings += "Early-heavy draft — close fast or add scaling"
        }
        return CompAnalysis(
            physicalCount = phys,
            magicCount = magic,
            trueMixedCount = tm,
            frontlineScore = frontline,
            ccScore = cc,
            waveClearScore = wave,
            mobilityScore = mob,
            sustainScore = sustain,
            earlyPower = early,
            latePower = late,
            filledLanes = filled,
            openLanes = open,
            warnings = warnings,
        )
    }

    fun recommendBans(
        bundle: HeroBundle,
        state: DraftState,
        pool: UserHeroPool? = null,
        limit: Int = 8,
    ): List<BanRecommendation> {
        val unavailable = (state.allyBans + state.enemyBans + state.allyPicks.map { it.heroId } + state.enemyPicks.map { it.heroId }).toSet()
        val hoverSet = state.allyHovers.toSet()
        val enemyHoverSet = state.enemyHovers.toSet()
        val allies = (state.allyPicks.map { it.heroId } + state.allyHovers).mapNotNull { bundle.heroesById[it] }

        return bundle.heroList.mapNotNull { hero ->
            if (hero.id in unavailable) return@mapNotNull null
            val st = hero.statsFor(state.rankTier)
            var meta = (st.winRate - 0.48) * 120.0 + min(st.banRate, 0.95) * 26.0 + min(st.pickRate, 0.04) * 80.0
            meta += clamp(st.trendWrDelta * 160.0, -4.0, 5.0) + clamp(st.trendBrDelta * 25.0, -2.0, 5.0)
            if (hero.patchStatus == "buff") meta += 2.5

            val reasons = mutableListOf<String>()
            if (st.banRate >= 0.30) reasons += "${(st.banRate * 100).toInt()}% ban rate"
            if (st.winRate >= 0.53) reasons += "${"%.1f".format(st.winRate * 100)}% WR"
            if (hero.patchStatus == "buff") reasons += "Rising post-patch"

            var threat = 0.0
            var worstName = ""
            var worstEdge = 0.0
            for (ally in allies) {
                val edge = bidirectionalCounter(hero, ally, state.rankTier)
                if (edge > 0.01) {
                    threat += edge * 180.0
                    if (edge > worstEdge) {
                        worstEdge = edge
                        worstName = ally.name
                    }
                }
            }
            if (worstName.isNotEmpty()) reasons += "Counters $worstName"

            var hoverBonus = 0.0
            if (hero.id in enemyHoverSet) {
                hoverBonus = 10.0
                reasons += "Enemy hover"
            }

            var penalty = 0.0
            var warning = ""
            if (hero.id in hoverSet) {
                if (state.side == "blue" && state.allyPicks.isEmpty()) {
                    penalty = 24.0
                    warning = "Ally wants to first-pick"
                } else {
                    penalty = 14.0
                    warning = "Ally hover — confirm before banning"
                }
            }
            if (pool != null && state.side == "blue" && state.allyPicks.isEmpty() && (pool.mastery[hero.id] ?: 0) >= 5) {
                penalty += 5.0
            }
            if (reasons.isEmpty()) reasons += "Meta threat (${hero.roles.joinToString("/")})"

            val banType = when {
                worstName.isNotEmpty() -> "protect_plan"
                st.banRate >= 0.30 || st.winRate >= 0.54 -> "safe_meta"
                else -> "high_threat"
            }
            BanRecommendation(
                heroId = hero.id,
                heroName = hero.name,
                score = meta + threat + hoverBonus - penalty,
                banType = banType,
                reasons = reasons.take(3),
                winRate = st.winRate,
                banRate = st.banRate,
                warning = warning,
            )
        }.sortedByDescending { it.score }.take(limit)
    }

    fun recommendPicks(
        bundle: HeroBundle,
        state: DraftState,
        pool: UserHeroPool? = null,
        lane: Lane? = null,
        limit: Int = 8,
        poolOnly: Boolean = false,
    ): List<PickRecommendation> {
        val w = weightProfiles.getValue(state.queueType)
        val unavailable = (state.allyBans + state.enemyBans + state.allyPicks.map { it.heroId } + state.enemyPicks.map { it.heroId }).toSet()
        val enemies = state.enemyPicks.mapNotNull { bundle.heroesById[it.heroId] }
        val allies = state.allyPicks.mapNotNull { bundle.heroesById[it.heroId] }
        val allyComp = analyzeComp(bundle, state.allyPicks)
        val enemyComp = analyzeComp(bundle, state.enemyPicks)
        val targetLanes = if (lane != null) listOf(lane) else allyComp.openLanes.ifEmpty { Lane.ALL }
        val excludeUnlisted = poolOnly || (pool?.excludeUnlisted == true)

        return bundle.heroList.mapNotNull { hero ->
            if (hero.id in unavailable) return@mapNotNull null
            val mastery = pool?.mastery?.get(hero.id) ?: 0
            if (excludeUnlisted && mastery <= 0) return@mapNotNull null

            val matchedLane = targetLanes.firstOrNull { it in hero.lanes } ?: return@mapNotNull null
            val metaRaw = metaScore(hero, state.rankTier)

            var cSum = 0.0
            var bestCName = ""
            var bestCEdge = 0.0
            for (enemy in enemies) {
                val edge = bidirectionalCounter(hero, enemy, state.rankTier)
                cSum += edge * 240.0
                if (edge > bestCEdge) {
                    bestCEdge = edge
                    bestCName = enemy.name
                }
            }
            val (mechBonus, mechReasons) = mechanicCounter(hero, enemies)
            val counterRaw = cSum + mechBonus

            var sSum = 0.0
            var bestSName = ""
            var bestSEdge = 0.0
            for (ally in allies) {
                val edge = bidirectionalSynergy(hero, ally, state.rankTier)
                sSum += edge * 200.0
                if (edge > bestSEdge) {
                    bestSEdge = edge
                    bestSName = ally.name
                }
            }

            var compRaw = 0.0
            val compReasons = mutableListOf<String>()
            if (allies.size >= 2) {
                if (allyComp.magicCount == 0 && hero.damageType in setOf("magic", "mixed", "true")) {
                    compRaw += 4.5
                    compReasons += "Adds missing magic/mixed dmg"
                } else if (allyComp.physicalCount == 0 && hero.damageType in setOf("physical", "mixed", "true")) {
                    compRaw += 4.0
                    compReasons += "Adds missing physical dmg"
                }
            }
            if (allies.isNotEmpty() && allyComp.frontlineScore < 1.0 && ("frontline" in hero.tags || hero.durability >= 70)) {
                compRaw += 4.5
                compReasons += "Provides frontline"
            }
            if (allyComp.ccScore < 1.4 && ("hard_cc" in hero.tags || hero.control >= 65)) {
                compRaw += if (enemyComp.mobilityScore >= 2.0) 3.2 else 2.0
                if (compReasons.size < 2) compReasons += "Adds hard CC"
            }
            if (allies.size >= 2 && allyComp.waveClearScore < 2.0 && "wave_clear" in hero.tags) compRaw += 1.8
            if (allies.size >= 2 && "push" in hero.tags) compRaw += 1.2
            if (allies.size >= 2) {
                if (allyComp.earlyPower > allyComp.latePower + 1.0 && hero.powerPhase == "late") {
                    compRaw += 2.2
                    if (compReasons.size < 2) compReasons += "Adds late-game scaling"
                } else if (allyComp.latePower > allyComp.earlyPower + 1.0 && hero.powerPhase == "early") {
                    compRaw += 2.2
                    if (compReasons.size < 2) compReasons += "Stabilizes early game"
                }
            }

            val poolRaw = mastery * 2.2 + if (pool != null && matchedLane in pool.mainLanes) 1.5 else 0.0
            val flexBonus = if (hero.lanes.size >= 2) 2.2 else 0.0
            var safetyReason = ""
            val safetyRaw = when {
                state.pickSlotIndex <= 2 -> {
                    if (flexBonus > 0) safetyReason = "Safe flex early pick"
                    flexBonus + if (hero.durability >= 55 || "cc_immune" in hero.tags) 1.0 else 0.0
                }
                state.pickSlotIndex >= 4 -> max(0.0, counterRaw * 0.5)
                else -> flexBonus * 0.5
            }

            val bd = mapOf(
                "meta" to w.meta * metaRaw,
                "counter" to w.counter * counterRaw,
                "synergy" to w.synergy * sSum,
                "comp_fit" to w.compFit * compRaw,
                "pool" to w.pool * poolRaw,
                "slot_safety" to w.slotSafety * safetyRaw,
            )
            val total = bd.values.sum()

            val reasons = mutableListOf<String>()
            if (mastery >= 4) reasons += "Your Main"
            if (bestCName.isNotEmpty() && bestCEdge >= 0.01) {
                reasons += "Counters $bestCName (+${"%.1f".format(bestCEdge * 100)}%)"
            } else if (mechReasons.isNotEmpty()) {
                reasons += mechReasons.first()
            }
            if (bestSName.isNotEmpty() && bestSEdge >= 0.01) reasons += "Synergy: $bestSName"
            for (cr in compReasons) if (reasons.size < 3) reasons += cr
            if (safetyReason.isNotEmpty() && reasons.size < 3) reasons += safetyReason
            if (hero.patchStatus == "buff" && reasons.size < 3) reasons += "Patch Buff Trend"
            val st = hero.statsFor(state.rankTier)
            if (reasons.isEmpty()) reasons += "${"%.1f".format(st.winRate * 100)}% WR (${state.rankTier.label})"

            PickRecommendation(
                heroId = hero.id,
                heroName = hero.name,
                lane = matchedLane,
                score = total,
                breakdown = bd,
                reasons = reasons.take(3),
                winRate = st.winRate,
                banRate = st.banRate,
                inPool = mastery > 0,
                mastery = mastery,
            )
        }.sortedByDescending { it.score }.take(limit)
    }

    fun buildPostLockTips(bundle: HeroBundle, state: DraftState): PostLockTips {
        val enemies = state.enemyPicks.mapNotNull { bundle.heroesById[it.heroId] }
        val allyComp = analyzeComp(bundle, state.allyPicks)
        val enemyComp = analyzeComp(bundle, state.enemyPicks)

        val spells = mutableListOf<String>()
        if (enemies.count { "hard_cc" in it.tags || it.control >= 65 } >= 2) spells += "Purify (heavy enemy CC)"
        if (enemies.any { "suppress" in it.tags }) spells += "Spacing warning — Purify cannot cancel Suppress"
        if (enemies.count { "dps" in it.tags || "burst" in it.tags } >= 2) spells += "Vengeance (tanks/fighters vs DPS)"
        if (enemies.any { "dive" in it.tags }) spells += "Flicker / Sprint (backline escape)"
        if (spells.isEmpty()) spells += "Flicker / Retribution (standard lane setup)"

        val items = mutableListOf<CounterItemTip>()
        val healers = enemies.filter { "sustain_heal" in it.tags }.map { it.name }
        if (healers.isNotEmpty()) {
            items += CounterItemTip("Dominance Ice / Sea Halberd / Glowing Wand", "Anti-heal vs regen/shield sustain", healers.take(3))
        }
        val physBurst = enemies.filter { it.damageType == "physical" && "burst" in it.tags }.map { it.name }
        if (physBurst.isNotEmpty()) {
            items += CounterItemTip("Antique Cuirass", "Reduces enemy physical skill burst", physBurst.take(3))
        }
        val mm = enemies.filter { "Marksman" in it.roles }.map { it.name }
        if (mm.isNotEmpty()) {
            items += CounterItemTip("Blade Armor / Wind of Nature", "Reflects/blocks basic-attack DPS", mm.take(3))
        }
        val magicBurst = enemies.filter { it.damageType == "magic" && "burst" in it.tags }.map { it.name }
        if (magicBurst.isNotEmpty()) {
            items += CounterItemTip("Athena's Shield", "Blocks sudden magic burst combos", magicBurst.take(3))
        }
        val magicPoke = enemies.filter { it.damageType == "magic" && "poke" in it.tags && it.name !in magicBurst }.map { it.name }
        if (magicPoke.isNotEmpty()) {
            items += CounterItemTip("Radiant Armor", "Mitigates continuous magic poke/DoT", magicPoke.take(3))
        }
        val tanks = enemies.filter { "frontline" in it.tags }.map { it.name }
        if (tanks.size >= 2) {
            items += CounterItemTip("Malefic Roar / Divine Glaive / Wishing Lantern", "Shreds double frontline", tanks.take(3))
        }

        val emblemTip = when {
            enemyComp.physicalCount >= 3 -> "Prioritize Physical Defense / Tenacity nodes vs heavy physical comp."
            enemyComp.magicCount >= 3 -> "Prioritize Magic Defense / Tough Boots early vs heavy magic comp."
            enemyComp.ccScore >= 2.2 -> "Run Tough Boots + Tenacity/Purify setup to survive CC chains."
            else -> "Run standard damage/sustain emblem setup targeting your lane matchup."
        }

        val winCondition = when {
            allyComp.earlyPower > enemyComp.earlyPower + 0.8 -> "Invade early, contest Turtles, and snowball before enemy scaling."
            allyComp.latePower > enemyComp.latePower + 0.8 -> "Play safe early, protect Gold/Hyper, and win late 5v5 fights."
            allyComp.ccScore > enemyComp.ccScore + 0.8 -> "Group on objectives and force pick-offs/set-ups with your CC edge."
            else -> "Win lane tempo, control vision around Lord/Turtle, and punish overextensions."
        }

        return PostLockTips(
            battleSpells = spells.take(3),
            counterItems = items.take(5),
            emblemTip = emblemTip,
            winCondition = winCondition,
        )
    }

    fun evaluateDraft(
        bundle: HeroBundle,
        state: DraftState,
        pool: UserHeroPool? = null,
        poolOnly: Boolean = false,
        limit: Int = 8,
    ): DraftReport {
        val allyComp = analyzeComp(bundle, state.allyPicks)
        val enemyComp = analyzeComp(bundle, state.enemyPicks)
        val totalBans = state.allyBans.size + state.enemyBans.size
        val totalPicks = state.allyPicks.size + state.enemyPicks.size
        val phase = when {
            totalPicks >= 10 -> "adjust"
            totalPicks == 0 && totalBans < state.draftFormat.bansPerTeam * 2 -> "ban"
            else -> "pick"
        }
        val picksByLane = Lane.ALL.associateWith { l ->
            recommendPicks(bundle, state, pool = pool, lane = l, limit = limit, poolOnly = poolOnly)
        }
        return DraftReport(
            phase = phase,
            patchVersion = bundle.patchVersion,
            rankTier = state.rankTier,
            bans = recommendBans(bundle, state, pool = pool, limit = limit),
            picksByLane = picksByLane,
            topOverall = recommendPicks(bundle, state, pool = pool, lane = state.targetLane, limit = limit, poolOnly = poolOnly),
            allyComp = allyComp,
            enemyComp = enemyComp,
            postLockTips = buildPostLockTips(bundle, state),
        )
    }
}
