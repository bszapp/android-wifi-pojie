#!/usr/bin/env python3
"""Generate deterministic local captures with explicit test-only credentials."""

import argparse
import collections
import gzip
import hashlib
import hmac
import importlib
import json
from pathlib import Path
import random
import struct
import sys

from cryptography.hazmat.primitives.ciphers.aead import AESCCM
from scapy.layers.dhcp import BOOTP, DHCP
from scapy.layers.dns import DNS, DNSQR
from scapy.layers.inet import ICMP, IP, TCP, UDP, fragment
from scapy.layers.l2 import ARP
from scapy.packet import Raw


def address(value):
    return ":".join(f"{byte:02x}" for byte in value)


class Writer:
    def __init__(self, path):
        self.file = path.open("xb")
        self.file.write(struct.pack("<IHHIIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, 105))
        self.count = self.bytes = 0
        self.timestamp_us = 1_800_000_000_000_000

    def packet(self, data):
        self.timestamp_us += 1000
        seconds, micros = divmod(self.timestamp_us, 1_000_000)
        self.file.write(struct.pack("<IIII", seconds, micros, len(data), len(data)))
        self.file.write(data)
        self.count += 1
        self.bytes += len(data)

    def close(self):
        self.file.close()


class Environment:
    def __init__(self, args):
        self.args = args
        self.random = random.Random(args.seed)
        sys.path.insert(0, str(args.legacy.resolve()))
        self.legacy = importlib.import_module("monitor_decrypt")
        self.writer = Writer(args.directory / "environment.pcap")
        self.networks = []
        self.expected = collections.Counter()
        self.next_mac = 1

    def mac(self):
        value = bytes((2,)) + self.next_mac.to_bytes(5, "big")
        self.next_mac += 1
        return value

    def management(self, network, client, subtype, body, download=False):
        ap = network["ap"]
        receiver, transmitter = (client["mac"], ap) if download else (ap, client["mac"])
        header = struct.pack("<HH", subtype << 4, 0) + receiver + transmitter + ap + b"\0\0"
        self.writer.packet(header + body)

    def data(self, network, client, payload, download=False, encrypted=True, amsdu=False):
        ap, mac = network["ap"], client["mac"]
        receiver, transmitter = (mac, ap) if download else (ap, mac)
        sequence = client["sequence"] & 4095
        client["sequence"] += 1
        protected = encrypted and network["mode"] != "open"
        flags = 0x0088 | (0x0200 if download else 0x0100) | (0x4000 if protected else 0)
        header = struct.pack("<HH", flags, 0) + receiver + transmitter + ap + struct.pack("<H", sequence << 4) + bytes((128 if amsdu else 0, 0))
        if protected:
            client["pn"] += 1
            pn = client["pn"].to_bytes(6, "little")
            ccmp = pn[:2] + bytes((0, 32)) + pn[2:]
            nonce = b"\0" + transmitter + pn[::-1]
            aad = bytes((header[0] & 0x8F, header[1] & 0xC7)) + header[4:22] + b"\0\0\0\0"
            payload = ccmp + client["cipher"].encrypt(nonce, payload, aad)
        self.writer.packet(header + payload)

    def network_packet(self, network, client, value, download=False, ether_type=0x0800):
        self.data(network, client, b"\xaa\xaa\x03\0\0\0" + struct.pack(">H", ether_type) + bytes(value), download)

    def handshake(self, network, client):
        pmk = hashlib.pbkdf2_hmac("sha1", network["password"].encode(), network["ssid"].encode(), 4096, 32)
        anonce, snonce = self.random.randbytes(32), self.random.randbytes(32)
        ptk = self.legacy.derive_ptk(pmk, address(network["ap"]), address(client["mac"]), anonce, snonce)
        previous_cipher = client.get("cipher")
        next_cipher = AESCCM(ptk[32:48], tag_length=8)
        client["cipher"] = previous_cipher or next_cipher
        for index, flags in enumerate((0x008A, 0x010A, 0x03CA, 0x030A), 1):
            frame = bytearray(99)
            frame[:4] = struct.pack(">BBH", 2, 3, 95)
            frame[4] = 2
            frame[5:9] = struct.pack(">HH", flags, 16)
            frame[9:17] = struct.pack(">Q", 1 if index < 3 else 2)
            frame[17:49] = snonce if index == 2 else anonce if index in (1, 3) else bytes(32)
            if index != 1:
                frame[81:97] = hmac.digest(ptk[:16], bytes(frame), "sha1")[:16]
            self.data(network, client, b"\xaa\xaa\x03\0\0\0\x88\x8e" + frame, index in (1, 3), encrypted=False)
            if previous_cipher and index in (2, 3):
                client["cipher"] = previous_cipher if index == 2 else next_cipher
                query = IP(src=client["ip"], dst="192.0.2.1") / UDP(sport=53000, dport=53) / DNS(
                    id=self.writer.count % 65536, qd=DNSQR(qname=f"rekey-{'old' if index == 2 else 'new'}-{self.writer.count}.example.test"))
                self.network_packet(network, client, query)
                self.expect(network, client, "dns")
        client["cipher"] = next_cipher

    def create_networks(self):
        rsn = bytes.fromhex("0100000fac040100000fac040100000fac020000")
        for index in range(self.args.networks):
            mode = ("open", "known", "delayed", "unknown")[index % 4]
            ssid = f"fixture-{index:04d}-{self.random.randrange(1 << 24):06x}"
            if index % 5 == 0:
                ssid += "-\u6d4b\u8bd5"
            network = dict(ap=self.mac(), ssid=ssid, password=f"fixture-password-{self.random.getrandbits(64):016x}", mode=mode, clients=[])
            self.networks.append(network)
            hidden = index % 3 == 0
            visible = b"" if hidden else ssid.encode()
            elements = bytes((0, len(visible))) + visible
            security = b"" if mode == "open" else bytes((48, len(rsn))) + rsn
            header = struct.pack("<HH", 0x0080, 0) + bytes([255]) * 6 + network["ap"] * 2 + b"\0\0"
            self.writer.packet(header + struct.pack("<QHH", 0, 100, 1 if mode == "open" else 17) + elements + security)
            for device in range(self.args.clients):
                client = dict(mac=self.mac(), ip=f"10.{index // 250}.{index % 250 + 1}.{device + 2}", sequence=0, pn=0)
                network["clients"].append(client)
                name = ssid.encode()
                self.management(network, client, 0, struct.pack("<HH", 1 if mode == "open" else 17, 10) + bytes((0, len(name))) + name + security)
                if mode != "open":
                    self.handshake(network, client)

    def expect(self, network, client, kind, count=1):
        if network["mode"] != "unknown":
            self.expected[(network["ssid"], address(client["mac"]), kind)] += count

    def traffic(self, network, client, round_index):
        source, target = client["ip"], "192.0.2.1"
        if round_index == 0:
            hostname = f"device-{address(client['mac']).replace(':', '')}"
            discover = IP(src="0.0.0.0", dst="255.255.255.255") / UDP(sport=68, dport=67) / BOOTP(chaddr=client["mac"], xid=self.random.getrandbits(32)) / DHCP(options=[("message-type", "discover"), ("hostname", hostname.encode()), "end"])
            self.network_packet(network, client, discover)
            self.expect(network, client, "dhcp")
        domain = f"r{round_index}-{self.random.randrange(1 << 24):06x}.example.test"
        query = IP(src=source, dst=target) / UDP(sport=10000 + round_index % 50000, dport=53) / DNS(id=round_index % 65536, qd=DNSQR(qname=domain))
        self.network_packet(network, client, query)
        self.expect(network, client, "dns")
        if round_index % 2 == 0:
            snap = b"\xaa\xaa\x03\0\0\0\x08\x00" + bytes(query)
            part = network["ap"] + client["mac"] + struct.pack(">H", len(snap)) + snap
            padding = bytes((-len(part)) % 4)
            self.data(network, client, part + padding + part, amsdu=True)
            self.expect(network, client, "dns", 2)
        if round_index % 3 == 0:
            fragments = fragment(query, fragsize=16)
            for value in reversed(fragments):
                self.network_packet(network, client, value)
            self.expect(network, client, "dns")
        arp = ARP(op=1, hwsrc=address(client["mac"]), psrc=source, pdst=target)
        self.network_packet(network, client, arp, ether_type=0x0806)
        self.expect(network, client, "arp")
        self.network_packet(network, client, IP(src=source, dst=target) / ICMP() / Raw(b"echo-fixture"))
        self.expect(network, client, "icmp")
        for _ in range(2):
            value = IP(src=source, dst=target) / UDP(sport=22000, dport=22001) / Raw(self.random.randbytes(self.args.payload_bytes))
            self.network_packet(network, client, value)
        if round_index == 0:
            self.expect(network, client, "udp")
        port = 30000 + round_index % 30000
        body = f"seed={self.args.seed};round={round_index};client={address(client['mac'])};\u6d4b\u8bd5".encode()
        request = b"POST /fixture HTTP/1.1\r\nHost: fixture.example.test\r\nContent-Length: " + str(len(body)).encode() + b"\r\n\r\n" + body
        compressed = gzip.compress(body, mtime=0)
        response = b"HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: " + str(len(compressed)).encode() + b"\r\n\r\n" + compressed
        segments = [(False, 100, "S", b""), (True, 500, "SA", b"")]
        for download, start, data in ((False, 101, request), (True, 501, response)):
            parts = [(download, start + offset, "PA", data[offset:offset + 37]) for offset in range(0, len(data), 37)]
            if len(parts) > 2 and self.random.randrange(2):
                parts[1], parts[2] = parts[2], parts[1]
            segments.extend(parts)
            segments.append((download, start, "PA", data[:37]))
        for download, sequence, flags, data in segments:
            tcp = TCP(sport=80 if download else port, dport=port if download else 80, seq=sequence, flags=flags)
            value = IP(src=target if download else source, dst=source if download else target) / tcp / Raw(data)
            self.network_packet(network, client, value, download)
        self.expect(network, client, "tcp")
        self.expect(network, client, "http")
        if round_index % 2 == 0:
            encoded = bytes(query[DNS])
            data = struct.pack(">H", len(encoded)) + encoded
            for sequence, flags, part in ((1000, "S", b""), (1001, "PA", data[:1]), (1002, "PA", data[1:])):
                packet = IP(src=source, dst=target) / TCP(sport=35000 + round_index % 20000, dport=53, seq=sequence, flags=flags) / Raw(part)
                self.network_packet(network, client, packet)
            self.expect(network, client, "tcp")
            self.expect(network, client, "dns")

    def run(self):
        self.create_networks()
        try:
            for round_index in range(self.args.rounds):
                clients = [(network, client) for network in self.networks for client in network["clients"]]
                self.random.shuffle(clients)
                for network, client in clients:
                    if self.args.rekey_every and round_index and round_index % self.args.rekey_every == 0 and network["mode"] != "open":
                        self.handshake(network, client)
                    self.traffic(network, client, round_index)
        finally:
            self.writer.close()
        credentials = []
        for network in self.networks:
            if network["mode"] in ("known", "delayed"):
                credentials.append(dict(ssid=network["ssid"], password=network["password"], phase=network["mode"]))
        result = dict(seed=self.args.seed, packets=self.writer.count, capturedBytes=self.writer.bytes,
            networks=len(self.networks), rekeyEvery=self.args.rekey_every, credentials=credentials,
            expected=[dict(ssid=ssid, mac=mac, kind=kind, count=count) for (ssid, mac, kind), count in sorted(self.expected.items())])
        (self.args.directory / "manifest.json").write_text(json.dumps(result, ensure_ascii=True, sort_keys=True), encoding="ascii")
        print(json.dumps(dict(directory=str(self.args.directory), packets=self.writer.count, capturedBytes=self.writer.bytes, networks=len(self.networks)), sort_keys=True))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    parser.add_argument("--legacy", type=Path, required=True)
    parser.add_argument("--seed", type=int, default=0x50434150)
    parser.add_argument("--networks", type=int, default=16)
    parser.add_argument("--clients", type=int, default=3)
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--payload-bytes", type=int, default=512)
    parser.add_argument("--rekey-every", type=int, default=0)
    args = parser.parse_args()
    if args.directory.exists():
        parser.error("Choose a new output directory")
    if not 4 <= args.networks <= 1000 or not 1 <= args.clients <= 200 or not 1 <= args.rounds or not 1 <= args.payload_bytes <= 32000 or args.rekey_every < 0:
        parser.error("Unsupported generator dimensions")
    args.directory.mkdir(parents=True)
    Environment(args).run()


if __name__ == "__main__":
    main()
