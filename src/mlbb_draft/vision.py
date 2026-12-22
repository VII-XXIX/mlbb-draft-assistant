"""Lightweight, Android-portable MLBB hero portrait embedder and cosine matcher.

Designed around a clean embedder interface so the pure NumPy/Pillow extractor
can later be swapped for a TFLite MobileNetV3 model with zero matcher changes.
"""

from __future__ import annotations

from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
from typing import Protocol

import numpy as np
from PIL import Image, ImageEnhance, ImageFilter, ImageOps

EMBED_VERSION = "1.0.0"
INPUT_SIZE = 64
# Central crop fraction removes circular/square lock-in frames and edge timer chips.
DEFAULT_INNER_CROP = 0.78


class PortraitEmbedder(Protocol):
    dim: int

    def embed(self, image: Image.Image) -> np.ndarray:
        ...


@dataclass(frozen=True)
class MatchResult:
    hero_id: int
    hero_name: str
    score: float
    variant: str
    margin: float  # Gap over best distinct second hero
    confident: bool


def _l2_normalize(vec: np.ndarray) -> np.ndarray:
    norm = float(np.linalg.norm(vec))
    if norm < 1e-8:
        return np.zeros_like(vec, dtype=np.float32)
    return (vec / norm).astype(np.float32)


def _center_crop(image: Image.Image, inner_ratio: float = DEFAULT_INNER_CROP) -> Image.Image:
    w, h = image.size
    side = max(1, int(round(min(w, h) * inner_ratio)))
    left = max(0, (w - side) // 2)
    top = max(0, (h - side) // 2)
    return image.crop((left, top, left + side, top + side))


def _circular_mask(size: int) -> np.ndarray:
    yy, xx = np.mgrid[0:size, 0:size]
    c = (size - 1) / 2.0
    r = size / 2.0
    dist = np.sqrt((xx - c) ** 2 + (yy - c) ** 2) / r
    return np.clip(1.0 - np.maximum(0.0, dist - 0.68) / 0.32, 0.0, 1.0).astype(np.float32)


_MASK_16 = _circular_mask(16)
_MASK_16_3 = _MASK_16[:, :, None]


class MultiCuePortraitEmbedder:
    """Fast L2-normalized multi-cue visual descriptor (RGB layout + HOG-like edges + HSV hist).

    Properties:
    - Resilient to brightness/contrast shifts (zero-mean RGB & normalized gradients)
    - Resilient to border glows, ban rings, and timer badges (inner circular mask)
    - Fast (< 1 ms per slot on CPU, easily ported to Kotlin/Android or replaced by TFLite)
    """

    def __init__(self, inner_crop: float = DEFAULT_INNER_CROP) -> None:
        self.inner_crop = inner_crop
        # 16*16*3 (768) + 4*4*8 (128) + 12*3 (36) + 8 (luma stats) = 940? Wait compute exact:
        # spatial RGB (12*12*3 = 432) + gradient grid (4*4*8 = 128) + HSV hist (16 + 8 + 8 = 32) = 592
        self.dim = 432 + 128 + 32

    def embed(self, image: Image.Image) -> np.ndarray:
        crop = _center_crop(image.convert("RGB"), self.inner_crop)

        # 1. Normalized spatial RGB layout (12x12, circularly weighted, zero-mean unit-var)
        small_rgb = crop.filter(ImageFilter.GaussianBlur(radius=0.8)).resize((12, 12), Image.Resampling.BILINEAR)
        rgb = np.asarray(small_rgb, dtype=np.float32) / 255.0
        # Apply gentle circular mask emphasizing the face/center
        m12 = _circular_mask(12)[:, :, None]
        rgb_w = rgb * m12
        flat_rgb = rgb_w.reshape(-1)
        flat_rgb = flat_rgb - flat_rgb.mean()
        rgb_feat = _l2_normalize(flat_rgb) * 1.15

        # 2. Edge orientation histogram (4x4 spatial grid x 8 orientation bins)
        gray_img = crop.convert("L").resize((32, 32), Image.Resampling.BILINEAR)
        gray = np.asarray(gray_img, dtype=np.float32) / 255.0
        gx = np.zeros_like(gray)
        gy = np.zeros_like(gray)
        gx[:, 1:-1] = gray[:, 2:] - gray[:, :-2]
        gy[1:-1, :] = gray[2:, :] - gray[:-2, :]
        mag = np.sqrt(gx * gx + gy * gy)
        ang = (np.arctan2(gy, gx) + np.pi) % np.pi  # unsigned 0..pi
        bin_idx = np.clip((ang / np.pi * 8).astype(np.int32), 0, 7)
        hog = np.zeros((4, 4, 8), dtype=np.float32)
        for ry in range(4):
            for rx in range(4):
                y0, y1 = ry * 8, (ry + 1) * 8
                x0, x1 = rx * 8, (rx + 1) * 8
                sub_b = bin_idx[y0:y1, x0:x1].reshape(-1)
                sub_m = mag[y0:y1, x0:x1].reshape(-1)
                hog[ry, rx] = np.bincount(sub_b, weights=sub_m, minlength=8)
        hog_feat = _l2_normalize(hog.reshape(-1)) * 1.05

        # 3. Compact HSV color histogram (resilient to small translations)
        hsv_img = crop.resize((32, 32), Image.Resampling.BILINEAR).convert("HSV")
        hsv = np.asarray(hsv_img, dtype=np.float32)
        h_ch = hsv[:, :, 0] / 256.0
        s_ch = hsv[:, :, 1] / 255.0
        v_ch = hsv[:, :, 2] / 255.0
        # Weight hue bins by saturation * value so gray/black frames don't dominate
        hue_bins = np.clip((h_ch * 16).astype(np.int32), 0, 15).reshape(-1)
        hue_hist = np.bincount(hue_bins, weights=(s_ch * v_ch).reshape(-1), minlength=16).astype(np.float32)
        sat_bins = np.clip((s_ch * 8).astype(np.int32), 0, 7).reshape(-1)
        sat_hist = np.bincount(sat_bins, minlength=8).astype(np.float32)
        val_bins = np.clip((v_ch * 8).astype(np.int32), 0, 7).reshape(-1)
        val_hist = np.bincount(val_bins, minlength=8).astype(np.float32)
        color_feat = _l2_normalize(np.concatenate([hue_hist, sat_hist * 0.5, val_hist * 0.4])) * 0.85

        return _l2_normalize(np.concatenate([rgb_feat, hog_feat, color_feat]))


def generate_reference_variants(image: Image.Image) -> list[tuple[str, Image.Image]]:
    """Create canonical + slightly zoomed + desaturated variants for draft/ban robustness."""
    base = image.convert("RGB")
    w, h = base.size
    zoom_crop = base.crop((int(w * 0.06), int(h * 0.06), int(w * 0.94), int(h * 0.94))).resize((w, h), Image.Resampling.BILINEAR)
    desat = ImageEnhance.Color(base).enhance(0.18)
    bright = ImageEnhance.Brightness(base).enhance(1.18)
    return [
        ("default", base),
        ("zoom", zoom_crop),
        ("banned_dim", desat),
        ("bright", bright),
    ]


class PortraitIndex:
    """Matrix-backed cosine similarity index for fast MLBB hero portrait lookup."""

    def __init__(
        self,
        embeddings: np.ndarray,
        hero_ids: np.ndarray,
        variants: list[str],
        hero_names: dict[int, str],
        embed_version: str = EMBED_VERSION,
        patch_version: str = "unknown",
    ) -> None:
        self.embeddings = embeddings.astype(np.float32, copy=False)
        self.hero_ids = hero_ids.astype(np.int32, copy=False)
        self.variants = variants
        self.hero_names = hero_names
        self.embed_version = embed_version
        self.patch_version = patch_version

    @property
    def dim(self) -> int:
        return int(self.embeddings.shape[1])

    def save(self, npz_path: Path, manifest_path: Path | None = None) -> dict:
        npz_path.parent.mkdir(parents=True, exist_ok=True)
        # Save as float16 for ultra-compact Android bundle (< 500 KB)
        np.savez_compressed(
            npz_path,
            embeddings=self.embeddings.astype(np.float16),
            hero_ids=self.hero_ids,
            variants=np.asarray(self.variants, dtype="U20"),
        )
        names_json = {str(k): v for k, v in sorted(self.hero_names.items())}
        sha256 = hashlib.sha256(npz_path.read_bytes()).hexdigest()
        manifest = {
            "embed_version": self.embed_version,
            "embed_dim": self.dim,
            "patch_version": self.patch_version,
            "vector_count": int(self.embeddings.shape[0]),
            "hero_count": len(self.hero_names),
            "file": npz_path.name,
            "bytes": npz_path.stat().st_size,
            "sha256": sha256,
            "hero_names": names_json,
        }
        if manifest_path:
            manifest_path.parent.mkdir(parents=True, exist_ok=True)
            manifest_path.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
        return manifest

    @classmethod
    def load(cls, npz_path: Path, manifest_path: Path) -> "PortraitIndex":
        data = np.load(npz_path, allow_pickle=False)
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        hero_names = {int(k): v for k, v in manifest["hero_names"].items()}
        return cls(
            embeddings=data["embeddings"].astype(np.float32),
            hero_ids=data["hero_ids"].astype(np.int32),
            variants=[str(x) for x in data["variants"].tolist()],
            hero_names=hero_names,
            embed_version=manifest.get("embed_version", EMBED_VERSION),
            patch_version=manifest.get("patch_version", "unknown"),
        )

    def match_embedding(
        self,
        query: np.ndarray,
        top_k: int = 3,
        confidence_threshold: float = 0.72,
        exclude_ids: set[int] | None = None,
    ) -> list[MatchResult]:
        q = _l2_normalize(query)
        sims = self.embeddings @ q

        # Collapse variants to best score per hero ID
        best_per_hero: dict[int, tuple[float, str]] = {}
        for idx, score_val in enumerate(sims):
            hid = int(self.hero_ids[idx])
            if exclude_ids and hid in exclude_ids:
                continue
            sc = float(score_val)
            prev = best_per_hero.get(hid)
            if prev is None or sc > prev[0]:
                best_per_hero[hid] = (sc, self.variants[idx])

        ranked = sorted(best_per_hero.items(), key=lambda kv: kv[1][0], reverse=True)
        results: list[MatchResult] = []
        for rank_i, (hid, (sc, var)) in enumerate(ranked[:top_k]):
            next_sc = ranked[rank_i + 1][1][0] if rank_i + 1 < len(ranked) else 0.0
            margin = sc - next_sc
            confident = sc >= confidence_threshold and (rank_i == 0 and margin >= 0.03 or rank_i > 0)
            results.append(
                MatchResult(
                    hero_id=hid,
                    hero_name=self.hero_names.get(hid, f"Hero#{hid}"),
                    score=round(sc, 4),
                    variant=var,
                    margin=round(margin, 4),
                    confident=confident,
                )
            )
        return results

    def match_image(
        self,
        image: Image.Image,
        embedder: PortraitEmbedder,
        top_k: int = 3,
        confidence_threshold: float = 0.72,
        exclude_ids: set[int] | None = None,
    ) -> list[MatchResult]:
        q = embedder.embed(image)
        return self.match_embedding(q, top_k=top_k, confidence_threshold=confidence_threshold, exclude_ids=exclude_ids)
