import base64
import itertools
import json
import os
import re
import sqlite3


DETAIL_PAGE_BYTES = 64 * 1024
RECORD_PAGE_BYTES = 192 * 1024
TEXT_CHANNELS = {
    "DETAIL", "REQUEST", "RESPONSE", "REQUEST_HEADERS", "RESPONSE_HEADERS",
    "REQUEST_BODY", "RESPONSE_BODY",
}
CHANNELS = TEXT_CHANNELS | {
    "RAW_REQUEST", "RAW_RESPONSE", "RAW_REQUEST_BODY", "RAW_RESPONSE_BODY",
    "RAW_UPLOAD", "RAW_DOWNLOAD", "RAW_DNS",
}
IDENTITY_FIELDS = (
    "ssid", "deviceName", "bssid", "deviceMac", "summary", "sourceAddress",
    "destinationAddress", "domain", "url", "method", "protocol", "contentType",
)
HANDSHAKE_STEPS = {
    "authentication": "AUTHENTICATION", "association": "ASSOCIATION",
    "eapol1": "EAPOL_MESSAGE_1", "eapol2": "EAPOL_MESSAGE_2",
    "eapol3": "EAPOL_MESSAGE_3", "eapol4": "EAPOL_MESSAGE_4",
    "disconnection": "DISCONNECTION",
}


