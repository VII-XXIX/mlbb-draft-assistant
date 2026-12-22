#!/usr/bin/env python3
"""Refresh data/mlbb_bundle.json and data/manifest.json from Moonton GMS."""

from pathlib import Path
import json
import sys

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "src"))

from mlbb_draft.sync import sync_live_bundle


def main() -> None:
    out_bundle = ROOT / "data" / "mlbb_bundle.json"
    out_manifest = ROOT / "data" / "manifest.json"
    bundle, manifest = sync_live_bundle(
        output_path=out_bundle,
        manifest_path=out_manifest,
        fallback_path=out_bundle if out_bundle.exists() else None,
    )
    print(f"Synced MLBB bundle: {bundle.hero_count} heroes (Patch {bundle.patch_version})")
    print(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    main()
