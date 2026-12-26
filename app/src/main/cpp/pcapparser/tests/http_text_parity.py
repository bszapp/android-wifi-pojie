#!/usr/bin/env python3
"""Compare ordinary HTTP body text using one local PCAP and the legacy parser."""

import argparse
import base64
import gzip
import importlib
import json
import os
from pathlib import Path
import random
import sys
import time
import zlib

from scapy.all import Dot11, IP, LLC, PcapWriter, Raw, SNAP, TCP

from native_reference import Native, load_library
from python_baseline import Sink, placeholder


def cases():
    samples = [b"", b"plain ASCII\n", "\u4e2d\u6587\U0001f4e6".encode(), bytes(range(256)),
               b"\xc2", b"\xe1\x80", b"\xf1\x80\x80", b"\xe1\x80!", b"\xf1\x80\x80!",
               b"\xe0\x80\x80", b"\xed\xa0\x80", b"\xf4\x90\x80\x80", b"\xef\xbb\xbfhello"]
    randomizer = random.Random(2026122302)
    samples.extend(randomizer.randbytes(randomizer.randrange(1, 160)) for _ in range(64))
    result = []
    for index, body in enumerate(samples):
        result.append(dict(path=f"/utf8-{index}", body=body, wire=body, charset="utf-8", encoding=""))
    for encoding in ("identity", "br", "zstd", "x-unknown", "gzip", "deflate"):
        for charset in ("utf-8", "iso-8859-1", "latin1", "latin-1", "unknown-fixture-charset"):
            body = b"HTTP body \xe4\xb8\xad\xe6\x96\x87\n\xe1\x80"
            wire = gzip.compress(body, mtime=0) if encoding == "gzip" else zlib.compress(body) if encoding == "deflate" else body
            result.append(dict(path=f"/{encoding}-{charset}", body=body, wire=wire, charset=charset, encoding=encoding))
    multilingual = {
        "ascii": b"ab\x80\xff", "windows-1252": b"\x80\x96\x97\x9f\x81", "iso-8859-15": b"\xa4",
        "gb2312": "中文分包".encode("gb2312"), "gbk": "中文扩展镕".encode("gbk"),
        "gb18030": "文本\U0001f4e6\u0085跨包".encode("gb18030") + b"\x841\xa50!", "big5": "繁體中文".encode("big5"),
        "shift_jis": "日本語".encode("shift_jis"), "euc-jp": "日本語".encode("euc-jp"),
        "euc-kr": "한국어".encode("euc-kr"), "cp1251": "текст".encode("cp1251"),
        "utf-16le": b"\x00\xd8A\x00\x01", "utf-32be": b"\x00\x11\x00\x00\x00",
    }
    for name in ("utf-8-sig", "utf-16", "utf-16-le", "utf-16-be", "utf-32", "utf-32-le", "utf-32-be"):
        multilingual[name] = "跨包\U0001f4e6\ufeff结尾".encode(name)
    for encoding in ("identity", "gzip", "deflate"):
        for charset, body in multilingual.items():
            if encoding != "identity" and charset in ("utf-16", "utf-32", "utf-8-sig", "gb18030"):
                body += ("A\U0001f4e6文本" * 1200).encode(charset)
            wire = gzip.compress(body, mtime=0) if encoding == "gzip" else zlib.compress(body) if encoding == "deflate" else body
            result.append(dict(path=f"/{encoding}-{charset}", body=body, wire=wire, charset=charset, encoding=encoding))
    return result


def fixture(path, values):
    sequence, timestamp, packets = 100, 1_800_400_000_000_000, 0
    with PcapWriter(str(path), linktype=105, sync=True) as writer:
        def emit(data, syn=False):
            nonlocal sequence, timestamp, packets
            packet = Dot11(type=2, subtype=0, FCfield="to-DS", addr1="02:00:00:00:00:01",
                           addr2="02:00:00:00:00:02", addr3="02:00:00:00:00:03") / LLC() / SNAP() / \
                IP(src="192.0.2.2", dst="192.0.2.1") / TCP(sport=12000, dport=80, seq=sequence, flags="S" if syn else "PA")
            if data:
                packet /= Raw(data)
            packet.time = timestamp / 1_000_000
            writer.write(packet)
            timestamp += 1000
            sequence += len(data) + int(syn)
            packets += 1

        emit(b"", syn=True)
        for index, value in enumerate(values):
            header = (f"POST {value['path']} HTTP/1.1\r\nHost: text.fixture\r\nContent-Type: text/plain; charset={value['charset']}\r\n"
                      f"Content-Length: {len(value['wire'])}\r\n")
            if value["encoding"]:
                header += f"Content-Encoding: {value['encoding']}\r\n"
            header = header.encode() + b"\r\n"
            emit(header)
            step = index % 7 + 1
            for offset in range(0, len(value["wire"]), step):
                emit(value["wire"][offset:offset + step])
    return packets


