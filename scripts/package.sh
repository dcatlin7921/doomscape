#!/usr/bin/env bash
# Make a local test APK or stop before signing for an external signing step.
set -euo pipefail
cd -P "$(dirname "$0")/.."
root=$PWD
source_dir="$root/android/app/src/main"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
tools="$sdk/build-tools/36.0.0"
platform="$sdk/platforms/android-36/android.jar"
test -f "$platform" || { echo "Missing $platform" >&2; exit 1; }
unsigned=false
if [[ "${1:-}" == --unsigned ]]; then unsigned=true; shift; fi
if (( $# == 0 )); then set -- x86_64 arm64-v8a; fi
for abi in "$@"; do
    case "$abi" in x86_64|arm64-v8a) ;; *) echo "Unsupported ABI $abi" >&2; exit 2 ;; esac
    test -f "build/$abi/libdoomscape.so" || { echo "Run scripts/native.sh $abi first" >&2; exit 1; }
done
code=$(sed -n 's/^versionCode=//p' VERSION)
version=$(sed -n 's/^versionName=//p' VERSION)
[[ "$code" =~ ^[0-9]+$ && "$version" =~ ^[0-9]+[.][0-9]+[.][0-9]+$ ]]
if ! grep -Fq "The public Build $code source is tagged v$version." "$source_dir/assets/legal/NOTICE.txt"; then
    echo "Update the source tag in legal/NOTICE.txt to match VERSION before packaging." >&2
    exit 1
fi
umask 077
work=$(mktemp -d "$root/build/package.XXXXXXXX")
cd "$work"
mkdir classes dex lib
cc -I"$root/runtime/src" -fsyntax-only "$root/src/offsets_check.c"
cc -I"$root/runtime/src" "$root/src/gen_offsets.c" -o gen_offsets
./gen_offsets > HeaderOffsets.java
cmp HeaderOffsets.java "$source_dir/java/com/doomscape/wallpaper/HeaderOffsets.java"
javac --release 8 -cp "$platform" -d classes \
    "$source_dir"/java/com/doomscape/wallpaper/*.java "$source_dir"/java/org/libsdl/app/*.java
jar cf classes.jar -C classes .
"$tools/d8" --lib "$platform" --min-api 21 --output dex classes.jar
python3 "$root/scripts/assets.py" assets
"$tools/aapt2" compile --dir "$source_dir/res" -o resources.zip
"$tools/aapt2" link -o unsigned.apk -I "$platform" -A assets --manifest "$source_dir/AndroidManifest.xml" \
    --min-sdk-version 21 --target-sdk-version 36 --version-code "$code" --version-name "$version" resources.zip
for abi in "$@"; do
    mkdir -p "lib/$abi"
    # Keep full symbols in the build tree, outside the APK.
    strip=$(sed -n 's/^CMAKE_STRIP:FILEPATH=//p' "$root/build/$abi/CMakeCache.txt")
    "$strip" --strip-unneeded -o "lib/$abi/libdoomscape.so" "$root/build/$abi/libdoomscape.so"
done
python3 - <<'PY'
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
with ZipFile("unsigned.apk", "a", ZIP_DEFLATED) as apk:
    for dex in Path("dex").glob("*.dex"):
        apk.write(dex, dex.name)
    for so in Path("lib").glob("*/*.so"):
        # Reject stale native binaries from before the Android music libraries
        # were disabled. Their compiled-in banks are not separate WAD files.
        binary = so.read_bytes()
        if any(marker in binary for marker in (b"adl_getBankNames", b"DMX (Doom 2)", b"SNES_SPC")):
            raise ValueError(f"Unexpected music library in {so}. Rebuild with scripts/native.sh.")
        apk.write(so)
    for path in apk.namelist():
        if path.lower().endswith((".wad", ".iwad", ".pk3")) or "private-game-data" in path:
            raise ValueError("Unexpected game data in " + path)
    for asset in ("base/root.edf", "base/doom/eternity.pke", "legal/NOTICE.txt", "legal/COPYING-EE",
                  "legal/COPYING-eternity.txt", "legal/LICENSE.LGPL-2.1.txt",
                  "legal/LICENSE-libpng.txt", "legal/LICENSE-zlib.txt"):
        if not apk.getinfo("assets/" + asset).file_size:
            raise ValueError("Missing " + asset)
PY
"$tools/zipalign" -P 16 4 unsigned.apk aligned.apk
if "$unsigned"; then
    "$tools/zipalign" -c -P 16 4 aligned.apk
    echo "$work/aligned.apk"
    exit 0
fi
key="$root/build/local-debug.p12"
passfile="$root/build/local-debug.pass"
# Keep a separate test identity in the ignored build directory.
if [[ ! -e "$key" ]]; then
    if [[ ! -e "$passfile" ]]; then
        python3 -c 'import secrets; print(secrets.token_hex(24))' > "$passfile"
    fi
    keytool -genkeypair -keystore "$key" -storetype PKCS12 -storepass:file "$passfile" -alias local-test \
        -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=DoomScape Local Test" -noprompt
fi
apk="DoomScape-$version-$code-local.apk"
"$tools/apksigner" sign --ks "$key" --ks-pass "file:$passfile" --out "$apk" aligned.apk
"$tools/apksigner" verify "$apk"
"$tools/zipalign" -c -P 16 4 "$apk"
badging=$("$tools/aapt2" dump badging "$apk")
grep -F "versionCode='$code' versionName='$version'" <<<"$badging"
echo "$work/$apk"
