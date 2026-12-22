#!/usr/bin/env python3
"""Download alternate official hero icons (smallmap / hero.data.head) for stronger draft-slot matching.

Also ensures data/vision/skins/ exists so extra skin portraits named '<hero_id>_<skin>.png'
are automatically picked up by build_vision_index.py.
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor, as_completed
import json
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "src"))

from mlbb_draft.sync import SRC_HERO_CATALOG, _fetch_all_records

ALT_DIR = ROOT / "data" / "vision" / "portraits_alt"
SKINS_DIR = ROOT / "data" / "vision" / "skins"
META_PATH = ROOT / "data" / "vision" / "portraits_alt_index.json"


def _download_one(item: tuple[int, str, list[str]]) -> dict:
    hid, name, urls = item
    dest = ALT_DIR / f"{hid:03d}_alt.png"
    if dest.exists() and dest.stat().st_size > 1000:
        return {"id": hid, "name": name, "file": dest.name, "status": "cached"}
    for url in urls:
        if not url:
            continue
        tmp = dest.with_suffix(".tmp")
        try:
            subprocess.check_call(
                ["curl", "-sSL", "--fail", "-m", "20", "-o", str(tmp), url],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            if tmp.exists() and tmp.stat().st_size > 500:
                from PIL import Image

                with Image.open(tmp) as im:
                    im = im.convert("RGBA")
                    bg = Image.new("RGBA", im.size, (18, 22, 32, 255))
                    composed = Image.alpha_composite(bg, im).convert("RGB")
                    composed = composed.resize((128, 128), Image.Resampling.LANCZOS)
                    composed.save(dest, format="PNG")
                tmp.unlink(missing_ok=True)
                return {"id": hid, "name": name, "file": dest.name, "source_url": url, "status": "downloaded"}
        except Exception:
            tmp.unlink(missing_ok=True)
    return {"id": hid, "name": name, "file": "", "status": "skipped"}


def main() -> int:
    ALT_DIR.mkdir(parents=True, exist_ok=True)
    SKINS_DIR.mkdir(parents=True, exist_ok=True)

    records = _fetch_all_records(SRC_HERO_CATALOG, page_size=100, max_pages=5)
    jobs: list[tuple[int, str, list[str]]] = []
    for rec in records:
        d = rec.get("data", {})
        hid = int(d["hero_id"])
        hdata = (d.get("hero") or {}).get("data") or {}
        name = (hdata.get("name") or "").strip()
        primary_url = str(d.get("head") or "")
        # Prefer distinct alternate icon (smallmap / hero.data.head) over primary_url
        alt_urls = [
            str(u)
            for u in (hdata.get("smallmap"), hdata.get("head"), hdata.get("squarehead"))
            if u and str(u) != primary_url
        ]
        if name and alt_urls:
            jobs.append((hid, name, alt_urls))

    results: list[dict] = []
    with ThreadPoolExecutor(max_workers=12) as pool:
        futs = [pool.submit(_download_one, j) for j in jobs]
        for f in as_completed(futs):
            results.append(f.result())

    results.sort(key=lambda r: r["id"])
    ok = [r for r in results if r["status"] in ("downloaded", "cached")]
    META_PATH.write_text(json.dumps({"total": len(jobs), "ok": len(ok), "icons": results}, indent=2), encoding="utf-8")
    print(f"Alternate official hero icons ready: {len(ok)}/{len(jobs)} (skins folder: {SKINS_DIR})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
