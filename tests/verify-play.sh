#!/usr/bin/env bash
# Google Play dosyasını denetler: kendini güncelleme kodu ve kısıtlı izinler yok,
# hedef API 36, 64 bit kütüphaneler 16 KB hizalı. Kullanım: verify-play.sh <apk> <aab>
set -euo pipefail
APK=$1; AAB=$2
fail() { echo "::error::Play sürümü: $1"; exit 1; }
AAPT2=$(ls "$ANDROID_HOME"/build-tools/*/aapt2 | sort -V | tail -n1)
BADGING=$("$AAPT2" dump badging "$APK")
grep -q "^targetSdkVersion:'36'" <<<"$BADGING" || fail "hedef API 36 değil"
for P in REQUEST_INSTALL_PACKAGES UPDATE_PACKAGES_WITHOUT_USER_ACTION QUERY_ALL_PACKAGES REQUEST_IGNORE_BATTERY_OPTIMIZATIONS; do
  if grep -q "android.permission.$P'" <<<"$BADGING"; then fail "$P izni kalmış"; fi
done
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
unzip -q "$AAB" -d "$TMP"
if grep -rqa "api.github.com" "$TMP/base/dex"; then fail "güncelleme denetimi kodu kalmış"; fi
for ABI in arm64-v8a armeabi-v7a x86_64; do
  for LIB in dpicore hev-socks5-tunnel wgbridge; do
    SO="$TMP/base/lib/$ABI/lib$LIB.so"
    [ -f "$SO" ] || fail "lib/$ABI/lib$LIB.so yok"
    [ "$ABI" = armeabi-v7a ] && continue
    for ALIGN in $(readelf -lW "$SO" | awk '$1=="LOAD"{print $NF}'); do
      (( ALIGN >= 16384 )) || fail "$ABI/lib$LIB.so 16 KB hizalı değil ($ALIGN)"
    done
  done
done
echo "Play sürümü denetimi geçti."
