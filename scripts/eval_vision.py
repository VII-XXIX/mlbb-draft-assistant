#!/usr/bin/env python3
"""Synthetic benchmark evaluating Phase 2 portrait recognition, draft gate, and lifecycle tracker."""

from __future__ import annotations

import io
import json
from pathlib import Path
import random
import sys
import time

import numpy as np
from PIL import Image, ImageDraw, ImageEnhance

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "src"))

from mlbb_draft.draft_detector import (
    DEFAULT_LAYOUT_BAN10,
    DEFAULT_LAYOUT_BAN6,
    DraftLifecycleTracker,
    DraftScreenGate,
    ROILayout,
)
from mlbb_draft.engine import evaluate_draft
from mlbb_draft.schema import Bundle, DraftFormat, RankTier
from mlbb_draft.vision import MultiCuePortraitEmbedder, PortraitIndex

PORTRAITS_DIR = ROOT / "data" / "vision" / "portraits"
INDEX_NPZ = ROOT / "data" / "vision" / "hero_embeddings.npz"
INDEX_MANIFEST = ROOT / "data" / "vision" / "vision_manifest.json"
EVAL_DIR = ROOT / "data" / "vision" / "eval"
BUNDLE_PATH = ROOT / "data" / "mlbb_bundle.json"


def _distort_portrait(im: Image.Image, mode: str, rng: random.Random) -> Image.Image:
    out = im.convert("RGB").copy()
    w, h = out.size
    if mode == "clean":
        return out
    if mode == "brightness_contrast":
        out = ImageEnhance.Brightness(out).enhance(rng.uniform(1.12, 1.28))
        out = ImageEnhance.Contrast(out).enhance(rng.uniform(1.08, 1.22))
        return out
    if mode == "glow_and_badge":
        draw = ImageDraw.Draw(out)
        # Simulated gold/cyan lock-in border glow + small corner lane/timer badge
        draw.rectangle([0, 0, w - 1, h - 1], outline=(255, 215, 80), width=6)
        draw.ellipse([w - 28, h - 28, w - 4, h - 4], fill=(22, 160, 220), outline=(255, 255, 255), width=2)
        return out
    if mode == "jpeg_jitter":
        dx = rng.randint(-4, 4)
        dy = rng.randint(-4, 4)
        crop = out.crop((max(0, 4 + dx), max(0, 4 + dy), min(w, w - 4 + dx), min(h, h - 4 + dy))).resize((w, h), Image.Resampling.BILINEAR)
        buf = io.BytesIO()
        crop.save(buf, format="JPEG", quality=60)
        buf.seek(0)
        return Image.open(buf).convert("RGB")
    if mode == "banned_x":
        out = ImageEnhance.Color(out).enhance(0.15)
        out = ImageEnhance.Brightness(out).enhance(0.85)
        draw = ImageDraw.Draw(out)
        draw.line([(10, 10), (w - 10, h - 10)], fill=(225, 45, 45), width=7)
        draw.line([(w - 10, 10), (10, h - 10)], fill=(225, 45, 45), width=7)
        return out
    raise ValueError(mode)


def render_synthetic_draft(
    size: tuple[int, int],
    layout: ROILayout,
    ally_bans: list[int],
    enemy_bans: list[int],
    ally_picks: list[int],
    enemy_picks: list[int],
    rng: random.Random,
    annotate_rois: bool = False,
) -> Image.Image:
    w, h = size
    # Realistic deep blue/slate draft background with subtle center glow
    img = Image.new("RGB", (w, h), (16, 24, 42))
    draw = ImageDraw.Draw(img)
    draw.rectangle([0, 0, w, int(h * 0.14)], fill=(24, 34, 58))
    draw.rectangle([int(w * 0.35), 0, int(w * 0.65), int(h * 0.12)], fill=(38, 52, 86))
    draw.line([(0, int(h * 0.14)), (w, int(h * 0.14))], fill=(90, 120, 180), width=2)
    # Center hero-grid suggestion silhouette
    draw.rectangle([int(w * 0.18), int(h * 0.22), int(w * 0.82), int(h * 0.88)], fill=(20, 29, 50), outline=(55, 76, 118), width=2)

    def _draw_slot(rect, hid: int | None, is_ban: bool, border_col: tuple[int, int, int]) -> None:
        box = rect.to_pixels(w, h)
        x0, y0, x1, y1 = box
        draw.rectangle(box, fill=(32, 46, 78), outline=border_col, width=3)
        if hid is not None:
            p_path = PORTRAITS_DIR / f"{hid:03d}.png"
            with Image.open(p_path) as raw_p:
                p = _distort_portrait(raw_p, "banned_x" if is_ban else "glow_and_badge", rng)
                p = p.resize((max(1, x1 - x0 - 4), max(1, y1 - y0 - 4)), Image.Resampling.BILINEAR)
                img.paste(p, (x0 + 2, y0 + 2))
        if annotate_rois:
            draw.rectangle(box, outline=(0, 255, 140), width=2)

    for i, r in enumerate(layout.ally_ban_slots):
        _draw_slot(r, ally_bans[i] if i < len(ally_bans) else None, True, (110, 175, 255))
    for i, r in enumerate(layout.enemy_ban_slots):
        _draw_slot(r, enemy_bans[i] if i < len(enemy_bans) else None, True, (255, 110, 110))
    for i, r in enumerate(layout.ally_pick_slots):
        _draw_slot(r, ally_picks[i] if i < len(ally_picks) else None, False, (95, 185, 255))
    for i, r in enumerate(layout.enemy_pick_slots):
        _draw_slot(r, enemy_picks[i] if i < len(enemy_picks) else None, False, (255, 105, 105))

    return img


