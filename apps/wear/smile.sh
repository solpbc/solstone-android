#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (c) 2026 sol pbc
set -eu
cd "$(dirname "$0")/../../vendor/smile"
export PATH="$HOME/.cargo/bin:$PATH"
export CARGO_TARGET_DIR="$1/../cargo"
case "$(uname -s)" in
    Linux) host=linux-x86_64 ;;
    Darwin) host=darwin-x86_64 ;;
    *) echo "Unsupported NDK host" >&2; exit 1 ;;
esac
bin="$2/toolchains/llvm/prebuilt/$host/bin"
out="$1"
build() {
    local cc="$bin/${3}30-clang"
    [[ -x "$cc" ]] || { echo "Missing NDK compiler $cc" >&2; exit 1; }
    mkdir -p "$out/$1"
    env "CARGO_TARGET_${4}_LINKER=$cc" cargo build --lib --release --locked --target "$2"
    "$cc" -Wl,--strip-all -shared -O2 -I. wear/native.c "$CARGO_TARGET_DIR/$2/release/libsmile.a" \
        -ldl -lm -llog -Wl,-z,max-page-size=16384 -o "$out/$1/libplayer.so"
}
build x86_64 x86_64-linux-android x86_64-linux-android X86_64_LINUX_ANDROID
build arm64-v8a aarch64-linux-android aarch64-linux-android AARCH64_LINUX_ANDROID
build armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi ARMV7_LINUX_ANDROIDEABI
