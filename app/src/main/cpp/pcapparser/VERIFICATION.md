# Native Parser Verification

## 普通离线 PCAP 性能与功能复核

### 最终代码的 WSL 验证

在 WSL 的 Linux 文件系统中，使用同一份 64 台设备、6,144 帧的明文 UDP 会话数据库副本交替测量。
两版各测三轮，表中为各轮 P95 的中位数。每轮每个搜索词查 20 次，按 ID 查页测 100 次。
计时包含 Python 调用 C 接口和 JSON 编解码。两版分别为增加搜索缓存前和本次最终代码。

| 查询 | 优化前 | 优化后 | 核对内容 |
| --- | ---: | ---: | --- |
| `payload` | 120.94 ms | 2.20 ms | 48 条命中 |
| `block-1` | 52.95 ms | 3.11 ms | 1 条命中 |
| `noSuchFixtureWord` | 1.71 ms | 1.38 ms | 0 条命中 |
| `communicationRecords` | 0.60 ms | 0.47 ms | 20 条记录的顺序和内容 |

批量查询在单次请求内复用正文全文索引的命中结果，前 8 个词各有一个覆盖 8,192 个文本块 ID 的位图。
位图合计最多 8 KiB，窗口以外的命中和其余词继续通过索引核对。单条查询直接查索引。
条目上限仍为每次最多扫描 512 条记录、返回 100 个命中。测试也核对了大小写、带引号的词、多词组合、重复和缺失的 ID。

- `pcapparser_queries`、`pcapparser_malformed` 和 `pcapparser_quota` 三组通过。
  20,000 条记录覆盖分页、跨块词、窗口两侧命中、第九个关键词、身份更新及滚动空洞。异常输入共 5,000 帧。
  配额测试用等长占位数据核对四级淘汰顺序、同级先淘汰旧包、事务回滚和容量动态变化。
- `tcp_binary_parity.py` 与旧 Python 对照通过。144 帧包含二进制 TCP 上行 79,875 字节、下行 73,476 字节，
  两种分页长度均逐字节一致。5 条 DHCP 对应 4 个阶段，部分清理后仅保留这 5 帧且通信列表为空。另有 7 条数据报通过。
  `http_text_parity.py` 的 3,023 帧、167 条 HTTP 与旧 Python 一致，覆盖跨段字符、非法字节和压缩正文。
- 64 台设备样本与最初基线逐项核对了 64 条记录、12,288 个通道数据块、6,144 段文本、128 组通道计数、
  64 组设备计数、2 个接入点和 64 台设备。两版导出的 PCAP 文件逐字节相同，并逐帧核对了输入数据和时间戳单位换算。
- `pcapparser_cli --stdio` 重开了下表五个会话。导出字节计数、搜索命中数及游标一致，数据库完整，外键违规、丢弃和容量受限跳过均为 0。
  预算为 0 时按运行环境动态决定容量。工作预算限制缓存，进程 RSS 还包括运行库和测试程序。

| 设备数 | 磁盘 / 工作预算 (MiB) | 保留帧 | 滚动淘汰帧 |
| ---: | ---: | ---: | ---: |
| 64 | 256 / 32 | 6,144 | 0 |
| 1 | 256 / 32 | 6,144 | 0 |
| 512 | 32 / 32 | 1,712 | 4,432 |
| 64 | 8 / 8 | 393 | 5,751 |
| 64 | 0 / 0 | 6,144 | 0 |

### 复现普通明文样本

从项目根目录运行，`B` 指向 WSL 原生 Release 构建目录。每次导入使用新目录，保持 Python 断言开启。

```bash
P=app/src/main/cpp/pcapparser
T=$(mktemp -d /var/tmp/pcap-plain.XXXXXX)
python3 "$P/tests/stress_test.py" generate "$T/udp" --bytes 6660096 --payload-bytes 1024 --devices 64 --seed 20261225
python3 "$P/tests/plaintext_benchmark.py" "$B/libpcapparser.so" "$T/udp" "$T/run01" --disk-mib 256 --memory-mib 32 --poll-ms 60 --queries 100 --search-queries 20
ctest --test-dir "$B" -R 'pcapparser_(queries|malformed|quota)$' --output-on-failure
```

`--search-queries` 指定每个词的测量次数，默认为 0。脚本通过独立的 `records` 查询核对首个搜索页的 ID 和版本，
同时检查会话配额、保留的原始通道和 PCAP。对照测试复用相同数据的独立副本，轮换运行顺序。

### 此前的导入和 Android 测量

