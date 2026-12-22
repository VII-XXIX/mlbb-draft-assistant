"""Pure, offline-first MLBB draft scoring engine (zero network or I/O)."""

from __future__ import annotations

from dataclasses import dataclass

from .schema import (
    ALL_LANES,
    BanRecommendation,
    Bundle,
    CompAnalysis,
    CounterItemTip,
    DraftFormat,
    DraftReport,
    DraftState,
    HeroRecord,
    Lane,
    PickRecommendation,
    PickSlot,
    PostLockTips,
    QueueType,
    RankTier,
    UserHeroPool,
)


@dataclass(frozen=True)
class WeightProfile:
    meta: float
    counter: float
    synergy: float
    comp_fit: float
    pool: float
    slot_safety: float


_WEIGHT_PROFILES: dict[QueueType, WeightProfile] = {
    QueueType.SOLO: WeightProfile(meta=1.15, counter=1.35, synergy=0.70, comp_fit=1.00, pool=1.25, slot_safety=0.65),
    QueueType.DUO_TRIO: WeightProfile(meta=1.05, counter=1.35, synergy=1.05, comp_fit=1.15, pool=1.05, slot_safety=0.75),
    QueueType.FIVE_MAN: WeightProfile(meta=0.95, counter=1.40, synergy=1.35, comp_fit=1.30, pool=0.75, slot_safety=0.90),
}


def _matchup_edge(
    source_hero: HeroRecord,
    target_id: int,
    rank: RankTier,
    kind: str,
) -> float:
    """Return signed WR delta for source_hero vs/with target_id."""
    rank_key = rank.value
    fallback_key = RankTier.ALL.value

    if kind == "counter":
        pos_edges = source_hero.strong_against.get(rank_key) or source_hero.strong_against.get(fallback_key) or ()
        neg_edges = source_hero.weak_against.get(rank_key) or source_hero.weak_against.get(fallback_key) or ()
    else:
        pos_edges = source_hero.synergy_with.get(rank_key) or source_hero.synergy_with.get(fallback_key) or ()
        neg_edges = source_hero.anti_synergy_with.get(rank_key) or source_hero.anti_synergy_with.get(fallback_key) or ()

    for e in pos_edges:
        if e.hero_id == target_id:
            return e.increase_win_rate
    for e in neg_edges:
        if e.hero_id == target_id:
            return e.increase_win_rate
    return 0.0


def _bidirectional_counter_edge(
    bundle: Bundle,
    candidate: HeroRecord,
    enemy: HeroRecord,
    rank: RankTier,
) -> float:
    direct = _matchup_edge(candidate, enemy.id, rank, "counter")
    reverse = -_matchup_edge(enemy, candidate.id, rank, "counter")
    if direct != 0.0 and reverse != 0.0:
        return (direct + reverse) / 2.0
    return direct if direct != 0.0 else reverse


def _bidirectional_synergy_edge(
    bundle: Bundle,
    candidate: HeroRecord,
    ally: HeroRecord,
    rank: RankTier,
) -> float:
    direct = _matchup_edge(candidate, ally.id, rank, "synergy")
    reverse = _matchup_edge(ally, candidate.id, rank, "synergy")
    if direct != 0.0 and reverse != 0.0:
        return (direct + reverse) / 2.0
    return direct if direct != 0.0 else reverse


def _clamp(value: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, value))


def _meta_score(hero: HeroRecord, rank: RankTier) -> float:
    """Centered roughly in [-15, +30]."""
    st = hero.stats_for(rank)
    wr_component = (st.win_rate - 0.50) * 140.0  # +5% WR -> +7 pts
    ban_component = min(st.ban_rate, 0.90) * 14.0  # 50% BR -> +7 pts
    pick_component = min(st.pick_rate, 0.04) * 90.0  # 2% PR -> +1.8 pts
    trend_component = _clamp(st.trend_wr_delta * 180.0, -5.0, 5.0) + _clamp(st.trend_br_delta * 20.0, -3.0, 3.0)
    patch_prior = {"buff": 2.5, "nerf": -2.5, "adjust": 0.4, "new": 1.2, "neutral": 0.0}.get(hero.patch_status, 0.0)
    return round(wr_component + ban_component + pick_component + trend_component + patch_prior, 2)


