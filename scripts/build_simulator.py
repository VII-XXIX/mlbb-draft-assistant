#!/usr/bin/env python3
"""Inject the compacted live MLBB hero bundle into the standalone HTML draft simulator."""

from __future__ import annotations

import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_BUNDLE = ROOT / "data" / "mlbb_bundle.json"
DEFAULT_TEMPLATE = Path(
    "/home/antigravity/.gemini/jetski/brain/v1/default/jetski_remote_agents_3p_devbox/"
    "5832a6aa-79e5-4a04-b6cc-2c7a4a4a235e/mlbb_draft_simulator.html"
)
REPO_COPY = ROOT / "simulator" / "index.html"

PLACEHOLDER = "/*__MLBB_DATA__*/null"


def build_compact_payload(bundle_path: Path) -> str:
    raw = json.loads(bundle_path.read_text(encoding="utf-8"))
    lm = {"gold": "g", "mid": "m", "exp": "e", "jungle": "j", "roam": "r"}
    dm = {"physical": "p", "magic": "m", "mixed": "x", "true": "t"}
    pm = {"early": "e", "mid": "m", "late": "l", "balanced": "b"}
    ps = {"neutral": "n", "buff": "b", "nerf": "d", "adjust": "a", "new": "w"}
    rm = {"all": "a", "epic": "e", "legend": "l", "mythic": "m", "honor": "h", "glory": "g"}

    tags = sorted({t for h in raw["heroes"] for t in h["tags"]})
    roles = sorted({r for h in raw["heroes"] for r in h["roles"]})
    t_idx = {t: i for i, t in enumerate(tags)}
    r_idx = {r: i for i, r in enumerate(roles)}

    def ce(m: dict) -> dict:
        return {
            rm[k]: [[e["hero_id"], int(round(e["increase_win_rate"] * 10000))] for e in v]
            for k, v in m.items()
            if k in rm
        }

    def cs(m: dict) -> dict:
        return {
            rm[k]: [
                int(round(s["win_rate"] * 10000)),
                int(round(s["pick_rate"] * 10000)),
                int(round(s["ban_rate"] * 10000)),
                int(round(s["trend_wr_delta"] * 10000)),
                int(round(s["trend_br_delta"] * 10000)),
            ]
            for k, s in m.items()
            if k in rm
        }

    compact = []
    for h in raw["heroes"]:
        compact.append([
            h["id"],
            h["name"],
            [r_idx[r] for r in h["roles"]],
            "".join(lm[l] for l in h["lanes"]),
            [h["durability"], h["offense"], h["control"]],
            dm[h["damage_type"]],
            [t_idx[t] for t in h["tags"]],
            pm[h["power_phase"]],
            ps[h["patch_status"]],
            cs(h["stats_by_rank"]),
            ce(h["strong_against"]),
            ce(h["weak_against"]),
            ce(h["synergy_with"]),
            ce(h["anti_synergy_with"]),
        ])

    payload = {
        "p": raw["patch_version"],
        "u": raw["updated_at_iso"][:10],
        "R": roles,
        "T": tags,
        "H": compact,
    }
    return json.dumps(payload, separators=(",", ":"))


def main() -> None:
    html = DEFAULT_TEMPLATE.read_text(encoding="utf-8")
    if PLACEHOLDER not in html:
        raise SystemExit(f"Placeholder not found in {DEFAULT_TEMPLATE}")
    data_js = build_compact_payload(DEFAULT_BUNDLE)
    # Prevent accidental </script> termination inside JSON
    data_js = data_js.replace("</", "<\\/")
    built = html.replace(PLACEHOLDER, data_js, 1)
    DEFAULT_TEMPLATE.write_text(built, encoding="utf-8")
    REPO_COPY.parent.mkdir(parents=True, exist_ok=True)
    REPO_COPY.write_text(built, encoding="utf-8")
    print(f"Embedded {len(data_js):,} bytes of live Patch data into:")
    print(f"  - {DEFAULT_TEMPLATE}")
    print(f"  - {REPO_COPY}")


if __name__ == "__main__":
    main()