以下数据测于最后一次搜索优化之前。使用相同的 64 台设备样本，磁盘 256 MiB、工作预算 32 MiB，导入期间每 60 ms 轮询一次。
WSL 三轮中位吞吐从 1,134 升至 3,034 帧/秒，空闲 `health` 的 P95 中位数从 11.46 降至 0.094 ms。
会话磁盘占用从 97,427,456 降至 57,360,384 字节。导入批处理与读取快照未改变 SQLite 同步设置。

API 35 实机在 ADB shell 通过 `app_process` 运行自建 DEX，三轮中位吞吐从 486 升至 1,399 帧/秒。
当时按 ID 取 20 条的 P95 中位数为 1.01 ms，仍高于初始基线的 0.64 ms。原字节、PCAP 和服务桥接检查通过。
该版 arm64-v8a 库的 226 个强导入符号均能在 API 24 系统库中找到，有 11 个 JNI 入口，ELF 加载段按 16 KiB 对齐。
最终搜索改动仅在 WSL 运行回归，未重测 Android，未构建或安装 APK。

文本快路径按目标使用 AArch64 NEON 或 x86 SSE2，保留标量处理。早期三轮导入试验中，WSL 通用版与仅对文本代码使用
`-march=native -mtune=native` 的版本分别为 2,569 和 2,205 帧/秒。实机通用版、`-mtune=cortex-a78` 试验版和
关闭手写向量扫描的对照版分别为 936、980、979 帧/秒。未观察到稳定的设备专用收益，项目保持通用构建配置。

## 原生录制和抓包解析页联调

以下为离线性能调整前的应用接入回归。旧Python仅在测试进程内替换编码函数，使用占位文本，
未改动原脚本。比较覆盖记录类型、地址、方向、字节数和指定通道的原始内容，不比较提示时间。

### WSL

| 检查 | 结果 |
| --- | --- |
| CTest | 核心、查询、状态、异常输入、配额共5组全部通过 |
| 指定真实PCAP | 32,176帧，延后提供已知凭据后从1条变为258条。与Python同为10条ARP、4条DHCP、55条DNS、75条HTTPS、109条TCP、4条其他、1条展示记录 |
| 原始数据 | 89条有负载的TCP或TLS流及55条DNS的原始通道逐字节相同。原生版还保留ARP、其他和DHCP的原始负载 |
| 二进制TCP和DHCP | 144帧，重排、重传和序号回绕。上行79,875字节，下行73,476字节，分别以65,536和8,191字节分页核对。5条DHCP按4个阶段展示，其中请求重复一次 |
| 其他数据报 | 7条记录，覆盖普通67和68端口流量、BOOTP、缺少消息类型的DHCP、IPv4和无线分片、ICMPv4和ICMPv6填充。清理后保留相应DHCP分片 |
| HTTP和QUIC | 3,023帧生成167条HTTP，覆盖拆分字符、多种字符集、非法字节、压缩和回退。QUIC v1及v2共16例通过 |
| 已知凭据和设备元数据 | 161帧的17种协议或状态场景通过。独立元数据样本17帧，4个接入点、5台设备 |
| 随机通信 | 种子2026122501，无轮换时双方同为972条。含两轮更新的3,664帧样本在预先和延后提供凭据时均得1,032条普通记录和108条提示。Python得到732条，原生多出的408条符合生成器预期，未遗漏Python记录 |
| 32MiB磁盘和16MiB工作预算 | 追加64MiB负载后累计7,746帧，淘汰7,031帧，保留715帧，丢弃0帧。握手、SSID、DHCP分别保留480、16、36帧。结束时会话占用19,865,600字节 |
| 8MiB磁盘和8MiB工作预算 | 6,064帧，滚动淘汰4,043帧，丢弃0帧，采样占用峰值4,820,992字节。发生42次容量受限的分析跳过，结束时仍保留且有已知上下文的未解析包为0 |
| 清理与恢复 | 在两档压力库副本上分别执行两种清理并重开。部分清理后分别保留532帧和796帧，两种清理的通信记录数都归零，完整性检查通过且外键违规为0。中断恢复保留256个已提交包并回滚1个未提交包，中断的补解析恢复至1,140条 |

复核入口包括`tests/python_baseline.py`、`tests/native_reference.py`、`tests/tcp_binary_parity.py`、
`tests/http_text_parity.py`、`tests/quic_parity.py`、`tests/metadata_parity.py`和
`tests/known_decryption_parity.py`。随机环境由`tests/random_environment.py`生成，
使用`tests/random_verify.py`、`tests/stress_test.py`、`tests/capacity_test.py`及
`tests/recovery_test.py`检查。各次测试使用独立目录。

