#!/usr/bin/env python3
"""Compare unmodified stream bytes, exported frames, and clear visibility against an offline fixture."""
import argparse
import base64
import importlib
import json
import os
from pathlib import Path
import struct
import sys

from scapy.all import BOOTP, DHCP, Dot11, IP, LLC, PcapWriter, Raw, SNAP, TCP, UDP
from scapy.all import ICMP, ICMPv6EchoRequest, IPv6, Padding, fragment
from native_reference import Native, load_library
from python_baseline import Sink, placeholder


AP = "02:00:00:00:00:01"
DEVICE = "02:00:00:00:00:02"
UP = bytes(range(256)) * 312 + b"\0\xff\x80"
DOWN = b"\x80\xfe\x00\n" + bytes(reversed(range(256))) * 287


def fixture(path):
    timestamp = 1_800_400_000_000_000
    with PcapWriter(str(path), linktype=105, sync=True) as writer:
        def emit(layer, down=False):
            nonlocal timestamp
            packet = Dot11(type=2, subtype=0, FCfield="from-DS" if down else "to-DS",
                           addr1=DEVICE if down else AP, addr2=AP if down else DEVICE,
                           addr3="02:00:00:00:00:03") / LLC() / SNAP() / layer
            packet.time = timestamp / 1_000_000
            writer.write(packet)
            timestamp += 1000

        for down, data in [(False, UP), (True, DOWN)]:
            def tcp(offset, flags, payload=b""):
                seq = ((0xfffff000 if down else 700) + offset) & 0xffffffff
                emit(IP(src="192.0.2.1" if down else "192.0.2.2", dst="192.0.2.2" if down else "192.0.2.1") /
                     TCP(sport=12001 if down else 12000, dport=12000 if down else 12001, seq=seq, flags=flags) / Raw(payload), down)
            tcp(0, "SA" if down else "S")
            parts = list(range(0, len(data), 1200))
            parts[1], parts[2] = parts[2], parts[1]
            for offset in parts:
                tcp(1 + offset, "PA", data[offset:offset + 1200])
                if offset in (0, 2400, 3600):
                    tcp(1 + offset, "PA", data[offset:offset + 1200])
            tcp(1 + len(data), "FA")
        for kind in (1, 2, 3, 3, 5):
            down = kind in (2, 5)
            options = [("message-type", kind), ("hostname", b"parity-device")]
            if kind == 3:
                options.append(("requested_addr", "192.0.2.2"))
            if down:
                options += [("server_id", "192.0.2.1"), ("lease_time", 7200), ("router", "192.0.2.1"),
                            ("name_server", "192.0.2.53"), ("subnet_mask", "255.255.255.0")]
            emit(IP(src="192.0.2.1" if down else "0.0.0.0", dst="255.255.255.255") /
                 UDP(sport=67 if down else 68, dport=68 if down else 67) /
                 BOOTP(op=2 if down else 1, chaddr=bytes.fromhex(DEVICE.replace(":", "")), xid=0xf123cdef,
                       yiaddr="192.0.2.2" if down else "0.0.0.0") / DHCP(options=options + ["end"]), down)


def packets(path):
    with path.open("rb") as stream:
        header = stream.read(24)
        assert len(header) == 24 and struct.unpack_from("<I", header, 20)[0] == 105
        scale = {b"\xd4\xc3\xb2\xa1": 1000, b"\x4d\x3c\xb2\xa1": 1}[header[:4]]
        while item := stream.read(16):
            sec, fraction, length, original = struct.unpack("<IIII", item)
            data = stream.read(length)
            assert len(data) == length
            yield sec, fraction * scale, length, original, data


