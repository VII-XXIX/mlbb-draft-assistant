"""Draft-screen gate, aspect-ratio ROI layouts, and temporal state tracker.

Handles both 6-Ban and 10-Ban MLBB layouts across 16:9, 19.5:9, and 20:9 phones
by anchoring normalized coordinates to MLBB's centered 16:9 safe HUD viewport.
"""

from __future__ import annotations

from collections import Counter, deque
from dataclasses import dataclass, field
from enum import Enum
import json
from pathlib import Path
from typing import Callable

import numpy as np
from PIL import Image, ImageDraw

from .schema import Bundle, DraftFormat, DraftState, Lane, PickSlot, QueueType, RankTier
from .vision import MatchResult, PortraitEmbedder, PortraitIndex


@dataclass(frozen=True)
class NormRect:
    """Normalized rectangle (x, y, w, h) in [0, 1] relative to the 16:9 safe viewport."""

    x: float
    y: float
    w: float
    h: float

    def to_pixels(self, img_w: int, img_h: int) -> tuple[int, int, int, int]:
        vx, vy, vw, vh = compute_safe_viewport(img_w, img_h)
        x0 = max(0, min(img_w - 1, int(round(vx + self.x * vw))))
        y0 = max(0, min(img_h - 1, int(round(vy + self.y * vh))))
        x1 = max(x0 + 1, min(img_w, int(round(vx + (self.x + self.w) * vw))))
        y1 = max(y0 + 1, min(img_h, int(round(vy + (self.y + self.h) * vh))))
        return (x0, y0, x1, y1)


def compute_safe_viewport(img_w: int, img_h: int, target_aspect: float = 16.0 / 9.0) -> tuple[float, float, float, float]:
    """Return (x, y, w, h) of the centered 16:9 HUD viewport inside any screen aspect ratio."""
    actual = img_w / max(1, img_h)
    if actual > target_aspect + 0.01:
        # Wide phone (19.5:9, 20:9): HUD is horizontally centered
        vw = img_h * target_aspect
        vx = (img_w - vw) / 2.0
        return (vx, 0.0, vw, float(img_h))
    if actual < target_aspect - 0.01:
        # Tall tablet (4:3, 16:10): HUD is vertically centered
        vh = img_w / target_aspect
        vy = (img_h - vh) / 2.0
        return (0.0, vy, float(img_w), vh)
    return (0.0, 0.0, float(img_w), float(img_h))


@dataclass(frozen=True)
class ROILayout:
    name: str
    draft_format: DraftFormat
    banner_rect: NormRect
    ally_ban_slots: tuple[NormRect, ...]
    enemy_ban_slots: tuple[NormRect, ...]
    ally_pick_slots: tuple[NormRect, ...]
    enemy_pick_slots: tuple[NormRect, ...]

    def save(self, path: Path) -> None:
        def _r(r: NormRect) -> list[float]:
            return [r.x, r.y, r.w, r.h]

        payload = {
            "name": self.name,
            "draft_format": self.draft_format.value,
            "banner_rect": _r(self.banner_rect),
            "ally_ban_slots": [_r(r) for r in self.ally_ban_slots],
            "enemy_ban_slots": [_r(r) for r in self.enemy_ban_slots],
            "ally_pick_slots": [_r(r) for r in self.ally_pick_slots],
            "enemy_pick_slots": [_r(r) for r in self.enemy_pick_slots],
        }
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(payload, indent=2), encoding="utf-8")

    @classmethod
    def load(cls, path: Path) -> "ROILayout":
        raw = json.loads(path.read_text(encoding="utf-8"))
        _r = lambda a: NormRect(float(a[0]), float(a[1]), float(a[2]), float(a[3]))
        return cls(
            name=raw["name"],
            draft_format=DraftFormat(raw["draft_format"]),
            banner_rect=_r(raw["banner_rect"]),
            ally_ban_slots=tuple(_r(x) for x in raw["ally_ban_slots"]),
            enemy_ban_slots=tuple(_r(x) for x in raw["enemy_ban_slots"]),
            ally_pick_slots=tuple(_r(x) for x in raw["ally_pick_slots"]),
            enemy_pick_slots=tuple(_r(x) for x in raw["enemy_pick_slots"]),
        )


