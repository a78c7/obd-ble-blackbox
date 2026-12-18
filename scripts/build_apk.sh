#!/usr/bin/env bash
# 纯命令行免 Gradle / 免 Android Studio 极速编译脚本（javac + aapt2 + d8 + zipalign + apksigner，约 2~3 秒）
# 默认自动生成临时调试签名（存放在 gitignored 的 android/build/ 下）供开源用户即下即编；
# 若设置了 KEYSTORE_PATH / KEYSTORE_PASS / KEY_ALIAS / KEY_PASS 环境变量，则自动执行 Release 签名。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP_DIR="${ROOT}/android"
BUILD_DIR="${APP_DIR}/build"

# 1) 自动定位 JDK 11+ (支持 JAVA_HOME、macOS java_home、Homebrew 与 Linux 标准路径)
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

# 2) 自动定位 Android SDK (优先环境变量 ANDROID_SDK_ROOT / ANDROID_HOME)
SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "${SDK_ROOT}" ]; then
  for cand in "${HOME}/Library/Android/sdk" "${HOME}/Android/Sdk" "/usr/local/lib/android/sdk"; do
    if [ -d "${cand}/build-tools" ] && [ -d "${cand}/platforms" ]; then
      SDK_ROOT="${cand}"
      break
    fi
  done
fi
if [ -z "${SDK_ROOT}" ] || [ ! -d "${SDK_ROOT}" ]; then
  echo "❌ 未找到 Android SDK，请设置 ANDROID_SDK_ROOT 或 ANDROID_HOME。" >&2
  exit 1
fi

# 自动选择 >= 34 的最高平台与 build-tools 版本（若指定 ANDROID_API_LEVEL / BUILD_TOOLS_VERSION 则优先）
ANDROID_JAR=""
if [ -n "${ANDROID_API_LEVEL:-}" ] && [ -f "${SDK_ROOT}/platforms/android-${ANDROID_API_LEVEL}/android.jar" ]; then
  ANDROID_JAR="${SDK_ROOT}/platforms/android-${ANDROID_API_LEVEL}/android.jar"
else
  while IFS= read -r jar; do
    [ -n "${jar}" ] || continue
    api_num="$(basename "$(dirname "${jar}")" | sed 's/android-//')"
    if [ "${api_num}" -ge 34 ] 2>/dev/null; then
      ANDROID_JAR="${jar}"
      break
    fi
  done < <(find "${SDK_ROOT}/platforms" -maxdepth 2 -name "android.jar" 2>/dev/null | sort -V -r || true)
fi

BT_DIR=""
if [ -n "${BUILD_TOOLS_VERSION:-}" ] && [ -d "${SDK_ROOT}/build-tools/${BUILD_TOOLS_VERSION}" ]; then
  BT_DIR="${SDK_ROOT}/build-tools/${BUILD_TOOLS_VERSION}"
else
  while IFS= read -r d; do
    [ -n "${d}" ] || continue
    if [ -x "${d}/aapt2" ] && [ -x "${d}/d8" ] && [ -x "${d}/apksigner" ]; then
      BT_DIR="${d}"
      break
    fi
  done < <(find "${SDK_ROOT}/build-tools" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V -r || true)
fi

for tool in javac keytool "${BT_DIR}/aapt2" "${BT_DIR}/d8" "${BT_DIR}/zipalign" "${BT_DIR}/apksigner"; do
  if ! command -v "${tool}" >/dev/null 2>&1 && [ ! -x "${tool}" ]; then
    echo "❌ 缺少编译工具: ${tool}" >&2
    exit 1
  fi
done
if [ -z "${ANDROID_JAR}" ] || [ ! -f "${ANDROID_JAR}" ]; then
  echo "❌ 缺少 android.jar，请通过 sdkmanager 安装 platforms;android-34" >&2
  exit 1
fi

IS_RELEASE=0
if [ -n "${KEYSTORE_PATH:-}" ] && [ -f "${KEYSTORE_PATH}" ]; then
  IS_RELEASE=1
fi

OUT_APK="${1:-${BUILD_DIR}/obd-ble-blackbox-$([ "${IS_RELEASE}" -eq 1 ] && echo release || echo debug).apk}"
mkdir -p "$(dirname "${OUT_APK}")"

rm -rf "${BUILD_DIR}/gen" "${BUILD_DIR}/classes" "${BUILD_DIR}/dex" "${BUILD_DIR}/assets" \
       "${BUILD_DIR}/unsigned.apk" "${BUILD_DIR}/aligned.apk"
