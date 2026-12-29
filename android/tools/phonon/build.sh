#!/bin/sh
# Builds libphonon.so for arm64 into android/libs/phonon. Needs Rust with the
# aarch64-linux-android target, cargo-ndk, and ANDROID_NDK_HOME.
# No target-cpu: the engine looks for the phone's dot product instructions itself,
# so one library runs on every arm64 phone.
set -e
cd "$(dirname "$0")"
RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,--gc-sections" \
    cargo ndk -t arm64-v8a -P 26 build --release --locked
out="${CARGO_TARGET_DIR:-target}/aarch64-linux-android/release/libphonon.so"
mkdir -p ../../libs/phonon/arm64-v8a
cp "$out" ../../libs/phonon/arm64-v8a/libphonon.so
ls -l ../../libs/phonon/arm64-v8a/libphonon.so