在WSL直接调用界面模块编译后的文本拼接函数，验证跨页中文、缺页和空窗口。
调用应用缓存编译后的预览检测代码，2至4字节UTF-8字符在各处分割与截断的42组检查均通过。

### Android

- 项目当前目标为arm64-v8a，原生平台为android-24。检查8,453,912字节的共享库，
  226个强导入符号均可由API24的系统库提供，包含11个JNI入口，ELF加载段按16KiB对齐。
  服务、契约和界面模块离线编译通过。
- 先在WSL完成上述检查，再通过ADB shell在API35设备的临时目录使用自建DEX。
  使用`CLASSPATH=parser-test.zip app_process /system/bin`启动
  `NativeParserShellTest`和`NativeCaptureBridgeShellTest`，输入均为生成样本。
  未安装或更新应用，未操作图形界面。
- 生产录制器在停止输入后完成补解析，得到1,032条普通记录和108条带时间的提示。
  验证了服务契约、分页、变更、搜索、缓存和清理。整份PCAP的144帧一致，部分清理后仅留下5帧DHCP，
  在解析页不可见。清理期间并发提交的144帧均被接收。应用缓存保存的两个方向二进制文件逐字节一致。
- 独立执行同一共享库导入144帧产生6条记录，无丢弃或待处理任务。以`--stdio`重开后，
  记录范围为1到6，数据库完整且无外键违规。另一个10帧数据报样本导入得到7条记录，重开后完整性正常。
  另经JNI验证了16条QUIC、随机通信、17种已知凭据场景及元数据。
- 首次新增预览验证时，API35在第65,536字节恰好截断多字节字符的样本上未报告错误。
  补齐解码器结束和缓冲检查后，1,617,895字节的测试DEX通过跨页中文、后页非法字节、残缺末尾及原始文件导出检查。

### 覆盖边界

仅在API35实机运行，API24符号和16KiB对齐为静态检查，未在每个Android版本或不同页大小的设备上逐一运行。
此次未打包整套APK，也未核验图形界面的实际呈现。内存预算控制工作缓存，进程RSS还包含运行库等开销。
固定容量下可能出现`analysisCapacitySkips`，计数可从`health`读取。分片TKIP等未支持情形见[说明](README.md)。

## 历史测量（2026-12-23至2026-12-24）

以下数据保留原构建及测试条件。旧接入状态、计数和覆盖范围仅适用于对应历史版本。

### Ordinary Query Bridge and Refreshes

Current artifact: `build/pcapparser-test/android-20261224-02/libpcapparser.so`
(7,827,712 bytes), with `build/pcapparser-test/dex-20261223-09/parser-test.zip`
(1,116,970 bytes). The DEX includes the production JNI wrapper,
`NativeCaptureQueries`, contract models and `MonitorCommunicationIndex`.
No APK is installed and no graphical interface is operated.

The native ordinary bridge provides bounded explicit-ID pages, range metadata,
search pages, update cursors and validated device/session detail requests.
Missing requested IDs remain in `processedIds`, allowing the app index to remove
rolled-out rows and their filter/search entries. AP/device pages are converted
only when requested; the service adapter does not hold a cumulative mirror.

Late identity and content-removal updates use persistent refresh jobs. A batch
processes at most 100 records and yields after roughly 12 ms. An indexed
`bssid,id` range prevents each AP job from repeatedly scanning its whole history.
Record revisions, FTS documents and notifications are refreshed together.
`health` reports `metadataPending` and `metadataError`.

`recordUpdates` coalesces repeated ordinary IDs in the retained change window,
orders them by their last event and emits at most 100 distinct IDs. The final
page advances past unrelated entity events. Tests cover dense entity traffic,
120 repeated changes to one record, 120 unique updates split into 100/20 pages,
lost windows, interior removal tombstones, stale sessions, 20,000 searchable
records, 450 late-named records, bounded refresh batches and restart completion.
Final relinked host CTest: 5/5 passed in 66.29 seconds.

API 35 shell `app_process` on the current artifact passes in 954 ms: seven
ordinary records, four APs and five devices. Checks include Parcel round trips,
real Android SQLite mirror deletion, search, detail ownership, stale sessions,
and an ordinary record receiving SSID/name notifications after capture without
another communication packet. The standalone entry point reopens that JNI
session, serves ordinary ID pages, retains dynamic quota mode and passes
integrity/foreign keys.

The following parsing measurements use the preceding `android-20261224-01`
artifact and matching indexed-refresh host build. The current artifact changes
only ordinary update-feed batching relative to that build.

