#!/usr/bin/env python3
"""Regenerate or check Rust third-party notices from locked Cargo registry archives."""
import argparse
import hashlib
import io
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tomllib

FIRST_PARTY_GIT_PREFIX = "git+https://github.com/solpbc/spl-rust"
TARGETS = [
    "aarch64-linux-android",
    "armv7-linux-androideabi",
    "i686-linux-android",
    "x86_64-linux-android",
    "x86_64-unknown-linux-gnu",
]
NOTICE_PREFIXES = ("LICENSE", "LICENCE", "COPYING", "COPYRIGHT", "NOTICE")


def active_packages(root: Path) -> set[tuple[str, str]]:
    active: set[tuple[str, str]] = set()
    manifest = str(root / "Cargo.toml")
    for target in TARGETS:
        proc = subprocess.run(
            [
                "cargo",
                "tree",
                "--manifest-path",
                manifest,
                "--locked",
                "--offline",
                "--target",
                target,
                "--edges=normal,build",
                "--prefix",
                "none",
                "-f",
                "{p}",
            ],
            check=True,
            capture_output=True,
            text=True,
        )
        for line in proc.stdout.splitlines():
            parts = line.split()
            if len(parts) >= 2 and parts[1].startswith("v"):
                active.add((parts[0], parts[1][1:]))
    return active


def extract_notice_blocks(tar: tarfile.TarFile, pkg_dir: str) -> list[str]:
    members = []
    for member in tar.getmembers():
        if not member.isfile():
            continue
        if not member.name.startswith(pkg_dir + "/"):
            continue
        rel = member.name[len(pkg_dir) + 1 :]
        if "/" in rel:
            continue
        upper = rel.upper()
        if any(upper.startswith(prefix) for prefix in NOTICE_PREFIXES):
            members.append(member)
    members.sort(key=lambda m: m.name)
    blocks: list[str] = []
    for member in members:
        extracted = tar.extractfile(member)
        if extracted is None:
            continue
        text = extracted.read().decode("utf-8").replace("\r\n", "\n").replace("\r", "\n").strip()
        if text:
            blocks.append(text)
    if blocks:
        return blocks

    cargo_toml_member = tar.extractfile(pkg_dir + "/Cargo.toml")
    if cargo_toml_member is not None:
        manifest = tomllib.loads(cargo_toml_member.read().decode("utf-8"))
        spdx = manifest.get("package", {}).get("license")
        if isinstance(spdx, str) and spdx.strip():
            return [f"SPDX-License-Identifier: {spdx.strip()}"]
    raise ValueError(f"No license/notice text or SPDX license field found in {pkg_dir}")


def render_notices(root: Path) -> str:
    lock_bytes = (root / "Cargo.lock").read_bytes()
    registry = Path(os.environ.get("CARGO_HOME", Path.home() / ".cargo")) / "registry/cache"
    active = active_packages(root)
    texts = [
        "Solstone mobile Rust dependencies",
        "Cargo.lock SHA-256 " + hashlib.sha256(lock_bytes).hexdigest(),
    ]
    packages = tomllib.loads(lock_bytes.decode("utf-8"))["package"]
    for package in packages:
        source = package.get("source")
        if not source:
            continue
        if source.startswith(FIRST_PARTY_GIT_PREFIX):
            continue
        if source.startswith("git+"):
            raise ValueError(f"Unexpected git source in Cargo.lock: {source}")
        key = (package["name"], package["version"])
        if key not in active:
            continue
        pkg_dir = f"{package['name']}-{package['version']}"
        candidates = sorted(registry.glob(f"*/{pkg_dir}.crate"))
        if not candidates:
            raise FileNotFoundError(
                f"Missing cached crate archive for {pkg_dir} under {registry}"
            )
        archive = candidates[0].read_bytes()
        if hashlib.sha256(archive).hexdigest() != package["checksum"]:
            raise ValueError(f"Unexpected registry archive checksum for {pkg_dir}")
        with tarfile.open(fileobj=io.BytesIO(archive)) as tar:
            blocks = extract_notice_blocks(tar, pkg_dir)
            texts.append(pkg_dir)
            texts.extend(blocks)
    return "\n\n".join(texts) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true", help="Verify RustNotices.txt is up to date")
    args = parser.parse_args()

    root = Path(__file__).resolve().parent
    rendered = render_notices(root)
    notice_path = root / "notices/RustNotices.txt"
    if args.check:
        if not notice_path.exists() or notice_path.read_bytes() != rendered.encode("utf-8"):
            print("Rust/notices/RustNotices.txt is stale; run python3 Rust/notices.py", file=sys.stderr)
            return 1
        return 0
    notice_path.parent.mkdir(exist_ok=True)
    notice_path.write_bytes(rendered.encode("utf-8"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
