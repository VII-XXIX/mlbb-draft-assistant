"""Unit tests for Phase 2 portrait matcher, ROI safe-area mapping, draft gate, and lifecycle tracker."""

from __future__ import annotations

from pathlib import Path
import random
import sys

import numpy as np
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "src"))

from mlbb_draft.draft_detector import (
    DEFAULT_LAYOUT_BAN10,
    DEFAULT_LAYOUT_BAN6,
    DraftLifecycleTracker,
    DraftScreenGate,
    LifecycleState,
    NormRect,
    compute_safe_viewport,
    is_slot_occupied,
)
from mlbb_draft.schema import DraftFormat
from mlbb_draft.vision import MultiCuePortraitEmbedder, PortraitIndex


def _make_synthetic_portrait(seed: int) -> Image.Image:
    rng = np.random.default_rng(seed)
    arr = rng.integers(30, 230, size=(8, 8, 3), dtype=np.uint8)
    return Image.fromarray(arr).resize((128, 128), Image.Resampling.NEAREST)


def test_safe_viewport_aspect_ratios() -> None:
    # Exact 16:9
    assert compute_safe_viewport(1280, 720) == (0.0, 0.0, 1280.0, 720.0)
    # Wide 20:9 phone horizontally centered
    vx, vy, vw, vh = compute_safe_viewport(2400, 1080)
    assert vy == 0.0 and abs(vw - 1920.0) < 1.0 and abs(vx - 240.0) < 1.0
    # Tall 4:3 tablet vertically centered
    vx, vy, vw, vh = compute_safe_viewport(1600, 1200)
    assert vx == 0.0 and abs(vh - 900.0) < 1.0 and abs(vy - 150.0) < 1.0


def test_is_slot_occupied() -> None:
    empty = Image.new("RGB", (64, 64), (32, 46, 78))
    assert not is_slot_occupied(empty)
    busy = _make_synthetic_portrait(11)
    assert is_slot_occupied(busy)


def test_portrait_index_match_and_save_load(tmp_path: Path) -> None:
    embedder = MultiCuePortraitEmbedder()
    p1, p2, p3 = _make_synthetic_portrait(1), _make_synthetic_portrait(2), _make_synthetic_portrait(3)
    vecs = np.vstack([embedder.embed(p1), embedder.embed(p2), embedder.embed(p3)])
    idx = PortraitIndex(
        embeddings=vecs,
        hero_ids=np.asarray([10, 20, 30], dtype=np.int32),
        variants=["default", "default", "default"],
        hero_names={10: "HeroA", 20: "HeroB", 30: "HeroC"},
        patch_version="2.2.38",
    )
    npz_p = tmp_path / "idx.npz"
    man_p = tmp_path / "man.json"
    idx.save(npz_p, man_p)

    loaded = PortraitIndex.load(npz_p, man_p)
    matches = loaded.match_image(p2, embedder, top_k=2)
    assert matches[0].hero_id == 20
    assert matches[0].confident is True


def test_draft_gate_and_ocr_hook() -> None:
    w, h = 1280, 720
    frame = Image.new("RGB", (w, h), (16, 24, 42))
    draw = ImageDraw.Draw(frame)
    draw.rectangle([0, 0, w, int(h * 0.14)], fill=(26, 38, 66))
    for r in DEFAULT_LAYOUT_BAN10.ally_ban_slots + DEFAULT_LAYOUT_BAN10.enemy_ban_slots:
        draw.rectangle(r.to_pixels(w, h), fill=(35, 50, 82), outline=(140, 185, 255), width=3)
    for r in DEFAULT_LAYOUT_BAN10.ally_pick_slots + DEFAULT_LAYOUT_BAN10.enemy_pick_slots:
        draw.rectangle(r.to_pixels(w, h), fill=(35, 50, 82), outline=(140, 185, 255), width=3)

    gate = DraftScreenGate()
    res = gate.evaluate(frame)
    assert res.is_draft is True
    assert res.detected_format == DraftFormat.BAN_10

    # Flat dark screen must be rejected
    dark = Image.new("RGB", (w, h), (10, 12, 18))
    assert gate.evaluate(dark).is_draft is False

    # OCR callback confirmation boosts confidence on borderline banner
    gate_ocr = DraftScreenGate(ocr_callback=lambda _crop: "ENEMY IS BANNING")
    assert gate_ocr.evaluate(frame).signals["ocr"] == 1.0


def test_lifecycle_tracker_debounce_and_mask() -> None:
    embedder = MultiCuePortraitEmbedder()
    p1 = _make_synthetic_portrait(7)
    idx = PortraitIndex(
        embeddings=np.vstack([embedder.embed(p1)]),
        hero_ids=np.asarray([99], dtype=np.int32),
        variants=["default"],
        hero_names={99: "TestHero"},
    )
    w, h = 1280, 720
    draft = Image.new("RGB", (w, h), (16, 24, 42))
    draw = ImageDraw.Draw(draft)
    draw.rectangle([0, 0, w, int(h * 0.14)], fill=(26, 38, 66))
    for r in DEFAULT_LAYOUT_BAN6.ally_ban_slots + DEFAULT_LAYOUT_BAN6.enemy_ban_slots:
        draw.rectangle(r.to_pixels(w, h), fill=(35, 50, 82), outline=(140, 185, 255), width=3)
    for r in DEFAULT_LAYOUT_BAN6.ally_pick_slots + DEFAULT_LAYOUT_BAN6.enemy_pick_slots:
        draw.rectangle(r.to_pixels(w, h), fill=(35, 50, 82), outline=(140, 185, 255), width=3)
    # Paste hero into ally pick slot 0
    x0, y0, x1, y1 = DEFAULT_LAYOUT_BAN6.ally_pick_slots[0].to_pixels(w, h)
    draft.paste(p1.resize((x1 - x0 - 4, y1 - y0 - 4)), (x0 + 2, y0 + 2))
    dark = Image.new("RGB", (w, h), (10, 12, 18))

    tracker = DraftLifecycleTracker(index=idx, embedder=embedder, show_debounce_frames=2, hide_debounce_frames=2, vote_frames=2)
    assert tracker.process_frame(draft).overlay_visible is False
    assert tracker.process_frame(draft).overlay_visible is True
    upd = tracker.process_frame(draft)
    assert upd.lifecycle_state == LifecycleState.DRAFT_PICK
    assert 99 in upd.ally_picks

    # Loading screen hides overlay after 2 frames
    assert tracker.process_frame(dark).overlay_visible is True
    final = tracker.process_frame(dark)
    assert final.overlay_visible is False
    assert final.lifecycle_state == LifecycleState.HIDDEN
