#!/bin/sh
# Builds the Android arm64 aireplay-ng executable bundled as libaireplay.so.
#
# Requirements on the Linux build host: Android NDK r27c at ANDROID_NDK_DIR,
# autotools (autoconf, automake, libtool), flex, bison, pkg-config, make, curl,
# python3 and tar. Output: app/src/main/jniLibs/arm64-v8a/libaireplay.so.
set -eu

ROOT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PROJECT_DIR=$(CDPATH= cd -- "$ROOT_DIR/../.." && pwd)
NDK=${ANDROID_NDK_DIR:-/var/cache/wlantool-android/android-ndk-r27c}
TOOLCHAIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
CC=$TOOLCHAIN/aarch64-linux-android24-clang
AR=$TOOLCHAIN/llvm-ar
RANLIB=$TOOLCHAIN/llvm-ranlib
STRIP=$TOOLCHAIN/llvm-strip
READELF=$TOOLCHAIN/llvm-readelf
JOBS=${JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)}
WORK=${AIREPLAY_WORK_DIR:-$ROOT_DIR/build/aireplay-ng}
DIST=$WORK/distfiles
SRC=$WORK/src
PREFIX=$WORK/prefix
OUTPUT=${AIREPLAY_OUTPUT:-$PROJECT_DIR/app/src/main/jniLibs/arm64-v8a/libaireplay.so}

AIRCRACK_VERSION=1.7
AIRCRACK_SHA256=05a704e3c8f7792a17315080a21214a4448fd2452c1b0dd5226a3a55f90b58c3
OPENSSL_VERSION=3.5.1
OPENSSL_SHA256=529043b15cffa5f36077a4d0af83f3de399807181d607441d734196d889b641f
LIBNL_VERSION=3.12.0
LIBNL_SHA256=fc51ca7196f1a3f5fdf6ffd3864b50f4f9c02333be28be4eeca057e103c0dd18

die() {
  echo "build-aireplay.sh: $*" >&2
  exit 1
}

for tool in "$CC" "$AR" "$RANLIB" "$STRIP" "$READELF" make curl tar python3; do
  [ -x "$tool" ] || command -v "$tool" >/dev/null 2>&1 || die "missing build tool: $tool"
done
for tool in autoconf automake libtoolize flex bison; do
  command -v "$tool" >/dev/null 2>&1 || die "missing build tool: $tool"
done
[ -f "$DIST/aircrack-ng-$AIRCRACK_VERSION.tar.gz" ] || true
mkdir -p "$DIST" "$SRC" "$PREFIX"
cd "$DIST"

fetch() {
  url=$1
  file=$2
  [ -f "$file" ] || curl -fsSL --retry 3 --max-time 600 "$url" -o "$file.part"
  if [ -f "$file.part" ]; then mv "$file.part" "$file"; fi
}

fetch "https://codeload.github.com/aircrack-ng/aircrack-ng/tar.gz/refs/tags/$AIRCRACK_VERSION" "aircrack-ng-$AIRCRACK_VERSION.tar.gz"
[ "$(sha256sum "aircrack-ng-$AIRCRACK_VERSION.tar.gz" | awk '{print $1}')" = "$AIRCRACK_SHA256" ] || die "aircrack-ng source checksum mismatch"
fetch "https://github.com/openssl/openssl/releases/download/openssl-$OPENSSL_VERSION/openssl-$OPENSSL_VERSION.tar.gz" "openssl-$OPENSSL_VERSION.tar.gz"
[ "$(sha256sum "openssl-$OPENSSL_VERSION.tar.gz" | awk '{print $1}')" = "$OPENSSL_SHA256" ] || die "OpenSSL source checksum mismatch"
fetch "https://github.com/thom311/libnl/releases/download/libnl3_12_0/libnl-$LIBNL_VERSION.tar.gz" "libnl-$LIBNL_VERSION.tar.gz"
[ "$(sha256sum "libnl-$LIBNL_VERSION.tar.gz" | awk '{print $1}')" = "$LIBNL_SHA256" ] || die "libnl source checksum mismatch"

rm -rf "$SRC" "$PREFIX" "$WORK/obj" "$WORK/include" "$WORK/inc"
mkdir -p "$SRC" "$PREFIX" "$WORK/obj" "$WORK/include" "$WORK/inc"
tar -xzf "aircrack-ng-$AIRCRACK_VERSION.tar.gz" -C "$SRC" --strip-components=1
tar -xzf "openssl-$OPENSSL_VERSION.tar.gz" -C "$SRC"
tar -xzf "libnl-$LIBNL_VERSION.tar.gz" -C "$SRC"