def legacy(args, path):
    sys.path.insert(0, str(args.legacy.resolve()))
    module = importlib.import_module("monitor_stats")
    module.build_hc22000 = placeholder
    store = module.MonitorCommunicationStore(str(args.directory / "python"))
    reader = module.GrowingPcapReader(str(path))
    analysis = module.CaptureAnalysis()
    sink = Sink(store)
    try:
        last = 0.0
        while records := reader.read_available(max_packets=128, max_bytes=1024 * 1024):
            for record in records:
                packet = module.decode_packet(record[0], record[2])
                if packet is not None:
                    packet.time = record[5]
                analysis.consume(record, packet, reader.global_header, sink)
                last = record[5]
            analysis.publish(reader.global_header, sink, last)
            store.commit()
        analysis.decoder.flush_details(sink, force=True)
        store.commit()
        result = {}
        for record_id, metadata in store.db.execute("SELECT id,metadata FROM records"):
            value = json.loads(metadata)
            if value["kind"] == "http":
                result[value["url"]] = dict(body=store._read(record_id, "REQUEST_BODY", 0, 1024 * 1024).hex(),
                                            uploadBytes=value["uploadBytes"], downloadBytes=value["downloadBytes"])
        return result
    finally:
        reader.close()
        store.close()


def native(args, path, packets):
    library = load_library(args.library)
    session = Native(library, args.directory / "native", 64 * 1024 * 1024, 16 * 1024 * 1024)
    try:
        session.invoke(library.pcapparser_import, 1, os.fsencode(path))
        state = session.wait_history()
        assert state["packets"] == packets and state["droppedPackets"] == state["evictedPackets"] == 0, state
        request = dict(op="records", kind="http", limit=17, includeCount=False)
        records = []
        while True:
            page = session.query(**request)
            assert "count" not in page
            records.extend(page["values"])
            if page["nextAfter"] is None:
                break
            request["after"] = page["nextAfter"]
        for value in records:
            session.query(op="detail", id=value["id"], channel="requestBody", limit=7)
        deadline = time.monotonic() + 30
        while True:
            state = session.query(op="health")
            assert not state["contentError"], state
            if not state["contentPending"]:
                break
            assert time.monotonic() < deadline, "HTTP content work did not finish"
            time.sleep(0.005)
        result = {}
        for value in records:
            cursor, body = 0, bytearray()
            while True:
                page = session.query(op="detail", id=value["id"], channel="requestBody", cursor=cursor, limit=7)
                assert not page["loading"] and page["cursor"] == cursor, page
                body.extend(base64.b64decode(page["dataBase64"], validate=True))
                assert page["nextCursor"] == len(body) and (not page["complete"] or len(body) == page["totalBytes"]), page
                if page["complete"]:
                    break
                assert page["nextCursor"] > cursor, page
                cursor = page["nextCursor"]
            result[value["url"]] = dict(body=body.hex(), uploadBytes=value["uploadBytes"], downloadBytes=value["downloadBytes"])
        check = session.query(op="integrity")
        assert check["integrity"] == "ok" and check["foreignKeyViolations"] == 0, check
        return result
    finally:
        session.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("library", type=Path)
    parser.add_argument("legacy", type=Path)
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    if args.directory.exists():
        parser.error("Choose a new HTTP text fixture directory")
    args.directory.mkdir(parents=True)
    values = cases()
    path = args.directory / "http-text.pcap"
    packets = fixture(path, values)
    old = legacy(args, path)
    actual = native(args, path, packets)
    for name, value in (("python", old), ("native", actual)):
        (args.directory / (name + ".json")).write_text(json.dumps(value, sort_keys=True, indent=2), encoding="ascii")
    expected = {}
    for value in values:
        charset = "utf-8" if value["charset"] == "unknown-fixture-charset" else value["charset"]
        expected["http://text.fixture" + value["path"]] = value["body"].decode(charset, errors="replace").encode().hex()
    assert {key: value["body"] for key, value in old.items()} == expected, "Python body text differs from its fixture"
    assert actual == old, "HTTP body text differs; inspect python.json and native.json"
    print(json.dumps(dict(status="passed", packets=packets, httpRecords=len(values),
                         scope="split Unicode, CJK, single-byte encodings, invalid input, charset fallback, gzip and deflate"), sort_keys=True))


if __name__ == "__main__":
    main()
