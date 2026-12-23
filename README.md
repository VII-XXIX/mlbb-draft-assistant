# MLBB Draft Assistant (Phase 1)

Offline-first recommendation engine and live patch-sync pipeline for **Mobile Legends: Bang Bang**.

## What's Included (Phase 1)
- **Live GMS Sync Pipeline (`src/mlbb_draft/sync.py`, `scripts/sync_data.py`):** Pulls all 134 heroes directly from Moonton's public web-facing GMS endpoints (catalog, rank-filtered WR/pick/ban rates across `Epic`, `Legend`, `Mythic`, `Honor`, `Glory+`, and `All`, counter/synergy matchup edges, and 7-day trend series) into a versioned `data/mlbb_bundle.json` + SHA-256 `data/manifest.json` with automatic fallback protection.
- **Automatic Mechanic Tagging (`src/mlbb_draft/tags.py`):** Derives damage type (`physical`, `magic`, `mixed`, `true`), mechanic tags (`frontline`, `hard_cc`, `suppress`, `anti_dash`, `sustain_heal`, `shield`, `mobility`, `dive`, `burst`, `poke`, `dps`, `push`, `wave_clear`, `tank_melter`, `cc_immune`), and power phase straight from official skill descriptions.
- **Pure Scoring Engine (`src/mlbb_draft/engine.py`):** Zero network/I/O math engine computing:
  - Ban suggestions (meta threat + counter threat to allies/hovers + ally-hover protection)
  - Counter picks & role suggestions across `Jungle/Hyper`, `Gold`, `Mid`, `EXP`, and `Roam`
  - Team composition analysis & warnings (damage mix, frontline, hard CC, wave clear, early/late scaling)
  - Personal hero-pool mastery weighting (`1..5` stars + `My Pool Only` mode)
  - Post-lock tips (battle spells, counter items, emblem guidance, 1-line win condition)
- **CLI Simulator (`src/mlbb_draft/cli.py`):** Quick draft testing straight from the terminal.
- **Unit Tests (`tests/test_engine.py`):** Fast deterministic coverage via `pytest`.

## Quick Start

```bash
# Refresh live hero, meta, counter, and trend data
python3 scripts/sync_data.py

# Run unit tests
pytest -v

# Simulate a Mythic draft
PYTHONPATH=src python3 -m mlbb_draft.cli \
  --rank mythic \
  --queue solo \
  --side blue \
  --slot 4 \
  --ally-bans "Marcel" \
  --enemy-picks "Hirara:jungle,Belerick:roam,Obsidia:gold" \
  --ally-picks "Argus:exp,Floryn:roam" \
  --pool "Hayabusa:5,Ling:4,Xavier:5,Granger:4"
```

## Phase 2 — Vision Pipeline
- `scripts/download_portraits.py` — Downloads & normalizes all 134 official portraits (`128×128`).
- `scripts/build_vision_index.py` — Builds a compact `477 KB` float16 multi-variant embedding index (`536` vectors, `dim=592`).
- `src/mlbb_draft/vision.py` & `src/mlbb_draft/draft_detector.py` — Multi-cue embedder, `16:9`/`19.5:9`/`20:9` ROI layouts (`6-Ban`/`10-Ban`), `DraftScreenGate`, and hysteresis `DraftLifecycleTracker`.
- `scripts/eval_vision.py` — Synthetic benchmark (`99.3%–100.0%` top-1 hero match, `100%` gate accuracy in synthetic tests).

## Phase 3 — Android App (`android/`)
- Export assets: `python3 scripts/export_android_assets.py`
- Kotlin + Jetpack Compose Material 3 app with 4 tabs: **Draft**, **My Pool**, **Meta**, and **Overlay** setup.
- Pure Kotlin scoring engine (`DraftScoringEngine.kt`) mirroring Python Phase 1 logic + daily `WorkManager` sync (`BundleSyncWorker.kt`).
- Build & test:
  ```bash
  gradle -p android testDebugUnitTest assembleDebug --no-daemon
  ```

## Phase 4 — Auto-Show/Hide Overlay & On-Device Vision
- `android/app/src/main/java/com/mlbb/draftassistant/vision/` — Pure-Kotlin `PixelImage`, `MultiCuePortraitEmbedder`, IEEE 754 `float16` `PortraitIndex`, `DraftScreenGate`, and `DraftLifecycleTracker`.
- `android/app/src/main/java/com/mlbb/draftassistant/overlay/` — Draggable translucent `DraftOverlayView` (`TYPE_APPLICATION_OVERLAY` with self-occlusion masking) + Android 14–16 compliant `DraftWatchService` (`foregroundServiceType="mediaProjection"`).

## Phase 5 — Automation, Calibration & Polish (`v1.0.0-phase5`)
- **Expanded Vision Index:** `scripts/download_alt_icons.py` pulls 134 alternate official circular icons (`804` vectors total, `930 KB` raw float16) and supports drop-in skin portraits under `data/vision/skins/<hero_id>_<skin>.png`.
- **ROI Calibrator:** Adjust slot boxes against any real phone screenshot and import the JSON straight into the app (**Overlay → Import ROI JSON**):
  ```bash
  python3 scripts/calibrate_roi.py --screenshot draft.png --format ban_10 --output roi_ban_10.json --preview preview.png
  ```
- **Automated Daily Sync:** `.github/workflows/daily_sync.yml` runs daily at `04:00 UTC`, refreshes Patch stats + hero icons + vision vectors, runs `pytest`, and publishes a `latest-data` GitHub Release.
- **Hot-Sync, Patch Alerts & Low-Power Mode:** `BundleSyncWorker` downloads both updated hero data and vision packs into `filesDir`, fires a local notification when a new patch arrives, and `SetupScreen` includes a Low-Power Mode toggle (`960px` capture, `1.5s/3.0s` polling).

## Security Hardening (`v1.0.1-hardened`)
- `android:allowBackup="false"`, `android:fullBackupContent="false"`, `android:usesCleartextTraffic="false"`, and `network_security_config.xml` (HTTPS-only).
- R8 code shrinking + resource shrinking enabled (`isDebuggable = false` in release builds).
- `BundleSyncWorker` enforces HTTPS on every redirect hop, strict byte limits (`256 KB` manifest, `16 MB` bundle/vision), mandatory SHA-256 verification, and fail-closed **ECDSA P-256** verification when `MANIFEST_PUBLIC_KEY` is pinned.
- **Optional permanent release signing (GitHub Repo → Settings → Secrets → Actions):**
  - `RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD` — keeps the same upgrade signature across every release.
  - `BUNDLE_SIGNING_KEY_PEM` + `MANIFEST_PUBLIC_KEY` — signs `manifest.json` (`manifest.json.sig`) on every daily sync and pins the matching public key inside the APK.
