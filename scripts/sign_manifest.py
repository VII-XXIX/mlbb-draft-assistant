#!/usr/bin/env python3
"""Sign manifest.json with an ECDSA P-256 private key (OpenSSL) for Android pinning.

Outputs base64-encoded DER signature to <manifest>.sig.
Never commit your private key; store it in GitHub Actions secret BUNDLE_SIGNING_KEY_PEM.
"""

from __future__ import annotations

import argparse
import base64
from pathlib import Path
import subprocess
import tempfile


def main() -> int:
    parser = argparse.ArgumentParser(description="Sign manifest.json using ECDSA P-256 PEM private key")
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--key-pem", type=Path, required=True)
    parser.add_argument("--out", type=Path, default=None)
    args = parser.parse_args()

    out_path = args.out or Path(f"{args.manifest}.sig")
    with tempfile.NamedTemporaryFile(delete=True) as tmp_sig:
        subprocess.check_call(
            [
                "openssl", "dgst", "-sha256",
                "-sign", str(args.key_pem),
                "-out", tmp_sig.name,
                str(args.manifest),
            ]
        )
        sig_b64 = base64.b64encode(Path(tmp_sig.name).read_bytes()).decode("ascii")
    out_path.write_text(sig_b64 + "\n", encoding="utf-8")
    print(f"Signed {args.manifest} -> {out_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
