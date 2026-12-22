"""CLI simulator for testing MLBB draft recommendations against the synced bundle."""

from __future__ import annotations

import argparse
from pathlib import Path
import sys

from .engine import evaluate_draft
from .schema import Bundle, DraftFormat, DraftState, Lane, PickSlot, QueueType, RankTier, UserHeroPool

DEFAULT_BUNDLE = Path(__file__).resolve().parent.parent.parent / "data" / "mlbb_bundle.json"


def _parse_hero_list(bundle: Bundle, raw: str | None) -> tuple[int, ...]:
    if not raw:
        return ()
    ids: list[int] = []
    for token in raw.split(","):
        token = token.strip()
        if not token:
            continue
        hero = bundle.by_name(token)
        if hero is None:
            print(f"Warning: hero '{token}' not found in bundle", file=sys.stderr)
            continue
        ids.append(hero.id)
    return tuple(ids)


def _parse_pick_slots(bundle: Bundle, raw: str | None) -> tuple[PickSlot, ...]:
    if not raw:
        return ()
    slots: list[PickSlot] = []
    for token in raw.split(","):
        token = token.strip()
        if not token:
            continue
        if ":" in token:
            name, lane_s = token.split(":", 1)
            lane = Lane(lane_s.strip().lower())
        else:
            name, lane = token, None
        hero = bundle.by_name(name)
        if hero is None:
            print(f"Warning: hero '{name}' not found in bundle", file=sys.stderr)
            continue
        slots.append(PickSlot(hero_id=hero.id, lane=lane))
    return tuple(slots)


def _parse_pool(bundle: Bundle, raw: str | None) -> UserHeroPool:
    mastery: dict[int, int] = {}
    if raw:
        for token in raw.split(","):
            token = token.strip()
            if not token:
                continue
            if ":" in token:
                name, stars_s = token.split(":", 1)
                stars = max(1, min(5, int(stars_s.strip())))
            else:
                name, stars = token, 4
            hero = bundle.by_name(name)
            if hero:
                mastery[hero.id] = stars
    return UserHeroPool(mastery=mastery)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Simulate MLBB draft recommendations")
    parser.add_argument("--bundle", type=Path, default=DEFAULT_BUNDLE)
    parser.add_argument("--rank", choices=[r.value for r in RankTier], default="mythic")
    parser.add_argument("--queue", choices=[q.value for q in QueueType], default="solo")
    parser.add_argument("--format", dest="fmt", choices=[f.value for f in DraftFormat], default="ban_10")
    parser.add_argument("--side", choices=["blue", "red"], default="blue")
    parser.add_argument("--slot", type=int, default=3, help="Your pick slot 1..5")
    parser.add_argument("--lane", choices=[l.value for l in Lane], default=None)
    parser.add_argument("--ally-bans", default="")
    parser.add_argument("--enemy-bans", default="")
    parser.add_argument("--ally-picks", default="", help="Comma list e.g. 'Tigreal:roam,Xavier:mid'")
    parser.add_argument("--enemy-picks", default="")
    parser.add_argument("--ally-hovers", default="")
    parser.add_argument("--pool", default="", help="Comma list e.g. 'Hayabusa:5,Ling:4'")
    parser.add_argument("--limit", type=int, default=5)
    args = parser.parse_args(argv)

    bundle = Bundle.load(args.bundle)
    state = DraftState(
        rank_tier=RankTier(args.rank),
        queue_type=QueueType(args.queue),
        draft_format=DraftFormat(args.fmt),
        side=args.side,
        ally_bans=_parse_hero_list(bundle, args.ally_bans),
        enemy_bans=_parse_hero_list(bundle, args.enemy_bans),
        ally_picks=_parse_pick_slots(bundle, args.ally_picks),
        enemy_picks=_parse_pick_slots(bundle, args.enemy_picks),
        ally_hovers=_parse_hero_list(bundle, args.ally_hovers),
        pick_slot_index=args.slot,
        target_lane=Lane(args.lane) if args.lane else None,
    )
    pool = _parse_pool(bundle, args.pool)
    report = evaluate_draft(bundle, state, pool=pool, limit=args.limit)

    print(f"=== MLBB Draft Report | Patch {report.patch_version} | Rank: {report.rank_tier.value.upper()} | Phase: {report.phase.upper()} ===")
    print("\n[TOP BANS]")
    for i, b in enumerate(report.bans, 1):
        warn = f" [WARN: {b.warning}]" if b.warning else ""
        print(f"  {i}. {b.hero_name:<15} score={b.score:>5.1f}  ({b.ban_type})  {' • '.join(b.reasons)}{warn}")

    print("\n[TOP PICKS — BY ROLE]")
    for lane in Lane:
        recs = report.picks_by_lane.get(lane.value, ())[:3]
        line = ", ".join(f"{r.hero_name} ({r.score:.1f}: {' / '.join(r.reasons[:2])})" for r in recs)
        print(f"  {lane.value.upper():<7}: {line}")

    if report.ally_comp.warnings:
        print("\n[TEAM WARNINGS]")
        for w in report.ally_comp.warnings:
            print(f"  ⚠ {w}")

    if report.post_lock_tips:
        print("\n[POST-LOCK TIPS]")
        print(f"  Win Condition : {report.post_lock_tips.win_condition}")
        print(f"  Battle Spells : {' | '.join(report.post_lock_tips.battle_spells)}")
        print(f"  Emblem        : {report.post_lock_tips.emblem_tip}")
        for tip in report.post_lock_tips.counter_items:
            print(f"  Item          : {tip.item_name} — {tip.reason} (vs {', '.join(tip.target_heroes)})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
