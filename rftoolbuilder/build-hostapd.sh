#!/bin/sh
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
STAGE=${1:?rootfs stage required}
BIN=${ANDROID_NDK_DIR:?}/toolchains/llvm/prebuilt/linux-x86_64/bin
WORK=$ROOT/build/hostapd
MUSL=$ROOT/build/pixiewps/musl
CC=$BIN/clang
BUILTINS=$(find "$BIN/../lib/clang" -name libclang_rt.builtins-aarch64-android.a | sort | head -n 1)
test -f "$BUILTINS"
test -f "$MUSL/lib/Scrt1.o"

# Build from the vendored release in a disposable build tree. Only headers
# come from development packages. Link against exactly the staged libraries.
mkdir -p "$WORK/source" "$WORK/deps" "$WORK/lib"
cp -R "$ROOT/src/hostapd/." "$WORK/source/"
for pkg in linux-headers-6.16.12-r0 libnl3-dev-3.11.0-r0 openssl-dev-3.5.10-r0; do
  tar -xzf "$ROOT/distfiles/alpine/$pkg.apk" -C "$WORK/deps" usr/include
done
for lib in nl-3.so.200 nl-genl-3.so.200 nl-route-3.so.200 crypto.so.3 ssl.so.3; do
  test -f "$STAGE/usr/lib/lib$lib"
  ln -sf "$STAGE/usr/lib/lib$lib" "$WORK/lib/lib${lib%.*}"
done
INC=$WORK/deps/usr/include
export CFLAGS="-MMD -O2 -fPIE -nostdinc -isystem $MUSL/include -isystem $INC -isystem $("$CC" -print-resource-dir)/include"
export LDFLAGS="-fuse-ld=lld -nostdlib -pie -Wl,--dynamic-linker=/lib/ld-musl-aarch64.so.1 -Wl,-z,relro,-z,now,-z,max-page-size=16384 -L$WORK/lib -L$MUSL/lib $MUSL/lib/Scrt1.o $MUSL/lib/crti.o"
export LIBS="$BUILTINS $STAGE/lib/libc.musl-aarch64.so.1 $MUSL/lib/crtn.o"
cd "$WORK/source/hostapd"
cp ../rftool.config .config
make -j"$(nproc)" CC="$CC --target=aarch64-linux-musl" LIBNL_INC="$INC/libnl3" hostapd hostapd_cli
for exe in hostapd hostapd_cli; do
  "$BIN/llvm-readelf" -h "$exe" | grep -q 'Machine:.*AArch64'
  "$BIN/llvm-strip" --strip-unneeded "$exe"
done
install -Dm755 hostapd "$STAGE/usr/sbin/hostapd"
install -Dm755 hostapd_cli "$STAGE/usr/bin/hostapd_cli"