def _vertical_pick_slots(x: float, w: float = 0.088, h: float = 0.132, y_start: float = 0.175, gap: float = 0.022) -> tuple[NormRect, ...]:
    return tuple(NormRect(x=x, y=round(y_start + i * (h + gap), 4), w=w, h=h) for i in range(5))


def _ban_slots(x_start: float, count: int, w: float = 0.044, h: float = 0.078, y: float = 0.032, gap: float = 0.009) -> tuple[NormRect, ...]:
    return tuple(NormRect(x=round(x_start + i * (w + gap), 4), y=y, w=w, h=h) for i in range(count))


DEFAULT_LAYOUT_BAN10 = ROILayout(
    name="default_ban_10",
    draft_format=DraftFormat.BAN_10,
    banner_rect=NormRect(x=0.35, y=0.015, w=0.30, h=0.11),
    ally_ban_slots=_ban_slots(x_start=0.068, count=5, w=0.042, h=0.075, y=0.032, gap=0.008),
    enemy_ban_slots=_ban_slots(x_start=0.690, count=5, w=0.042, h=0.075, y=0.032, gap=0.008),
    ally_pick_slots=_vertical_pick_slots(x=0.018),
    enemy_pick_slots=_vertical_pick_slots(x=0.894),
)

DEFAULT_LAYOUT_BAN6 = ROILayout(
    name="default_ban_6",
    draft_format=DraftFormat.BAN_6,
    banner_rect=NormRect(x=0.35, y=0.015, w=0.30, h=0.11),
    ally_ban_slots=_ban_slots(x_start=0.130, count=3, w=0.044, h=0.075, y=0.032, gap=0.010),
    enemy_ban_slots=_ban_slots(x_start=0.718, count=3, w=0.044, h=0.075, y=0.032, gap=0.010),
    ally_pick_slots=_vertical_pick_slots(x=0.018),
    enemy_pick_slots=_vertical_pick_slots(x=0.894),
)


class LifecycleState(str, Enum):
    IDLE = "idle"
    LOBBY_CHECK = "lobby_check"
    DRAFT_BAN = "draft_ban"
    DRAFT_PICK = "draft_pick"
    DRAFT_ADJUST = "draft_adjust"
    HIDDEN = "hidden"


_DRAFT_KEYWORDS = ("banning", "picking", "adjust", "select lane", "your team", "enemy", "draft", "hero selection")


def _mask_rect(image: Image.Image, rect: tuple[int, int, int, int] | None) -> Image.Image:
    if rect is None:
        return image
    masked = image.copy()
    draw = ImageDraw.Draw(masked)
    draw.rectangle(rect, fill=(0, 0, 0))
    return masked


def is_slot_occupied(crop: Image.Image) -> bool:
    """Distinguish a populated hero portrait from an empty dark/flat placeholder slot."""
    small = crop.convert("RGB").resize((32, 32), Image.Resampling.BILINEAR)
    arr = np.asarray(small, dtype=np.float32) / 255.0
    std_all = float(arr.std())
    gray = 0.299 * arr[:, :, 0] + 0.587 * arr[:, :, 1] + 0.114 * arr[:, :, 2]
    # Interior gradient energy avoids reacting purely to a bright slot border
    inner = gray[4:-4, 4:-4]
    gx = np.abs(inner[:, 1:] - inner[:, :-1]).mean()
    gy = np.abs(inner[1:, :] - inner[:-1, :]).mean()
    edge_energy = float(gx + gy)
    return std_all >= 0.11 and edge_energy >= 0.055


@dataclass(frozen=True)
class GateResult:
    is_draft: bool
    confidence: float
    detected_format: DraftFormat
    signals: dict[str, float]


