"""Sync live MLBB hero catalog, rank stats, matchups, and daily trends from Moonton GMS."""

from __future__ import annotations

from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import subprocess
from typing import Any

from .schema import (
    Bundle,
    HeroRecord,
    HeroStats,
    Lane,
    MatchupEdge,
    RANK_BIGRANK_MAP,
    RankTier,
)
from .tags import extract_mechanic_tags, infer_damage_type, infer_power_phase

GMS_BASE = "https://api.gms.moontontech.com/api/gms/source/2669606"
SRC_HERO_CATALOG = 2756564
SRC_RANK_STATS_RECENT = 2756567
SRC_RANK_STATS_7D = 2756568
SRC_RANK_STATS_30D = 2756569
SRC_DAILY_TREND = 2674709

SCHEMA_VERSION = "1.0.0"

_BIGRANK_TO_TIER: dict[str, RankTier] = {v: k for k, v in RANK_BIGRANK_MAP.items()}
_PATCH_RE = re.compile(r"homepage_(\d+_\d+_\d+)")

_ROAD_TO_LANE: dict[str, Lane] = {
    "gold lane": Lane.GOLD,
    "mid lane": Lane.MID,
    "exp lane": Lane.EXP,
    "jungling": Lane.JUNGLE,
    "jungle": Lane.JUNGLE,
    "roam": Lane.ROAM,
}


def _post_gms(source_id: int, body: dict[str, Any], timeout_s: int = 25) -> dict[str, Any]:
    """POST to Moonton GMS via curl (avoids WAF 405 on default urllib UA)."""
    url = f"{GMS_BASE}/{source_id}"
    out = subprocess.check_output(
        [
            "curl",
            "-sS",
            "--fail",
            "-m",
            str(timeout_s),
            "-X",
            "POST",
            url,
            "-H",
            "Content-Type: application/json",
            "-d",
            json.dumps(body),
        ],
        timeout=timeout_s + 5,
    )
    payload = json.loads(out.decode("utf-8"))
    if payload.get("code") != 0:
        raise RuntimeError(f"GMS source {source_id} returned code={payload.get('code')}: {payload.get('message')}")
    return payload


def _fetch_all_records(
    source_id: int,
    filters: list[dict[str, Any]] | None = None,
    page_size: int = 100,
    max_pages: int = 30,
) -> list[dict[str, Any]]:
    records: list[dict[str, Any]] = []
    for page in range(1, max_pages + 1):
        res = _post_gms(
            source_id,
            {
                "pageSize": page_size,
                "pageIndex": page,
                "filters": filters or [],
                "sorts": [],
            },
        )
        batch = res.get("data", {}).get("records", []) or []
        records.extend(batch)
        total = int(res.get("data", {}).get("total", len(records)))
        if not batch or len(records) >= total:
            break
    return records


def _parse_lanes(raw_labels: list[str] | None, roles: list[str]) -> tuple[Lane, ...]:
    lanes: list[Lane] = []
    for label in raw_labels or []:
        key = (label or "").strip().lower()
        lane = _ROAD_TO_LANE.get(key)
        if lane and lane not in lanes:
            lanes.append(lane)
    if not lanes:
        role_set = {r.lower() for r in roles}
        if "marksman" in role_set:
            lanes.append(Lane.GOLD)
        if "mage" in role_set:
            lanes.append(Lane.MID)
        if "fighter" in role_set:
            lanes.append(Lane.EXP)
        if "assassin" in role_set:
            lanes.append(Lane.JUNGLE)
        if "tank" in role_set or "support" in role_set:
            lanes.append(Lane.ROAM)
    return tuple(lanes) or (Lane.EXP,)


def _extract_skill_text(hero_data: dict[str, Any]) -> str:
    parts: list[str] = []
    for group in hero_data.get("heroskilllist") or []:
        for skill in group.get("skilllist") or []:
            parts.append(str(skill.get("skilldesc") or ""))
    return "\n".join(parts)


def _extract_patch_version(urls: list[str]) -> str:
    for url in urls:
        match = _PATCH_RE.search(url or "")
        if match:
            return match.group(1).replace("_", ".")
    return "unknown"