def _mechanic_counter_score(candidate: HeroRecord, enemies: list[HeroRecord]) -> tuple[float, list[str]]:
    score = 0.0
    reasons: list[str] = []
    ctags = set(candidate.tags)

    mobile_enemies = [e for e in enemies if "mobility" in e.tags or "dive" in e.tags]
    healer_enemies = [e for e in enemies if "sustain_heal" in e.tags]
    tank_enemies = [e for e in enemies if "frontline" in e.tags]
    cc_heavy_enemies = [e for e in enemies if "hard_cc" in e.tags]
    squishy_enemies = [e for e in enemies if e.durability < 40 and ("dps" in e.tags or "poke" in e.tags)]

    if mobile_enemies and ("suppress" in ctags or "anti_dash" in ctags):
        score += 4.5 + min(len(mobile_enemies), 2) * 1.2
        reasons.append(f"Shuts down {mobile_enemies[0].name}'s mobility")
    elif mobile_enemies and "hard_cc" in ctags and candidate.control >= 65:
        score += 2.2
        reasons.append("Strong CC vs dive/mobility")

    if len(tank_enemies) >= 2 and "tank_melter" in ctags:
        score += 4.0
        reasons.append("Melts enemy frontline")

    if healer_enemies and "burst" in ctags:
        score += 1.6
        if len(reasons) < 2:
            reasons.append("Burst pressures sustain comps")

    if len(cc_heavy_enemies) >= 2 and "cc_immune" in ctags:
        score += 3.0
        reasons.append("CC immune vs enemy control")

    if len(squishy_enemies) >= 2 and "dive" in ctags:
        score += 2.2
        if len(reasons) < 2:
            reasons.append("Punishes squishy backline")

    return round(score, 2), reasons


def _resolve_open_lanes(bundle: Bundle, picks: tuple[PickSlot, ...]) -> tuple[tuple[Lane, ...], tuple[Lane, ...]]:
    filled: list[Lane] = []
    # 1. Explicit lane tags first
    unassigned: list[HeroRecord] = []
    for slot in picks:
        if slot.lane is not None:
            if slot.lane not in filled:
                filled.append(slot.lane)
        else:
            hero = bundle.heroes.get(slot.hero_id)
            if hero:
                unassigned.append(hero)
    # 2. Greedily assign remaining picked heroes to their primary free lane
    for hero in unassigned:
        assigned = next((l for l in hero.lanes if l not in filled), None)
        if assigned is not None:
            filled.append(assigned)
    open_lanes = tuple(l for l in ALL_LANES if l not in filled)
    return tuple(filled), open_lanes


def analyze_comp(bundle: Bundle, picks: tuple[PickSlot, ...]) -> CompAnalysis:
    heroes = [bundle.heroes[p.hero_id] for p in picks if p.hero_id in bundle.heroes]
    phys = sum(1 for h in heroes if h.damage_type == "physical")
    magic = sum(1 for h in heroes if h.damage_type == "magic")
    tm = sum(1 for h in heroes if h.damage_type in ("true", "mixed"))

    frontline = sum(1.0 for h in heroes if "frontline" in h.tags or h.durability >= 70)
    cc = sum((h.control / 100.0) for h in heroes)
    wave_clear = sum(1.0 for h in heroes if "wave_clear" in h.tags)
    mobility = sum(1.0 for h in heroes if "mobility" in h.tags)
    sustain = sum(1.0 for h in heroes if "sustain_heal" in h.tags or "shield" in h.tags)
    burst = sum(1.0 for h in heroes if "burst" in h.tags)
    early_power = sum(1.0 if h.power_phase == "early" else 0.5 if h.power_phase == "mid" else 0.25 for h in heroes)
    late_power = sum(1.0 if h.power_phase == "late" else 0.5 if h.power_phase == "mid" else 0.25 for h in heroes)

    filled, open_lanes = _resolve_open_lanes(bundle, picks)
    warnings: list[str] = []
    if len(heroes) >= 3:
        if magic == 0 and tm == 0:
            warnings.append("All physical damage — add magic damage")
        elif phys == 0 and tm == 0:
            warnings.append("All magic damage — add physical DPS")
        if frontline < 1.0:
            warnings.append("No true frontline — risk getting zoned")
        if cc < 1.2:
            warnings.append("Low hard CC — vulnerable to fast dives")
    if len(heroes) >= 4:
        if wave_clear < 1.5:
            warnings.append("Weak wave clear — tough defense when behind")
        if late_power < 1.6 and early_power >= 2.5:
            warnings.append("Early-heavy draft — close fast or add scaling")

    return CompAnalysis(
        physical_count=phys,
        magic_count=magic,
        true_mixed_count=tm,
        frontline_score=round(frontline, 2),
        cc_score=round(cc, 2),
        wave_clear_score=round(wave_clear, 2),
        mobility_score=round(mobility, 2),
        sustain_score=round(sustain, 2),
        burst_score=round(burst, 2),
        early_power=round(early_power, 2),
        late_power=round(late_power, 2),
        filled_lanes=filled,
        open_lanes=open_lanes,
        warnings=tuple(warnings),
    )