def render_negative_frame(kind: str, size: tuple[int, int], rng: random.Random) -> Image.Image:
    w, h = size
    if kind == "dark_loading":
        img = Image.new("RGB", (w, h), (10, 12, 18))
        draw = ImageDraw.Draw(img)
        draw.rectangle([int(w * 0.2), int(h * 0.90), int(w * 0.8), int(h * 0.93)], fill=(65, 165, 255))
        return img
    if kind == "lobby":
        img = Image.new("RGB", (w, h), (26, 38, 66))
        draw = ImageDraw.Draw(img)
        draw.ellipse([int(w * 0.32), int(h * 0.20), int(w * 0.68), int(h * 0.80)], fill=(70, 95, 140))
        draw.rectangle([int(w * 0.40), int(h * 0.82), int(w * 0.60), int(h * 0.92)], fill=(215, 168, 60))
        return img
    if kind == "match_green":
        arr = np.zeros((h, w, 3), dtype=np.uint8)
        arr[:, :, 0] = 48
        arr[:, :, 1] = 104
        arr[:, :, 2] = 62
        noise = np.random.default_rng(rng.randint(1, 9999)).integers(-18, 18, size=arr.shape)
        return Image.fromarray(np.clip(arr.astype(np.int16) + noise, 0, 255).astype(np.uint8))
    if kind == "white_flash":
        return Image.new("RGB", (w, h), (242, 245, 250))
    raise ValueError(kind)


