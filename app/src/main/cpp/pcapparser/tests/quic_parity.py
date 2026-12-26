#!/usr/bin/env python3
"""Offline QUIC Initial metadata parity. Use only generated ClientHello data."""
import argparse
import importlib
import json
import os
from pathlib import Path
import struct
import sys

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from scapy.all import Dot11, LLC, SNAP, IP, UDP, Raw, PcapWriter
from native_reference import Native, load_library
from python_baseline import Sink, placeholder
from tcp_binary_parity import AP, DEVICE, content


def hello(ech=False):
    def sized(value):
        return struct.pack('>H', len(value)) + value
    server = b'\0\0' + sized(sized(b'\0' + sized(b'example.test')))
    extensions = server + (b'\xfe\x0d\x00\x01\0' if ech else b'')
    body = b'\x03\x03' + bytes(range(32)) + b'\0\0\x02\x13\x01\x01\0' + sized(extensions)
    return b'\x01' + len(body).to_bytes(3, 'big') + body


def initial(module, version, seq, offset, part):
    def number(n):
        return struct.pack('>H', 0x4000 | n)
    dcid = b'fixture1'
    key, iv, hp = module.quic_initial_keys(version, dcid)
    prefix = bytes([0xc1 if version == 1 else 0xd1]) + struct.pack('>I', version) + b'\x08' + dcid + b'\0\0'
    frames = b'\x01\x06' + number(offset) + number(len(part)) + part
    frames = frames.ljust(1200 - len(prefix) - 20, b'\0')
    header = prefix + number(len(frames) + 18) + struct.pack('>H', seq)
    payload = AESGCM(key).encrypt((int.from_bytes(iv, 'big') ^ seq).to_bytes(12, 'big'), frames, header)
    cipher = Cipher(algorithms.AES(hp), modes.ECB()).encryptor()
    mask = cipher.update(payload[2:18]) + cipher.finalize()
    return bytes([header[0] ^ (mask[0] & 15)]) + header[1:-2] + bytes([header[-2] ^ mask[1], header[-1] ^ mask[2]]) + payload


def fixture(path):
    module = importlib.import_module('monitor_decrypt')
    body = hello()
    cases = []
    for version in (1, 0x6b3343cf):
        first = initial(module, version, 0, 0, body[:29])
        last = initial(module, version, 1, 29, body[29:])
        full = initial(module, version, 0, 0, body)
        cases.extend([([full], 'https', 'example.test'), ([last, first], 'https', 'example.test'),
                      ([first + last], 'https', 'example.test'), ([first, first, last], 'https', 'example.test'),
                      ([initial(module, version, 0, 0, hello(True))], 'https', ''), ([first], 'https', ''),
                      ([full[:-1]], 'udp', ''), ([full[:-1] + bytes([full[-1] ^ 1])], 'udp', '')])
    with PcapWriter(str(path), linktype=105, sync=True) as writer:
        n = 0
        for i, (packets, _, _) in enumerate(cases):
            for data in packets:
                frame = Dot11(type=2, subtype=0, FCfield='to-DS', addr1=AP, addr2=DEVICE,
                              addr3='02:00:00:00:00:03') / LLC() / SNAP() / IP(src='192.0.2.2', dst='192.0.2.1') / \
                        UDP(sport=14000 + i, dport=443) / Raw(data)
                frame.time = 1800400000 + n / 1000
                writer.write(frame)
                n += 1
    return cases


def legacy(directory, path):
    module = importlib.import_module('monitor_stats')
    module.build_hc22000 = placeholder
    store = module.MonitorCommunicationStore(str(directory / 'python'))
    reader = module.GrowingPcapReader(str(path))
    analysis, sink = module.CaptureAnalysis(), Sink(store)
    try:
        while batch := reader.read_available(max_packets=128, max_bytes=1024 * 1024):
            for item in batch:
                packet = module.decode_packet(item[0], item[2]); packet.time = item[5]
                analysis.consume(item, packet, reader.global_header, sink)
            analysis.publish(reader.global_header, sink, batch[-1][5])
        analysis.decoder.flush_details(sink, force=True)
        store.commit()
        return [json.loads(v) for v, in store.db.execute('SELECT metadata FROM records ORDER BY id')]
    finally:
        reader.close(); store.close()


def main():
    parser = argparse.ArgumentParser()
    for name in ('library', 'legacy', 'directory'):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    sys.path.insert(0, str(args.legacy.resolve()))
    args.directory.mkdir(parents=True)
    path = args.directory / 'quic.pcap'
    cases = fixture(path)
    old = legacy(args.directory, path)
    lib = load_library(args.library)
    session = Native(lib, args.directory / 'native', 32 << 20, 16 << 20)
    try:
        session.invoke(lib.pcapparser_import, 1, os.fsencode(path))
        session.wait_history()
        values = session.query(op='records', limit=100)['values']
        assert len(old) == len(cases) == len(values), (len(old), len(cases), len(values))
        for i, ((packets, kind, domain), record, reference) in enumerate(zip(cases, values, old)):
            assert (record['kind'], record.get('domain', '')) == (kind, domain), i
            for field in ('kind', 'domain', 'summary', 'url', 'uploadBytes', 'downloadBytes'):
                assert (record.get(field) or '') == (reference.get(field) or ''), (i, field, record.get(field), reference.get(field))
            assert content(session, record['id'], 'rawUpload') == b''.join(packets)
            if domain:
                assert content(session, record['id'], 'detail').decode().count('example.test') == 1
        print(json.dumps(dict(status='passed', cases=len(values), versions=[1, 2])))
    finally:
        session.close()


if __name__ == '__main__':
    main()