| Reference fixture / credential timing | Input and ready | Later replay | Peak RSS |
| --- | ---: | ---: | ---: |
| Existing Python, credential before input | 49.498 s | included | 65,912 KiB |
| Native, credential before input | 16.667 s | none | 42,184 KiB |
| Native, credential after input | 6.050 s | 17.754 s | 50,820 KiB |

These host runs were sequential. The preloaded-credential native run is about
2.97 times faster for this fixture; the delayed run is a different scenario.
Both native runs and the Python baseline agree on 257 ordinary kind counts and
directional byte totals: ARP 10/280, DHCP 4/1,284, DNS 55/4,332, HTTPS 75/761,955,
other 4/64 and TCP 109/14. This is aggregate agreement, not a comparison of
every ordinary field or every retained content channel.

The API 35 reference DEX run passes with 32,176 packets and 257 ordinary records:
49,144 ms, 399 observed intermediate import states, mean query 10.263 ms,
maximum 140.529 ms, no drops/evictions/capacity skips. Its frequent polling is
included in elapsed time. The dynamic-space DEX fixture passes in 283 ms;
allocating an external 16 MiB file reduces the ceiling from 33,303,404,544 to
33,286,602,752 bytes, and truncation restores it to 33,303,400,448 bytes.

The indexed-refresh host build passes the 6,064-packet generated connection-change
fixture with all 1,668 manifest records: input 7.783 s, delayed replay 2.047 s,
peak RSS 38,388 KiB, no drops/evictions/capacity skips, body checks and reopen.
The immediately preceding refresh build also passes an 8 MiB rolling fixture:
2,371 retained packets, 3,693 evicted, no drops, 528 retained ordinary records,
4,833,280 accounted bytes, zero analysis-capacity skips and no retained known-
context packet left undecoded. That rolling run takes 18.556 s with maximum
query 94.055 ms; it predates only the extra AP-range index and update batching.
Passive metadata still agrees with Python for all 17 fixture packets, four APs
and five devices.

These tests do not switch `WorldCaptureRecorder` to native. Its clear/export
lifecycle and the app's full-channel detail prefetch still require integration.
The typed adapter currently handles ordinary records only, with no HC call path.

### Dynamic Available-Space Policy

The confirmed production ceiling is accounted session file bytes plus currently
available space on the recording filesystem. A zero disk budget selects this
mode through the C ABI, JNI and standalone entry point. `statvfs` is reread on
file growth and budget queries; recording admission and SQLite page limits
follow changes without reopening. Fixed positive quotas remain available for
explicit callers and bounded tests. `health` exposes `diskLimitDynamic`.

Dynamic sessions select `PERSIST` before any initialization pragma that may
write the database. The allocated rollback journal counts toward session usage
and survives normal close/reopen for reuse. Failed writes restore accounting
from the actual file size. A failed available-space lookup reports an error;
it cannot turn the quota into an unlimited allowance. The filesystem can still
become full if another process allocates space between checking and writing.
Persistent journals do not preallocate every possible future transaction need.

`pcapparser_quota` tests changing simulated external allocations, own-file
growth, zero free space, rejected growth, allowed overwrites/shrinks, lookup
failure/recovery, reduced-capacity rolling of older ordinary packets, expanded
capacity, fixed-limit isolation, real `statvfs` readings and persistent-journal
reopening. These tests allocate only bounded fixture files, not a full host
partition. Final CTest: 5/5 passed in 55.82 seconds.

Earlier quota artifact: `build/pcapparser-test/android-20261223-10/libpcapparser.so`
(7,793,416 bytes); DEX `build/pcapparser-test/dex-20261223-07/parser-test.zip`
(12,518 bytes). API 24 arm64 build passes. API 35 shell `app_process` results:

- Dynamic-space fixture: passed in 223 ms, maximum query 1.409 ms. A bounded
  16 MiB file outside the session reduced its live limit from 33,114,611,712
  to 33,097,809,920 bytes. Truncating that external fixture restored the live
  limit to 33,114,607,616 bytes. Each health check separately verifies that
  limit minus session usage agrees with current Android `StatFs` readings.
- The same session imports 17 packets into four APs and seven ordinary records,
  with no drops, evictions or capacity skips. Integrity and reopen pass.
- Fixed-limit passive-metadata mode agrees with the existing Python expectation
  snapshot for 17 packets, four APs and five devices: 186 ms, 17 queries,
  maximum query 1.273 ms.
