#!/usr/bin/env bash
# Doomshared — derle, kur, Vector'a modül olarak etkinleştir ve scope ayarla.
# Kullanım: ./scripts/install-module.sh [--restart-systemui]
# NOT: --restart-systemui SystemUI'yi yeniden başlatır (ekran bir an karanlıklaşır).
set -euo pipefail

PKG="dev.kc4ca.doomshared"
PROJ_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ADB="$SDK/platform-tools/adb"
GRADLE_BIN="${GRADLE_BIN:-$HOME/.gradle/wrapper/dists/gradle-8.13-bin/5xuhj0ry160q40clulazy9h7d/gradle-8.13/bin/gradle}"
CLI="/data/adb/modules/zygisk_vector/cli"

# Gradle 8.13 Java 25 ile çöker (Android Studio JBR'ı artık 25) — JDK 17'ye ihtiyaç duyar.
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME:-}/bin/java" ]]; then
  for _jdk in "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" \
              "/usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" \
              "$(/usr/libexec/java_home -v 17 2>/dev/null || true)"; do
    [[ -x "$_jdk/bin/java" ]] && export JAVA_HOME="$_jdk" && break
  done
fi

step() { printf '\n▸ %s\n' "$*"; }

step "Derleme (release)…"
"$GRADLE_BIN" -p "$PROJ_ROOT" :app:assembleRelease

APK="$PROJ_ROOT/app/build/outputs/apk/release/app-release.apk"
[[ -f "$APK" ]] || { echo "APK yok: $APK" >&2; exit 1; }

step "Cihaz kontrolü…"
"$ADB" wait-for-device
"$ADB" devices | grep -q "device$" || { echo "Cihaz bağlı değil" >&2; exit 1; }

step "Kurulum…"
"$ADB" install -r "$APK"

step "Vector: modül etkinleştir + scope…"
# Kurulum enable'ı sıfırlayabildiği için enable en son Vector işlemi.
"$ADB" shell "su 0 $CLI scope add $PKG com.android.systemui/0 com.android.intentresolver/0" || true
"$ADB" shell "su 0 $CLI modules enable $PKG"

step "Durum…"
"$ADB" shell "su 0 $CLI modules ls" | grep -E "PACKAGE|$PKG" || true
"$ADB" shell "su 0 $CLI scope ls $PKG" || true

if [[ "${1:-}" == "--restart-systemui" ]]; then
  step "SystemUI yeniden başlatılıyor (modül enjeksiyonu için)…"
  "$ADB" shell "su 0 sh -c 'killall com.android.systemui; killall com.android.intentresolver; true'"
  sleep 3
  step "Vector log (doomshared)…"
  "$ADB" shell "su 0 $CLI log cat" 2>/dev/null | grep -i doomshared | tail -20 || echo "(henüz log yok)"
else
  cat <<'EOF'

NOT: Modülün SystemUI'ye enjekte olması için SystemUI bir kez yeniden
başlamalı. Hazır olduğun da: ./scripts/install-module.sh --restart-systemui
veya elle: su 0 killall com.android.systemui
EOF
fi

printf '\n✓ Kurulum tamam\n'