class DraftScreenGate:
    """Multi-signal detector deciding whether the current frame is an MLBB draft screen."""

    def __init__(
        self,
        layout_ban10: ROILayout = DEFAULT_LAYOUT_BAN10,
        layout_ban6: ROILayout = DEFAULT_LAYOUT_BAN6,
        ocr_callback: Callable[[Image.Image], str] | None = None,
        threshold: float = 0.58,
    ) -> None:
        self.layout_ban10 = layout_ban10
        self.layout_ban6 = layout_ban6
        self.ocr_callback = ocr_callback
        self.threshold = threshold

    def _slot_border_score(self, gray: np.ndarray, rect: tuple[int, int, int, int]) -> float:
        x0, y0, x1, y1 = rect
        h, w = gray.shape
        x0, x1 = max(2, x0), min(w - 2, x1)
        y0, y1 = max(2, y0), min(h - 2, y1)
        if x1 - x0 < 10 or y1 - y0 < 10:
            return 0.0
        # Compare brightness along the vertical outer edges vs adjacent background strip
        left_in = float(gray[y0:y1, x0 : x0 + 2].mean())
        left_out = float(gray[y0:y1, x0 - 2 : x0].mean())
        right_in = float(gray[y0:y1, x1 - 2 : x1].mean())
        right_out = float(gray[y0:y1, x1 : x1 + 2].mean())
        top_in = float(gray[y0 : y0 + 2, x0:x1].mean())
        top_out = float(gray[y0 - 2 : y0, x0:x1].mean())
        contrast = (abs(left_in - left_out) + abs(right_in - right_out) + abs(top_in - top_out)) / 3.0
        return float(np.clip(contrast / 0.14, 0.0, 1.0))

    def _detect_format(self, gray: np.ndarray, img_w: int, img_h: int) -> DraftFormat:
        # Check whether the two outer ban slots present only in 10-Ban have box structure
        outer_scores = []
        for slot in (self.layout_ban10.ally_ban_slots[0], self.layout_ban10.enemy_ban_slots[-1]):
            outer_scores.append(self._slot_border_score(gray, slot.to_pixels(img_w, img_h)))
        return DraftFormat.BAN_10 if (sum(outer_scores) / 2.0) >= 0.40 else DraftFormat.BAN_6

    def evaluate(self, frame: Image.Image) -> GateResult:
        rgb = frame.convert("RGB")
        w, h = rgb.size
        # Downscale for ultra-fast gate evaluation (< 2 ms)
        scale = min(1.0, 480.0 / max(1, w))
        sw, sh = max(64, int(round(w * scale))), max(36, int(round(h * scale)))
        small = rgb.resize((sw, sh), Image.Resampling.BILINEAR)
        arr = np.asarray(small, dtype=np.float32) / 255.0
        gray = 0.299 * arr[:, :, 0] + 0.587 * arr[:, :, 1] + 0.114 * arr[:, :, 2]

        # 1. Left & right 5-slot column structure score
        left_scores = [self._slot_border_score(gray, r.to_pixels(sw, sh)) for r in self.layout_ban10.ally_pick_slots]
        right_scores = [self._slot_border_score(gray, r.to_pixels(sw, sh)) for r in self.layout_ban10.enemy_pick_slots]
        col_score = float((np.mean(left_scores) + np.mean(right_scores)) / 2.0)

        # 2. Left-right column symmetry (draft UI has mirrored blue/red columns)
        symmetry = float(1.0 - abs(np.mean(left_scores) - np.mean(right_scores)))
        sym_weighted = symmetry * col_score

        # 3. Top banner dark/contrast bar & ban slots present
        bx0, by0, bx1, by1 = self.layout_ban10.banner_rect.to_pixels(sw, sh)
        banner_patch = gray[by0:by1, bx0:bx1]
        banner_contrast = float(np.clip(banner_patch.std() / 0.18, 0.0, 1.0)) if banner_patch.size else 0.0
        ban_fmt = self._detect_format(gray, sw, sh)
        ban_layout = self.layout_ban10 if ban_fmt == DraftFormat.BAN_10 else self.layout_ban6
        ban_scores = [self._slot_border_score(gray, r.to_pixels(sw, sh)) for r in ban_layout.ally_ban_slots + ban_layout.enemy_ban_slots]
        ban_bar_score = float(np.mean(ban_scores))

        # 4. Reject truly flat dark/bright screens (loading blackouts, blank frames)
        global_std = float(gray.std())
        not_flat = 1.0 if global_std >= 0.035 else 0.0

        # 5. Optional OCR keyword confirmation (Android ML Kit Text Recognition hook)
        ocr_score = 0.0
        if self.ocr_callback is not None:
            full_bx0, full_by0, full_bx1, full_by1 = self.layout_ban10.banner_rect.to_pixels(w, h)
            text = (self.ocr_callback(rgb.crop((full_bx0, full_by0, full_bx1, full_by1))) or "").lower()
            if any(kw in text for kw in _DRAFT_KEYWORDS):
                ocr_score = 1.0

        if self.ocr_callback is not None:
            conf = (0.34 * col_score + 0.16 * sym_weighted + 0.20 * ban_bar_score + 0.08 * banner_contrast + 0.22 * ocr_score) * not_flat
        else:
            conf = (0.44 * col_score + 0.22 * sym_weighted + 0.24 * ban_bar_score + 0.10 * banner_contrast) * not_flat

        conf = float(np.clip(conf, 0.0, 1.0))
        return GateResult(
            is_draft=conf >= self.threshold,
            confidence=round(conf, 4),
            detected_format=ban_fmt,
            signals={
                "col_score": round(col_score, 3),
                "symmetry": round(symmetry, 3),
                "ban_bar": round(ban_bar_score, 3),
                "banner_contrast": round(banner_contrast, 3),
                "ocr": round(ocr_score, 3),
                "global_std": round(global_std, 3),
            },
        )