- Standalone `--stdio` with disk budget zero reopens the JNI-created dynamic
  session, retains its 499,712 accounted bytes including journal, reports all
  seven ordinary records, passes integrity/foreign keys, and closes normally.

The external fixture is retained at zero length. No APK was installed, no
graphical interface was operated, and the device partition was not filled.
These checks cover the new quota path, not a new full-reference or multi-GiB
performance run. This run preceded the production service cutover.

### Latest Parity Repairs

`tests/known_decryption_parity.py` generates one 161-packet offline fixture and
feeds it to the existing Python parser and native library using fixed, explicitly
known test credentials. All 17 device protocol/status cases agree; both produce
10 DNS and 18 DHCP ordinary records. Coverage includes:

- WPA2 CCMP/GCMP and PSK-SHA256 with CCMP/GCMP.
- SAE/OWE `secure`, enterprise `unsupported`, GCMP256/CCMP256 `unsupported`,
  PSK-SHA256/TKIP `unsupported`, explicit `noPassword`, and password mismatch.
- `protocolUnknown` after a failed known-credential check with no selected
  M2 AKM; it is not projected into an initial incomplete state.
- Partial exchanges and an invalid M3 remaining incomplete; a new partial
  candidate preserving a previous ready connection and its usable traffic.
- M3 GTK data, separate group-key exchanges, repeated rotations of one GTK
  index and late-credential replay of packets from every retained generation.
- WPA RC4 group-key data, WPA TKIP unicast/group traffic, and rejection of
  an invalid Michael value despite a matching CRC. Invalid GTK updates do
  not replace a usable key.

`pcapparser_states` additionally checks credential lookup failures, explicit
empty results, invalidation epochs, stale replies and reopen/retry behavior.
Display-only tests cover ordered stages, M2 retry failure, router rejection,
partial attempts, ten-second capture-time expiration, SSID/security backfill
from a frame without a unicast BSSID, pagination and reopening. The tests assert
that no MIC, nonce, EAPOL body, HC text or packet-export field is returned.

Before the dynamic-space changes, host CTest passed 4/4 tests in 36.64 seconds. This includes the
existing 5,000 malformed inputs and a 20,000-record query fixture. Record pages
can omit counts with `includeCount:false`; supplied filters use bound indexed
conditions instead of optional-OR expressions. These finite tests do not prove
full cipher coverage or elimination of the previously observed latency tail.

The 107-case HTTP text comparison also passes with 2,285 packets: split and
invalid UTF-8, Latin-1 variants, unknown charset fallback, gzip/deflate and
unrecognized content-encoding text fallback agree with Python. Other character
encodings remain outside this coverage.

With display metadata enabled, the reference still produces 257 ordinary
records, with no eviction/drop/capacity skip: input 8.014 seconds, replay
13.905 seconds, peak RSS 49,740 KiB. This host measurement overlapped other
tests and preceded the final internal status-projection marker.

The updated 8 MiB rolling check passes: 6,064 input packets, 2,372 retained,
3,692 evicted, no drops, 530 retained ordinary records, 4,841,472 accounted
bytes, and 15 explicit capacity skips. All retained packets with prepared
known contexts finish decoding. Query maximum was 40.536 ms; elapsed was
15.619 seconds. Reopen, integrity and foreign keys pass. Interrupted replay
also recovers all 1,668 expected ordinary records; 256 committed packets
survive a killed process and one uncommitted packet rolls back. These two
checks preceded only the final internal status-projection marker.

Earlier parity artifact: `build/pcapparser-test/android-20261223-07/libpcapparser.so`
(7,785,168 bytes), DEX `build/pcapparser-test/dex-20261223-06/parser-test.zip`.
API 24 arm64 build and 16 KiB ELF LOAD alignment pass. On the API 35 device:

| Shell DEX fixture | Result | Elapsed | Max query |
| --- | --- | ---: | ---: |
| Known-credential/status/display | 161 packets, 17 cases, 28 ordinary records | 664 ms | 50.359 ms |
| Reference | 32,176 packets, 257 ordinary records | 27,754 ms | 87.929 ms |

The final known-credential mode checks JNI credential result/failure/invalidation
calls, epoch rejection, pure display metadata pagination and device counts.
The reference observes intermediate input progress 309 times, mean query
8.411 ms, no drops/evictions/capacity skips. Standalone `--stdio` reopens its
JNI-created database, pages display metadata, passes integrity and closes
normally. No APK installation or graphical interaction is involved.

Earlier tables below are retained as historical measurements, not timing
claims for the final artifact. API 24/16 KiB runtime devices remain untested.

