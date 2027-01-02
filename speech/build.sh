#!/usr/bin/env bash
# Voice network of sanoTTS for a page: voice.wasm (SIMD) and voice-relaxed.wasm (relaxed SIMD).
# usage: build.sh SANOTTS_CLONE ZIG      (sanoTTS d6268ef, zig 0.17.1: pip install ziglang)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"; mcu="$(cd "$1/mcu" && pwd)"; zig="$2"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
patch -s -o "$tmp/snt_piperlite.c" "$mcu/src/snt_piperlite.c" "$here/src/piperlite-threads.patch"
build() {
  local out="$1"; shift
  "$zig" cc -target wasm32-wasi -mexec-model=reactor -O3 -msimd128 "$@" -s -std=gnu99 -D_GNU_SOURCE \
    -I"$mcu/include" -I"$mcu/src" -I"$here/src" \
    "$mcu/src/snt_front_f32.c" "$tmp/snt_piperlite.c" "$here/src/par1.c" "$mcu/ports/wasm/snt_voice_wasm.c" \
    -Wl,--export=malloc -Wl,--export=free -Wl,--export=snt_voice_synthesize -Wl,--max-memory=536870912 -o "$here/$out"
}
build voice.wasm
build voice-relaxed.wasm -mrelaxed-simd -ffp-contract=fast