@dataclass
class _SlotVoteBuffer:
    history: deque[int | None] = field(default_factory=lambda: deque(maxlen=3))
    locked_id: int | None = None
    last_score: float = 0.0
    uncertain: bool = False

    def push(self, match: MatchResult | None, min_votes: int = 2) -> None:
        if match is None:
            self.history.append(None)
            self.last_score = 0.0
            self.uncertain = False
            if len(self.history) >= min_votes and all(v is None for v in list(self.history)[-min_votes:]):
                self.locked_id = None
            return
        self.last_score = match.score
        if match.confident:
            self.history.append(match.hero_id)
            counts = Counter(v for v in self.history if v is not None)
            if counts:
                top_id, cnt = counts.most_common(1)[0]
                if cnt >= min_votes:
                    self.locked_id = top_id
                    self.uncertain = False
        else:
            self.uncertain = True


@dataclass(frozen=True)
class TrackerUpdate:
    lifecycle_state: LifecycleState
    overlay_visible: bool
    gate_confidence: float
    draft_format: DraftFormat
    ally_bans: tuple[int, ...]
    enemy_bans: tuple[int, ...]
    ally_picks: tuple[int, ...]
    enemy_picks: tuple[int, ...]
    uncertain_slots: tuple[str, ...]

    def to_draft_state(
        self,
        rank_tier: RankTier = RankTier.MYTHIC,
        queue_type: QueueType = QueueType.SOLO,
        side: str = "blue",
        pick_slot_index: int = 3,
        target_lane: Lane | None = None,
    ) -> DraftState:
        return DraftState(
            rank_tier=rank_tier,
            queue_type=queue_type,
            draft_format=self.draft_format,
            side=side,
            ally_bans=self.ally_bans,
            enemy_bans=self.enemy_bans,
            ally_picks=tuple(PickSlot(hero_id=hid) for hid in self.ally_picks),
            enemy_picks=tuple(PickSlot(hero_id=hid) for hid in self.enemy_picks),
            pick_slot_index=pick_slot_index,
            target_lane=target_lane,
        )


