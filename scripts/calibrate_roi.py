#!/usr/bin/env python3
"""Overlay and adjust MLBB draft ROI slot boxes on a real screenshot.

Usage:
  python3 scripts/calibrate_roi.py --screenshot phone_draft.png --format ban_10 \
    --preview out_preview.png --output roi_ban_10.json
"""

from __future__ import annotations

import argparse
from pathlib import Path
import sys

from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "src"))

from mlbb_draft.draft_detector import DEFAULT_LAYOUT_BAN10, DEFAULT_LAYOUT_BAN6, NormRect, ROILayout


def _shift_rect(r: NormRect, dx: float = 0.0, dy: float = 0.0, w: float | None = None, h: float | None = None) -> NormRect:
    return NormRect(
        x=round(max(0.0, min(0.99, r.x + dx)), 4),
        y=round(max(0.0, min(0.99, r.y + dy)), 4),
        w=round(w if w is not None else r.w, 4),
        h=round(h if h is not None else r.h, 4),
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="Calibrate MLBB ROI boxes against a real screenshot")
    parser.add_argument("--screenshot", type=Path, required=True, help="Real MLBB draft screenshot (PNG/JPG)")
    parser.add_argument("--format", dest="fmt", choices=["ban_10", "ban_6"], default="ban_10")
    parser.add_argument("--base-json", type=Path, default=None, help="Optional existing ROI JSON to tweak")
    parser.add_argument("--ban-y", type=float, default=None)
    parser.add_argument("--ban-x-shift", type=float, default=0.0, help="Mirror-shifts ally outward/inward and enemy opposite")
    parser.add_argument("--pick-x-shift", type=float, default=0.0, help="Mirror-shifts left column and right column symmetrically")
    parser.add_argument("--pick-y-start", type=float, default=None)
    parser.add_argument("--pick-h", type=float, default=None)
    parser.add_argument("--pick-gap", type=float, default=None)
    parser.add_argument("--output", type=Path, default=None, help="Save calibrated ROI JSON")
    parser.add_argument("--preview", type=Path, default=None, help="Save annotated screenshot preview")
    args = parser.parse_args()

    if args.base_json:
        base = ROILayout.load(args.base_json)
    else:
        base = DEFAULT_LAYOUT_BAN10 if args.fmt == "ban_10" else DEFAULT_LAYOUT_BAN6

    ban_y = args.ban_y
    ally_bans = tuple(
        _shift_rect(r, dx=args.ban_x_shift, dy=(ban_y - r.y) if ban_y is not None else 0.0)
        for r in base.ally_ban_slots
    )
    enemy_bans = tuple(
        _shift_rect(r, dx=-args.ban_x_shift, dy=(ban_y - r.y) if ban_y is not None else 0.0)
        for r in base.enemy_ban_slots
    )

    pick_h = args.pick_h if args.pick_h is not None else base.ally_pick_slots[0].h
    pick_y0 = args.pick_y_start if args.pick_y_start is not None else base.ally_pick_slots[0].y
    default_gap = base.ally_pick_slots[1].y - (base.ally_pick_slots[0].y + base.ally_pick_slots[0].h)
    pick_gap = args.pick_gap if args.pick_gap is not None else default_gap

    ally_picks = tuple(
        NormRect(
            x=round(max(0.0, base.ally_pick_slots[i].x + args.pick_x_shift), 4),
            y=round(pick_y0 + i * (pick_h + pick_gap), 4),
            w=base.ally_pick_slots[i].w,
            h=round(pick_h, 4),
        )
        for i in range(5)
    )
    enemy_picks = tuple(
        NormRect(
            x=round(max(0.0, base.enemy_pick_slots[i].x - args.pick_x_shift), 4),
            y=round(pick_y0 + i * (pick_h + pick_gap), 4),
            w=base.enemy_pick_slots[i].w,
            h=round(pick_h, 4),
        )
        for i in range(5)
    )

    calibrated = ROILayout(
        name=f"calibrated_{args.fmt}",
        draft_format=base.draft_format,
        banner_rect=base.banner_rect,
        ally_ban_slots=ally_bans,
        enemy_ban_slots=enemy_bans,
        ally_pick_slots=ally_picks,
        enemy_pick_slots=enemy_picks,
    )

    out_json = args.output or (ROOT / "data" / "vision" / "eval" / f"roi_{args.fmt}.json")
    calibrated.save(out_json)

    img = Image.open(args.screenshot).convert("RGB")
    draw = ImageDraw.Draw(img)
    w, h = img.size
    draw.rectangle(calibrated.banner_rect.to_pixels(w, h), outline=(255, 220, 60), width=3)
    for r in calibrated.ally_ban_slots + calibrated.enemy_ban_slots:
        draw.rectangle(r.to_pixels(w, h), outline=(0, 255, 180), width=3)
    for r in calibrated.ally_pick_slots + calibrated.enemy_pick_slots:
        draw.rectangle(r.to_pixels(w, h), outline=(80, 190, 255), width=3)

    out_preview = args.preview or (ROOT / "data" / "vision" / "eval" / f"calibrated_{args.fmt}_preview.png")
    out_preview.parent.mkdir(parents=True, exist_ok=True)
    img.save(out_preview)

    print(f"Saved ROI JSON    : {out_json}")
    print(f"Saved preview PNG : {out_preview}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
