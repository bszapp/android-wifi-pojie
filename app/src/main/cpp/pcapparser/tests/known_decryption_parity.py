#!/usr/bin/env python3
"""Compare standard decryption with fixed, explicitly known fixture secrets."""

import argparse
import base64
import collections
import ctypes
import hashlib
import hmac
import importlib
import json
import os
from pathlib import Path
import sqlite3
import struct
import sys

from cryptography.hazmat.primitives.ciphers.aead import AESCCM, AESGCM
from cryptography.hazmat.primitives.cmac import CMAC
from cryptography.hazmat.primitives.ciphers.algorithms import AES
from cryptography.hazmat.primitives.ciphers import Cipher
from cryptography.hazmat.decrepit.ciphers.algorithms import ARC4
from cryptography.hazmat.primitives.keywrap import aes_key_wrap
from scapy.all import BOOTP, DHCP, DNS, DNSQR, IP, UDP
from scapy.modules.krack.crypto import gen_TKIP_RC4_key, michael
import zlib

from native_reference import Native, load_library
from python_baseline import Sink, placeholder
from random_environment import Writer, address


PASSWORD = "known-fixture-password"


class Fixture:
    def __init__(self, directory, legacy):
        self.writer = Writer(directory / "known.pcap")
        self.legacy = legacy
        self.cases = []

    def begin(self, name, cipher=4, akm=2, password=PASSWORD, wpa=False):
        index = len(self.cases) + 1
        case = dict(name=name, ap=bytes((2, 0, 0, 1, 0, index)), mac=bytes((2, 0, 0, 2, 0, index)),
                    ssid=("known-" + name).encode(), password=password, cipher=cipher, akm=akm, wpa=wpa, pn=0, group_pn=0)
        case["rsn"] = b"\x30\x14\x01\x00\x00\x0f\xac" + bytes((cipher,)) + b"\x01\x00\x00\x0f\xac" + bytes((cipher,)) + b"\x01\x00\x00\x0f\xac" + bytes((akm,)) + b"\x00\x00"
        if wpa:
            case["rsn"] = b"\xdd\x16\x00\x50\xf2\x01\x01\x00\x00\x50\xf2" + bytes((cipher,)) + b"\x01\x00\x00\x50\xf2" + bytes((cipher,)) + b"\x01\x00\x00\x50\xf2\x02"
        self.cases.append(case)
        name_element = bytes((0, len(case["ssid"]))) + case["ssid"]
        header = struct.pack("<HH", 0x80, 0) + b"\xff" * 6 + case["ap"] * 2 + b"\0\0"
        self.writer.packet(header + struct.pack("<QHH", 0, 100, 17) + name_element + case["rsn"])
        header = b"\0\0\0\0" + case["ap"] + case["mac"] + case["ap"] + b"\0\0"
        self.writer.packet(header + struct.pack("<HH", 17, 10) + name_element + case["rsn"])
        return case

    def data(self, case, body, download=False, group=False, key=None, corrupt_mic=False):
        protected = key is not None
        flags = 0x08 | (0x200 if download else 0x100) | (0x4000 if protected else 0)
        receiver = b"\xff" * 6 if group else case["mac"] if download else case["ap"]
        transmitter = case["ap"] if download else case["mac"]
        header = struct.pack("<HH", flags, 0) + receiver + transmitter + case["ap"] + b"\0\0"
        if protected:
            field = "group_pn" if group else "pn"
            case[field] += 1
            pn = case[field].to_bytes(6, "little")
            aad = bytes((header[0] & 0x8f, header[1] & 0xc7)) + header[4:22] + b"\0\0"
            nonce = transmitter + pn[::-1]
            if case["cipher"] == 2:
                mic_key = key[16:24] if group else case["ptk"][48:56] if download else case["ptk"][56:64]
                body += bytes(michael(mic_key, receiver + (case["ap"] if download else case["mac"]) + bytes(4) + body))
                if corrupt_mic:
                    body = body[:-1] + bytes((body[-1] ^ 1,))
                body += struct.pack("<I", zlib.crc32(body) & 0xffffffff)
                rc4_key = gen_TKIP_RC4_key(list(pn), list(transmitter), list(key[:16]))
                encoder = Cipher(ARC4(rc4_key), mode=None).encryptor()
                body = bytes((pn[1], (pn[1] | 0x20) & 0x7f, pn[0], 0x60 if group else 0x20)) + pn[2:] + encoder.update(body)
            else:
                body = (AESGCM(key).encrypt(nonce, body, aad) if case["cipher"] == 8 else
                        AESCCM(key, tag_length=8).encrypt(b"\0" + nonce, body, aad))
                body = pn[:2] + bytes((0, 0x60 if group else 0x20)) + pn[2:] + body
        self.writer.packet(header + body)

    def key_frame(self, case, flags, nonce, key_data=b"", corrupt=False):
        frame = bytearray(99 + len(key_data))
        frame[:9] = struct.pack(">BBHBHH", 2, 3, 95 + len(key_data), 254 if case["wpa"] else 2, flags, 16)
        if case["wpa"] and not flags & 8 and key_data:
            frame[7:9] = struct.pack(">H", len(key_data))
        frame[9:17] = struct.pack(">Q", 1 if not flags & 0x200 else 2)
        frame[17:49] = nonce
        if case["wpa"] and not flags & 8 and key_data:
            frame[49:65] = bytes(range(16))
            encoder = Cipher(ARC4(bytes(frame[49:65]) + case["ptk"][16:32]), mode=None).encryptor()
            key_data = encoder.update(bytes(256) + key_data)[256:]
        frame[97:99] = struct.pack(">H", len(key_data))
        frame[99:] = key_data
        if flags & 0x100:
            if flags & 7 == 3:
                signer = CMAC(AES(case["ptk"][:16])); signer.update(bytes(frame)); signature = signer.finalize()
            else:
                signature = hmac.digest(case["ptk"][:16], frame, "md5" if flags & 7 == 1 else "sha1")[:16]
            frame[81:97] = signature
            if corrupt:
                frame[81] ^= 1
        self.data(case, b"\xaa\xaa\x03\0\0\0\x88\x8e" + frame, download=bool(flags & 0x80))

    def exchange(self, case, partial=False, corrupt_m3=False, gtk=None, selected=True):
        anonce = hashlib.sha256(case["ssid"] + b"ap").digest()
        snonce = hashlib.sha256(case["ssid"] + b"client").digest()
        pmk = hashlib.pbkdf2_hmac("sha1", PASSWORD.encode(), case["ssid"], 4096, 32)
        case["ptk"] = self.legacy.derive_ptk(pmk, address(case["ap"]), address(case["mac"]), anonce, snonce, case["akm"] == 6)
        version = 1 if case["wpa"] else 3 if case["akm"] == 6 else 2
        self.key_frame(case, 0x88 | version, anonce)
        self.key_frame(case, 0x108 | version, snonce, case["rsn"] if selected else b"")
        if partial:
            return
        key_data = b""
        if gtk is not None:
            kde = b"\xdd\x16\x00\x0f\xac\x01\x01\x00" + gtk
            key_data = aes_key_wrap(case["ptk"][16:32], kde)
        self.key_frame(case, (0x13c8 if key_data else 0x3c8) | version, anonce, key_data, corrupt_m3)
        self.key_frame(case, 0x308 | version, bytes(32))

    def dns(self, case, corrupt_mic=False):
        packet = IP(src="192.0.2.2", dst="192.0.2.1") / UDP(sport=53000, dport=53) / DNS(qd=DNSQR(qname=case["name"] + ".example.test"))
        self.data(case, b"\xaa\xaa\x03\0\0\0\x08\0" + bytes(packet), key=case["ptk"][32:48], corrupt_mic=corrupt_mic)

    def dhcp(self, case, key, index):
        packet = IP(src="192.0.2.1", dst="255.255.255.255") / UDP(sport=67, dport=68) / BOOTP(op=2, htype=1, hlen=6, chaddr=case["mac"], xid=index) / DHCP(options=[("message-type", "ack"), "end"])
        self.data(case, b"\xaa\xaa\x03\0\0\0\x08\0" + bytes(packet), download=True, group=True, key=key)

    def create(self):
        for name, cipher, akm in (("ccmp", 4, 2), ("gcmp", 8, 2), ("sha256-ccmp", 4, 6), ("sha256-gcmp", 8, 6)):
            case = self.begin(name, cipher, akm)
            gtk = hashlib.sha256(case["ssid"] + b"gtk").digest()[:16]
            self.exchange(case, gtk=gtk); self.dns(case); self.dhcp(case, gtk, 1)
            for index in (2, 3):
                gtk = hashlib.sha256(case["ssid"] + bytes((index,))).digest()[:16]
                kde = b"\xdd\x16\x00\x0f\xac\x01\x01\x00" + gtk
                self.key_frame(case, 0x1383 if akm == 6 else 0x1382, bytes(32), aes_key_wrap(case["ptk"][16:32], kde))
                self.key_frame(case, 0x303 if akm == 6 else 0x302, bytes(32))
                self.dhcp(case, gtk, index)
            invalid = hashlib.sha256(case["ssid"] + b"invalid").digest()[:16]
            kde = b"\xdd\x16\x00\x0f\xac\x01\x01\x00" + invalid
            self.key_frame(case, 0x1383 if akm == 6 else 0x1382, bytes(32), aes_key_wrap(case["ptk"][16:32], kde), corrupt=True)
            self.dhcp(case, gtk, 4)
            association = b"\0\0\0\0" + case["ap"] + case["mac"] + case["ap"] + b"\0\0"
            self.writer.packet(association + struct.pack("<HH", 17, 10) + bytes((0, len(case["ssid"]))) + case["ssid"] + case["rsn"])
            self.key_frame(case, 0x8b if akm == 6 else 0x8a, hashlib.sha256(case["ssid"] + b"candidate").digest())
            self.dns(case)
        case = self.begin("wpa-rc4-group", wpa=True)
        self.exchange(case); self.dns(case)
        gtk = hashlib.sha256(case["ssid"] + b"gtk").digest()[:16]
        self.key_frame(case, 0x1391, bytes(32), gtk)
        self.key_frame(case, 0x311, bytes(32))
        self.dhcp(case, gtk, 1)
        case = self.begin("wpa-tkip", cipher=2, wpa=True)
        self.exchange(case); self.dns(case)
        self.dns(case, corrupt_mic=True)
        gtk = hashlib.sha256(case["ssid"] + b"gtk").digest()
        self.key_frame(case, 0x1391, bytes(32), gtk)
        self.key_frame(case, 0x311, bytes(32))
        self.dhcp(case, gtk, 1)
        for name, cipher, akm in (("gcmp256", 9, 2), ("ccmp256", 10, 2), ("sha256-tkip", 2, 6), ("sae", 4, 8), ("owe", 4, 18), ("enterprise", 4, 1)):
            self.exchange(self.begin(name, cipher, akm))
        self.exchange(self.begin("partial"), partial=True)
        self.exchange(self.begin("bad-m3"), corrupt_m3=True)
        self.exchange(self.begin("mismatch", password="different-fixture-password"))
        self.exchange(self.begin("unknown-mismatch", password="different-fixture-password"), selected=False)
        self.exchange(self.begin("no-password", password=""))
        self.writer.close()


