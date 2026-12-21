#!/bin/bash
# Compila hev-socks5-tunnel (tun2socks, licenza MIT) per Android con l'NDK.
# Serve a "Tor da solo": porta il traffico della VPN di Android dentro Tor (proxy SOCKS locale).
# Uso: ANDROID_NDK_HOME=... bash android/tun2socks/build.sh CARTELLA_USCITA
set -euo pipefail
OUT=${1:?cartella di uscita}
VER=2.21.0
W=$(mktemp -d)
git clone -q --depth 1 --branch "$VER" --recursive --shallow-submodules https://github.com/heiher/hev-socks5-tunnel "$W/jni"
# Interfaccia JNI attesa dall'app (app.varco.vpn.TProxyService)
grep -q '"TProxyStartService", "(Ljava/lang/String;I)Z"' "$W/jni/src/hev-jni.c" || { echo "Interfaccia JNI cambiata"; exit 1; }
cd "$W"
"$ANDROID_NDK_HOME/ndk-build" NDK_PROJECT_PATH=. APP_BUILD_SCRIPT=jni/Android.mk NDK_APPLICATION_MK=jni/Application.mk \
  APP_ABI="arm64-v8a armeabi-v7a x86_64" APP_PLATFORM=android-24 \
  APP_CFLAGS="-O3 -DPKGNAME=app/varco/vpn -DCLSNAME=TProxyService" -j"$(nproc)" >/dev/null
for a in arm64-v8a armeabi-v7a x86_64; do
  mkdir -p "$OUT/$a"
  cp "libs/$a/libhev-socks5-tunnel.so" "$OUT/$a/"
done
{ echo "hev-socks5-tunnel $VER — https://github.com/heiher/hev-socks5-tunnel"; echo; cat jni/License; } > "$OUT/NOTICE-TUN2SOCKS.txt"
ls -la "$OUT"/*
