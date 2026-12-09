#!/bin/sh
# Builds libveingram_js for the host with CMake and runs the JVM tests that need it (NativeRuntimeTest and what builds
# on it). Needs cmake, a JDK, gcc/g++, the quickjs submodule and the jars named below.
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../../../src"
BUILD="${1:-${TMPDIR:-/tmp}/vg_jni_build}"
LIBS="${GRADLE_LIB:-/opt/gradle-8.14.3/lib}"
CP="$LIBS/junit-4.13.2.jar:$LIBS/hamcrest-core-1.3.jar:$LIBS/gson-2.10.jar"

cmake -S "$HERE" -B "$BUILD/native" -DCMAKE_BUILD_TYPE=Release >/dev/null
cmake --build "$BUILD/native" -j"$(nproc)" >/dev/null

rm -rf "$BUILD/classes" && mkdir -p "$BUILD/classes"
javac -nowarn -d "$BUILD/classes" -cp "$CP" \
    $(find "$SRC/main/java/org/telegram/veingram/hooks" "$SRC/main/java/org/telegram/veingram/engine" -name '*.java' ! -name VeingramEventBridge.java) \
    "$SRC/main/java/org/telegram/veingram/core/VeingramAccess.java" \
    $(find "$SRC/test/java/org/telegram/veingram/engine" -name '*.java') 2>&1 | grep -v "Picked up" || true

TESTS="$(cd "$SRC/test/java" && find org/telegram/veingram/engine/runtime org/telegram/veingram/engine/ipc -name '*Test.java' | sed 's/\.java$//; s#/#.#g')"
java -Dveingram.jslib="$BUILD/native/libveingram_js.so" -cp "$BUILD/classes:$CP" org.junit.runner.JUnitCore $TESTS 2>&1 | grep -v "Picked up"
