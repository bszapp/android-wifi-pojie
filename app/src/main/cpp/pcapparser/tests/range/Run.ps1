# Run from the repository root after preparing the UI QA Kotlin compiler classpath.
param([switch]$Encrypted, [string]$Baseline)
$ErrorActionPreference = "Stop"
$prefix = 'io/github/bszapp/wifitoolbox'
$c = "contract/src/main/java/$prefix/contract/world/modules/capture"
$u = "ui/src/main/java/$prefix/ui/world/modules/capture"
$work = "$pwd/ui/build/ui-qa/pcap-range"
[void][IO.Directory]::CreateDirectory("$work/classes")
$compiler = (Get-Content ui/build/ui-qa/compiler-classpath.txt -Raw).Trim()
$stdlib = $compiler -split ';' | Where-Object { $_ -match 'kotlin-stdlib-[0-9].*jar$' } | Select-Object -First 1
$json = Get-ChildItem "$env:USERPROFILE/.gradle/caches/modules-2/files-2.1/org.json/json" -Recurse -Filter '*.jar' |
    Where-Object { $_.Name -match '^json-[0-9]+\.jar$' } | Sort-Object Name -Descending | Select-Object -First 1
Copy-Item -LiteralPath $stdlib -Destination "$work/kotlin.jar"
Copy-Item -LiteralPath $json.FullName -Destination "$work/json.jar"
# Compile the production options and health/configure methods without Android Parcelable or page models.
$options = [regex]::Match((Get-Content "$c/Data.kt" -Raw -Encoding UTF8), '(?s)data class CaptureParserOptions\(.*?\) : Parcelable \{.*?\n\}').Value.Replace(' : Parcelable','')
$queries = ((Get-Content "$c/NativePcapQueries.kt" -Encoding UTF8 -Raw) -split '    fun range\(\):')[0] -replace 'import android.app.*|import android.system.*|import android.util.Base64',''
$extra = @()
if ($Encrypted) {
    $s = "service/src/main/java/$prefix/service/world/modules/capture"
    $cp = (Get-Content ui/build/ui-qa/compile-runtime-classpath.txt -Raw).Trim()
    $coroutines = $cp -split ';' | Where-Object { $_ -match 'kotlinx-coroutines-core-jvm-[0-9].*jar$' } | Select-Object -First 1
    Copy-Item -LiteralPath $coroutines -Destination "$work/coroutines.jar"
    $queries = $queries.Replace('private fun query(', 'internal fun query(')
    & python "$PSScriptRoot/desktop_fixture.py"
    if ($LASTEXITCODE) { throw 'Desktop adapters failed' }
    Push-Location $work
    try {
        & python "$PSScriptRoot/encrypted_fixture.py"
        if ($LASTEXITCODE) { throw 'Fixture failed' }
    } finally { Pop-Location }
    $extra = @("$work/WifiConfiguration.kt","$work/SystemClock.kt","$work/Base64.kt","$work/FileFlow.kt",
        "$s/NativeCaptureSession.kt","$s/NativeCaptureQueries.kt","$PSScriptRoot/EncryptedReplay.kt")
}
[IO.File]::WriteAllText("$work/Options.kt",$queries + "}" + [char]10 + $options)
& javac -d "$work/classes" "$c/NativePcapParser.java"
if ($LASTEXITCODE) { throw 'javac failed' }
& java -cp $compiler org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -jvm-target 21 -no-stdlib -classpath "$work/classes;$stdlib;$($json.FullName);$coroutines" -d "$work/classes" "$work/Options.kt" "$c/DeferredPcapInput.kt" "$c/CaptureFrameTypes.kt" "$u/PcapInput.kt" "$PSScriptRoot/Os.kt" "$PSScriptRoot/RangeBenchmark.kt" @extra
if ($LASTEXITCODE) { throw 'Kotlin compilation failed' }
$linux = @'
set -eo pipefail
src=app/src/main/cpp/pcapparser
b=/var/tmp/wft-range-release
cmake -S $src -B $b -G Ninja -DCMAKE_BUILD_TYPE=Release | tail -3
cmake --build $b --target pcapparser -j 6 | tail -4
j=/usr/lib/jvm/java-21-openjdk-amd64/include
g++ -std=c++17 -O2 -shared -fPIC -I$j -I$j/linux -I$src/include $src/src/jni.cpp -L$b -Wl,-rpath,$b -lpcapparser -o $b/libadapter.so
cd ui/build/ui-qa/pcap-range
tmp=$(mktemp -d)
if [[ $test_mode == encrypted ]]; then
    java -Djava.io.tmpdir=$tmp --add-opens java.base/java.io=ALL-UNNAMED -cp classes:kotlin.jar:json.jar:coroutines.jar io.github.bszapp.wifitoolbox.ui.world.modules.capture.EncryptedReplayKt $b/libadapter.so
    python3 - "$tmp" <<'PY'
