#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/.."
export PATH="$HOME/.cargo/bin:$PATH"
shasum -a 256 -c vendor/solstone-folder-eligibility.sha256
cmp Rust/include/folder.h vendor/solstone-folder-eligibility/ffi/folder.h
shasum -a 256 -c vendor/solstone-core-structured-exports.sha256
shasum -a 256 -c vendor/solstone-core-ogg-opus.sha256
shasum -a 256 -c vendor/solstone-core-garmin-glow.sha256
shasum -a 256 -c vendor/solstone-import-transfer.sha256
shasum -a 256 -c vendor/solstone-notice-presentation.sha256
cd Rust
lock=$(shasum -a 256 Cargo.lock)
grep -Fqx "Cargo.lock SHA-256 ${lock%% *}" notices/RustNotices.txt || {
    echo "Refresh Rust notices after changing Cargo.lock" >&2
    exit 1
}
export CARGO_TARGET_DIR="$PWD/build/cargo"
# A sync can replace sources with older files. Check their contents before
# Cargo uses timestamps, even when host tests and packaging start together.
python3 - <<'PYTHON'
import fcntl
import hashlib
import os
from pathlib import Path
import re
import subprocess

cache = Path(os.environ["CARGO_TARGET_DIR"])
cache.mkdir(parents=True, exist_ok=True)
with (cache / "mobile.lock").open("a") as lock:
    fcntl.flock(lock, fcntl.LOCK_EX)
    key = hashlib.sha256()
    sources = [Path(name) for name in ("Cargo.lock", "Cargo.toml", "rust-toolchain.toml", "bridge.c")]
    sources += sorted(Path("include").rglob("*.h"))
    sources += sorted(Path("src").rglob("*.rs"))
    sources += sorted(Path("../vendor").glob("solstone-*.sha256"))
    for path in sources:
        key.update(str(path).encode() + b"\0" + hashlib.sha256(path.read_bytes()).digest())
    stamp = cache / "mobile.inputs"
    if not stamp.exists() or stamp.read_text() != key.hexdigest():
        # Keep registry dependencies. Invalidate local crates in both profiles.
        # Include each Cargo.toml path dependency here. Inline modules build with solstone-mobile.
        clean = ["cargo", "clean", "--locked", "-p", "solstone-mobile",
                 "-p", "solstone-import-transfer", "-p", "solstone-core-structured-exports",
                 "-p", "solstone-notice-presentation", "-p", "solstone-core-ogg-opus",
                 "-p", "solstone-core-garmin-glow"]
        targets = re.search(r"targets\s*=\s*\[([^]]+)\]", Path("rust-toolchain.toml").read_text())
        for target in re.findall(r'"([^"]+)"', targets.group(1)):
            clean.extend(["--target", target])
        subprocess.run(clean, check=True)
        subprocess.run(clean + ["--release"], check=True)
        stamp.write_text(key.hexdigest())
PYTHON
case "$1" in
    test)
        cargo fmt --check
        cargo clippy --locked --all-targets -- -D warnings
        cargo test --locked
        python3 notices.py --check
        cargo deny --manifest-path Cargo.toml --locked --offline check licenses bans sources
        exit ;;
    host)
        cargo build --locked --release
        case "$(uname -s)" in
            Linux) os=linux; suffix=so ;;
            Darwin) os=darwin; suffix=dylib ;;
            *) echo "Host JNI tests require Linux or macOS" >&2; exit 1 ;;
        esac
        mkdir -p "$2"
        cc -O2 -shared -fPIC -I"$3/include" -I"$3/include/$os" bridge.c \
            "$CARGO_TARGET_DIR/release/libsolstone_mobile.a" -ldl -lpthread -lm \
            -o "$2/libsolstone_mobile.$suffix"
        exit ;;
    android)
        case "$(uname -s)" in
            Linux) host=linux-x86_64 ;;
            Darwin) host=darwin-x86_64 ;;
            *) exit 1 ;;
        esac ;;
    *) exit 1 ;;
esac
tools="$3/toolchains/llvm/prebuilt/$host/bin"
out="$2"
ndk="$3"
build() {
    local abi="$1" rust="$2" clang="$tools/${3:-$2}26-clang"
    if [[ ! -x "$clang" ]]; then
        echo "Missing $clang. Install the NDK version in platform/phone-rust/build.gradle.kts." >&2
        exit 1
    fi
    local u_target="${rust//-/_}"
    local U_TARGET
    U_TARGET="$(printf '%s' "$u_target" | tr '[:lower:]' '[:upper:]')"
    local page_flags=()
    if [[ "$abi" == "arm64-v8a" || "$abi" == "x86_64" ]]; then
        page_flags=(-Wl,-z,max-page-size=16384)
    fi
    env \
        PATH="$tools:$PATH" \
        ANDROID_NDK_HOME="$ndk" \
        "CC_${u_target}=$clang" \
        "CXX_${u_target}=${clang}++" \
        "AR_${u_target}=$tools/llvm-ar" \
        "RANLIB_${u_target}=$tools/llvm-ranlib" \
        "CARGO_TARGET_${U_TARGET}_LINKER=$clang" \
        cargo build --release --locked --target "$rust"
    mkdir -p "$out/$abi" "build/symbols/$abi"
    "$clang" -O2 -shared -fPIC bridge.c "$CARGO_TARGET_DIR/$rust/release/libsolstone_mobile.a" \
        "${page_flags[@]}" \
        -Wl,--no-undefined,--gc-sections,--version-script=export.map,-soname,libsolstone_mobile.so \
        -ldl -lm -llog -o "build/symbols/$abi/libsolstone_mobile.so"
    # The consuming application can have a different (or absent) NDK.
    "$tools/llvm-strip" --strip-unneeded "build/symbols/$abi/libsolstone_mobile.so" \
        -o "$out/$abi/libsolstone_mobile.so"
}
build arm64-v8a aarch64-linux-android
build armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi
build x86 i686-linux-android
build x86_64 x86_64-linux-android