# OpenSSL: static libcrypto only, no apps, tests, legacy provider or dynamic engines.
(
  cd "$SRC/openssl-$OPENSSL_VERSION"
  export PATH=$TOOLCHAIN:$PATH
  export ANDROID_NDK_ROOT=$NDK
  ./Configure android-arm64 no-shared no-tests \
    no-docs no-apps no-legacy no-dso -D__ANDROID_API__=24 \
    --prefix="$PREFIX" --openssldir="$PREFIX/ssl" >"$WORK/openssl-configure.log" 2>&1
  make -j"$JOBS" build_libs >"$WORK/openssl-build.log" 2>&1
  make install_sw >"$WORK/openssl-install.log" 2>&1
)

# libnl: Android bionic does not define in_addr_t; the typedef must precede
# <netinet/in.h>/<arpa/inet.h> so both the library and its headers compile.
python3 - "$SRC/libnl-$LIBNL_VERSION/include/base/nl-base-utils.h" <<'PY'
import sys
path = sys.argv[1]
text = open(path, encoding="utf-8").read()
needle = "#include <netinet/in.h>\n"
patch = ("#ifdef __ANDROID__\n#ifndef __in_addr_t_defined\n"
         "typedef uint32_t in_addr_t;\n#define __in_addr_t_defined 1\n#endif\n#endif\n") + needle
if "typedef uint32_t in_addr_t" not in text:
    if needle not in text:
        raise SystemExit("libnl header layout changed; review Android in_addr_t patch")
    text = text.replace(needle, patch, 1)
    open(path, "w", encoding="utf-8").write(text)
PY
(
  cd "$SRC/libnl-$LIBNL_VERSION"
  CC="$CC" AR="$AR" RANLIB="$RANLIB" ./configure --host=aarch64-linux-android --prefix="$PREFIX" \
    --disable-shared --enable-static --disable-cli --disable-pthreads --disable-debug --with-pic \
    >"$WORK/libnl-configure.log" 2>&1
  make -j"$JOBS" >"$WORK/libnl-build.log" 2>&1
  make install >"$WORK/libnl-install.log" 2>&1
)

AC=$SRC
# Android bionic has no iwpriv/iwconfig and spawning a shell for sysfs probes is
# wasteful. Detect mac80211 and the two legacy sysfs injection nodes directly.
python3 - "$AC/lib/osdep/linux.c" <<'PY'
import sys
path = sys.argv[1]
text = open(path, encoding="utf-8").read()
replacements = (
    ('\t/* mac80211 stack detection */\n'
     '\tmemset(strbuf, 0, sizeof(strbuf));\n'
     '\tsnprintf(strbuf,\n'
     '\t\t\t sizeof(strbuf) - 1,\n'
     '\t\t\t "ls /sys/class/net/%s/phy80211/subsystem >/dev/null 2>/dev/null",\n'
     '\t\t\t iface);\n\n'
     '\tif (system(strbuf) == 0) dev->drivertype = DT_MAC80211_RT;\n',
     '\t/* mac80211 stack detection */\n'
     '\tmemset(strbuf, 0, sizeof(strbuf));\n'
     '\tsnprintf(strbuf, sizeof(strbuf) - 1, "/sys/class/net/%s/phy80211/subsystem", iface);\n'
     '\tif (access(strbuf, F_OK) == 0) dev->drivertype = DT_MAC80211_RT;\n'),
    ('\t/* IPW2200 detection */\n'
     '\tmemset(strbuf, 0, sizeof(strbuf));\n'
     '\tsnprintf(strbuf,\n'
     '\t\t\t sizeof(strbuf) - 1,\n'
     '\t\t\t "ls /sys/class/net/%s/device/inject >/dev/null 2>/dev/null",\n'
     '\t\t\t iface);\n\n'
     '\tif (system(strbuf) == 0) dev->drivertype = DT_IPW2200;\n',
     '\t/* IPW2200 detection */\n'
     '\tmemset(strbuf, 0, sizeof(strbuf));\n'
     '\tsnprintf(strbuf, sizeof(strbuf) - 1, "/sys/class/net/%s/device/inject", iface);\n'
     '\tif (access(strbuf, F_OK) == 0) dev->drivertype = DT_IPW2200;\n'),
    ('\t/* BCM43XX detection */\n'
     '\tmemset(strbuf, 0, sizeof(strbuf));\n'
     '\tsnprintf(strbuf,\n'
     '\t\t\t sizeof(strbuf) - 1,\n'
     '\t\t\t "ls /sys/class/net/%s/device/inject_nofcs >/dev/null 2>/dev/null",\n'
     '\t\t\t iface);\n\n'
     '\tif (system(strbuf) == 0) dev->drivertype = DT_BCM43XX;\n',
     '\t/* BCM43XX detection */\n'
     '\tmemset(strbuf, 0, sizeof(strbuf));\n'
     '\tsnprintf(strbuf, sizeof(strbuf) - 1, "/sys/class/net/%s/device/inject_nofcs", iface);\n'
     '\tif (access(strbuf, F_OK) == 0) dev->drivertype = DT_BCM43XX;\n'),
)
for old, new in replacements:
    if new in text:
        continue
    if old not in text:
        raise SystemExit("aircrack-ng linux.c layout changed; review Android sysfs probe patch")
    text = text.replace(old, new, 1)