def legacy_run(args, fixture):
    legacy = importlib.import_module("monitor_stats")
    legacy.build_hc22000 = placeholder
    for case in fixture.cases:
        legacy.CREDENTIALS.update(dict(ssidBase64=base64.b64encode(case["ssid"]).decode(), password=case["password"], credentialEpoch=0))
    store = legacy.MonitorCommunicationStore(str(args.directory / "python"))
    reader = legacy.GrowingPcapReader(str(args.directory / "known.pcap"))
    analysis, sink, last = legacy.CaptureAnalysis(), Sink(store), 0
    try:
        while batch := reader.read_available(max_packets=128, max_bytes=1024 * 1024):
            for record in batch:
                packet = legacy.decode_packet(record[0], record[2]); packet.time = record[5]
                analysis.consume(record, packet, reader.global_header, sink); last = record[5]
            analysis.publish(reader.global_header, sink, last); store.commit()
        return {case["name"]: dict(protocol=analysis.access_points[address(case["ap"])]["devices"][address(case["mac"])]["protocol"],
                status=analysis.access_points[address(case["ap"])]["devices"][address(case["mac"])]["decryptionStatus"]) for case in fixture.cases}, collections.Counter(
                    json.loads(row[0])["kind"] for row in store.db.execute("SELECT metadata FROM records") if json.loads(row[0])["kind"] != "wpa_handshake")
    finally:
        reader.close(); store.close()