def _comp_fit_score(
    candidate: HeroRecord,
    ally_comp: CompAnalysis,
    enemy_comp: CompAnalysis,
    ally_count: int,
) -> tuple[float, list[str]]:
    score = 0.0
    reasons: list[str] = []

    # Damage balance
    if ally_count >= 2:
        if ally_comp.magic_count == 0 and candidate.damage_type in ("magic", "mixed", "true"):
            score += 4.5
            reasons.append("Adds missing magic/mixed dmg")
        elif ally_comp.physical_count == 0 and candidate.damage_type in ("physical", "mixed", "true"):
            score += 4.0
            reasons.append("Adds missing physical dmg")

    # Frontline need
    if ally_count >= 1 and ally_comp.frontline_score < 1.0 and ("frontline" in candidate.tags or candidate.durability >= 70):
        score += 4.5
        reasons.append("Provides frontline")

    # Hard CC need (especially vs mobile enemies)
    if ally_comp.cc_score < 1.4 and ("hard_cc" in candidate.tags or candidate.control >= 65):
        boost = 3.2 if enemy_comp.mobility_score >= 2.0 else 2.0
        score += boost
        if len(reasons) < 2:
            reasons.append("Adds hard CC")

    # Wave clear / push need
    if ally_count >= 2 and ally_comp.wave_clear_score < 2.0 and "wave_clear" in candidate.tags:
        score += 1.8
    if ally_count >= 2 and "push" in candidate.tags:
        score += 1.2

    # Early vs late balance
    if ally_count >= 2:
        if ally_comp.early_power > ally_comp.late_power + 1.0 and candidate.power_phase == "late":
            score += 2.2
            if len(reasons) < 2:
                reasons.append("Adds late-game scaling")
        elif ally_comp.late_power > ally_comp.early_power + 1.0 and candidate.power_phase == "early":
            score += 2.2
            if len(reasons) < 2:
                reasons.append("Stabilizes early game")

    return round(score, 2), reasons


def _slot_safety_score(hero: HeroRecord, pick_slot_index: int, counter_edge: float) -> tuple[float, str]:
    """Slots 1-2 reward flex/blind-safe picks; slots 4-5 reward specialized counters."""
    flex_bonus = 2.2 if len(hero.lanes) >= 2 else 0.0
    if pick_slot_index <= 2:
        safety = flex_bonus + (1.0 if hero.durability >= 55 or "cc_immune" in hero.tags else 0.0)
        reason = "Safe flex early pick" if flex_bonus > 0 else ""
        return round(safety, 2), reason
    if pick_slot_index >= 4:
        return round(max(0.0, counter_edge * 0.5), 2), ""
    return round(flex_bonus * 0.5, 2), ""