open(path, "w", encoding="utf-8").write(text)
PY
mkdir -p "$WORK/include/aircrack-ng" "$WORK/inc/radiotap"
cp -R "$AC/include/aircrack-ng/." "$WORK/include/aircrack-ng/"
sed -e 's/@_MAJ@/1/' -e 's/@_MIN@/7/' -e 's/@_SUB_MIN@/0/' -e 's/@_BETA@/0/' \
  -e 's/@_RC@/0/' -e 's/@_SCM@//' -e 's/@LT_VER@/1/' \
  "$AC/include/aircrack-ng/version.h.in" > "$WORK/include/aircrack-ng/version.h"
cp "$AC/lib/radiotap/"*.h "$WORK/inc/radiotap/"
cp "$AC/include/aircrack-ng/osdep/"*.h "$WORK/inc/"
cp "$AC/lib/osdep/"*.h "$WORK/inc/" 2>/dev/null || true
cat > "$WORK/include/config.h" <<'EOF'
#define _GNU_SOURCE 1
#define _REVISION "1.7.0"
#define CACHELINE_SIZE 64
#define CONFIG_LIBNL 1
#define CONFIG_LIBNL30 1
#define PACKAGE_VERSION "1.7.0"
EOF
# aireplay-ng needs only CRC/known_clear from crypto.c; OpenSSL supplies the
# remaining crypto symbols and Android's NDK provides no nl_langinfo(CODESET).
cat > "$WORK/android_compat.c" <<'EOF'
#include <langinfo.h>
#include <stdlib.h>
#include <aircrack-ng/support/fragments.h>
pFrag_t rFragment = NULL;
char *nl_langinfo(nl_item item) { (void)item; return "UTF-8"; }
EOF

CFLAGS="-O2 -fPIE -fno-common -D_GNU_SOURCE -D_REVISION=1.7.0 -DRADIOTAP_SUPPORT_OVERRIDES \
  -DHAVE_CONFIG_H -DCACHELINE_SIZE=64 -DCONFIG_LIBNL -DCONFIG_LIBNL30 \
  -I$WORK/include -I$WORK/inc -I$AC -I$AC/include -I$AC/lib/radiotap -I$AC/lib/osdep \
  -I$AC/lib/libac -I$PREFIX/include -I$PREFIX/include/libnl3 \
  -Wno-error=implicit-function-declaration -Wno-int-conversion -Wno-incompatible-pointer-types \
  -Wno-deprecated-declarations -Wno-macro-redefined -Wno-error=incompatible-function-pointer-types"
SOURCES="
src/aireplay-ng/aireplay-ng.c
lib/osdep/osdep.c
lib/osdep/file.c
lib/osdep/network.c
lib/osdep/linux.c
lib/osdep/linux_tap.c
lib/osdep/common.c
lib/radiotap/radiotap.c
lib/crypto/crypto.c
lib/libac/support/common.c
lib/libac/support/communications.c
lib/libac/support/fragments.c
lib/libac/support/mcs_index_rates.c
lib/libac/adt/avl_tree.c
lib/libac/adt/circular_buffer.c
lib/libac/adt/circular_queue.c
lib/libac/cpu/simd_cpuid.c
lib/libac/cpu/trampoline_stubs.c
lib/libac/cpu/cpuset_pthread.c
lib/libac/tui/console.c
lib/libac/utf8/verifyssid.c
"
for file in $SOURCES; do
  object=$WORK/obj/$(echo "$file" | tr '/' '_').o
  # shellcheck disable=SC2086
  $CC $CFLAGS -c "$AC/$file" -o "$object"
done
# shellcheck disable=SC2086
$CC $CFLAGS -c "$WORK/android_compat.c" -o "$WORK/obj/android_compat.o"

$CC -pie -Wl,-z,max-page-size=16384 -o "$WORK/aireplay-ng" "$WORK"/obj/*.o \
  "$PREFIX/lib/libnl-genl-3.a" "$PREFIX/lib/libnl-3.a" "$PREFIX/lib/libcrypto.a" \
  -lm -ldl -lz -llog
$STRIP --strip-unneeded "$WORK/aireplay-ng"
$READELF -h "$WORK/aireplay-ng" | grep -q 'Machine:.*AArch64' || die "built file is not AArch64"
if $READELF -d "$WORK/aireplay-ng" | grep -qE 'NEEDED.*(libcrypto|libnl|libpcap)'; then
  die "aireplay-ng must not depend on bundled non-system libraries"
fi
mkdir -p "$(dirname "$OUTPUT")"
install -m 755 "$WORK/aireplay-ng" "$OUTPUT"
echo "Built $OUTPUT ($(wc -c < "$OUTPUT") bytes)"
