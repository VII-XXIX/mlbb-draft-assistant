#!/usr/bin/env python3
"""Export compact offline data & vision assets into the Android app's assets directory."""

from __future__ import annotations

import json
from pathlib import Path
import sys

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "src"))

from mlbb_draft.draft_detector import DEFAULT_LAYOUT_BAN10, DEFAULT_LAYOUT_BAN6

SRC_BUNDLE = ROOT / "data" / "mlbb_bundle.json"
SRC_MANIFEST = ROOT / "data" / "manifest.json"
SRC_EMB_NPZ = ROOT / "data" / "vision" / "hero_embeddings.npz"
SRC_VISION_MANIFEST = ROOT / "data" / "vision" / "vision_manifest.json"

ASSETS_DIR = ROOT / "android" / "app" / "src" / "main" / "assets"


def main() -> int:
    ASSETS_DIR.mkdir(parents=True, exist_ok=True)

    # 1. Minified hero bundle (faster JSON parse + smaller APK than pretty-printed JSON)
    raw_bundle = json.loads(SRC_BUNDLE.read_text(encoding="utf-8"))
    out_bundle = ASSETS_DIR / "mlbb_bundle.json"
    out_bundle.write_text(json.dumps(raw_bundle, separators=(",", ":")), encoding="utf-8")

    # 2. Bundle manifest (MUST hash the minified Android bundle bytes so WorkManager SHA-256 check passes!)
    if SRC_MANIFEST.exists():
        import hashlib

        manifest_data = json.loads(SRC_MANIFEST.read_text(encoding="utf-8"))
        bundle_bytes = out_bundle.read_bytes()
        manifest_data["bundle_file"] = out_bundle.name
        manifest_data["bundle_bytes"] = len(bundle_bytes)
        manifest_data["sha256"] = hashlib.sha256(bundle_bytes).hexdigest()
        (ASSETS_DIR / "manifest.json").write_text(json.dumps(manifest_data, indent=2), encoding="utf-8")

    # 3. Vision embeddings exported as raw little-endian float16 binary for zero-dep ByteBuffer loading
    if SRC_EMB_NPZ.exists() and SRC_VISION_MANIFEST.exists():
        npz = np.load(SRC_EMB_NPZ, allow_pickle=False)
        emb = np.asarray(npz["embeddings"], dtype="<f2")  # float16 LE
        ids = np.asarray(npz["hero_ids"], dtype="<i4")    # int32 LE
        variants = [str(x) for x in npz["variants"].tolist()]

        (ASSETS_DIR / "hero_embeddings_f16.bin").write_bytes(emb.tobytes())
        (ASSETS_DIR / "hero_ids_i32.bin").write_bytes(ids.tobytes())

        vman = json.loads(SRC_VISION_MANIFEST.read_text(encoding="utf-8"))
        vman["binary_embeddings_file"] = "hero_embeddings_f16.bin"
        vman["binary_ids_file"] = "hero_ids_i32.bin"
        vman["variants"] = variants
        (ASSETS_DIR / "vision_manifest.json").write_text(json.dumps(vman, separators=(",", ":")), encoding="utf-8")

    # 4. Preserve calibrated ROI layouts if already present (only seed defaults when missing)
    roi10_out = ASSETS_DIR / "roi_ban_10.json"
    roi6_out = ASSETS_DIR / "roi_ban_6.json"
    if not roi10_out.exists():
        DEFAULT_LAYOUT_BAN10.save(roi10_out)
    if not roi6_out.exists():
        DEFAULT_LAYOUT_BAN6.save(roi6_out)

    total = sum(f.stat().st_size for f in ASSETS_DIR.iterdir() if f.is_file())
    print(f"Exported Android assets to {ASSETS_DIR} ({total / 1024:.1f} KB total):")
    for f in sorted(ASSETS_DIR.iterdir()):
        if f.is_file():
            print(f"  - {f.name:<28} {f.stat().st_size / 1024:7.1f} KB")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
