#!/bin/bash
# Fabrique dist/PACAM-Android.apk depuis Ubuntu 24.04, sans SDK Android.
# Paquets : aapt dalvik-exchange apksigner zipalign libandroid-23-java android-framework-res default-jdk
# La clé de signature n'est jamais dans le dépôt : PACAM_KEYSTORE (défaut ~/.pacam/pacam.p12) et ~/.pacam/motdepasse
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd); B=$(mktemp -d); mkdir -p "$R/dist"
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS || true
K=${PACAM_KEYSTORE:-$HOME/.pacam/pacam.p12}; P=$(dirname "$K")/motdepasse
if [ ! -f "$K" ]; then
  mkdir -p "$(dirname "$K")"; (umask 077; head -c 24 /dev/urandom | base64 | tr -d '/+=\n' > "$P")
  keytool -genkeypair -keystore "$K" -storetype PKCS12 -storepass:file "$P" -alias pacam -keyalg RSA -keysize 2048 -validity 12000 -dname "CN=PACAM"
fi
FW=$(ls /usr/share/android-framework-res/framework-res.apk)
aapt package -f -M "$R/android/AndroidManifest.xml" -S "$R/android/res" -I "$FW" -0 arsc -J "$B" -F "$B/a.apk"
mkdir "$B/c"
javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -bootclasspath /usr/lib/android-sdk/platforms/android-23/android.jar -d "$B/c" "$R"/android/src/ci/pacam/camera/*.java "$B"/R.java
dalvik-exchange --dex --min-sdk-version=26 --output="$B/classes.dex" "$B/c"
(cd "$B" && aapt add a.apk classes.dex >/dev/null)
zipalign -f 4 "$B/a.apk" "$B/b.apk"
apksigner sign --ks "$K" --ks-pass "file:$P" --ks-key-alias pacam --min-sdk-version 26 --out "$R/dist/PACAM-Android.apk" "$B/b.apk"
rm -f "$R/dist/PACAM-Android.apk.idsig"
apksigner verify --print-certs "$R/dist/PACAM-Android.apk" | head -2
ls -la "$R/dist/PACAM-Android.apk"
