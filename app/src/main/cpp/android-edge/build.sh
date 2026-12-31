#!/bin/sh
set -eu
cd "$(dirname "$0")"
cache="$1/android-edge"
output="$2"
mkdir -p "$cache" "$(dirname "$output")"
# Download into the same cache as the other native inputs. Go verifies the
# module archives against the committed go.sum even with a local proxy.
fetch() {
    test -s "$2" && return 0
    mkdir -p "$(dirname "$2")"
    if ! curl -fsSL --connect-timeout 8 --retry 1 "$1" > "$2.part"; then
        /mnt/c/Windows/System32/curl.exe -fsSL --retry 2 "$1" > "$2.part"
    fi
    mv "$2.part" "$2"
}
case "$(uname -m)" in
    x86_64)
        archive="$cache/go1.24.13.linux-amd64.tar.gz"
        fetch "https://dl.google.com/go/go1.24.13.linux-amd64.tar.gz" "$archive"
        echo "1fc94b57134d51669c72173ad5d49fd62afb0f1db9bf3f798fd98ee423f8d730  $archive" | sha256sum -c -
        export GOROOT="$cache/sdk-1.24.13/go"
        if [ ! -x "$GOROOT/bin/go" ]; then
            mkdir -p "$cache/sdk-1.24.13"
            tar -xzf "$archive" -C "$cache/sdk-1.24.13"
        fi
        export PATH="$GOROOT/bin:$PATH"
        ;;
    *) command -v go >/dev/null ;;
esac
awk '$2 ~ /^v/ {print $1 "/@v/" $2}' go.mod | while read -r dep; do
    for ext in info mod zip; do
        fetch "https://proxy.golang.org/$dep.$ext" "$cache/proxy/$dep.$ext"
    done
done
export GOPROXY="file://$cache/proxy" GOTOOLCHAIN=local GOOS=linux GOARCH=arm64 CGO_ENABLED=0
go build -mod=readonly -buildvcs=false -trimpath -ldflags="-s -w" -o "$output" .
