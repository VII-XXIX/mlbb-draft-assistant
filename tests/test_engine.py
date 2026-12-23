"""Unit tests for the pure MLBB draft scoring engine and tag extractor."""

from __future__ import annotations

from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "src"))

from mlbb_draft.engine import analyze_comp, build_post_lock_tips, evaluate_draft, recommend_bans, recommend_picks
from mlbb_draft.schema import (
    Bundle,
    DraftFormat,
    DraftState,
    HeroRecord,
    HeroStats,
    Lane,
    MatchupEdge,
    PickSlot,
    QueueType,
    RankTier,
    UserHeroPool,
)
from mlbb_draft.tags import extract_mechanic_tags, infer_damage_type


def _make_bundle() -> Bundle:
    def _hero(
        hid: int,
        name: str,
        roles: tuple[str, ...],
        lanes: tuple[Lane, ...],
        damage_type: str,
        tags: tuple[str, ...],
        wr: float,
        br: float,
        dur: int = 50,
        ctrl: int = 50,
        power: str = "mid",
        strong: tuple[MatchupEdge, ...] = (),
        weak: tuple[MatchupEdge, ...] = (),
        syn: tuple[MatchupEdge, ...] = (),
        patch_status: str = "neutral",
    ) -> HeroRecord:
        return HeroRecord(
            id=hid,
            name=name,
            head_url="",
            square_head_url="",
            roles=roles,
            lanes=lanes,
            specialities=(),
            durability=dur,
            offense=65,
            control=ctrl,
            difficulty=45,
            damage_type=damage_type,
            tags=tags,
            power_phase=power,
            patch_status=patch_status,
            stats_by_rank={
                RankTier.MYTHIC.value: HeroStats(win_rate=wr, pick_rate=0.015, ban_rate=br),
                RankTier.ALL.value: HeroStats(win_rate=wr, pick_rate=0.015, ban_rate=br),
            },
            strong_against={RankTier.MYTHIC.value: strong},
            weak_against={RankTier.MYTHIC.value: weak},
            synergy_with={RankTier.MYTHIC.value: syn},
        )

    heroes = {
        1: _hero(1, "MetaAss", ("Assassin",), (Lane.JUNGLE,), "physical", ("mobility", "dive", "burst"), 0.56, 0.72, dur=35, ctrl=30, power="early"),
        2: _hero(2, "SuppressTank", ("Tank",), (Lane.ROAM,), "magic", ("frontline", "hard_cc", "suppress", "anti_dash"), 0.51, 0.05, dur=85, ctrl=90, power="mid", strong=(MatchupEdge(1, 0.05),)),
        3: _hero(3, "HealerSup", ("Support",), (Lane.ROAM,), "magic", ("support", "sustain_heal", "shield"), 0.54, 0.30, dur=45, ctrl=40, power="mid"),
        4: _hero(4, "PokeMage", ("Mage",), (Lane.MID,), "magic", ("poke", "wave_clear", "burst"), 0.52, 0.04, dur=30, ctrl=55, power="mid", syn=(MatchupEdge(2, 0.04),)),
        5: _hero(5, "CritMM", ("Marksman",), (Lane.GOLD,), "physical", ("dps", "push", "wave_clear"), 0.52, 0.06, dur=25, ctrl=20, power="late"),
        6: _hero(6, "MainExp", ("Fighter",), (Lane.EXP, Lane.JUNGLE), "physical", ("frontline", "sustain_heal", "hard_cc"), 0.50, 0.02, dur=75, ctrl=65, power="mid"),
        7: _hero(7, "AltExp", ("Fighter",), (Lane.EXP,), "physical", ("dps",), 0.50, 0.02, dur=60, ctrl=30, power="mid"),
        8: _hero(8, "PhysJungler", ("Assassin",), (Lane.JUNGLE,), "physical", ("mobility", "burst"), 0.51, 0.03, dur=40, ctrl=30, power="early"),
    }
    return Bundle(
        schema_version="1.0.0",
        patch_version="2.2.38",
        updated_at_iso="2026-12-22T00:00:00Z",
        source="unit_test",
        hero_count=len(heroes),
        heroes=heroes,
    )


def test_tag_and_damage_extraction() -> None:
    desc = "Deals 300 (+1.0 Total Magic Power) Magic Damage and suppresses the target for 1.5s. Restores HP."
    assert infer_damage_type(["Mage"], desc) == "magic"
    tags = extract_mechanic_tags(["Tank"], ["Control"], 80, 30, 85, desc)
    assert "suppress" in tags
    assert "anti_dash" in tags
    assert "frontline" in tags
    assert "sustain_heal" in tags

    defensive_desc = "Charges forward. This skill can only be interrupted by Suppression."
    def_tags = extract_mechanic_tags(["Fighter"], ["Damage"], 65, 65, 20, defensive_desc)
    assert "suppress" not in def_tags
    assert "anti_dash" not in def_tags


