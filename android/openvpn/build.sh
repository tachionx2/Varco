#!/bin/bash
# Compila OpenVPN (upstream, non modificato) per Android con mbedTLS.
# Il risultato è un eseguibile separato che Varco avvia come processo: OpenVPN resta sotto la sua
# licenza GPL (il sorgente usato è indicato in NOTICE-OPENVPN.txt), il codice di Varco resta tuo.
# Uso: ANDROID_NDK_HOME=/percorso/ndk bash build.sh OUT_DIR
set -euo pipefail
OVPN_VER=2.6.12
MBED_VER=2.28.8
API=24
OUT=$(realpath -m "${1:-out}")
NDK=${ANDROID_NDK_HOME:?ANDROID_NDK_HOME non impostato}
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
WORK=$(mktemp -d)
cd "$WORK"

curl -fsSL -o ovpn.tar.gz "https://github.com/OpenVPN/openvpn/releases/download/v$OVPN_VER/openvpn-$OVPN_VER.tar.gz"
curl -fsSL -o mbed.tar.gz "https://github.com/Mbed-TLS/mbedtls/archive/refs/tags/v$MBED_VER.tar.gz"

for ABI in arm64-v8a armeabi-v7a x86_64; do
  case $ABI in
    arm64-v8a) HOST=aarch64-linux-android; CCP=aarch64-linux-android ;;
    armeabi-v7a) HOST=arm-linux-androideabi; CCP=armv7a-linux-androideabi ;;
    x86_64) HOST=x86_64-linux-android; CCP=x86_64-linux-android ;;
  esac
  PREFIX=$WORK/prefix-$ABI
  rm -rf mbed ovpn; mkdir mbed ovpn
  tar xzf mbed.tar.gz -C mbed --strip-components=1
  tar xzf ovpn.tar.gz -C ovpn --strip-components=1

  cmake -S mbed -B mbed/build -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=$ABI -DANDROID_PLATFORM=$API -DCMAKE_BUILD_TYPE=Release -DCMAKE_POLICY_VERSION_MINIMUM=3.5 -DCMAKE_INSTALL_PREFIX="$PREFIX" \
    -DENABLE_TESTING=OFF -DENABLE_PROGRAMS=OFF -DUSE_SHARED_MBEDTLS_LIBRARY=OFF -DUSE_STATIC_MBEDTLS_LIBRARY=ON >/dev/null
  cmake --build mbed/build -j"$(nproc)" --target install >/dev/null

  (
    cd ovpn
    export CC="$TC/bin/${CCP}${API}-clang" AR="$TC/bin/llvm-ar" RANLIB="$TC/bin/llvm-ranlib" STRIP="$TC/bin/llvm-strip"
    # TARGET_ANDROID: interfaccia di rete e protezione dei socket gestite dall'app (VpnService)
    export CFLAGS="-O2 -fPIE -DTARGET_ANDROID" LDFLAGS="-pie"
    # libcap-ng non esiste su Android: supero il controllo e poi tolgo la funzione da config.h
    LIBCAPNG_CFLAGS=" " LIBCAPNG_LIBS=" " \
    ./configure --host="$HOST" --with-crypto-library=mbedtls \
      MBEDTLS_CFLAGS="-I$PREFIX/include" MBEDTLS_LIBS="-L$PREFIX/lib -lmbedtls -lmbedx509 -lmbedcrypto" \
      --disable-lzo --disable-lz4 --disable-plugins --disable-plugin-auth-pam --disable-plugin-down-root \
      --disable-dco --disable-unit-tests --disable-debug --disable-pkcs11 --disable-systemd --disable-selinux \
      --disable-iproute2 >/dev/null
    sed -i '/HAVE_LIBCAPNG/d' config.h
    # su Android vale TARGET_ANDROID (come in "OpenVPN for Android"), non le parti specifiche di Linux
    sed -i '/define TARGET_LINUX/d;/ENABLE_FEATURE_TUN_PERSIST/d' config.h
    make -j"$(nproc)" >/dev/null
    grep -q "OPENTUN" src/openvpn/openvpn || { echo "supporto Android (OPENTUN) mancante" >&2; exit 1; }
    "$STRIP" src/openvpn/openvpn
  )
  mkdir -p "$OUT/$ABI"
  # nome lib*.so: Android lo estrae nella cartella delle librerie, da cui si può eseguire
  cp ovpn/src/openvpn/openvpn "$OUT/$ABI/libovpnexec.so"
  file "$OUT/$ABI/libovpnexec.so"
done

cat > "$OUT/NOTICE-OPENVPN.txt" <<EOF
Varco include OpenVPN $OVPN_VER (https://openvpn.net, licenza GPLv2) compilato senza modifiche
con mbed TLS $MBED_VER (licenza Apache 2.0), come programma separato.
Sorgenti: https://github.com/OpenVPN/openvpn/releases/tag/v$OVPN_VER
          https://github.com/Mbed-TLS/mbedtls/releases/tag/v$MBED_VER
Script di compilazione: android/openvpn/build.sh nel repository di Varco.
EOF
echo "OpenVPN $OVPN_VER pronto in $OUT"