def recommend_bans(
    bundle: Bundle,
    state: DraftState,
    pool: UserHeroPool | None = None,
    limit: int = 8,
) -> tuple[BanRecommendation, ...]:
    banned = set(state.ally_bans) | set(state.enemy_bans)
    picked = {p.hero_id for p in state.ally_picks} | {p.hero_id for p in state.enemy_picks}
    unavailable = banned | picked

    ally_hover_set = set(state.ally_hovers)
    enemy_hover_set = set(state.enemy_hovers)
    ally_heroes = [bundle.heroes[p.hero_id] for p in state.ally_picks if p.hero_id in bundle.heroes]
    ally_heroes += [bundle.heroes[hid] for hid in state.ally_hovers if hid in bundle.heroes]

    results: list[BanRecommendation] = []
    for hero in bundle.heroes.values():
        if hero.id in unavailable:
            continue
        st = hero.stats_for(state.rank_tier)
        meta_threat = (st.win_rate - 0.48) * 120.0 + min(st.ban_rate, 0.95) * 26.0 + min(st.pick_rate, 0.04) * 80.0
        meta_threat += _clamp(st.trend_wr_delta * 160.0, -4.0, 5.0) + _clamp(st.trend_br_delta * 25.0, -2.0, 5.0)
        if hero.patch_status == "buff":
            meta_threat += 2.5

        reasons: list[str] = []
        if st.ban_rate >= 0.30:
            reasons.append(f"{st.ban_rate * 100:.0f}% ban rate")
        if st.win_rate >= 0.53:
            reasons.append(f"{st.win_rate * 100:.1f}% WR")
        if hero.patch_status == "buff":
            reasons.append("Rising post-patch")

        # Threat against allies/hovers
        threat_vs_us = 0.0
        worst_target = ""
        worst_edge = 0.0
        for ally in ally_heroes:
            edge = _bidirectional_counter_edge(bundle, hero, ally, state.rank_tier)
            if edge > 0.01:
                threat_vs_us += edge * 180.0
                if edge > worst_edge:
                    worst_edge = edge
                    worst_target = ally.name
        if worst_target:
            reasons.append(f"Counters {worst_target}")

        # Enemy hover boost
        hover_bonus = 0.0
        if hero.id in enemy_hover_set:
            hover_bonus = 10.0
            reasons.append("Enemy hover")

        # Ally protect penalty (don't ban your own teammate's hover)
        protect_penalty = 0.0
        warning = ""
        if hero.id in ally_hover_set:
            if state.side == "blue" and not state.ally_picks:
                protect_penalty = 24.0
                warning = "Ally wants to first-pick"
            else:
                protect_penalty = 14.0
                warning = "Ally hover — confirm before banning"

        # Slightly reduce ban priority for user's top-5 comfort heroes if first pick
        if pool and state.side == "blue" and not state.ally_picks and pool.mastery.get(hero.id, 0) >= 5:
            protect_penalty += 5.0

        total = round(meta_threat + threat_vs_us + hover_bonus - protect_penalty, 2)
        if worst_target:
            ban_type = "protect_plan"
        elif st.ban_rate >= 0.30 or st.win_rate >= 0.54:
            ban_type = "safe_meta"
        else:
            ban_type = "high_threat"

        if not reasons:
            reasons.append(f"Meta threat ({'/'.join(hero.roles)})")

        results.append(
            BanRecommendation(
                hero_id=hero.id,
                hero_name=hero.name,
                head_url=hero.head_url,
                score=total,
                ban_type=ban_type,
                reasons=tuple(reasons[:3]),
                win_rate=round(st.win_rate, 4),
                ban_rate=round(st.ban_rate, 4),
                warning=warning,
            )
        )

    results.sort(key=lambda r: r.score, reverse=True)
    return tuple(results[:limit])


