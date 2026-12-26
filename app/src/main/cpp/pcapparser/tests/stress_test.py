#!/usr/bin/env python3
"""Generate and replay bounded-memory, multi-gigabyte local UDP fixtures."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import random
import resource
import sqlite3
import statistics
import struct
import threading
import time

from native_reference import Native, load_library


def checksum(data):
    values = struct.unpack("!" + "H" * (len(data) // 2), data)
    value = sum(values)
    while value >> 16:
        value = (value & 65535) + (value >> 16)
    return ~value & 65535


def generate(args):
    if args.directory.exists():
        raise ValueError("Choose a new fixture directory")
    args.directory.mkdir(parents=True)
    randomizer = random.Random(args.seed)
    payloads = [randomizer.randbytes(args.payload_bytes) if i % 4 == 0 else
                (f"fixture-seed-{args.seed}-block-{i} text payload\n".encode() * (args.payload_bytes // 20 + 1))[:args.payload_bytes]
                for i in range(256)]
    templates = []
    for i in range(args.devices):
        ap = bytes((2, 240, 0, 0, (i // 32) >> 8, (i // 32) & 255))
        mac = bytes((2, 241)) + (i + 1).to_bytes(4, "big")
        dot11 = struct.pack("<HH", 0x0108, 0) + ap + mac + bytes((2, 242, 0, 0, 0, 1))
        source = bytes((10, i // 65025, i // 255 % 255, i % 255 + 1))
        ip = bytearray(struct.pack("!BBHHHBBH4s4s", 0x45, 0, args.payload_bytes + 28, i & 65535, 0, 64, 17, 0,
                                   source, bytes((192, 0, 2, 1))))
        ip[10:12] = struct.pack("!H", checksum(ip))
        udp = struct.pack("!HHHH", 10000 + i % 50000, 9000, args.payload_bytes + 8, 0)
        templates.append(dot11 + b"\0\0\xaa\xaa\x03\0\0\0\x08\0" + ip + udp)
    length = len(templates[0]) + args.payload_bytes
    count = (args.bytes + length - 1) // length
    path = args.directory / "stress.pcap"
    with path.open("xb") as output:
        output.write(struct.pack("<IHHIIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, 105))
        for index in range(count):
            timestamp = 1_800_100_000_000_000 + index * 1000
            seconds, micros = divmod(timestamp, 1_000_000)
            output.write(struct.pack("<IIII", seconds, micros, length, length))
            header = templates[index % len(templates)]
            output.write(header[:22] + struct.pack("<H", (index & 4095) << 4) + header[24:])
            payload = payloads[index % len(payloads)]
            output.write(index.to_bytes(8, "little") + payload[8:])
    manifest = dict(seed=args.seed, packets=count, capturedBytes=count * length, payloadBytes=args.payload_bytes,
                    devices=args.devices, fileBytes=path.stat().st_size)
    (args.directory / "manifest.json").write_text(json.dumps(manifest, sort_keys=True), encoding="ascii")
    print(json.dumps(manifest, sort_keys=True))


def protected(directory):
    with sqlite3.connect(f"file:{directory / 'capture.sqlite'}?mode=ro", uri=True) as db:
        result = {}
        for priority in (1, 2, 3):
            digest = hashlib.sha256()
            count = 0
            for (payload,) in db.execute("SELECT payload FROM packets WHERE priority=? ORDER BY id", (priority,)):
                digest.update(len(payload).to_bytes(4, "little"))
                digest.update(payload)
                count += 1
            result[priority] = (count, digest.hexdigest())
        return result


def allocated(directory):
    return sum((path.stat().st_size + 4095) // 4096 * 4096 for path in directory.iterdir() if path.is_file())


def rss():
    with Path("/proc/self/status").open() as status:
        for line in status:
            if line.startswith("VmRSS:"):
                return int(line.split()[1]) * 1024
    raise RuntimeError("Cannot read resident memory")


def run(args):
    if args.directory.exists():
        raise ValueError("Choose a new native session directory")
    fixture = json.loads((args.fixture / "manifest.json").read_text())
    context = json.loads((args.environment / "manifest.json").read_text())
    library = load_library(args.library)
    disk = args.disk_mib * 1024 * 1024
    memory = args.memory_mib * 1024 * 1024
    session = Native(library, args.directory, disk, memory)
    samples, delays, failures = [], [], []
    done = threading.Event()
    try:
        for credential in context["credentials"]:
            session.credential(credential["ssid"].encode(), credential["password"])
        session.wait_history()
        session.invoke(library.pcapparser_import, 1, os.fsencode(args.environment / "environment.pcap"))
        session.wait_history()
        session.invoke(library.pcapparser_flush)
        initial = protected(args.directory)
        assert all(value[0] for value in initial.values()), initial
        before = session.query(op="health")

        def import_stream():
            try:
                session.invoke(library.pcapparser_import, 2, os.fsencode(args.fixture / "stress.pcap"))
                session.wait_history()
            except BaseException as error:
                failures.append(error)
            finally:
                done.set()

        started = time.perf_counter()
        worker = threading.Thread(target=import_stream)
        worker.start()
        monitoring_error = None
        try:
            while not done.wait(0.1):
                query_started = time.perf_counter()
                health = session.query(op="health")
                delays.append(time.perf_counter() - query_started)
                used = allocated(args.directory)
                assert used <= disk, (used, disk)
                assert health["diskBytes"] <= disk and not health["historyError"] and not health["contentError"], health
                samples.append((health["packets"], rss()))
        except BaseException as error:
            monitoring_error = error
        finally:
            worker.join()
        if monitoring_error:
            raise monitoring_error
        if failures:
            raise failures[0]
        elapsed = time.perf_counter() - started
        session.invoke(library.pcapparser_flush)
        health = session.query(op="health")
        assert health["packets"] == before["packets"] + fixture["packets"], health
        assert health["capturedBytes"] == before["capturedBytes"] + fixture["capturedBytes"], health
        assert health["droppedPackets"] == 0 and health["evictedPackets"] > 0, health
        assert protected(args.directory) == initial, "Low priority traffic displaced protected packets"
        assert allocated(args.directory) <= disk
        check = session.query(op="integrity")
        assert check["integrity"] == "ok" and check["foreignKeyViolations"] == 0, check
        warm = [value for packets, value in samples if packets > before["packets"] + fixture["packets"] // 4]
        assert warm, "Load completed too quickly to sample memory"
        assert max(warm) - min(warm) <= max(memory, 32 * 1024 * 1024), "Resident memory did not stabilize after warmup"
        assert max(warm) <= memory * 2 + 64 * 1024 * 1024, "Resident memory exceeded the test working-set envelope"
        session.close()
        session = Native(library, args.directory, disk, memory)
        reopened = session.query(op="health")
        assert reopened["packets"] == health["packets"] and reopened["recordCount"] == health["recordCount"], "Restart lost committed state"
        print(json.dumps(dict(capturedBytes=fixture["capturedBytes"], packets=fixture["packets"], elapsedSeconds=elapsed,
            inputMiBPerSecond=fixture["capturedBytes"] / 1048576 / elapsed, peakRssKiB=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
            steadyRssMinimumBytes=min(warm), steadyRssMaximumBytes=max(warm), sampleCount=len(samples),
            healthQueryP95Millis=sorted(delays)[min(len(delays) - 1, int(len(delays) * .95))] * 1000,
            healthQueryMaxMillis=max(delays) * 1000, healthQueryMedianMillis=statistics.median(delays) * 1000,
            protectedPacketCounts={key: value[0] for key, value in initial.items()}, health=reopened), sort_keys=True))
    finally:
        session.close()


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    generator = commands.add_parser("generate")
    generator.add_argument("directory", type=Path)
    generator.add_argument("--bytes", type=int, default=2 * 1024 * 1024 * 1024)
    generator.add_argument("--payload-bytes", type=int, default=16384)
    generator.add_argument("--devices", type=int, default=128)
    generator.add_argument("--seed", type=int, default=0x53545253)
    runner = commands.add_parser("run")
    runner.add_argument("library", type=Path)
    runner.add_argument("environment", type=Path)
    runner.add_argument("fixture", type=Path)
    runner.add_argument("directory", type=Path)
    runner.add_argument("--disk-mib", type=int, default=64)
    runner.add_argument("--memory-mib", type=int, default=32)
    args = parser.parse_args()
    if args.command == "generate":
        if not 8 <= args.payload_bytes <= 32000 or not 1 <= args.devices <= 65025 or args.bytes < 1:
            parser.error("Unsupported fixture dimensions")
        generate(args)
    else:
        run(args)


if __name__ == "__main__":
    main()
