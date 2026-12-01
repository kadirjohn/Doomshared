#!/usr/bin/env bash
# Doomshared — release APK derler ve SHA-256 özetiyle birlikte yolunu yazdırır.
# Kullanım: ./scripts/build-release.sh
# JAVA_HOME gerekmiyor: script Gradle 8.13 ile uyumlu JDK 17'yi otomatik bulur
# (Android Studio JBR'ı Java 25 — Gradle 8.13 bundan çöker, "25.0.4.1" hatası).
set -euo pipefail

PROJ_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK_DIR="$PROJ_ROOT/app/build/outputs/apk/release"
APK="$APK_DIR/app-release.apk"

# Gradle 8.13'ün çalıştığı JDK 17'yi bul: homebrew openjdk@17 → sistem java_home sırasıyla dene.
find_java17() {
  local candidates=(
    "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
    "/usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
  )
  for c in "${candidates[@]}"; do
    if [[ -x "$c/bin/java" ]]; then
      echo "$c"
      return 0
    fi
  done
  /usr/libexec/java_home -v 17 2>/dev/null || true
}

export JAVA_HOME="${JAVA_HOME:-$(find_java17)}"
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME:-}/bin/java" ]]; then
  echo "HATA: JDK 17 bulunamadı. 'brew install openjdk@17' ya da JAVA_HOME'u elle ayarlayın." >&2
  exit 1
fi
export PATH="$JAVA_HOME/bin:$PATH"

# Gradle: proje wrapper jar'ı yok (yalnızca properties), cache'teki 8.13 dağıtımını kullan.
GRADLE_BIN="${GRADLE_BIN:-$HOME/.gradle/wrapper/dists/gradle-8.13-bin/5xuhj0ry160q40clulazy9h7d/gradle-8.13/bin/gradle}"
if [[ ! -x "$GRADLE_BIN" ]]; then
  # Cache yoksa gradle-wrapper.properties'teki sürüme denk gelen herhangi bir dist'i ara.
  GRADLE_BIN="$(find "$HOME/.gradle/wrapper/dists" -name gradle -type f -path "*bin*" 2>/dev/null | head -1 || true)"
fi
if [[ -z "${GRADLE_BIN:-}" || ! -x "${GRADLE_BIN:-}" ]]; then
  echo "HATA: Gradle bulunamadı. GRADLE_BIN ile tam yolu verin." >&2
  exit 1
fi

echo "▸ JDK  : $("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"
echo "▸ Gradle: $GRADLE_BIN"
echo "▸ Derleniyor (release)…"
"$GRADLE_BIN" -p "$PROJ_ROOT" :app:assembleRelease

[[ -f "$APK" ]] || { echo "HATA: $APK üretilmedi." >&2; exit 1; }

SHA="$(shasum -a 256 "$APK" | awk '{print $1}')"
echo
echo "✓ APK hazır: $APK"
echo "  Boyut   : $(du -h "$APK" | awk '{print $1}')"
echo "  SHA-256 : $SHA"
