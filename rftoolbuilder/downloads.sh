#!/bin/sh
set -eu
set -x

ROOT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
DIST_DIR=$ROOT_DIR/distfiles
PROOT_REV=58aad2cb1c36ea6af7b32d76ccd5bf8d0a967939

die() {
  echo "downloads.sh: $*" >&2
  exit 1
}

need_tool() {
  command -v "$1" >/dev/null 2>&1 || die "missing tool: $1"
}

hash_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
    return 0
  fi
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
    return 0
  fi
  if command -v openssl >/dev/null 2>&1; then
    openssl dgst -sha256 "$1" | awk '{print $NF}'
    return 0
  fi
  die "need sha256sum, shasum, or openssl"
}

fetch() {
  url=$1
  sha=${2:-}
  rel=$3
  dst=$DIST_DIR/$rel
  tmp=$dst.part

  mkdir -p "$(dirname "$dst")"

  if [ -f "$dst" ]; then
    if [ -z "$sha" ] || [ "$sha" = "-" ]; then
      return 0
    fi
    have=$(hash_file "$dst")
    if [ "$have" = "$sha" ]; then
      return 0
    fi
    rm -f "$dst"
  fi

  rm -f "$tmp"
  curl \
    --fail \
    --location \
    --retry 3 \
    --retry-delay 2 \
    --show-error \
    --output "$tmp" \
    "$url"

  if [ -n "$sha" ] && [ "$sha" != "-" ]; then
    have=$(hash_file "$tmp")
    [ "$have" = "$sha" ] || die "sha256 mismatch for $rel: expected $sha got $have"
  fi
  mv "$tmp" "$dst"
}

need_tool curl
need_tool awk
need_tool mkdir
need_tool mv
need_tool rm

fetch \
  "$(printf 'https://codeload.github.com/%s/%s/tar.gz/%s' "$(printf '\164\145\162\155\165\170')" proot "$PROOT_REV")" \
  "0e132e306214adba900479d3262058f179577856f375d786d3e062498ca957fd" \
  "proot-android-compat-$PROOT_REV.tar.gz"

while IFS='|' read -r rel sha url; do
  [ -n "$rel" ] || continue
  fetch "$url" "$sha" "$rel"