The subsequent pre-dynamic-quota artifact `android-20261223-08` also passes the
6,064-packet connection-change DEX fixture with 1,668 ordinary records:
21,340 ms, 931 intermediate input queries, mean query 8.992 ms and maximum
86.838 ms. It reports no drops, evictions or analysis-capacity skips.

### WSL Reference Capture

Environment: Ubuntu 24.04, GCC 13, Release build. Supplied capture:
32,176 packets, 15,453,123 captured bytes, 26 access points.

| Implementation / credential timing | Input time | Historical replay | Peak RSS |
| --- | ---: | ---: | ---: |
| Existing Python, credential supplied before input | 46.218 s | included | 81,624 KiB |
| Native, credential supplied after input, run 08, before archived contexts | 6.505 s | 13.473 s | 49,220 KiB |
| Native, credential supplied after input, run 10, archived contexts and async preparation | 5.790 s | 12.158 s | 49,624 KiB |
| Native, credential supplied after input, run 12, passive metadata and atomic credential updates | 6.545 s | 11.481 s | 49,860 KiB |

Both produce these ordinary communication counts and byte totals:

| Kind | Records | Upload plus download bytes |
| --- | ---: | ---: |
| ARP | 10 | 280 |
| DHCP | 4 | 1,284 |
| DNS | 55 | 4,332 |
| HTTPS | 75 | 761,955 |
| TCP | 109 | 14 |
| Other | 4 | 64 |

Native ordinary total: 257. Python additionally produces one handshake display
record. Repeating the same credential does not duplicate communication records
or raw packet counters. Committed state survives reopening.

### Generated Environments

`tests/random_environment.py` writes deterministic local PCAP files. It does
not transmit packets. Networks include open, pre-known, delayed and unknown
credentials, visible/hidden and UTF-8 SSIDs, per-device identities, and explicit
test-only secrets. Fixtures contain DHCP, DNS, ARP, ICMP, UDP, TCP DNS, fragmented
IPv4, A-MSDU, retransmission, out-of-order TCP, HTTP and gzip bodies.

| Fixture | Networks | Devices | Packets | Ordinary records |
| --- | ---: | ---: | ---: | ---: |
| Seed 1346584912 | 16 | 48 | 3,232 | 936 |
| Seed 20261223 | 64 | 512 | 44,608 | 12,288 |
| Seed 2026122301, connection changes every round | 16 | 48 | 6,064 | 1,668 |

For the first two fixtures, Python/native ordinary kind counts and aggregate byte totals
match. Native results also match the generator's per-SSID/device/kind manifest.
Unknown networks remain undecoded; adding delayed credentials decodes retained
history. Requested gzip responses equal their corresponding request fixture
bodies, and records survive reopening.

The passive-metadata build additionally passes the large fixture with 12,288
records: input 25.073 s, delayed replay 10.517 s, peak RSS 46,508 KiB. This run
preceded the final credential-transaction patch and overlapped another load.

Large fixture performance, measured before archived-context/async-preparation changes:

- Python, all explicit credentials preloaded: 34.815 s, peak RSS 85,968 KiB.
- Native, all explicit credentials preloaded: 25.441 s, peak RSS 38,748 KiB.
- Native delayed-credential scenario: input 20.824 s plus replay 15.075 s;
  peak RSS 45,280 KiB. This is a separate scenario, not a like-for-like speedup.

The third fixture tests repeated unicast connection changes using explicit
known test credentials. It includes old-context traffic after the second
exchange and new-context traffic after the third. Latest native results match
all 1,668 manifest records, including delayed-credential historical replay:
input 6.156 s, replay 1.842 s, peak RSS 37,496 KiB. The maximum credential-update
call was 119.030 ms in this run. This fixture has not been compared to Python.
The passive-metadata build rerun also passes all 1,668 records: input 5.447 s,
replay 1.893 s, peak RSS 37,972 KiB, maximum credential-update call 110.692 ms.

Known parsing contexts are archived with retained raw packets and removed by
foreign-key cascades when those packets roll out. Credential changes enqueue
persistent background preparation jobs; `keyPreparationPending` distinguishes
that phase from packet replay. The in-memory connection cache has at most 64
entries, with only one preceding context tried for a transition. These tests
cover unicast context changes, not historical group-key changes or all cipher
and partial-exchange variants.

### Passive Metadata Parity

`tests/metadata_parity.py` creates one unencrypted Radiotap PCAP and feeds the
same 17 packets to the Python and native implementations. It compares all
retained AP/device metadata in its fixture: four access points and five devices.
The latest host build matches exactly for:

- Device names from passive vendor attributes, DHCP and mDNS, including their
  priority order and reuse when a device appears under another access point.