def native_run(args, fixture, rolled_m3=False):
    library = load_library(args.library)
    directory = args.directory / ("native-without-m3-source" if rolled_m3 else "native")
    session = Native(library, directory, 64 * 1024 * 1024, 16 * 1024 * 1024)
    try:
        session.invoke(library.pcapparser_import, 1, os.fsencode(args.directory / "known.pcap")); session.wait_history()
        if rolled_m3:
            session.close()
            with sqlite3.connect(directory / "capture.sqlite") as db:
                db.execute("PRAGMA foreign_keys=ON")
                removed = []
                for packet, payload in db.execute("SELECT id,payload FROM packets WHERE subtype='data.eapol'"):
                    flags = int.from_bytes(payload[37:39], "big")
                    if flags & 8 and flags & 128 and flags & 256:
                        removed.append((packet,))
                assert removed, "The source-removal fixture contained no M3 packets"
                db.executemany("DELETE FROM packets WHERE id=?", removed)
                db.commit()
                assert not list(db.execute("PRAGMA foreign_key_check"))
            session = Native(library, directory, 64 * 1024 * 1024, 16 * 1024 * 1024)
        requests = session.query(op="credentialRequests", limit=100)
        assert requests["values"] and all(value["type"] == "credentialRequest" for value in requests["values"])
        assert not session.query(op="credentialRequests", limit=100)["values"], "Credential polling was not rate limited"
        for case in fixture.cases:
            session.credential(case["ssid"], case["password"])
        state = session.wait_history()
        actual = {}
        for case in fixture.cases:
            value = session.query(op="device", bssid=address(case["ap"]), mac=address(case["mac"]))
            actual[case["name"]] = dict(protocol=value["protocol"], status=value["decryptionStatus"])
        counts = collections.Counter(value["kind"] for value in session.query(op="records", limit=100)["values"]
                                     if value["kind"] != "wpa_handshake")
        assert state["packets"] == fixture.writer.count and state["droppedPackets"] == state["evictedPackets"] == 0, state
        assert session.query(op="integrity") == dict(integrity="ok", foreignKeyViolations=0)
        assert not session.query(op="credentialRequests", limit=100)["values"], "Resolved credentials remained pending"
        return actual, counts
    finally:
        session.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("library", type=Path); parser.add_argument("legacy", type=Path); parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    if args.directory.exists():
        parser.error("Choose a new fixture directory")
    args.directory.mkdir(parents=True)
    sys.path.insert(0, str(args.legacy.resolve()))
    fixture = Fixture(args.directory, importlib.import_module("monitor_decrypt")); fixture.create()
    expected, old_counts = legacy_run(args, fixture)
    actual, counts = native_run(args, fixture)
    rolled, rolled_counts = native_run(args, fixture, rolled_m3=True)
    for name, value in (("python", dict(devices=expected, records=old_counts)), ("native", dict(devices=actual, records=counts))):
        (args.directory / (name + ".json")).write_text(json.dumps(value, indent=2, sort_keys=True), encoding="ascii")
    assert actual == expected, "Device protocol/status parity failed; inspect fixture JSON"
    assert counts == old_counts == collections.Counter(dns=10, dhcp=18), (counts, old_counts)
    assert rolled == actual and rolled_counts == counts, "Removing raw M3 while retaining the archived context broke delayed credential replay"
    manifest = dict(packets=fixture.writer.count, recordCounts=counts, cases=[dict(name=case["name"], bssid=address(case["ap"]),
        mac=address(case["mac"]), ssidBase64=base64.b64encode(case["ssid"]).decode(), password=case["password"], **expected[case["name"]]) for case in fixture.cases])
    (args.directory / "expectations.json").write_text(json.dumps(manifest, sort_keys=True), encoding="ascii")
    print(json.dumps(dict(status="passed", packets=fixture.writer.count, cases=len(fixture.cases), records=counts, devices=actual), sort_keys=True))


if __name__ == "__main__":
    main()