def recommend_picks(
    bundle: Bundle,
    state: DraftState,
    pool: UserHeroPool | None = None,
    lane: Lane | None = None,
    limit: int = 8,
    pool_only: bool = False,
) -> tuple[PickRecommendation, ...]:
    weights = _WEIGHT_PROFILES[state.queue_type]
    banned = set(state.ally_bans) | set(state.enemy_bans)
    picked = {p.hero_id for p in state.ally_picks} | {p.hero_id for p in state.enemy_picks}
    unavailable = banned | picked

    enemies = [bundle.heroes[p.hero_id] for p in state.enemy_picks if p.hero_id in bundle.heroes]
    allies = [bundle.heroes[p.hero_id] for p in state.ally_picks if p.hero_id in bundle.heroes]
    ally_comp = analyze_comp(bundle, state.ally_picks)
    enemy_comp = analyze_comp(bundle, state.enemy_picks)

    target_lanes = (lane,) if lane is not None else (ally_comp.open_lanes or ALL_LANES)
    mastery_map = pool.mastery if pool else {}
    exclude_unlisted = bool(pool_only or (pool and pool.exclude_unlisted))

    candidates: list[PickRecommendation] = []
    for hero in bundle.heroes.values():
        if hero.id in unavailable:
            continue
        hero_mastery = mastery_map.get(hero.id, 0)
        if exclude_unlisted and hero_mastery <= 0:
            continue

        matched_lane = next((l for l in target_lanes if l in hero.lanes), None)
        if matched_lane is None:
            continue

        meta_raw = _meta_score(hero, state.rank_tier)

        # Matchup counters vs locked enemies
        counter_sum = 0.0
        best_counter_name = ""
        best_counter_edge = 0.0
        for enemy in enemies:
            edge = _bidirectional_counter_edge(bundle, hero, enemy, state.rank_tier)
            counter_sum += edge * 240.0  # +4% WR edge -> +9.6 pts
            if edge > best_counter_edge:
                best_counter_edge = edge
                best_counter_name = enemy.name

        mech_bonus, mech_reasons = _mechanic_counter_score(hero, enemies)
        counter_raw = counter_sum + mech_bonus

        # Synergy with locked allies
        syn_sum = 0.0
        best_syn_name = ""
        best_syn_edge = 0.0
        for ally in allies:
            edge = _bidirectional_synergy_edge(bundle, hero, ally, state.rank_tier)
            syn_sum += edge * 200.0
            if edge > best_syn_edge:
                best_syn_edge = edge
                best_syn_name = ally.name

        comp_raw, comp_reasons = _comp_fit_score(hero, ally_comp, enemy_comp, len(allies))
        pool_raw = float(hero_mastery) * 2.2
        if pool and matched_lane in pool.main_lanes:
            pool_raw += 1.5
        safety_raw, safety_reason = _slot_safety_score(hero, state.pick_slot_index, counter_raw)

        # Combine weighted score
        score = (
            weights.meta * meta_raw
            + weights.counter * counter_raw
            + weights.synergy * syn_sum
            + weights.comp_fit * comp_raw
            + weights.pool * pool_raw
            + weights.slot_safety * safety_raw
        )

        # Explainable reasons (max 3 short chips)
        reasons: list[str] = []
        if hero_mastery >= 4:
            reasons.append("Your Main")
        if best_counter_name and best_counter_edge >= 0.01:
            reasons.append(f"Counters {best_counter_name} (+{best_counter_edge * 100:.1f}%)")
        elif mech_reasons:
            reasons.append(mech_reasons[0])
        if best_syn_name and best_syn_edge >= 0.01:
            reasons.append(f"Synergy: {best_syn_name}")
        for cr in comp_reasons:
            if len(reasons) < 3:
                reasons.append(cr)
        if safety_reason and len(reasons) < 3:
            reasons.append(safety_reason)
        if hero.patch_status == "buff" and len(reasons) < 3:
            reasons.append("Patch Buff Trend")
        st = hero.stats_for(state.rank_tier)
        if not reasons:
            reasons.append(f"{st.win_rate * 100:.1f}% WR ({state.rank_tier.value.title()})")

        candidates.append(
            PickRecommendation(
                hero_id=hero.id,
                hero_name=hero.name,
                head_url=hero.head_url,
                lane=matched_lane,
                score=round(score, 2),
                breakdown={
                    "meta": round(weights.meta * meta_raw, 2),
                    "counter": round(weights.counter * counter_raw, 2),
                    "synergy": round(weights.synergy * syn_sum, 2),
                    "comp_fit": round(weights.comp_fit * comp_raw, 2),
                    "pool": round(weights.pool * pool_raw, 2),
                    "slot_safety": round(weights.slot_safety * safety_raw, 2),
                },
                reasons=tuple(reasons[:3]),
                win_rate=round(st.win_rate, 4),
                ban_rate=round(st.ban_rate, 4),
                in_pool=hero_mastery > 0,
            )
        )

    candidates.sort(key=lambda c: c.score, reverse=True)
    return tuple(candidates[:limit])