def _parse_edges(items: list[dict[str, Any]] | None) -> tuple[MatchupEdge, ...]:
    edges: list[MatchupEdge] = []
    for item in items or []:
        hid = item.get("heroid")
        if hid is None:
            continue
        early_vals = [float(item.get(k) or 0.0) for k in ("min_win_rate6_8", "min_win_rate8_10") if item.get(k)]
        mid_vals = [float(item.get(k) or 0.0) for k in ("min_win_rate10_12", "min_win_rate12_14") if item.get(k)]
        late_vals = [float(item.get(k) or 0.0) for k in ("min_win_rate18_20", "min_win_rate20") if item.get(k)]
        edges.append(
            MatchupEdge(
                hero_id=int(hid),
                increase_win_rate=round(float(item.get("increase_win_rate") or 0.0), 5),
                appearance_rate=round(float(item.get("hero_appearance_rate") or 0.0), 5),
                hero_win_rate=round(float(item.get("hero_win_rate") or 0.5), 5),
                early_wr=round(sum(early_vals) / len(early_vals), 4) if early_vals else 0.5,
                mid_wr=round(sum(mid_vals) / len(mid_vals), 4) if mid_vals else 0.5,
                late_wr=round(sum(late_vals) / len(late_vals), 4) if late_vals else 0.5,
            )
        )
    return tuple(edges)


def _infer_patch_status(trend_wr_delta: float, trend_br_delta: float) -> str:
    if trend_wr_delta >= 0.012 or trend_br_delta >= 0.04:
        return "buff"
    if trend_wr_delta <= -0.012 or trend_br_delta <= -0.04:
        return "nerf"
    if abs(trend_wr_delta) >= 0.008 or abs(trend_br_delta) >= 0.025:
        return "adjust"
    return "neutral"


def _compute_trends(
    trend_records: list[dict[str, Any]],
) -> dict[tuple[int, str], tuple[float, float]]:
    """Compute recent vs older win-rate and ban-rate deltas per (hero_id, bigrank)."""
    out: dict[tuple[int, str], tuple[float, float]] = {}
    for rec in trend_records:
        d = rec.get("data", {})
        if str(d.get("camp_type")) != "0":
            continue
        br = str(d.get("bigrank"))
        if br not in _BIGRANK_TO_TIER:
            continue
        series = [p for p in (d.get("win_rate") or []) if p.get("date") and (p.get("win_rate") or 0) > 0]
        if len(series) < 4:
            continue
        series.sort(key=lambda x: x["date"])
        recent = series[-2:]
        older = series[:2]
        r_wr = sum(float(x.get("win_rate") or 0.0) for x in recent) / len(recent)
        o_wr = sum(float(x.get("win_rate") or 0.0) for x in older) / len(older)
        r_br = sum(float(x.get("ban_rate") or 0.0) for x in recent) / len(recent)
        o_br = sum(float(x.get("ban_rate") or 0.0) for x in older) / len(older)
        out[(int(d["main_heroid"]), br)] = (round(r_wr - o_wr, 5), round(r_br - o_br, 5))
    return out