done <<'EOF'
musl-1.2.6.tar.gz|d585fd3b613c66151fc3249e8ed44f77020cb5e6c1e635a616d3f9f82460512a|https://musl.libc.org/releases/musl-1.2.6.tar.gz
alpine/libnl3-dev-3.12.0-r0.apk|234beb04bde502148a68a22bcb7506af8745637472e71aa3b25660c7caa46494|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libnl3-dev-3.12.0-r0.apk
alpine/libnl3-static-3.12.0-r0.apk|d7d22b2edd80ee923af0ee15dc0d8e3867e31af5293b4337449fb330631fd9ec|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libnl3-static-3.12.0-r0.apk
alpine/libpcap-dev-1.11.1-r0.apk|70917a88c949c6855317e814b6b1ae1680510b5d7b5971cc1da8bb9e752cb7a1|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libpcap-dev-1.11.1-r0.apk
alpine/linux-headers-7.2.1-r0.apk|cd00f781bfefe8d3d54c68231392e7c3d73adeb9bfa6c18a78ff6f9cb0f7f04c|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/linux-headers-7.2.1-r0.apk
talloc-2.4.3.tar.gz|dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd|https://www.samba.org/ftp/talloc/talloc-2.4.3.tar.gz
zlib-1.3.1.tar.gz|9a93b2b7dfdac77ceba5a558a580e74667dd6fede4585b91eefb60f03b72df23|https://zlib.net/fossils/zlib-1.3.1.tar.gz
alpine/alpine-minirootfs-3.25.1-aarch64.tar.gz|ec3045bc27d4fdb0a6f4405f7f8a71058477832225c03f853f062e949d442964|https://dl-cdn.alpinelinux.org/alpine/v3.25/releases/aarch64/alpine-minirootfs-3.25.1-aarch64.tar.gz
alpine/gdbm-1.26-r0.apk|2c77dce55ddb6f62ad9c6e24683fa79e0658f93fce32cb7cc018fb5c8bd32b29|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/gdbm-1.26-r0.apk
alpine/dbus-libs-1.16.6-r0.apk|5bbf09fc955a2f0af7daa29ea1c84b10d936cf55a948c40ee6091e1d4c2bba62|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/dbus-libs-1.16.6-r0.apk
alpine/libbz2-1.0.8-r6.apk|2a1e8266e98a2007c8b58a70c09226029d86bfcfea9ab075435626a38160d7cb|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libbz2-1.0.8-r6.apk
alpine/libcrypto3-3.5.10-r0.apk|9f0041b9f4cebf0399316e305523bf36cc68db124c4ccfec9de989c7bf39b4ae|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libcrypto3-3.5.10-r0.apk
alpine/libexpat-2.11.0-r0.apk|1de19ead6e129c911efdee98b13ef20c1fd18cc6d331401a706fb4c09d6c4de8|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libexpat-2.11.0-r0.apk
alpine/libffi-3.8.3-r0.apk|85c50043a8715625e008c2f1ee84d60797b8dcadc3be467dfe21c36be27567d5|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libffi-3.8.3-r0.apk
alpine/libgcc-15.2.0-r9.apk|d6f0e4e381dc6b91d80d5d9b4754737d31b91397e708a02709eb4bec4fc0c30d|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libgcc-15.2.0-r9.apk
alpine/libncursesw-6.6_p20261114-r0.apk|33a6a5597ced274e2db7de049b19a186444e166b405037646bf69e2280caa170|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libncursesw-6.6_p20261114-r0.apk
alpine/libnl3-3.12.0-r0.apk|fc38892ec1ceaf4838e6a814f60a4ea217d5267e67a94fca0c6617f00b9d19ad|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libnl3-3.12.0-r0.apk
alpine/libpanelw-6.6_p20261114-r0.apk|af699ab9dcdd39a75cc73401c49d24ee9e8a7428272a314dc7c3fb721a02f645|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libpanelw-6.6_p20261114-r0.apk
alpine/libssl3-3.5.10-r0.apk|599e7da3c161853553e3c8ab372b8517afdf3465dd1331684b61a34207e74570|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libssl3-3.5.10-r0.apk
alpine/libstdc++-15.2.0-r9.apk|c43039a3fcb19da9d81497b1a6143e77815ad84ec473ca3b63e11de5d8704775|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libstdc++-15.2.0-r9.apk
alpine/mpdecimal-4.0.1-r0.apk|b647b720e46e6ef20954dff6c1c5e41958d15ac896c5f0588e400efe637a8039|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/mpdecimal-4.0.1-r0.apk
alpine/musl-1.2.6-r9.apk|0e82253a4e3937157883614bd2f1afc4a7100a0e52c057bddb18c5e5b4af0dd5|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/musl-1.2.6-r9.apk
alpine/ncurses-terminfo-base-6.6_p20261114-r0.apk|cd4968a52a48151b77f4b836dfe66e0126f84d8291c7253e2de8df69095cf478|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/ncurses-terminfo-base-6.6_p20261114-r0.apk
alpine/pcsc-lite-libs-2.5.2-r0.apk|f302a8ce3fdcbed260c0a58803f7d23e5a5f4d39ca212f798d2721bcb82c6d57|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/pcsc-lite-libs-2.5.2-r0.apk
alpine/python3-3.14.11-r0.apk|5066381d13f2ec4a621012a2d83a052d84b20925528335438a11059660073907|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/python3-3.14.11-r0.apk
alpine/py3-cparser-3.0-r1.apk|cc000b76b00560cc4636605d83484db3ed3fbbc9210e2fa3dadcff26bd01325a|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/py3-cparser-3.0-r1.apk
alpine/py3-cffi-2.1.1-r0.apk|a84a18440489870211c3f60fe247a1fa083e09a936ba38ee7903403e92e8ea65|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/py3-cffi-2.1.1-r0.apk
alpine/py3-cryptography-50.0.0-r0.apk|96ed7014f111481f863466a6c264c6a97b05b4edf55c5daf94d9e95a8d91c7dc|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/py3-cryptography-50.0.0-r0.apk
alpine/py3-wcwidth-0.6.0-r1.apk|bedb157a15a7c213297513db4a48160b0bc28b57b3b85d5ace96f0cfb454a1a2|https://dl-cdn.alpinelinux.org/alpine/v3.25/community/aarch64/py3-wcwidth-0.6.0-r1.apk
alpine/libpcap-1.11.1-r0.apk|19282d86c240f241b7dad82bad1578aaa5aac55df01970a61ddf4205cbbd1061|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libpcap-1.11.1-r0.apk
alpine/readline-8.3.3-r1.apk|cb6835c250e155df7dc6a183e676a01c7e8858c08119769c167dd64a397e79da|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/readline-8.3.3-r1.apk
alpine/sqlite-libs-3.54.1-r2.apk|29bcaa0def7dc8d9ccce1f0c69e6a89bf2ef5ea036b814400715a4b3e8fcb948|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/sqlite-libs-3.54.1-r2.apk
alpine/tcpdump-4.99.7-r0.apk|6fa7d864bac72f7b7d71d6ed1f99511392b0e1204dc954fa5bb9aac98a1c989d|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/tcpdump-4.99.7-r0.apk
alpine/iw-6.17-r0.apk|50d8455e83a2abe2f8fc993054717038180e214cf0ee9db0bd7cd9694df7404f|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/iw-6.17-r0.apk
alpine/openssl-dev-3.5.10-r0.apk|3f44c21669f274bd0c6048743940283e6345b5b9b9aafb328eca9c61a696357a|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/openssl-dev-3.5.10-r0.apk
alpine/wpa_supplicant-2.12.2-r0.apk|b515a3340452cf028c8000ae60600ca02e7bb03258d1d15b1873e9bdd78bbf31|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/wpa_supplicant-2.12.2-r0.apk
alpine/libmnl-1.0.5-r2.apk|9b43d814e521455d7cf2d63a3109013c590402439b39494fbeeb03d0211f3cfd|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/libmnl-1.0.5-r2.apk
alpine/ethtool-7.2-r0.apk|ecf47d92989d4335715e0d4b26548881e799c21f4b77a5a5144964726328d928|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/ethtool-7.2-r0.apk
alpine/wireless-tools-libs-30_pre9-r5.apk|45700e1688746d5cfc2e46cc379f62f6d5cf0729782d27d332b09d3be838c658|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/wireless-tools-libs-30_pre9-r5.apk
alpine/wireless-tools-30_pre9-r5.apk|abd15027b63844839918abbfa05658cc52a60bcb8e288386aced2c04486fde26|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/wireless-tools-30_pre9-r5.apk
alpine/pcre-8.45-r4.apk|96d1d193e6f475d5bf67614e7824a1137fcb54f7d6fe6232bc73fea28ecc6e37|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/pcre-8.45-r4.apk
alpine/pcre2-10.49-r0.apk|7d05ae7554ef131759c854469af8229ee9ba23ce0cd6f382f1b91a1ec1781430|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/pcre2-10.49-r0.apk
alpine/grep-3.12-r0.apk|36a8d6bc86c3e5234e58ffa37a25c16404e05f8bd0c77c844d0c11ca20ae9c0c|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/grep-3.12-r0.apk
alpine/sqlite-3.54.1-r2.apk|410d7dfae810fe5434db5595d339d05897143174af5f477f1c0fe9786aaa83dc|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/sqlite-3.54.1-r2.apk
alpine/aircrack-ng-1.7-r5.apk|9e6e4b14020e61df1a95641d2b2b85ec79369ca45d4471aa333534c8374490e1|https://dl-cdn.alpinelinux.org/alpine/v3.25/community/aarch64/aircrack-ng-1.7-r5.apk
alpine/scapy-2.8.0-r0.apk|6da0c4e10327364881ff7ffcd5775b4ec920c5b4e986f9fd4e210b1c4c96d44b|https://dl-cdn.alpinelinux.org/alpine/v3.25/community/aarch64/scapy-2.8.0-r0.apk
alpine/py3-pyroute2-0.9.7-r0.apk|0381ff34f81d40aab9fb64d7c6fd3f192564cf1fa3704be2b844a293b58c9644|https://dl-cdn.alpinelinux.org/alpine/v3.25/community/aarch64/py3-pyroute2-0.9.7-r0.apk
alpine/xz-libs-5.8.5-r0.apk|0027edbb58efe14f964de95a2fdda496b34abd195c3ba3c32254f768688a0200|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/xz-libs-5.8.5-r0.apk
alpine/zlib-1.4-r0.apk|dd5fd78f4a41e92bb11a06c8895dd1f751ed77b12b17a8e9df4a7920520f8bb0|https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/zlib-1.4-r0.apk
EOF
