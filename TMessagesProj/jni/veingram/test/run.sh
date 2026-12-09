#!/bin/sh
# Builds the plugin runtime for the host with AddressSanitizer and UBSan and runs its tests.
# Needs gcc and the quickjs submodule (git submodule update --init TMessagesProj/jni/veingram/quickjs).
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
Q="$HERE/../quickjs"
OUT="${1:-${TMPDIR:-/tmp}/vg_runtime_test}"
SAN="${SANITIZE:--fsanitize=address,undefined -fno-sanitize-recover=undefined}"
gcc -std=gnu11 -O1 -g $SAN -D_GNU_SOURCE -w \
    -I"$Q" "$HERE/../vg_runtime.c" "$HERE/vg_runtime_test.c" \
    "$Q/quickjs.c" "$Q/dtoa.c" "$Q/libregexp.c" "$Q/libunicode.c" \
    -lm -lpthread -o "$OUT"
ASAN_OPTIONS=detect_leaks=1 "$OUT"
