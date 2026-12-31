#!/bin/bash
# Проверка буфера трансляции (MirrorBuffer) на Mac, без телевизора.
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
"$JAVA_HOME/bin/javac" -encoding UTF-8 -d "$OUT" android/src/com/local/tvlauncher/MirrorBuffer.java tools/MirrorBufferTest.java
"$JAVA_HOME/bin/java" -cp "$OUT" com.local.tvlauncher.MirrorBufferTest