- Open/unknown protocol and plaintext/loading status for the captured evidence.
- Frame group order, empty groups, Chinese display labels, counts and byte totals.
- Probe-only state, per-transmitter signals, fractional average values and rates.
- Visible/hidden SSIDs and access-point signals.
- Probe-response-only visibility staying unknown, a named Probe Response
  preserving an earlier hidden Beacon state, an empty Probe Response preserving
  visible state, and a Beacon without an SSID element staying unknown.

Names use a disk-backed index anchored to retained raw packets. RadioTap bytes
are excluded from 802.11 frame counters; the original captured-byte counter
still includes them. AP transmissions no longer change the receiving device's
signal, EAPOL is excluded from communication byte rates, and repeated queries
without input do not alter measurements. Last signal values survive pruning
of the recent sample window and reopening.

This fixture does not establish encrypted protocol-status parity or full
device-identification coverage for every vendor attribute.

### Bounded Storage Load

The following 2 GiB measurement predates archived-context/async-preparation
changes. It must not be treated as a rerun of the latest binary.

`tests/stress_test.py` generated 2,147,487,736 captured bytes in 130,594 UDP
packets across 128 devices. It seeded protected context from the small random
environment before the load. Test limits: 64 MiB disk, 32 MiB memory budget.

- Elapsed: 520.783 s; input throughput: 3.933 MiB/s.
- Final raw counter: 133,826 packets; retained: 633; evicted: 133,193; dropped: 0.
- Final accounted session storage: 39,378,944 bytes, within 67,108,864 bytes.
- All sampled session-file sizes, rounded up to 4 KiB each, remain within quota.
  The quota includes SQLite, derived caches and journal files. Filesystem
  directory/inode metadata is outside this file-length accounting.
- Preserved byte-for-byte: 192 handshake-priority, 16 SSID-priority and
  36 DHCP-priority packets. Core tests additionally verify oldest-first ties
  and that lower classes cannot displace higher classes.
- Steady RSS after warmup: 42,700,800 to 43,593,728 bytes; peak: 46,396 KiB.
- Concurrent health latency: median 1.872 ms, P95 21.940 ms, max 46.451 ms.
- Integrity, foreign keys and committed state after reopen: passed.

RSS includes allocator, library and runtime overhead, beyond the cache budget.
This finite test is evidence of bounded behavior for this workload, not proof
for all malformed inputs or every device memory condition.

The latest binary was additionally rerun with 67,124,408 captured load bytes
and a 16 MiB disk limit: 21.356 s, 6,974 evictions, no drops, final accounted
storage 10,002,432 bytes. All 192 handshake-priority, 16 SSID-priority and 36
DHCP-priority packets remained unchanged. Steady RSS was 42,184,704 to
43,294,720 bytes. Concurrent health latency was P95 21.594 ms, max 34.685 ms.
Integrity, foreign keys, quota sampling and reopening passed.

The passive-metadata build was also rerun against the full 2 GiB load. This
measurement includes the new frame lengths, signal column and identity index;
it predates the final credential-transaction and notification patches:

- 559.034 s, 3.663 MiB/s; 133,826 total packets, 647 retained, 133,179 evicted,
  no drops. Final accounted session storage: 39,436,288 bytes under 64 MiB.
- All 192 handshake-priority, 16 SSID-priority and 36 DHCP-priority packets
  remain byte-for-byte intact. Quota sampling, integrity and reopening pass.
- Steady RSS: 42,176,512 to 43,470,848 bytes; peak RSS: 46,396 KiB.
- Health query median 2.001 ms, P95 21.930 ms, maximum 1,470.634 ms.

The isolated 1.47 s query tail has not been attributed to a specific cause.
Other host tests ran during part of this load. These results do not establish
that long-tail query stalls have been eliminated.

`tests/capacity_test.py` exercises the latest host build with an 8 MiB disk
limit and the 6,064-packet connection-change fixture. Credentials arrive only
after raw capture has already rolled. Results: 552 retained ordinary records,
2,470 raw packets retained, 3,594 evicted, no drops, final storage 4,849,664 bytes.
No retained protected packet with a prepared known context remains undecoded.
Nineteen space-pressure analysis skips are exposed as `analysisCapacitySkips`
in health. Integrity, foreign keys, raw counters and reopening pass. This checks
bounded late replay, not full-record parity once older input has been evicted.

### Correctness and Recovery

