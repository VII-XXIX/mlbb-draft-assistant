#!/usr/bin/env python3
"""Build compact float16 hero portrait embedding index (primary + alt icons + custom skins)."""

from __future__ import annotations

import json
from pathlib import Path
import sys

import numpy as np
from PIL import Image, ImageEnhance

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "src"))

from mlbb_draft.vision import MultiCuePortraitEmbedder, PortraitIndex, generate_reference_variants

INDEX_META = ROOT / "data" / "vision" / "portraits_index.json"
PORTRAITS_DIR = ROOT / "data" / "vision" / "portraits"
ALT_DIR = ROOT / "data" / "vision" / "portraits_alt"
SKINS_DIR = ROOT / "data" / "vision" / "skins"
OUT_NPZ = ROOT / "data" / "vision" / "hero_embeddings.npz"
OUT_MANIFEST = ROOT / "data" / "vision" / "vision_manifest.json"


def main() -> int:
    meta = json.loads(INDEX_META.read_text(encoding="utf-8"))
    embedder = MultiCuePortraitEmbedder()

    vecs: list[np.ndarray] = []
    hero_ids: list[int] = []
    variants: list[str] = []
    hero_names: dict[int, str] = {}
    alt_count = 0
    skin_count = 0

    for item in meta["portraits"]:
        if item["status"] not in ("downloaded", "cached"):
            continue
        p = PORTRAITS_DIR / item["file"]
        if not p.exists():
            continue
        hid = int(item["id"])
        hero_names[hid] = item["name"]
        with Image.open(p) as im:
            for var_name, var_img in generate_reference_variants(im):
                vecs.append(embedder.embed(var_img))
                hero_ids.append(hid)
                variants.append(var_name)

        # Include alternate official icon (smallmap / hero.data.head) when available
        alt_p = ALT_DIR / f"{hid:03d}_alt.png"
        if alt_p.exists():
            with Image.open(alt_p) as aim:
                vecs.append(embedder.embed(aim.convert("RGB")))
                hero_ids.append(hid)
                variants.append("icon_alt")
                vecs.append(embedder.embed(ImageEnhance.Color(aim.convert("RGB")).enhance(0.18)))
                hero_ids.append(hid)
                variants.append("icon_alt_dim")
                alt_count += 1

    # Include any drop-in skin portraits placed in data/vision/skins/<hero_id>_<skin>.png
    if SKINS_DIR.exists():
        for sp in sorted(SKINS_DIR.glob("*.png")):
            stem_head = sp.stem.split("_", 1)[0]
            if not stem_head.isdigit():
                continue
            hid = int(stem_head)
            if hid not in hero_names:
                continue
            with Image.open(sp) as sim:
                vecs.append(embedder.embed(sim.convert("RGB")))
                hero_ids.append(hid)
                variants.append(f"skin_{sp.stem[:14]}")
                skin_count += 1

    mat = np.vstack(vecs).astype(np.float32)
    index = PortraitIndex(
        embeddings=mat,
        hero_ids=np.asarray(hero_ids, dtype=np.int32),
        variants=variants,
        hero_names=hero_names,
        patch_version=meta.get("patch_version", "unknown"),
    )
    manifest = index.save(OUT_NPZ, OUT_MANIFEST)
    print(
        f"Built vision index: {manifest['hero_count']} heroes (+{alt_count} alt icons, +{skin_count} skins), "
        f"{manifest['vector_count']} vectors, dim={manifest['embed_dim']}, size={manifest['bytes'] / 1024:.1f} KB"
    )
    print(f"Manifest saved to {OUT_MANIFEST}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