def sync_live_bundle(
    output_path: Path,
    manifest_path: Path | None = None,
    fallback_path: Path | None = None,
) -> tuple[Bundle, dict[str, Any]]:
    """Fetch fresh live MLBB data and persist bundle + manifest with fallback protection."""
    try:
        catalog_recs = _fetch_all_records(SRC_HERO_CATALOG, page_size=100, max_pages=5)

        target_bigranks = list(RANK_BIGRANK_MAP.values())
        # Fetch recent (1d) stats and 7d stats for ALL/Epic/Legend/Mythic/Honor/Glory
        stat_recent: list[dict[str, Any]] = []
        stat_7d: list[dict[str, Any]] = []
        for br in target_bigranks:
            flt = [{"field": "bigrank", "operator": "eq", "value": br}]
            stat_recent.extend(_fetch_all_records(SRC_RANK_STATS_RECENT, filters=flt, page_size=150, max_pages=4))
            stat_7d.extend(_fetch_all_records(SRC_RANK_STATS_7D, filters=flt, page_size=150, max_pages=4))

        # Fetch daily time-series trends for ALL, Mythic, Glory+
        trend_recs: list[dict[str, Any]] = []
        for br in ("101", "7", "9", "5"):
            flt = [
                {"field": "bigrank", "operator": "eq", "value": br},
                {"field": "camp_type", "operator": "eq", "value": "0"},
            ]
            trend_recs.extend(_fetch_all_records(SRC_DAILY_TREND, filters=flt, page_size=150, max_pages=3))

        trends = _compute_trends(trend_recs)

        # Index stats & matchups by (hero_id, tier_name)
        stats_map: dict[tuple[int, str], HeroStats] = {}
        strong_map: dict[tuple[int, str], tuple[MatchupEdge, ...]] = {}
        weak_map: dict[tuple[int, str], tuple[MatchupEdge, ...]] = {}
        syn_map: dict[tuple[int, str], tuple[MatchupEdge, ...]] = {}
        asyn_map: dict[tuple[int, str], tuple[MatchupEdge, ...]] = {}
        early_acc: dict[int, list[float]] = {}
        late_acc: dict[int, list[float]] = {}
        patch_urls: list[str] = []

        # Populate stats from 7-day window first (more stable), fallback/blend with recent
        for source_recs in (stat_recent, stat_7d):
            for rec in source_recs:
                d = rec.get("data", {})
                tier = _BIGRANK_TO_TIER.get(str(d.get("bigrank")))
                if not tier:
                    continue
                hid = int(d["main_heroid"])
                key = (hid, tier.value)
                match_type = str(d.get("match_type"))
                head = ((d.get("main_hero") or {}).get("data") or {}).get("head") or ""
                if head:
                    patch_urls.append(head)

                if match_type == "0":
                    wr_delta, br_delta = trends.get((hid, str(d.get("bigrank"))), (0.0, 0.0))
                    wr = float(d.get("main_hero_win_rate") or 0.5)
                    pick = float(d.get("main_hero_appearance_rate") or 0.0)
                    ban = float(d.get("main_hero_ban_rate") or 0.0)
                    if source_recs is stat_7d or key not in stats_map:
                        stats_map[key] = HeroStats(
                            win_rate=round(wr, 5),
                            pick_rate=round(pick, 5),
                            ban_rate=round(ban, 5),
                            trend_wr_delta=wr_delta,
                            trend_br_delta=br_delta,
                        )
                    sub_pos = _parse_edges(d.get("sub_hero"))
                    sub_neg = _parse_edges(d.get("sub_hero_last"))
                    if source_recs is stat_7d or key not in strong_map:
                        if sub_pos:
                            strong_map[key] = sub_pos
                        if sub_neg:
                            weak_map[key] = sub_neg
                    if tier == RankTier.ALL and sub_pos:
                        for e in sub_pos:
                            if e.early_wr > 0:
                                early_acc.setdefault(hid, []).append(e.early_wr)
                            if e.late_wr > 0:
                                late_acc.setdefault(hid, []).append(e.late_wr)
                elif match_type == "1":
                    sub_pos = _parse_edges(d.get("sub_hero"))
                    sub_neg = _parse_edges(d.get("sub_hero_last"))
                    if source_recs is stat_7d or key not in syn_map:
                        if sub_pos:
                            syn_map[key] = sub_pos
                        if sub_neg:
                            asyn_map[key] = sub_neg

        heroes: dict[int, HeroRecord] = {}
        for rec in catalog_recs:
            d = rec.get("data", {})
            hid = int(d["hero_id"])
            hdata = (d.get("hero") or {}).get("data") or {}
            name = (hdata.get("name") or "").strip()
            if not name:
                continue
            roles = [r.strip() for r in (hdata.get("sortlabel") or []) if r and r.strip()]
            raw_roads = [r.strip() for r in (hdata.get("roadsortlabel") or []) if r and r.strip()]
            specialities = [s.strip() for s in (hdata.get("speciality") or []) if s and s.strip()]
            ability = hdata.get("abilityshow") or []
            dur = int(ability[0]) if len(ability) > 0 and str(ability[0]).isdigit() else 50
            off = int(ability[1]) if len(ability) > 1 and str(ability[1]).isdigit() else 50
            ctrl = int(ability[2]) if len(ability) > 2 and str(ability[2]).isdigit() else 50
            diff = int(ability[3]) if len(ability) > 3 and str(ability[3]).isdigit() else int(hdata.get("difficulty") or 50)

            skill_text = _extract_skill_text(hdata)
            damage_type = infer_damage_type(roles, skill_text)
            tags = extract_mechanic_tags(roles, specialities, dur, off, ctrl, skill_text)
            lanes = _parse_lanes(raw_roads, roles)

            avg_early = sum(early_acc[hid]) / len(early_acc[hid]) if hid in early_acc else None
            avg_late = sum(late_acc[hid]) / len(late_acc[hid]) if hid in late_acc else None
            power_phase = infer_power_phase(roles, specialities, avg_early, avg_late)

            h_stats = {t.value: stats_map[(hid, t.value)] for t in RankTier if (hid, t.value) in stats_map}
            h_strong = {t.value: strong_map[(hid, t.value)] for t in RankTier if (hid, t.value) in strong_map}
            h_weak = {t.value: weak_map[(hid, t.value)] for t in RankTier if (hid, t.value) in weak_map}
            h_syn = {t.value: syn_map[(hid, t.value)] for t in RankTier if (hid, t.value) in syn_map}
            h_asyn = {t.value: asyn_map[(hid, t.value)] for t in RankTier if (hid, t.value) in asyn_map}

            all_s = h_stats.get(RankTier.ALL.value)
            patch_status = _infer_patch_status(
                all_s.trend_wr_delta if all_s else 0.0,
                all_s.trend_br_delta if all_s else 0.0,
            )

            rel = d.get("relation") or {}
            head_url = str(d.get("head") or hdata.get("head") or "")
            sq_head_url = str(hdata.get("squarehead") or d.get("head_big") or head_url)
            if head_url:
                patch_urls.append(head_url)
            if hdata.get("smallmap"):
                patch_urls.append(str(hdata["smallmap"]))

            heroes[hid] = HeroRecord(
                id=hid,
                name=name,
                head_url=head_url,
                square_head_url=sq_head_url,
                roles=tuple(roles),
                lanes=lanes,
                specialities=tuple(specialities),
                durability=dur,
                offense=off,
                control=ctrl,
                difficulty=diff,
                damage_type=damage_type,
                tags=tags,
                power_phase=power_phase,
                skin_count=max(1, len(hdata.get("heroskin") or [])),
                patch_status=patch_status,
                stats_by_rank=h_stats,
                strong_against=h_strong,
                weak_against=h_weak,
                synergy_with=h_syn,
                anti_synergy_with=h_asyn,
                assist_desc=str((rel.get("assist") or {}).get("desc") or ""),
                strong_desc=str((rel.get("strong") or {}).get("desc") or ""),
                weak_desc=str((rel.get("weak") or {}).get("desc") or ""),
            )

        if len(heroes) < 100:
            raise RuntimeError(f"Suspiciously small hero catalog ({len(heroes)} heroes); aborting overwrite.")

        patch_version = _extract_patch_version(patch_urls)
        updated_at = datetime.now(timezone.utc).isoformat()

        bundle = Bundle(
            schema_version=SCHEMA_VERSION,
            patch_version=patch_version,
            updated_at_iso=updated_at,
            source="moonton_gms_live",
            hero_count=len(heroes),
            heroes=heroes,
        )
        bundle.save(output_path)

        sha256 = hashlib.sha256(output_path.read_bytes()).hexdigest()
        manifest = {
            "schema_version": SCHEMA_VERSION,
            "patch_version": patch_version,
            "updated_at_iso": updated_at,
            "source": "moonton_gms_live",
            "hero_count": len(heroes),
            "bundle_file": output_path.name,
            "bundle_bytes": output_path.stat().st_size,
            "sha256": sha256,
            "health": _check_health(bundle),
        }
        if manifest_path:
            manifest_path.parent.mkdir(parents=True, exist_ok=True)
            manifest_path.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
        return bundle, manifest
    except Exception as exc:
        if fallback_path and fallback_path.exists():
            bundle = Bundle.load(fallback_path)
            manifest = {
                "schema_version": bundle.schema_version,
                "patch_version": bundle.patch_version,
                "updated_at_iso": bundle.updated_at_iso,
                "source": f"fallback ({exc})",
                "hero_count": len(bundle.heroes),
                "health": _check_health(bundle),
            }
            return bundle, manifest
        raise


def _check_health(bundle: Bundle) -> dict[str, Any]:
    missing_stats = [h.name for h in bundle.heroes.values() if RankTier.MYTHIC.value not in h.stats_by_rank]
    missing_counters = [h.name for h in bundle.heroes.values() if not h.strong_against and not h.weak_against]
    missing_portraits = [h.name for h in bundle.heroes.values() if not h.head_url]
    return {
        "heroes_total": len(bundle.heroes),
        "missing_mythic_stats": len(missing_stats),
        "missing_matchups": len(missing_counters),
        "missing_portraits": len(missing_portraits),
        "patch_status_counts": {
            status: sum(1 for h in bundle.heroes.values() if h.patch_status == status)
            for status in ("buff", "nerf", "adjust", "neutral")
        },
        "lanes_covered": sorted({l.value for h in bundle.heroes.values() for l in h.lanes}),
    }