def main() -> int:
    rng = random.Random(42)
    index = PortraitIndex.load(INDEX_NPZ, INDEX_MANIFEST)
    embedder = MultiCuePortraitEmbedder()
    all_ids = sorted(index.hero_names.keys())

    # 1. Portrait recognition benchmark across all 134 heroes x 5 distortions
    modes = ["clean", "brightness_contrast", "glow_and_badge", "jpeg_jitter", "banned_x"]
    print("=== 1. Portrait Recognition Benchmark (134 heroes x 5 conditions) ===")
    t_total = 0.0
    n_total = 0
    for mode in modes:
        top1 = 0
        top3 = 0
        t0 = time.perf_counter()
        for hid in all_ids:
            with Image.open(PORTRAITS_DIR / f"{hid:03d}.png") as im:
                q_img = _distort_portrait(im, mode, rng)
                matches = index.match_image(q_img, embedder, top_k=3, confidence_threshold=0.72)
                if matches and matches[0].hero_id == hid:
                    top1 += 1
                if any(m.hero_id == hid for m in matches):
                    top3 += 1
        dt = (time.perf_counter() - t0) * 1000.0
        t_total += dt
        n_total += len(all_ids)
        print(f"  {mode:<21} top1={top1:>3}/{len(all_ids)} ({top1/len(all_ids)*100:5.1f}%)  top3={top3/len(all_ids)*100:5.1f}%  avg={dt/len(all_ids):.2f} ms/slot")

    # 2. Draft-Screen Gate benchmark (positives across 16:9 & 20:9, 6-ban & 10-ban vs negatives)
    gate = DraftScreenGate()
    pos_cases = [
        ((1280, 720), DEFAULT_LAYOUT_BAN10),
        ((2400, 1080), DEFAULT_LAYOUT_BAN10),
        ((1280, 720), DEFAULT_LAYOUT_BAN6),
        ((2400, 1080), DEFAULT_LAYOUT_BAN6),
        ((2340, 1080), DEFAULT_LAYOUT_BAN10),
    ]
    neg_kinds = ["dark_loading", "lobby", "match_green", "white_flash"]

    pos_frames = []
    for sz, layout in pos_cases:
        sample = rng.sample(all_ids, 12)
        frame = render_synthetic_draft(sz, layout, sample[:2], sample[2:4], sample[4:7], sample[7:10], rng)
        pos_frames.append((frame, layout.draft_format))
    neg_frames = [render_negative_frame(kind, (2400, 1080), rng) for kind in neg_kinds]

    pos_ok = 0
    fmt_ok = 0
    t0 = time.perf_counter()
    for frame, expected_fmt in pos_frames:
        res = gate.evaluate(frame)
        if res.is_draft:
            pos_ok += 1
        if res.detected_format == expected_fmt:
            fmt_ok += 1
    neg_ok = 0
    for frame in neg_frames:
        res = gate.evaluate(frame)
        if not res.is_draft:
            neg_ok += 1
    dt_gate = (time.perf_counter() - t0) * 1000.0 / (len(pos_frames) + len(neg_frames))
    print("\n=== 2. Draft-Screen Gate Benchmark ===")
    print(f"  Positives detected : {pos_ok}/{len(pos_cases)} (format accuracy: {fmt_ok}/{len(pos_cases)})")
    print(f"  Negatives rejected : {neg_ok}/{len(neg_kinds)}")
    print(f"  Avg gate latency   : {dt_gate:.2f} ms/frame")

    # 3. End-to-end Lifecycle Tracker + Vision -> Scoring Engine integration
    tracker = DraftLifecycleTracker(index=index, embedder=embedder, gate=gate, show_debounce_frames=2, hide_debounce_frames=2, vote_frames=2)
    bundle = Bundle.load(BUNDLE_PATH)
    sample_names = {
        "ally_bans": ["Marcel", "Diggie"],
        "enemy_bans": ["Kalea"],
        "ally_picks": ["Argus", "Floryn"],
        "enemy_picks": ["Hirara", "Belerick", "Obsidia"],
    }
    ids_of = lambda names: [bundle.by_name(n).id for n in names if bundle.by_name(n)]
    ab_ids, eb_ids = ids_of(sample_names["ally_bans"]), ids_of(sample_names["enemy_bans"])
    ap_ids, ep_ids = ids_of(sample_names["ally_picks"]), ids_of(sample_names["enemy_picks"])

    lobby = render_negative_frame("lobby", (2400, 1080), rng)
    ban_frame = render_synthetic_draft((2400, 1080), DEFAULT_LAYOUT_BAN10, ab_ids, eb_ids, [], [], rng)
    pick_frame = render_synthetic_draft((2400, 1080), DEFAULT_LAYOUT_BAN10, ab_ids, eb_ids, ap_ids, ep_ids, rng, annotate_rois=False)
    annotated = render_synthetic_draft((2400, 1080), DEFAULT_LAYOUT_BAN10, ab_ids, eb_ids, ap_ids, ep_ids, rng, annotate_rois=True)
    EVAL_DIR.mkdir(parents=True, exist_ok=True)
    annotated.resize((1200, 540), Image.Resampling.BILINEAR).save(EVAL_DIR / "sample_ban10_20x9_rois.png")
    loading = render_negative_frame("dark_loading", (2400, 1080), rng)

    print("\n=== 3. Auto Show/Hide Lifecycle & Engine Integration ===")
    u0 = tracker.process_frame(lobby)
    u1 = tracker.process_frame(ban_frame)
    u2 = tracker.process_frame(ban_frame)
    u3 = tracker.process_frame(pick_frame)
    u4 = tracker.process_frame(pick_frame)
    assert not u0.overlay_visible and not u1.overlay_visible, "Overlay should wait for 2-frame debounce"
    assert u2.overlay_visible, "Overlay should appear on frame 2 of draft"
    assert set(ap_ids).issubset(set(u4.ally_picks)), f"Missed ally picks: expected {ap_ids}, got {u4.ally_picks}"
    assert set(ep_ids).issubset(set(u4.enemy_picks)), f"Missed enemy picks: expected {ep_ids}, got {u4.enemy_picks}"
    assert set(ab_ids).issubset(set(u4.ally_bans)), f"Missed ally bans: expected {ab_ids}, got {u4.ally_bans}"

    rep = evaluate_draft(bundle, u4.to_draft_state(rank_tier=RankTier.MYTHIC), limit=3)
    print(f"  Frame 0 (Lobby)        -> visible={u0.overlay_visible}, state={u0.lifecycle_state.value}")
    print(f"  Frame 2 (Ban x2)       -> visible={u2.overlay_visible}, state={u2.lifecycle_state.value}, fmt={u2.draft_format.value}")
    print(f"  Frame 4 (Pick x2)      -> visible={u4.overlay_visible}, state={u4.lifecycle_state.value}, ally={u4.ally_picks}, enemy={u4.enemy_picks}")
    print(f"  Live Engine Top Mid    -> {[r.hero_name for r in rep.picks_by_lane['mid']]}")
    print(f"  Live Engine Top Hyper  -> {[r.hero_name for r in rep.picks_by_lane['jungle']]}")

    u5 = tracker.process_frame(loading)
    u6 = tracker.process_frame(loading)
    assert u5.overlay_visible, "Hide should debounce 1 frame"
    assert not u6.overlay_visible, "Overlay must hide on frame 2 of loading screen"
    print(f"  Frame 6 (Loading x2)   -> visible={u6.overlay_visible}, state={u6.lifecycle_state.value}")
    print(f"\nSaved ROI calibration preview: {EVAL_DIR / 'sample_ban10_20x9_rois.png'}")
    print(f"Overall avg portrait latency: {t_total / n_total:.2f} ms/slot")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
