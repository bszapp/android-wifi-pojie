# Native PCAP Parser

## Contract

- One native session owns recording, parsing, storage, credentials and queries.
- Input is a stream of PCAP records. Multiple upstream inputs remain distinct.
- Query results are bounded pages. Notifications carry revisions, never full lists.
- Known credentials may arrive after capture. Retained historical packets can be replayed.
- The per-session disk quota covers raw capture, indexes, derived content and journals.
- Retention order is handshake, SSID context, DHCP, other. Older data loses ties.
- Memory is a bounded working set, adjusted using available system memory.
- Android uses API 24, arm64-v8a, CPU-only ahead-of-time compiled code.
- The legacy `hc22000` field carries a timestamped display notice only.

## 应用接入

`WorldCapturePool`创建`NativeWorldCaptureRecorder`，由服务进程从应用原生库目录加载
`libpcapparser.so`。同一会话通过JNI完成收包、落盘、补解析、查询和PCAP导出。
`NativeCaptureSession`在停止录制后继续检查已保存网络变更并推送修订号。
`NativeCaptureQueries`向原服务接口提供分页和增量数据。解析页按编号展示，处理滚动淘汰
产生的缺号。打开详情后按通道分块建立磁盘快照，保存原始流时直接复制字节。

Android独立入口和JNI使用同一份库。以下命令中的目录为独占会话目录，预算单位为字节。
单次导入会等待历史、元数据和正文任务结束。`--stdio`逐行收发JSON。

```sh
./libpcapparser.so SESSION_DIRECTORY DISK_BYTES MEMORY_BYTES INPUT.pcap
./libpcapparser.so --stdio SESSION_DIRECTORY DISK_BYTES MEMORY_BYTES
```

服务创建会话时磁盘和内存预算均传0。原生配额统计每个会话的包体、索引、派生数据和数据库日志。
应用的详情快照、导出目标和共享输入源不计入原生会话的`diskBytes`，同一文件系统上的占用会影响可用空间。
本轮功能验证和历史测量分列在[验证记录](VERIFICATION.md)中。

Disk budget zero selects the production policy: accounted session file bytes
plus the recording filesystem's currently available bytes, obtained through
`statvfs`. Other applications taking or releasing space change this ceiling
without reopening the session. Each file-growth admission rechecks available
space; database page and maintenance limits follow it. Positive disk budgets
remain fixed limits for explicit callers and bounded tests.

Dynamic sessions use persistent rollback journals, included in their accounted
storage, so already allocated journal space can be reused. This does not reserve
all future journal needs. An external allocation between checking and writing
can still cause a filesystem-full error; that error remains observable. Failure
to read available space reports an error and does not disable quota enforcement.
Memory budget zero selects a dynamic budget from `/proc/meminfo`. The budget
controls caches and working buffers; it is not a process RSS limit.

## On-Demand Queries

- `health`: counters, revisions, worker status and storage usage, including
  `diskLimitDynamic` and the live `diskLimitBytes` ceiling,
  `keyPreparationPending` while known-credential parsing contexts are prepared
  and `analysisCapacitySkips` when storage pressure defers historical analysis.
  `metadataPending` / `metadataError` expose persisted ordinary-record refreshes.
- `accessPoints`, `devices`, `records`, `handshakes`, `disconnections`, `changes`:
  keyset pages, at most 100 items and 192 KiB serialized JSON.
- `accessPoint`, `device`: one retained entity.
- `communicationRange`: retained lower bound and monotonic record-ID high-water
  mark, including when the retained range becomes empty.
- `communicationRecords`: at most 100 explicitly requested IDs and 192 KiB.
  `processedIds` includes missing-record tombstones; unprocessed IDs are retried
  on the next request. Stale sessions return an empty reset page.
- `communicationSearch`: whitespace-separated AND terms across ordinary identity
  fields and indexed content; at most 512 scanned records and 100 hits per page.
- `recordUpdates`: at most 100 distinct ordinary-record IDs. Repeated changes
  are coalesced within the retained change window; unrelated entity events do
  not consume a page or leave a misleading empty intermediate page. A lost
  window requests a reset. Record removal is delivered through the same feed.