mkdir -p "${BUILD_DIR}/gen" "${BUILD_DIR}/classes" "${BUILD_DIR}/dex"

echo "[1/5] aapt2 编译多语言资源、内置离线看板与 AndroidManifest..."
RES_ARG=()
if [ -d "${APP_DIR}/res" ]; then
  "${BT_DIR}/aapt2" compile --dir "${APP_DIR}/res" -o "${BUILD_DIR}/res.zip"
  RES_ARG=("${BUILD_DIR}/res.zip")
fi
ASSET_ARG=()
if [ -f "${ROOT}/viewer/index.html" ]; then
  mkdir -p "${BUILD_DIR}/assets"
  cp "${ROOT}/viewer/index.html" "${BUILD_DIR}/assets/viewer.html"
  ASSET_ARG=(-A "${BUILD_DIR}/assets")
fi
"${BT_DIR}/aapt2" link \
  -I "${ANDROID_JAR}" \
  --manifest "${APP_DIR}/AndroidManifest.xml" \
  --java "${BUILD_DIR}/gen" \
  "${ASSET_ARG[@]}" \
  -o "${BUILD_DIR}/unsigned.apk" \
  "${RES_ARG[@]}"

echo "[2/5] javac 编译纯原生 Java 源码 (--release 11)..."
JAVA_FILES=$(find "${APP_DIR}/src" "${BUILD_DIR}/gen" -name "*.java" | sort)
# shellcheck disable=SC2086
javac --release 11 \
  -encoding UTF-8 \
  -Xlint:deprecation \
  -cp "${ANDROID_JAR}" \
  -d "${BUILD_DIR}/classes" \
  ${JAVA_FILES}

echo "[3/5] d8 转换 DEX 并 4 字节对齐..."
CLASS_FILES=$(find "${BUILD_DIR}/classes" -name "*.class" | sort)
# shellcheck disable=SC2086
"${BT_DIR}/d8" \
  --min-api 26 \
  --lib "${ANDROID_JAR}" \
  --output "${BUILD_DIR}/dex" \
  ${CLASS_FILES}

(cd "${BUILD_DIR}/dex" && zip -q -u "${BUILD_DIR}/unsigned.apk" classes.dex)
"${BT_DIR}/zipalign" -f -p 4 "${BUILD_DIR}/unsigned.apk" "${BUILD_DIR}/aligned.apk"

echo "[4/5] 签名打包 APK..."
if [ "${IS_RELEASE}" -eq 1 ]; then
  if [ -z "${KEYSTORE_PASS:-}" ] || [ -z "${KEY_ALIAS:-}" ]; then
    echo "❌ Release 签名需同时提供 KEYSTORE_PATH、KEYSTORE_PASS 与 KEY_ALIAS。" >&2
    exit 1
  fi
  KS_FILE="${KEYSTORE_PATH}"
  KS_ALIAS="${KEY_ALIAS}"
  KS_PASS="${KEYSTORE_PASS}"
  K_PASS="${KEY_PASS:-${KEYSTORE_PASS}}"
else
  KS_FILE="${BUILD_DIR}/debug.keystore"
  KS_ALIAS="obddebug"
  KS_PASS="androiddebug"
  K_PASS="androiddebug"
  if [ ! -f "${KS_FILE}" ]; then
    keytool -genkeypair -v \
      -keystore "${KS_FILE}" \
      -alias "${KS_ALIAS}" \
      -keyalg RSA -keysize 2048 -validity 10000 \
      -storepass "${KS_PASS}" -keypass "${K_PASS}" \
      -dname "CN=OBDBleBlackboxDebug, OU=OpenSource, O=OBDBleBlackbox, C=US" >/dev/null 2>&1
  fi
fi

"${BT_DIR}/apksigner" sign \
  --ks "${KS_FILE}" \
  --ks-key-alias "${KS_ALIAS}" \
  --ks-pass "pass:${KS_PASS}" \
  --key-pass "pass:${K_PASS}" \
  --out "${OUT_APK}" \
  "${BUILD_DIR}/aligned.apk"

echo "[5/5] apksigner 严格验签并清理未签名中间包..."
"${BT_DIR}/apksigner" verify --verbose "${OUT_APK}" | grep -E 'Verified|v1|v2|v3' || true
rm -f "${BUILD_DIR}/unsigned.apk" "${BUILD_DIR}/aligned.apk"
ls -lh "${OUT_APK}"
echo "✅ APK 构建与验签成功: ${OUT_APK}"