import json, sqlite3, sys
from pathlib import Path

for mode, first in (("file", 1), ("live", 2)):
    [database] = Path(sys.argv[1]).glob(mode + "*/capture.sqlite")
    db = sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)
    assert db.execute("PRAGMA quick_check").fetchone()[0] == "ok"
    assert db.execute("SELECT count(*) FROM packets WHERE encrypted=1 AND decoded=1").fetchone()[0] == 9600
    last = 0
    for network in (first, 3 - first):
        ap = f"02:00:00:00:01:0{network}"
        name = ("fixture-wpa", "fixture-rsn")[network-1]
        protocol = ("wpaPsk", "wpa2Psk")[network-1]
        device = db.execute("SELECT metadata FROM devices WHERE bssid=?", (ap,)).fetchone()
        assert json.loads(device[0])["protocol"] == protocol
        assert db.execute("SELECT count(*) FROM records WHERE kind='group' AND visible=1 AND bssid=?", (ap,)).fetchone()[0] == 4800
        rows = db.execute("""SELECT r.id, r.metadata, p.ts, p.bssid, p.decoded FROM records r
            JOIN packets p ON p.id=r.packet WHERE r.kind='udp' AND r.bssid=? ORDER BY r.id""", (ap,))
        stamps = set()
        for ident, metadata, timestamp, original, decoded in rows:
            data = json.loads(metadata)
            assert ident > last and original == ap and decoded == 1
            last = ident
            assert data["ssid"] == name and data["bssid"] == ap
            index = int(data["sourceAddress"].split(":")[1]) - 10000
            assert data["sourceAddress"] == f"192.0.2.{network}:{10000+index}"
            assert data["destinationAddress"] == f"198.18.{index//250}.{index%250+1}:9998"
            assert timestamp == 1700000000000000000 + (index+6)*1000000 + (network-1)*1000
            assert index not in stamps
            stamps.add(index)
        assert stamps == set(range(1,4801))
        print(mode, name, "4800 unique packet/record pairs verified")
    db.close()
PY
    exit
fi
if [[ -n "$baseline" ]]; then
    for version in before after; do
        lib="$b"
        if [[ "$version" == before ]]; then lib="$baseline"; fi
        LD_LIBRARY_PATH="$lib" java -Djava.io.tmpdir=$tmp --add-opens java.base/java.io=ALL-UNNAMED -cp classes:kotlin.jar:json.jar io.github.bszapp.wifitoolbox.ui.world.modules.capture.RangeBenchmarkKt "$lib/libadapter.so" "$version"
    done
    exit
fi
java -Djava.io.tmpdir=$tmp --add-opens java.base/java.io=ALL-UNNAMED -cp classes:kotlin.jar:json.jar io.github.bszapp.wifitoolbox.ui.world.modules.capture.RangeBenchmarkKt $b/libadapter.so
python3 - "$tmp" <<'PY'
import sys, sqlite3, pathlib
files = list(pathlib.Path(sys.argv[1]).glob('range-test*/*/capture.sqlite'))
assert len(files) == 8, files
for db in files:
    conn = sqlite3.connect(db.as_uri() + '?mode=ro', uri=True)
    small = db.parent.name.startswith("mgmt")
    expected = {"management.8": 1000, "management.1": 1000}
    if not small:
        expected.update({"control.13": 2000, "data.8": 12000, "data.0": 4000})
    observed = dict(conn.execute('SELECT subtype,count(*) FROM packets GROUP BY subtype'))
    assert expected == observed, (db, observed)
    timestamps = {row[0] for row in conn.execute('SELECT ts FROM packets')}
    assert timestamps == {1700000000000000000+i*1000000 for i in range(20000) if not small or i%20 < 2}, db
    conn.close()
print("sqlite: all 8 databases verified by subtype and timestamp")
PY
'@
if ($Baseline) {
    if ($Baseline -notmatch '^/var/tmp/wft-range-before-[a-zA-Z0-9]+$') { throw 'Invalid benchmark directory' }
    $linux = "baseline=$Baseline`n" + $linux
}
if ($Encrypted) { $linux = "test_mode=encrypted`n" + $linux }
$command = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($linux.Replace([string][char]13,'')))
& wsl.exe -d Ubuntu-24.04 -- bash -c "echo $command | base64 -d | bash"
if ($LASTEXITCODE) { throw 'Benchmark failed' }