def datagram_fixture(path):
    # The first two datagrams share the DHCP ports but contain no DHCP options.
    client = bytes.fromhex(DEVICE.replace(":", ""))
    def request(xid, options):
        return (IP(src="192.0.2.2", dst="192.0.2.12", id=xid) / UDP(sport=68, dport=67) /
                BOOTP(chaddr=client, xid=xid) / DHCP(options=options + ["end"]))
    ordinary = [IP(src="192.0.2.2", dst="192.0.2.10") / UDP(sport=68, dport=67) / Raw(b"udp payload"),
                IP(src="192.0.2.2", dst="192.0.2.11") / UDP(sport=68, dport=67) / BOOTP(chaddr=client),
                IP(src="192.0.2.2", dst="192.0.2.1") / ICMP() / Raw(b"test") / Padding(b"abcd"),
                IPv6(src="2001:db8::2", dst="2001:db8::1") / ICMPv6EchoRequest(data=b"ipv6test") / Padding(b"abcd")]
    dhcp = [request(1, [("hostname", b"no-type")]), request(2, [("message-type", 1)]),
            request(3, [("message-type", 3)])]
    with PcapWriter(str(path), linktype=105, sync=True) as writer:
        def emit(payload, sc=0, more=False):
            frame = Dot11(type=2, subtype=0, FCfield=5 if more else 1, SC=sc,
                          addr1=AP, addr2=DEVICE, addr3="02:00:00:00:00:03") / payload
            frame.time = 1_800_300_000
            writer.write(frame)
        for packet in ordinary + dhcp[:1]:
            emit(LLC() / SNAP() / packet)
        for part in reversed(fragment(dhcp[1], fragsize=96)):
            emit(LLC() / SNAP() / part)
        payload = bytes(LLC() / SNAP() / dhcp[2])
        emit(Raw(payload[100:]), 0x121)
        emit(Raw(payload[:100]), 0x120, True)
    return [("udp" if UDP in packet else "icmp", bytes(packet[UDP].payload if UDP in packet else packet.payload))
            for packet in ordinary] + [("dhcp", bytes(packet[UDP].payload)) for packet in dhcp]


def legacy(args, path, datagrams=None):
    sys.path.insert(0, str(args.legacy.resolve()))
    module = importlib.import_module("monitor_stats")
    module.build_hc22000 = placeholder
    store = module.MonitorCommunicationStore(str(args.directory / ("datagram-python" if datagrams else "python")))
    reader = module.GrowingPcapReader(str(path))
    analysis, sink = module.CaptureAnalysis(), Sink(store)
    try:
        while batch := reader.read_available(max_packets=128, max_bytes=1024 * 1024):
            for item in batch:
                packet = module.decode_packet(item[0], item[2])
                packet.time = item[5]
                analysis.consume(item, packet, reader.global_header, sink)
            analysis.publish(reader.global_header, sink, batch[-1][5])
            store.commit()
        analysis.decoder.flush_details(sink, force=True)
        store.commit()
        rows = [(n, json.loads(m)) for n, m in store.db.execute("SELECT id, metadata FROM records")]
        if datagrams:
            totals = [(v["kind"], v["uploadBytes"]) for _, v in rows]
            assert totals == [(kind, len(data)) for kind, data in datagrams], totals
            return
        [(record, value)] = [(n, v) for n, v in rows if v["kind"] == "tcp"]
        assert value["complete"] and (value["uploadBytes"], value["downloadBytes"]) == (len(UP), len(DOWN))
        assert store._read(record, "RAW_UPLOAD", 0, len(UP) + 1) == UP
        assert store._read(record, "RAW_DOWNLOAD", 0, len(DOWN) + 1) == DOWN
        assert len([v for n, v in rows if v["kind"] == "dhcp"]) == 5
        old = dict(id="example", bssid=AP, deviceMac=DEVICE, kind="wpa_handshake", summary="old-summary")
        store.record(old)
        for _ in range(2):
            store.reset(True)
            store.record(dict(old, summary="updated-summary"))
            assert store.latest == 0 and not store.summaries and not store.updated_ids
            assert not store._search("DHCP", 0, 500)["hits"] and not store._records([1], "")["entries"][0]["record"]
            assert store.db.execute("SELECT count(*) FROM records WHERE id<0").fetchone()[0] >= 2
        store.record(dict(id="fresh", bssid=AP, deviceMac=DEVICE, kind="dhcp", summary="fresh DHCP"))
        assert store.latest == 1 and len(store._search("fresh", 0, 1)["hits"]) == 1
    finally:
        reader.close()
        store.close()


