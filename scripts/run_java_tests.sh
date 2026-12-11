#!/usr/bin/env bash
# 零第三方依赖运行纯 Java 协议与安全围栏单元测试（无需 JUnit / Gradle）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="${ROOT}/android/build/java_tests"

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME}/bin/javac" ]; then
  if command -v /usr/libexec/java_home >/dev/null 2>&1; then
    JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null || /usr/libexec/java_home 2>/dev/null || true)"
  fi
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME}/bin/javac" ]; then
  for cand in /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
              /usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
              /usr/lib/jvm/temurin-17-jdk-amd64 \
              /usr/lib/jvm/java-17-openjdk-amd64; do
    if [ -x "${cand}/bin/javac" ]; then
      JAVA_HOME="${cand}"
      break
    fi
  done
fi
if [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/javac" ]; then
  export JAVA_HOME
  export PATH="${JAVA_HOME}/bin:${PATH}"
fi

rm -rf "${OUT_DIR}"
mkdir -p "${OUT_DIR}"

javac --release 11 -encoding UTF-8 -d "${OUT_DIR}" \
  "${ROOT}/android/src/io/github/a78c7/obdblackbox/ReadOnlyGuard.java" \
  "${ROOT}/android/src/io/github/a78c7/obdblackbox/ConfigValidator.java" \
  "${ROOT}/android/src/io/github/a78c7/obdblackbox/ObdProtocol.java" \
  "${ROOT}/tests/java/ObdProtocolTest.java"

java -cp "${OUT_DIR}" io.github.a78c7.obdblackbox.ObdProtocolTest
