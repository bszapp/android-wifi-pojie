#!/usr/bin/env python3
"""Verify interrupted transactions and credential replay after process termination."""

import argparse
import ctypes
import json
import os
from pathlib import Path
import subprocess
import sys

from native_reference import Native, load_library


def library_at(path):
    library = load_library(path)
    library.pcapparser_packet.argtypes = [ctypes.c_void_p, ctypes.c_uint64, ctypes.c_uint64,
        ctypes.c_uint32, ctypes.c_uint32, ctypes.c_void_p, ctypes.c_size_t, ctypes.POINTER(ctypes.c_void_p)]
    library.pcapparser_packet.restype = ctypes.c_int
    return library


def fixture_packet():
    return bytes.fromhex("080100000200000000010200000000020200000000030000aaaa0300000088b5") + b"recovery fixture"


def worker(args):
    library = library_at(args.library)
    session = Native(library, args.directory, 128 * 1024 * 1024, 32 * 1024 * 1024)
    if args.worker == "transaction":
        packet = fixture_packet()
        for index in range(256):
            session.invoke(library.pcapparser_packet, 1, 1_800_200_000_000_000_000 + index, 105, len(packet), packet, len(packet))
        session.invoke(library.pcapparser_flush)
        print(json.dumps(dict(stage="committed", health=session.query(op="health"))), flush=True)
        session.invoke(library.pcapparser_packet, 1, 1_800_200_000_000_001_000, 105, len(packet), packet, len(packet))
        print(json.dumps(dict(stage="uncommitted")), flush=True)
    else:
        manifest = json.loads((args.environment / "manifest.json").read_text())
        session.invoke(library.pcapparser_import, 1, os.fsencode(args.environment / "environment.pcap"))
        for credential in manifest["credentials"]:
            session.credential(credential["ssid"].encode(), credential["password"])
        notices = session.query(op="records", kind="wpa_handshake")["count"]
        print(json.dumps(dict(stage="credential", health=session.query(op="health"), notices=notices)), flush=True)
    sys.stdin.buffer.read(1)
    session.close()


def terminated(args, mode, directory):
    command = [sys.executable, str(Path(__file__).resolve()), str(args.library), str(args.environment),
               str(directory), "--worker", mode]
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as process:
        try:
            first = process.stdout.readline()
            if not first:
                raise RuntimeError(process.stderr.read())
            event = json.loads(first)
            if mode == "transaction":
                assert event["stage"] == "committed" and event["health"]["packets"] == 256, event
                second = process.stdout.readline()
                assert second and json.loads(second)["stage"] == "uncommitted", second
            else:
                assert event["stage"] == "credential", event
            process.kill()
            process.wait(timeout=30)
            assert process.returncode < 0, process.returncode
            return event
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=30)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("library", type=Path)
    parser.add_argument("environment", type=Path)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--worker", choices=("transaction", "history"))
    args = parser.parse_args()
    if args.worker:
        worker(args)
        return
    transaction = args.directory / "transaction"
    history = args.directory / "history"
    if args.directory.exists():
        parser.error("Choose a new test directory")
    args.directory.mkdir(parents=True)
    terminated(args, "transaction", transaction)
    library = library_at(args.library)
    session = Native(library, transaction, 128 * 1024 * 1024, 32 * 1024 * 1024)
    try:
        state = session.query(op="health")
        assert state["packets"] == state["retainedPackets"] == state["recordCount"] == 256, state
        check = session.query(op="integrity")
        assert check["integrity"] == "ok" and check["foreignKeyViolations"] == 0, check
    finally:
        session.close()
    interrupted = terminated(args, "history", history)
    manifest = json.loads((args.environment / "manifest.json").read_text())
    expected = sum(row["count"] for row in manifest["expected"])
    session = Native(library, history, 128 * 1024 * 1024, 32 * 1024 * 1024)
    try:
        state = session.wait_history()
        notices = session.query(op="records", kind="wpa_handshake")["count"]
        assert notices == interrupted["notices"], "Recovery changed the number of published notices"
        assert state["packets"] == manifest["packets"] and state["recordCount"] == expected + notices, state
        check = session.query(op="integrity")
        assert check["integrity"] == "ok" and check["foreignKeyViolations"] == 0, check
        print(json.dumps(dict(status="passed", committedPacketsRetained=256, uncommittedPacketsRolledBack=1,
            historyWasPending=interrupted["health"]["historyPending"], recoveredRecords=state["recordCount"], health=state), sort_keys=True))
    finally:
        session.close()


if __name__ == "__main__":
    main()