def content(session, record, channel, limit=65536):
    offset, result = 0, bytearray()
    while True:
        page = session.query(op="detail", id=record, cursor=offset, channel=channel, limit=limit)
        chunk = base64.b64decode(page["dataBase64"], validate=True)
        assert page["cursor"] == offset and len(chunk) <= limit and page["nextCursor"] == offset + len(chunk)
        result.extend(chunk)
        if page["complete"]:
            assert len(result) == page["totalBytes"]
            return bytes(result)
        assert chunk
        offset = page["nextCursor"]


def datagram_parity(args):
    path = args.directory / "datagrams.pcap"
    expected = datagram_fixture(path)
    legacy(args, path, expected)
    library = load_library(args.library)
    session = Native(library, args.directory / "datagram-native", 64 << 20, 16 << 20)
    try:
        session.invoke(library.pcapparser_import, 1, os.fsencode(path))
        session.wait_history()
        rows = session.query(op="records")["values"]
        actual = [(r["kind"], r["uploadBytes"]) for r in rows]
        assert actual == [(kind, len(data)) for kind, data in expected], actual
        for row, (_, data) in zip(rows, expected):
            assert content(session, row["id"], "rawUpload") == data, row["kind"]
        assert [r["messageType"] for r in rows if r["kind"] == "dhcp"] == [0, 1, 3]
        session.query(op="clear", handshakesOnly=True)
        assert session.query(op="health")["recordCount"] == 0
        retained = args.directory / "retained-fragments.pcap"
        session.export(retained)
        assert list(packets(retained)) == list(packets(path))[4:]
        assert session.query(op="integrity")["foreignKeyViolations"] == 0
    finally:
        session.close()


def native(args, path):
    library = load_library(args.library)
    session = Native(library, args.directory / "native", 64 << 20, 16 << 20)
    try:
        session.invoke(library.pcapparser_import, 1, os.fsencode(path))
        health = session.wait_history()
        assert health["recordCount"] == 6, health
        [item] = session.query(op="records", kind="tcp")["values"]
        assert item["complete"] and (item["uploadBytes"], item["downloadBytes"]) == (len(UP), len(DOWN))
        for limit in (65536, 8191):
            assert content(session, item["id"], "rawUpload", limit) == UP
            assert content(session, item["id"], "rawDownload", limit) == DOWN
        dhcp = session.query(op="records", kind="dhcp")["values"]
        assert [d["messageType"] for d in dhcp] == [1, 2, 3, 3, 5]
        detail = json.loads(content(session, dhcp[-1]["id"], "detail", 127))
        assert [(d["type"], d["count"]) for d in detail["exchange"]] == [(1, 1), (2, 1), (3, 2), (5, 1)]
        assert detail["transactionId"] == 0xf123cdef and detail["leaseSeconds"] == 7200
        assert detail["routers"] == ["192.0.2.1"] and detail["dnsServers"] == ["192.0.2.53"]
        assert detail["assignedAddress"] == dhcp[2]["requestedAddress"] == "192.0.2.2"
        output = args.directory / "export.pcap"
        session.export(output)
        frames = list(packets(path))
        assert list(packets(output)) == frames
        assert health["retainedCaptureBytes"] == output.stat().st_size - 24
        assert health["capturedBytes"] == sum(frame[2] for frame in frames)
        assert health["nonHandshakeBytes"] == sum(16 + frame[2] for frame in frames[:-5])
        session.query(op="clear", handshakesOnly=True)
        assert session.query(op="health")["recordCount"] == 0
        device = session.query(op="device", bssid=AP, mac=DEVICE)
        assert device["name"] == "parity-device" and not device["communicationCount"]
        retained = args.directory / "retained.pcap"
        session.export(retained)
        assert list(packets(retained)) == frames[-5:]
        assert output.stat().st_size - retained.stat().st_size == health["nonHandshakeBytes"]
        assert session.query(op="integrity")["foreignKeyViolations"] == 0
        print(json.dumps(dict(status="passed", frames=len(frames), upload=len(UP), download=len(DOWN), dhcp=len(dhcp))))
    finally:
        session.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for name in ("library", "legacy", "directory"):
        parser.add_argument(name, type=Path)
    options = parser.parse_args()
    options.directory.mkdir(parents=True)
    capture = options.directory / "binary.pcap"
    fixture(capture)
    legacy(options, capture)
    datagram_parity(options)
    native(options, capture)
