#!/usr/bin/env python3
"""Download official MLBB hero portraits from the synced bundle for Phase 2 CV."""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor, as_completed
import json
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parent.parent
BUNDLE_PATH = ROOT / "data" / "mlbb_bundle.json"
OUT_DIR = ROOT / "data" / "vision" / "portraits"
META_PATH = ROOT / "data" / "vision" / "portraits_index.json"


def _download_one(hero: dict) -> dict:
    hid = int(hero["id"])
    name = hero["name"]
    dest = OUT_DIR / f"{hid:03d}.png"
    urls = [u for u in (hero.get("head_url"), hero.get("square_head_url")) if u]

    if dest.exists() and dest.stat().st_size > 1000:
        return {"id": hid, "name": name, "file": dest.name, "status": "cached", "bytes": dest.stat().st_size}

    for url in urls:
        tmp = dest.with_suffix(".tmp")
        try:
            subprocess.check_call(
                ["curl", "-sSL", "--fail", "-m", "20", "-o", str(tmp), url],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            if tmp.exists() and tmp.stat().st_size > 500:
                # Normalize every downloaded portrait to clean 128x128 RGB PNG
                from PIL import Image

                with Image.open(tmp) as im:
                    im = im.convert("RGBA")
                    bg = Image.new("RGBA", im.size, (18, 22, 32, 255))
                    composed = Image.alpha_composite(bg, im).convert("RGB")
                    composed = composed.resize((128, 128), Image.Resampling.LANCZOS)
                    composed.save(dest, format="PNG")
                tmp.unlink(missing_ok=True)
                return {
                    "id": hid,
                    "name": name,
                    "file": dest.name,
                    "source_url": url,
                    "status": "downloaded",
                    "bytes": dest.stat().st_size,
                }
        except Exception:
            tmp.unlink(missing_ok=True)
            continue

    return {"id": hid, "name": name, "file": "", "status": "failed", "bytes": 0}


def main() -> int:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    bundle = json.loads(BUNDLE_PATH.read_text(encoding="utf-8"))
    heroes = bundle["heroes"]

    results: list[dict] = []
    with ThreadPoolExecutor(max_workers=12) as pool:
        futs = [pool.submit(_download_one, h) for h in heroes]
        for fut in as_completed(futs):
            results.append(fut.result())

    results.sort(key=lambda r: r["id"])
    ok = [r for r in results if r["status"] in ("downloaded", "cached")]
    failed = [r for r in results if r["status"] == "failed"]

    META_PATH.parent.mkdir(parents=True, exist_ok=True)
    META_PATH.write_text(
        json.dumps(
            {
                "patch_version": bundle["patch_version"],
                "total": len(heroes),
                "ok": len(ok),
                "failed": len(failed),
                "portraits": results,
            },
            indent=2,
        ),
        encoding="utf-8",
    )
    print(f"Portraits ready: {len(ok)}/{len(heroes)} (failed: {len(failed)})")
    if failed:
        print("Failed:", [f["name"] for f in failed])
    return 0 if not failed else 1


if __name__ == "__main__":
    raise SystemExit(main())