- `credentialRequests`: bounded SSID/epoch requests, with a two-second retry
  interval per SSID. Resolve them through `pcapparser_credential_result`, JNI
  `updateCredentialResult`, or the standalone `credential` command. Failed
  lookups remain `loading`; an explicit empty password means `noPassword`.
  `pcapparser_credentials_invalidate` / JNI `invalidateCredentials` advances
  the epoch and rejects stale replies. Requests survive session reopening.
- `detail`: one content channel, at most 64 KiB, byte cursor and truncation state.
  Compressed bodies start a bounded background cache job only when requested.
- `integrity`: explicit database and foreign-key verification.

Pass `nextAfter` back unchanged as `after`. Packet input and credential updates
are independent of which query pages the caller requests. Raw duplicate inputs
remain separate packets; retransmitted TCP bytes do not duplicate stream bodies.
For `records`, `includeCount:false` skips an unrequested total. Exact filtered
totals remain opt-in per request through the existing default `true` behavior.
The JNI wrapper permits concurrent input and queries. Closing waits for active
JNI calls and excludes new calls; native sessions serialize their own state.
Credential values, preparation jobs and historical replay markers commit in
one transaction. Credential/SSID changes notify affected devices even when
they have no retained parsing context; rolling entity removals are explicit.

Passive entity metadata preserves legacy name priority and frame-group labels.
Signals belong to the actual transmitter; their average remains fractional.
Identity indexes are disk-backed and anchored to retained source packets.
SSID visibility is determined only by Beacon frames containing an SSID element;
Probe Responses may teach the name without changing visibility.

Late SSID/device names and rolling content removal enqueue disk-backed ordinary
record refreshes. Each worker transaction updates at most 100 records, yielding
after roughly 12 ms of record processing. Revisions, search documents and change
notifications advance without requiring a new packet or manual refresh. Direct
record/detail reads project the current identity while a job is pending. Jobs
survive reopening and their storage remains within the session quota.

## Known-Credential Decoding

The parser consumes explicitly supplied network credentials. It implements
standard WPA/WPA2 PSK and PSK-SHA256 key preparation with OpenSSL, authenticated
CCMP/GCMP traffic decoding, and WPA RC4 / WPA2 AES-wrapped group-key data.
GTK history and separate group updates are disk-backed, anchored to retained
packets, and replayed when credentials arrive later. Invalid authentication
does not replace an accepted GTK. TKIP uses libtins with an additional Michael
check; fragmented TKIP MSDUs are currently rejected rather than accepted
without that end-to-end check.

M2 supplies negotiated AKM information. SAE/OWE are reported as `secure`, not
decrypted. GCMP256/CCMP256 and PSK-SHA256 with TKIP remain `unsupported`.
An incomplete or invalid new candidate cannot replace a previous `ready`
session; a decisive `ready`, `secure` or `plaintext` candidate can replace it.
Full ready status requires authenticated M2, M3 and M4, not just four labels.

## 展示、清理与导出

`handshakes`保留阶段、重试、拒绝、断开和超时信息。独立导入使用包时间，服务轮询时还提供
当前时间，用于收包间隙的超时判断。服务通过`publishedOnly`请求可展示项。
`src/hc22000.cpp`按现有输入条件，仅返回函数执行时的本地时间和提示
`[HH:mm:ss]该握手记录已经包含密码哈希信息`，条件不满足时无返回值。
提示经`hc22000`原字段传给校验弹窗，不生成校验材料，原校验器仍按原规则报错。

只清理非握手数据时，保留握手、相关SSID上下文和DHCP等受保护的原始帧。
`hiddenThroughPacket`记录清理边界，旧记录从抓包解析页消失，新数据继续可见。
清理完成后会话号变更，应用重置旧索引和详情。`retainedCaptureBytes`计入每帧16字节记录头，
导出整个PCAP时另有24字节全局头。`nonHandshakeBytes`按相同口径计算可清理的字节数。

详情中DHCP按协商阶段展示同一事务的消息及重试，DNS展示查询、回答和缓存时间。
原始TCP上下行按重组后的字节流分别保存，消除重传并保留不可解码字节。
文本、十六进制预览和协议概览不参与文件写入。查看逐帧的原始顺序和重传请使用PCAP导出。