`pcapparser_core` passes focused tests for retention ordering, duplicate raw
inputs, TCP retransmission/reordering, body search, content holes, pagination
byte limits, HTTP pipelining/chunking, UTF-8 boundary handling, lazy gzip,
IP/Wi-Fi fragment restart, UDP aggregation and TCP DNS framing.
The latest core run also checks that raw-packet eviction removes archived
contexts, pending preparation jobs and prepared state by foreign-key cascade.
It additionally covers passive identity priority, open/plaintext state,
fractional transmitter-specific signals, idle/reopened signals, retained frame
byte accounting, credential/SSID change notifications and explicit entity
removal events. A trigger-injected failure after writing a credential row
verifies rollback of credentials, revisions and replay state, including reopen.
Core and malformed tests passed in 35.83 s combined on the latest host build
while other verification processes were running.

`pcapparser_malformed_tests` passes 5,000 seeded truncated/random Radiotap,
802.11, IP, ARP and DNS inputs with accounting and database integrity intact.
This is a deterministic sample, not exhaustive fuzzing or a sanitizer result.

`tests/recovery_test.py` force-terminates child processes. Results:

- 256 committed packets survive; one uncommitted packet rolls back.
- An interrupted credential replay resumes after reopening and produces all
  1,668 expected ordinary records from the 6,064-packet connection-change
  fixture, without duplicate raw packet accounting. Work was still pending
  when the child process was terminated.

### Android Shell Verification

Historical artifact: `build/pcapparser-test/android-20261223-04/libpcapparser.so`
(7,668,608 bytes), with the updated JNI lifecycle wrapper and metadata test in
`build/pcapparser-test/dex-20261223-03/parser-test.zip`.
NDK r27c, arm64-v8a, API 24, static C++/SQLite/libtins/OpenSSL, platform zlib.
ELF has 16 KiB LOAD alignment, a standalone entry point and linker64 interpreter;
runtime dependencies are libc, libm, libdl and libz. It requires no runtime
kernel compiler, GPU/OpenCL or rootfs.

Connected test device: model 23054RA19C, Android API 35, 4 KiB pages. A custom
DEX built from `tests/NativeParserShellTest.java` and the production JNI wrapper
ran with `app_process` under shell. No APK was installed and no UI was operated.

| JNI fixture | Result | Elapsed | Mean query | Max query |
| --- | --- | ---: | ---: | ---: |
| Reference | 32,176 packets, 257 ordinary records | 39,623 ms | 11.505 ms | 124.363 ms |
| Random connection changes | 6,064 packets, 1,668 ordinary records | 23,867 ms | 9.576 ms | 94.577 ms |

The two rows above are the archived-context artifact `android-20261223-02`.
The passive-metadata artifact `android-20261223-03` additionally passes the
reference: 39,679 ms, 316 intermediate import queries, mean query 11.409 ms,
maximum query 120.407 ms. The latest artifact's metadata DEX mode passes in
231 ms (10 queries, maximum 1.174 ms) with dynamic memory budgeting and exact
agreement with the Python-generated expectation snapshot.

Latest artifact `android-20261223-04` also passes:

| JNI fixture | Result | Elapsed | Mean query | Max query |
| --- | --- | ---: | ---: | ---: |
| Reference | 32,176 packets, 257 ordinary records | 42,418 ms | 11.598 ms | 122.405 ms |
| Random connection changes | 6,064 packets, 1,668 ordinary records | 23,177 ms | 9.525 ms | 104.293 ms |

Intermediate import progress was observed 316 and 982 times respectively.
Neither latest run evicts or drops input; both report zero capacity skips.

Elapsed includes frequent worker-status polling and explicit query checks, not
only input parsing. JNI checks include delayed credentials, paging, gzip,
database integrity, reopening, UTF-8 paths and distinct upstream inputs.
The Java wrapper allows concurrent calls while its write lock excludes close.
Queries observed intermediate import progress 298 times for the reference
and 1,010 times for the connection-change fixture; this checks that import
does not serialize all queries behind the Java wrapper's lifecycle lock.

The archived-context `.so` ran directly with `--stdio`, reopened the JNI-created
reference session, returned 257 ordinary records, served bounded record pages,
passed integrity checks and exited normally on `close`. The preceding artifact
`android-20261223-01` had additionally imported the reference directly with a
preloaded credential and passed the 3,232-packet random JNI fixture.
The passive-metadata artifacts `android-20261223-03` and `android-20261223-04` also reopen their JNI-created
metadata session via standalone `--stdio`, returns named devices and legacy
frame groups, pass integrity and exit normally.

API 24 and 16 KiB runtime devices have not been exercised. Build/ELF checks
alone do not establish runtime coverage of every supported Android release.