def build_post_lock_tips(bundle: Bundle, state: DraftState) -> PostLockTips:
    enemies = [bundle.heroes[p.hero_id] for p in state.enemy_picks if p.hero_id in bundle.heroes]
    ally_comp = analyze_comp(bundle, state.ally_picks)
    enemy_comp = analyze_comp(bundle, state.enemy_picks)

    spells: list[str] = []
    if sum(1 for e in enemies if "hard_cc" in e.tags or e.control >= 65) >= 2:
        spells.append("Purify (heavy enemy CC)")
    if any("suppress" in e.tags for e in enemies):
        spells.append("Keep spacing — Purify does NOT cancel Suppress")
    if sum(1 for e in enemies if "dps" in e.tags or "burst" in e.tags) >= 2:
        spells.append("Vengeance (for tanks/fighters vs DPS)")
    if any("dive" in e.tags for e in enemies):
        spells.append("Flicker / Sprint (backline escape)")
    if not spells:
        spells.append("Flicker / Retribution (standard lane setup)")

    items: list[CounterItemTip] = []
    healers = [e.name for e in enemies if "sustain_heal" in e.tags]
    if len(healers) >= 1:
        items.append(
            CounterItemTip(
                item_name="Dominance Ice / Sea Halberd / Glowing Wand",
                reason="Anti-heal vs regen/shield sustain",
                target_heroes=tuple(healers[:3]),
            )
        )
    phys_burst = [e.name for e in enemies if e.damage_type == "physical" and "burst" in e.tags]
    if phys_burst:
        items.append(
            CounterItemTip(
                item_name="Antique Cuirass",
                reason="Reduces enemy physical skill burst",
                target_heroes=tuple(phys_burst[:3]),
            )
        )
    crit_mm = [e.name for e in enemies if "Marksman" in e.roles]
    if crit_mm:
        items.append(
            CounterItemTip(
                item_name="Blade Armor / Wind of Nature",
                reason="Reflects/blocks basic-attack DPS",
                target_heroes=tuple(crit_mm[:3]),
            )
        )
    magic_burst = [e.name for e in enemies if e.damage_type == "magic" and "burst" in e.tags]
    if magic_burst:
        items.append(
            CounterItemTip(
                item_name="Athena's Shield",
                reason="Blocks sudden magic burst combos",
                target_heroes=tuple(magic_burst[:3]),
            )
        )
    magic_poke = [e.name for e in enemies if e.damage_type == "magic" and "poke" in e.tags and e.name not in magic_burst]
    if magic_poke:
        items.append(
            CounterItemTip(
                item_name="Radiant Armor",
                reason="Mitigates continuous magic poke/DoT",
                target_heroes=tuple(magic_poke[:3]),
            )
        )
    tanks = [e.name for e in enemies if "frontline" in e.tags]
    if len(tanks) >= 2:
        items.append(
            CounterItemTip(
                item_name="Malefic Roar / Divine Glaive / Wishing Lantern",
                reason="Penetration & HP% shred vs double frontline",
                target_heroes=tuple(tanks[:3]),
            )
        )

    if enemy_comp.physical_count >= 3:
        emblem_tip = "Prioritize Physical Defense / Tenacity emblem nodes against heavy physical comp."
    elif enemy_comp.magic_count >= 3:
        emblem_tip = "Prioritize Magic Defense / Tough Boots early against heavy magic comp."
    elif enemy_comp.cc_score >= 2.2:
        emblem_tip = "Run Tough Boots + Tenacity/Purify focus to survive CC chains."
    else:
        emblem_tip = "Run standard damage/sustain emblem setup targeting your lane matchup."

    if ally_comp.early_power > enemy_comp.early_power + 0.8:
        win_condition = "Invade early, contest Turtles, and snowball before enemy scaling kicks in."
    elif ally_comp.late_power > enemy_comp.late_power + 0.8:
        win_condition = "Play safe early, protect your Gold Lane/Hyper, and win 5v5 late-game fights."
    elif ally_comp.cc_score > enemy_comp.cc_score + 0.8:
        win_condition = "Group around objectives and look for decisive pick-offs/set-ups with CC advantage."
    else:
        win_condition = "Win lane tempo, control vision around Lord/Turtle, and punish overextensions."

    return PostLockTips(
        battle_spells=tuple(spells[:3]),
        counter_items=tuple(items[:5]),
        emblem_tip=emblem_tip,
        win_condition=win_condition,
    )


def evaluate_draft(
    bundle: Bundle,
    state: DraftState,
    pool: UserHeroPool | None = None,
    limit: int = 5,
) -> DraftReport:
    ally_comp = analyze_comp(bundle, state.ally_picks)
    enemy_comp = analyze_comp(bundle, state.enemy_picks)

    ban_target = 6 if state.draft_format == DraftFormat.BAN_6 else 10
    total_bans = len(state.ally_bans) + len(state.enemy_bans)
    total_picks = len(state.ally_picks) + len(state.enemy_picks)

    if total_picks >= 10:
        phase = "adjust"
    elif total_picks == 0 and total_bans < ban_target:
        phase = "ban"
    else:
        phase = "pick"

    bans = recommend_bans(bundle, state, pool=pool, limit=limit)
    picks_by_lane: dict[str, tuple[PickRecommendation, ...]] = {}
    for lane in ALL_LANES:
        picks_by_lane[lane.value] = recommend_picks(bundle, state, pool=pool, lane=lane, limit=limit)
    top_overall = recommend_picks(bundle, state, pool=pool, lane=state.target_lane, limit=limit)
    post_lock = build_post_lock_tips(bundle, state) if total_picks >= 10 or len(state.enemy_picks) >= 3 else None

    return DraftReport(
        phase=phase,
        patch_version=bundle.patch_version,
        rank_tier=state.rank_tier,
        bans=bans,
        picks_by_lane=picks_by_lane,
        top_overall=top_overall,
        ally_comp=ally_comp,
        enemy_comp=enemy_comp,
        post_lock_tips=post_lock,
    )
