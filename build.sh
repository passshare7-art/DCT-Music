#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
VERSION="${DCT_VERSION:-4}"
CACHE_DIR="${DCT_DEPS_DIR:-$HOME/.cache/dct-music-deps}"
ANDROID_JAR="${ANDROID_JAR:-/opt/android-sdk/platforms/android-35/android.jar}"
D8_BIN="${D8_BIN:-/opt/android-sdk/build-tools/35.0.0/d8}"
KOTLINC_BIN="${KOTLINC_BIN:-$CACHE_DIR/kotlinc/bin/kotlinc}"
CS_CLASSES_JAR="${CS_CLASSES_JAR:-$CACHE_DIR/cloudstream_classes.jar}"

mkdir -p "$CACHE_DIR"

if [[ ! -f "$CS_CLASSES_JAR" ]]; then
  echo "Downloading CloudStream classes.jar (CSWeb TV pinned API)..."
  curl -fL --retry 3 -o "$CS_CLASSES_JAR" \
    "https://github.com/sostk/cloudstream-webos-native/releases/download/runtime-inputs-1/cloudstream_classes.jar"
fi

if [[ ! -x "$KOTLINC_BIN" ]]; then
  if command -v kotlinc >/dev/null 2>&1; then
    KOTLINC_BIN="$(command -v kotlinc)"
  else
    echo "Downloading Kotlin 2.4.0 compiler..."
    curl -fL --retry 3 -o "$CACHE_DIR/kotlin-compiler-2.4.0.zip" \
      "https://github.com/JetBrains/kotlin/releases/download/v2.4.0/kotlin-compiler-2.4.0.zip"
    unzip -q -o "$CACHE_DIR/kotlin-compiler-2.4.0.zip" -d "$CACHE_DIR"
    rm -f "$CACHE_DIR/kotlin-compiler-2.4.0.zip"
    KOTLINC_BIN="$CACHE_DIR/kotlinc/bin/kotlinc"
  fi
fi

KOTLINC_HOME="$(cd "$(dirname "$KOTLINC_BIN")/.." && pwd)"
COROUTINES_JAR="${COROUTINES_JAR:-$KOTLINC_HOME/lib/kotlinx-coroutines-core-jvm.jar}"
[[ -f "$COROUTINES_JAR" ]] || { echo "Missing kotlinx-coroutines-core-jvm.jar at $COROUTINES_JAR" >&2; exit 1; }
[[ -f "$ANDROID_JAR" ]] || { echo "Missing android.jar at $ANDROID_JAR" >&2; exit 1; }
[[ -x "$D8_BIN" ]] || { echo "Missing d8 at $D8_BIN" >&2; exit 1; }

BUILD_DIR="$ROOT/build"
CLASSES_DIR="$BUILD_DIR/classes"
DEX_DIR="$BUILD_DIR/dex"
CS3_STAGE="$BUILD_DIR/cs3"
rm -rf "$BUILD_DIR"
mkdir -p "$CLASSES_DIR" "$DEX_DIR" "$CS3_STAGE"

echo "Compiling Kotlin sources with $("$KOTLINC_BIN" -version 2>&1)..."
mapfile -t SRC_FILES < <(find "$ROOT/src/main/kotlin" -name '*.kt' | sort)
"$KOTLINC_BIN" \
  -jvm-target 1.8 \
  -no-reflect \
  -cp "$ANDROID_JAR:$CS_CLASSES_JAR:$COROUTINES_JAR" \
  -d "$CLASSES_DIR" \
  "${SRC_FILES[@]}"

echo "Converting bytecode to DEX (min-api 21)..."
"$D8_BIN" \
  --min-api 21 \
  --lib "$ANDROID_JAR" \
  --classpath "$CS_CLASSES_JAR" \
  --classpath "$COROUTINES_JAR" \
  --output "$DEX_DIR" \
  $(find "$CLASSES_DIR" -name '*.class' | sort)

cat > "$CS3_STAGE/manifest.json" <<EOF
{"requiresResources":false,"version":${VERSION},"pluginClassName":"dct.music.MusicPlugin","name":"DCTMusic"}
EOF
cp "$DEX_DIR/classes.dex" "$CS3_STAGE/classes.dex"

rm -f "$ROOT/DCTMusic.cs3"
(cd "$CS3_STAGE" && zip -q -X -9 "$ROOT/DCTMusic.cs3" manifest.json classes.dex)

FILE_SIZE=$(stat -c%s "$ROOT/DCTMusic.cs3")
FILE_HASH=$(sha256sum "$ROOT/DCTMusic.cs3" | awk '{print $1}')

python3 - "$ROOT/plugins.json" "$VERSION" "$FILE_SIZE" "$FILE_HASH" <<'PY'
import json, sys
path, version, size, sha = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4]
data = [
    {
        "name": "DCT Music",
        "internalName": "DCTMusic",
        "authors": ["DCT"],
        "version": version,
        "status": 1,
        "apiVersion": 1,
        "language": "en",
        "tvTypes": ["Others", "Music"],
        "description": "DCT Music v4: BitChord-inspired music client with YouTube Music as primary catalogue (charts, Hindi & regional music, unified search, albums, artists, playlists), independent per-user Google OAuth TV login (Liked Music, personal playlists, followed artists), BitChord/LastWave/NullBeat add-ons, QR LAN phone config, smart edition-guarded matching, real FLAC verification, and optional Archive.org/Audius fallbacks.",
        "url": "https://raw.githubusercontent.com/passshare7-art/DCT-Music/main/DCTMusic.cs3",
        "fileSize": size,
        "fileHash": f"sha256-{sha}",
        "repositoryUrl": "https://github.com/passshare7-art/DCT-Music",
    }
]
with open(path, "w", encoding="utf-8") as f:
    json.dump(data, f, indent=2)
    f.write("\n")
PY

echo "Built DCTMusic.cs3 v${VERSION} (${FILE_SIZE} bytes, sha256-${FILE_HASH})"