def encode_json(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def enum_name(value):
    return re.sub(r"(?<=[a-z0-9])(?=[A-Z])", "_", value).upper()


class MonitorCommunicationStore:
    """索引与正文属于当前解析会话，失败重启时与解析状态一起从 PCAP 重建。"""

    def __init__(self, directory):
        os.makedirs(directory, mode=0o700, exist_ok=True)
        self.database = os.path.join(directory, "communications.db")
        self.content_path = os.path.join(directory, "content.bin")
        self.dhcp_path = os.path.join(directory, "dhcp.bin")
        self.db = None
        self.files = ()
        self.epoch = -1
        self.identities = {}
        self.reset(False)

    def _open(self, retain):
        self.db = sqlite3.connect(self.database)
        try:
            self.files = (open(self.content_path, "w+b"),)
            self.files += (open(self.dhcp_path, "r+b" if retain else "w+b"),)
            self.db.executescript("""
                PRAGMA journal_mode=WAL;
                PRAGMA synchronous=NORMAL;
                CREATE TABLE records(id INTEGER PRIMARY KEY, bssid TEXT, mac TEXT,
                    metadata TEXT, revision INTEGER, retainName INTEGER, sourceId TEXT);
                CREATE UNIQUE INDEX record_source ON records(sourceId);
                CREATE INDEX record_retention ON records(retainName,id);
                CREATE INDEX record_device ON records(bssid,mac,id);
                CREATE TABLE chunks(id INTEGER, channel TEXT, part INTEGER, start INTEGER,
                    offset INTEGER, size INTEGER, lineEnd INTEGER, storage INTEGER,
                    PRIMARY KEY(id,channel,part));
                CREATE INDEX chunk_cursor ON chunks(id,channel,start);
                CREATE VIRTUAL TABLE search USING fts4(recordId, content,
                    notindexed=recordId, tokenize=unicode61);
            """)
        except BaseException:
            self.close()
            raise

    def close(self):
        try:
            if self.db is not None:
                self.db.close()
        finally:
            self.db = None
            for stream in self.files:
                stream.close()
            self.files = ()

    def reset(self, retain):
        if self.db is not None:
            self.commit()
        self.close()
        previous = self.database + ".previous"
        for suffix in ("", "-wal", "-shm", "-journal"):
            if os.path.exists(previous + suffix):
                os.unlink(previous + suffix)
        if retain:
            os.replace(self.database, previous)
        for suffix in ("", "-wal", "-shm", "-journal"):
            if os.path.exists(self.database + suffix):
                os.unlink(self.database + suffix)
        self._open(retain)
        self.latest = self.revision = 0
        self.updated_ids = {}
        self.dirty_devices = {}
        self.summaries = {}
        if retain:
            self._restore_retained(previous)
            os.unlink(previous)
        else:
            self.identities.clear()
        self.epoch += 1

    def _restore_retained(self, previous):
        self.db.execute("ATTACH DATABASE ? AS previous", (previous,))
        with self.db:
            self.db.execute("CREATE TEMP TABLE retained_ids(id INTEGER PRIMARY KEY, oldId INTEGER UNIQUE)")
            self.db.execute("INSERT INTO retained_ids(oldId) SELECT id FROM previous.records WHERE retainName>0 ORDER BY id")
            self.db.execute("""INSERT INTO records
                SELECT m.id,r.bssid,r.mac,r.metadata,r.revision,r.retainName,r.sourceId
                FROM retained_ids m JOIN previous.records r ON r.id=m.oldId""")
            self.db.execute("""INSERT INTO chunks
                SELECT m.id,c.channel,c.part,c.start,c.offset,c.size,c.lineEnd,c.storage
                FROM retained_ids m CROSS JOIN previous.chunks c WHERE c.id=m.oldId""")
            self.db.execute("DROP TABLE retained_ids")
            for record_id, bssid, mac, text, revision in self.db.execute(
                    "SELECT id,bssid,mac,metadata,revision FROM records ORDER BY id"):
                metadata = json.loads(text)
                metadata["id"] = str(record_id)
                self.db.execute("UPDATE records SET metadata=? WHERE id=?", (encode_json(metadata), record_id))
                self.latest = record_id
                self.revision = max(self.revision, revision)
                summary = self._bump((bssid, mac), added=True, parsed_delta=int(self._is_parsed(metadata)))
                summary[1] = max(summary[1] - 1, revision)
                self._index(record_id, encode_json(metadata))
                for channel, offset, size, storage in self.db.execute(
                        "SELECT channel,offset,size,storage FROM chunks WHERE id=? ORDER BY channel,part", (record_id,)):
                    if channel in TEXT_CHANNELS:
                        self.files[storage].seek(offset)
                        self._index(record_id, self.files[storage].read(size).decode("utf-8", errors="replace"))
        self.db.execute("DETACH DATABASE previous")
        self.identities = {key: value for key, value in self.identities.items() if key in self.summaries}

    def _index(self, record_id, text):
        if text.strip():
            self.db.execute("INSERT INTO search(recordId,content) VALUES(?,?)", (str(record_id), text))

    @staticmethod
    def _is_parsed(metadata):
        return bool(metadata and metadata["kind"] != "wpa_handshake" and not metadata.get("streamContainer"))

    def _bump(self, key, added=False, parsed_delta=0):
        summary = self.summaries.setdefault(key, [0, 0, 0])
        summary[0] += int(added)
        summary[1] += 1
        summary[2] += parsed_delta
        self.dirty_devices[key] = None
        return summary

    def update_identities(self, access_points):
        for point in access_points:
            for device in point["devices"]:
                self._identity(point["bssid"], device["mac"], point.get("ssid"), device.get("name"))

    def _identity(self, bssid, mac, ssid, name):
        key = (bssid, mac)
        value = (ssid or "", name or "")
        if self.identities.get(key) == value:
            return
        self.identities[key] = value
        for record_id, text in self.db.execute("SELECT id,metadata FROM records WHERE bssid=? AND mac=?", key):
            metadata = json.loads(text)
            metadata["ssid"], metadata["deviceName"] = value
            self.revision += 1
            self.db.execute("UPDATE records SET metadata=?,revision=? WHERE id=?",
                            (encode_json(metadata), self.revision, record_id))
            self.updated_ids[record_id] = None

    def record(self, event):
        bssid, mac = event["bssid"], event["deviceMac"]
        handshake = event["kind"] == "wpa_handshake"
        source_id = ("handshake:" if handshake else "communication:") + event["id"]
        row = self.db.execute("SELECT id,metadata FROM records WHERE sourceId=?", (source_id,)).fetchone()
        record_id = row[0] if row else self.latest + 1
        previous = json.loads(row[1]) if row else None
        if previous and (previous["bssid"], previous["deviceMac"]) != (bssid, mac):
            raise ValueError("通信来源 ID 对应的设备已改变")
        metadata = dict(event, id=str(record_id))
        identity = self.identities.get((bssid, mac))
        if identity:
            metadata["ssid"], metadata["deviceName"] = identity
        text = encode_json(metadata)
        if len(text.encode("utf-8")) > 8192:
            raise ValueError("通信摘要超出大小上限")
        if row and text == row[1]:
            return
        retain = 2 if handshake else int(bool(event.get("retainDeviceName")))
        self.revision += 1
        self.db.execute("INSERT OR REPLACE INTO records VALUES(?,?,?,?,?,?,?)",
                        (record_id, bssid, mac, text, self.revision, retain, source_id))
        if row is None:
            self.latest = record_id
            self._index(record_id, " ".join(event.get(key, "") for key in ("summary", "sourceAddress", "destinationAddress")))
        self.updated_ids[record_id] = None
        self._bump((bssid, mac), added=row is None,
                   parsed_delta=int(self._is_parsed(metadata)) - int(self._is_parsed(previous)))

    def handshake(self, data, validation):
        status = enum_name(data["status"])
        complete = status != "IN_PROGRESS"
        started = data["startUnixMillis"]
        duration = max(0, data["lastUnixMillis"] - started) if complete and status != "UNKNOWN" else None
        bssid, mac = data["bssid"], data["deviceMac"]
        detail = dict(
            id=data["id"], startUnixMillis=started, durationMillis=duration,
            status=status, captureQuality=enum_name(data["captureQuality"]),
            capturedSteps=[HANDSHAKE_STEPS[step] for step in data["capturedSteps"]],
            capturedPacketTypes=data["capturedPacketTypes"],
            failedAtStep=HANDSHAKE_STEPS.get(data["failedAtStep"]),
            failureReason=enum_name(data["failureReason"]) if data["failureReason"] else None,
            m2AttemptCount=data["m2AttemptCount"], exportPacketCount=data["exportPacketCount"],
            hc22000=validation,
        )
        self.record(dict(id=data["id"], bssid=bssid, deviceMac=mac, kind="wpa_handshake",
                         timestampUnixMillis=started, sourceAddress=mac, destinationAddress=bssid,
                         summary="WPA/WPA2 握手", protocol="WPA/WPA2握手", complete=complete, handshake=detail))

    def append(self, event):
        data = base64.b64decode(event["data"], validate=True)
        channel, part = event["channel"], event["index"]
        if not 1 <= len(data) <= 8192 or channel not in CHANNELS:
            raise ValueError("通信正文分块无效")
        source_id = "communication:" + event["id"]
        row = self.db.execute("SELECT id,bssid,mac,metadata FROM records WHERE sourceId=?", (source_id,)).fetchone()
        if row is None or row[1:3] != (event["bssid"], event["deviceMac"]):
            raise ValueError("通信正文没有对应记录")
        record_id, bssid, mac, metadata = row
        last = self.db.execute("""SELECT part+1,start+size,lineEnd FROM chunks
            WHERE id=? AND channel=? ORDER BY part DESC LIMIT 1""", (record_id, channel)).fetchone()
        count, start, lines = last or (0, 0, 0)
        if part < count:
            return
        if part != count:
            raise ValueError("通信正文分块不连续")
        storage = int(json.loads(metadata)["kind"] == "dhcp")
        stream = self.files[storage]
        offset = stream.seek(0, os.SEEK_END)
        stream.write(data)
        self.db.execute("INSERT INTO chunks VALUES(?,?,?,?,?,?,?,?)",
                        (record_id, channel, part, start, offset, len(data), lines + data.count(b"\n"), storage))
        if channel in TEXT_CHANNELS or event.get("searchable"):
            # 保留相邻分块的重叠部分，支持搜索跨块单词。
            previous = self._read(record_id, channel, max(0, start - 1024), min(start, 1024))
            self._index(record_id, (previous + data).decode("utf-8", errors="replace"))
        self.revision += 1
        self.db.execute("UPDATE records SET revision=? WHERE id=?", (self.revision, record_id))
        self._bump((bssid, mac))
        self.updated_ids[record_id] = None

    def commit(self):
        if self.db.in_transaction:
            for stream in self.files:
                stream.flush()
            self.db.commit()

    def publish_changes(self, writer, initial=False):
        self.commit()
        if not (initial or self.updated_ids or self.dirty_devices):
            return
        ids = iter(self.updated_ids)
        devices = iter(self.dirty_devices)
        while True:
            updates = list(itertools.islice(ids, 256))
            summaries = [[*key, *self.summaries[key]] for key in itertools.islice(devices, 128)]
            if not (initial or updates or summaries):
                break
            writer.write(dict(type="communicationChanged", epoch=self.epoch, latestId=self.latest,
                              updatedIds=updates, summaries=summaries))
            initial = False
        self.updated_ids.clear()
        self.dirty_devices.clear()

    @staticmethod
    def _phrase(token):
        return '"' + token.replace('"', '""') + '"'

    def _matches(self, record_id, metadata, keyword):
        identity = " ".join(str(metadata.get(key) or "") for key in IDENTITY_FIELDS).lower()
        return all(token.lower() in identity or self.db.execute(
            "SELECT 1 FROM search WHERE recordId=? AND search MATCH ? LIMIT 1",
            (str(record_id), self._phrase(token))).fetchone() is not None for token in keyword.split())

    def _result_record(self, metadata, revision, matches=True):
        stream_id = metadata.get("tcpStreamId")
        stream = self.db.execute("SELECT id FROM records WHERE sourceId=?",
                                 ("communication:" + stream_id,)).fetchone() if stream_id else None
        return dict(metadata, revision=revision, matchesSearch=matches, tcpStreamId=str(stream[0]) if stream else "")

    def _records(self, ids, keyword):
        if not 1 <= len(ids) <= 100 or any(type(value) is not int or value <= 0 for value in ids):
            raise ValueError("无效的通信记录范围")
        entries = []
        size = 0
        for record_id in ids:
            row = self.db.execute("SELECT metadata,revision FROM records WHERE id=?", (record_id,)).fetchone()
            if row:
                metadata = json.loads(row[0])
                record = self._result_record(metadata, row[1], self._matches(record_id, metadata, keyword))
                size += len(encode_json(record).encode("utf-8"))
                if size > RECORD_PAGE_BYTES and entries:
                    break
            else:
                record = None
            entries.append(dict(id=record_id, record=record))
        return dict(entries=entries)

    def _search(self, keyword, after, through):
        if not keyword or not 0 <= after <= through:
            raise ValueError("无效的通信搜索范围")
        args = [after, through]
        conditions = []
        for token in keyword.split():
            conditions.append("(lower(r.metadata) LIKE ? ESCAPE '\\' OR r.id IN "
                              "(SELECT CAST(recordId AS INTEGER) FROM search WHERE search MATCH ?))")
            args.extend(("%" + token.lower().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%",
                         self._phrase(token)))
        condition = " AND ".join(conditions) or "1"
        hits = self.db.execute(
            f"SELECT r.id,r.revision FROM records r WHERE r.id>? AND r.id<=? AND {condition} ORDER BY r.id LIMIT 100",
            args).fetchall()
        return dict(nextId=through if len(hits) < 100 else hits[-1][0], hits=hits)

    def _chunk_at(self, record_id, channel, cursor):
        return self.db.execute("""SELECT start,size,lineEnd FROM chunks
            WHERE id=? AND channel=? AND start<=? ORDER BY start DESC LIMIT 1""",
            (record_id, channel, cursor)).fetchone()

    def _read(self, record_id, channel, cursor, limit):
        if limit <= 0:
            return b""
        first = self._chunk_at(record_id, channel, cursor)
        output = bytearray()
        for start, offset, size, storage in self.db.execute("""SELECT start,offset,size,storage FROM chunks
                WHERE id=? AND channel=? AND start>=? AND start<? ORDER BY start""",
                (record_id, channel, first[0] if first else 0, cursor + limit)):
            skipped = max(0, cursor - start)
            length = min(size - skipped, limit - len(output))
            stream = self.files[storage]
            stream.seek(offset + skipped)
            data = stream.read(length)
            if len(data) != length:
                raise IOError("通信正文提前结束")
            output.extend(data)
        return bytes(output)

    def _detail(self, record_id, bssid, mac, cursor, channel):
        if channel not in CHANNELS:
            raise ValueError("无效的通信正文通道")
        row = self.db.execute("SELECT metadata,revision FROM records WHERE id=? AND bssid=? AND mac=?",
                              (record_id, bssid, mac)).fetchone()
        if row is None:
            raise ValueError("通信记录不存在")
        metadata = json.loads(row[0])
        tail = self.db.execute("""SELECT start+size FROM chunks
            WHERE id=? AND channel=? ORDER BY part DESC LIMIT 1""", (record_id, channel)).fetchone()
        total = tail[0] if tail else 0
        if not 0 <= cursor <= total:
            raise ValueError("通信正文偏移超出范围")
        data = self._read(record_id, channel, cursor, DETAIL_PAGE_BYTES)
        start_line = 1
        chunk = self._chunk_at(record_id, channel, cursor)
        if chunk:
            start, size, line_end = chunk
            body = self._read(record_id, channel, start, size)
            start_line += line_end - body.count(b"\n") + body[:cursor - start].count(b"\n")
        next_cursor = cursor + len(data)
        return dict(previousCursor=max(0, cursor - DETAIL_PAGE_BYTES) if cursor else -1,
                    nextCursor=next_cursor if next_cursor < total else -1, totalBytes=total,
                    data=base64.b64encode(data).decode("ascii"), startLine=start_line,
                    record=self._result_record(metadata, row[1]))

    def respond(self, command, writer):
        response = dict(type="communicationResult", requestId=command["requestId"], epoch=self.epoch)
        if command["epoch"] != self.epoch:
            writer.write(response)
            return
        try:
            self.publish_changes(writer)
            operation = command["operation"]
            if operation == "records":
                result = self._records(command["ids"], command["keyword"])
            elif operation == "search":
                result = self._search(command["keyword"], command["after"], command["through"])
            elif operation == "detail":
                result = self._detail(command["id"], command["bssid"], command["mac"], command["cursor"], command["channel"])
            else:
                raise ValueError("未知的通信查询")
            response["result"] = dict(result, latestId=self.latest)
        except (KeyError, ValueError, OverflowError, OSError, sqlite3.Error) as error:
            response["error"] = str(error) or type(error).__name__
        writer.write(response)
