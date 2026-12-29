# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (c) 2026 sol pbc

import argparse
import hashlib
import json
import subprocess
import sys
from pathlib import Path
from zipfile import ZipFile


CONTRACTS = ("host-contract", "import-host-contract", "export-host-contract",
             "tile-host-contract", "back-host-contract")


def verify_pin(provenance_path: Path, asset: Path) -> bool:
    label = f"journal web host contract pin ({asset.name})"
    try:
        provenance = json.loads(provenance_path.read_text(encoding="utf-8"))
        repository = provenance["repository"]
        commit = provenance["commit"]
        contract_path = provenance["path"]
        expected_digest = provenance["sha256"]
        vendored = asset.read_bytes()
    except Exception as error:
        print(f"{label}: cannot read inputs: {error}", file=sys.stderr)
        return False

    actual_digest = hashlib.sha256(vendored).hexdigest()
    if actual_digest != expected_digest:
        print(f"{label}: vendored digest differs from provenance", file=sys.stderr)
        return False

    endpoint = f"repos/{repository}/contents/{contract_path}?ref={commit}"
    try:
        fetched = subprocess.run(
            ["gh", "api", "-H", "Accept: application/vnd.github.raw", endpoint],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        ).stdout
    except Exception as error:
        print(f"{label}: fetch failed: {error}", file=sys.stderr)
        return False

    if fetched != vendored:
        print(f"{label}: fetched bytes differ from vendored asset", file=sys.stderr)
        return False
    return True


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", type=Path, help="compare packaged assets with local files")
    args = parser.parse_args()
    phone = Path(__file__).resolve().parents[2] / "apps/phone"
    assets = {name: Path(f"assets/journal-web-host/{name}.json") for name in CONTRACTS}
    source = phone / "src/main"
    if args.apk:
        with ZipFile(args.apk) as apk:
            for path in assets.values():
                expected = (source / path).read_bytes()
                try:
                    actual = apk.read(path.as_posix())
                except KeyError:
                    sys.exit(f"missing journal web host contract asset {path} in {args.apk}")
                if actual != expected:
                    sys.exit(f"journal web host contract asset mismatch ({path}) in {args.apk}")
        return 0

    results = [verify_pin(phone / f"{name}.provenance.json", source / path)
               for name, path in assets.items()]
    return 0 if all(results) else 1


if __name__ == "__main__":
    raise SystemExit(main())