def test_ban_recommendations_protect_ally_hover() -> None:
    bundle = _make_bundle()
    state_no_hover = DraftState(rank_tier=RankTier.MYTHIC, side="blue")
    bans_default = recommend_bans(bundle, state_no_hover, limit=3)
    assert bans_default[0].hero_name == "MetaAss"

    state_hover = DraftState(rank_tier=RankTier.MYTHIC, side="blue", ally_hovers=(1,))
    bans_hover = recommend_bans(bundle, state_hover, limit=3)
    assert bans_hover[0].hero_name != "MetaAss"
    meta_entry = next(b for b in recommend_bans(bundle, state_hover, limit=8) if b.hero_id == 1)
    assert "first-pick" in meta_entry.warning.lower()


def test_counter_and_synergy_scoring() -> None:
    bundle = _make_bundle()
    state = DraftState(
        rank_tier=RankTier.MYTHIC,
        enemy_picks=(PickSlot(1, Lane.JUNGLE),),
        ally_picks=(PickSlot(4, Lane.MID),),
        pick_slot_index=4,
    )
    roam_picks = recommend_picks(bundle, state, lane=Lane.ROAM, limit=3)
    assert roam_picks[0].hero_name == "SuppressTank"
    assert roam_picks[0].breakdown["counter"] > 0
    assert roam_picks[0].breakdown["synergy"] > 0


def test_personal_pool_boosts_main_and_filters() -> None:
    bundle = _make_bundle()
    state = DraftState(rank_tier=RankTier.MYTHIC, pick_slot_index=2)
    pool = UserHeroPool(mastery={6: 5}, main_lanes=(Lane.EXP,))
    exp_picks = recommend_picks(bundle, state, pool=pool, lane=Lane.EXP, limit=3)
    assert exp_picks[0].hero_name == "MainExp"
    assert exp_picks[0].in_pool is True
    assert "Your Main" in exp_picks[0].reasons

    only = recommend_picks(bundle, state, pool=pool, lane=Lane.EXP, pool_only=True)
    assert [r.hero_id for r in only] == [6]


def test_comp_warnings_and_post_lock_tips() -> None:
    bundle = _make_bundle()
    state = DraftState(
        rank_tier=RankTier.MYTHIC,
        queue_type=QueueType.FIVE_MAN,
        draft_format=DraftFormat.BAN_10,
        ally_picks=(PickSlot(1, Lane.JUNGLE), PickSlot(5, Lane.GOLD), PickSlot(7, Lane.EXP)),
        enemy_picks=(PickSlot(2, Lane.ROAM), PickSlot(3, Lane.ROAM), PickSlot(5, Lane.GOLD)),
    )
    comp = analyze_comp(bundle, state.ally_picks)
    assert any("magic" in w.lower() for w in comp.warnings)
    assert any("frontline" in w.lower() for w in comp.warnings)

    tips = build_post_lock_tips(bundle, state)
    item_names = " | ".join(i.item_name for i in tips.counter_items)
    assert "Dominance Ice" in item_names
    assert "Blade Armor" in item_names
    assert any("Suppress" in s for s in tips.battle_spells)


def test_evaluate_draft_phase_detection() -> None:
    bundle = _make_bundle()
    ban_state = DraftState(draft_format=DraftFormat.BAN_6, ally_bans=(1,))
    assert evaluate_draft(bundle, ban_state).phase == "ban"

    pick_state = DraftState(draft_format=DraftFormat.BAN_6, ally_picks=(PickSlot(4),))
    assert evaluate_draft(bundle, pick_state).phase == "pick"

    adjust_state = DraftState(
        ally_picks=(PickSlot(1), PickSlot(2), PickSlot(4), PickSlot(5), PickSlot(6)),
        enemy_picks=(PickSlot(3), PickSlot(7), PickSlot(8), PickSlot(1), PickSlot(2)),
    )
    rep = evaluate_draft(bundle, adjust_state)
    assert rep.phase == "adjust"
    assert rep.post_lock_tips is not None


def test_exported_android_manifest_checksum_matches_bundle() -> None:
    import hashlib
    import json

    assets = ROOT / "android" / "app" / "src" / "main" / "assets"
    man_path = assets / "manifest.json"
    bundle_path = assets / "mlbb_bundle.json"
    if not (man_path.exists() and bundle_path.exists()):
        return
    manifest = json.loads(man_path.read_text(encoding="utf-8"))
    raw_bytes = bundle_path.read_bytes()
    assert manifest["bundle_bytes"] == len(raw_bytes)
    assert manifest["sha256"] == hashlib.sha256(raw_bytes).hexdigest()