class DraftLifecycleTracker:
    """Combines DraftScreenGate + PortraitIndex + hysteresis debounce for auto show/hide."""

    def __init__(
        self,
        index: PortraitIndex,
        embedder: PortraitEmbedder,
        gate: DraftScreenGate | None = None,
        show_debounce_frames: int = 2,
        hide_debounce_frames: int = 2,
        confidence_threshold: float = 0.72,
        vote_frames: int = 2,
    ) -> None:
        self.index = index
        self.embedder = embedder
        self.gate = gate or DraftScreenGate()
        self.show_debounce_frames = show_debounce_frames
        self.hide_debounce_frames = hide_debounce_frames
        self.confidence_threshold = confidence_threshold
        self.vote_frames = vote_frames

        self.lifecycle_state = LifecycleState.IDLE
        self._pos_streak = 0
        self._neg_streak = 0
        self._overlay_visible = False
        self._slot_votes: dict[str, _SlotVoteBuffer] = {}
        self._current_format = DraftFormat.BAN_10

    def reset_draft(self) -> None:
        self._slot_votes.clear()

    def _vote_slot(
        self,
        frame: Image.Image,
        key: str,
        rect: NormRect,
        exclude_ids: set[int] | None = None,
    ) -> _SlotVoteBuffer:
        buf = self._slot_votes.setdefault(key, _SlotVoteBuffer())
        box = rect.to_pixels(*frame.size)
        crop = frame.crop(box)
        if not is_slot_occupied(crop):
            buf.push(None, min_votes=self.vote_frames)
            return buf
        matches = self.index.match_image(
            crop,
            self.embedder,
            top_k=2,
            confidence_threshold=self.confidence_threshold,
            exclude_ids=exclude_ids,
        )
        buf.push(matches[0] if matches else None, min_votes=self.vote_frames)
        return buf

    def process_frame(
        self,
        raw_frame: Image.Image,
        overlay_mask_rect: tuple[int, int, int, int] | None = None,
    ) -> TrackerUpdate:
        frame = _mask_rect(raw_frame.convert("RGB"), overlay_mask_rect)
        gate_res = self.gate.evaluate(frame)

        if gate_res.is_draft:
            self._pos_streak += 1
            self._neg_streak = 0
            if not self._overlay_visible and self._pos_streak >= self.show_debounce_frames:
                self._overlay_visible = True
                self._current_format = gate_res.detected_format
                self.reset_draft()
            elif not self._overlay_visible:
                self.lifecycle_state = LifecycleState.LOBBY_CHECK
        else:
            self._neg_streak += 1
            self._pos_streak = 0
            if self._overlay_visible and self._neg_streak >= self.hide_debounce_frames:
                self._overlay_visible = False
                self.lifecycle_state = LifecycleState.HIDDEN
                self.reset_draft()
            elif not self._overlay_visible:
                self.lifecycle_state = LifecycleState.IDLE if self.lifecycle_state == LifecycleState.IDLE else LifecycleState.HIDDEN

        if not self._overlay_visible:
            return TrackerUpdate(
                lifecycle_state=self.lifecycle_state,
                overlay_visible=False,
                gate_confidence=gate_res.confidence,
                draft_format=self._current_format,
                ally_bans=(),
                enemy_bans=(),
                ally_picks=(),
                enemy_picks=(),
                uncertain_slots=(),
            )

        layout = self.gate.layout_ban10 if self._current_format == DraftFormat.BAN_10 else self.gate.layout_ban6
        uncertain: list[str] = []
        used: set[int] = set()

        def _scan(prefix: str, rects: tuple[NormRect, ...]) -> tuple[int, ...]:
            out: list[int] = []
            for idx, r in enumerate(rects):
                key = f"{prefix}_{idx}"
                buf = self._vote_slot(frame, key, r, exclude_ids=used if prefix.startswith("pick") else None)
                if buf.locked_id is not None:
                    out.append(buf.locked_id)
                    used.add(buf.locked_id)
                elif buf.uncertain:
                    uncertain.append(key)
            return tuple(out)

        ally_bans = _scan("ban_ally", layout.ally_ban_slots)
        enemy_bans = _scan("ban_enemy", layout.enemy_ban_slots)
        ally_picks = _scan("pick_ally", layout.ally_pick_slots)
        enemy_picks = _scan("pick_enemy", layout.enemy_pick_slots)

        total_picks = len(ally_picks) + len(enemy_picks)
        if total_picks >= 10:
            self.lifecycle_state = LifecycleState.DRAFT_ADJUST
        elif total_picks == 0:
            self.lifecycle_state = LifecycleState.DRAFT_BAN
        else:
            self.lifecycle_state = LifecycleState.DRAFT_PICK

        return TrackerUpdate(
            lifecycle_state=self.lifecycle_state,
            overlay_visible=True,
            gate_confidence=gate_res.confidence,
            draft_format=self._current_format,
            ally_bans=ally_bans,
            enemy_bans=enemy_bans,
            ally_picks=ally_picks,
            enemy_picks=enemy_picks,
            uncertain_slots=tuple(uncertain),
        )
