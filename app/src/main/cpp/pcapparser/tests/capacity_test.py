#!/usr/bin/env python3
"""Check late known credentials after a generated capture has already rolled."""

import argparse
import json
import os
from pathlib import Path
import sqlite3
import time

from native_reference import Native, load_library


def allocated(directory):
    return sum((path.stat().st_size + 4095) // 4096 * 4096 for path in directory.iterdir() if path.is_file())


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("library", type=Path)
    parser.add_argument("environment", type=Path)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--disk-mib", type=int, default=8)
    args = parser.parse_args()
    if args.directory.exists():
        parser.error("Choose a new native session directory")
    disk = args.disk_mib * 1024 * 1024
    manifest = json.loads((args.environment / "manifest.json").read_text())
    library = load_library(args.library)
    session = Native(library, args.directory, disk, 8 * 1024 * 1024)
    started = time.perf_counter()
    maximum_disk = maximum_query = 0
    try:
        session.invoke(library.pcapparser_import, 1, os.fsencode(args.environment / "environment.pcap"))
        before = session.wait_history()
        assert before["packets"] == manifest["packets"] and before["evictedPackets"] > 0 and before["droppedPackets"] == 0, before
        for credential in manifest["credentials"]:
            session.credential(credential["ssid"].encode(), credential["password"])
        deadline = time.monotonic() + 180
        while True:
            query_started = time.perf_counter()
            health = session.query(op="health")
            maximum_query = max(maximum_query, time.perf_counter() - query_started)
            maximum_disk = max(maximum_disk, allocated(args.directory))
            assert maximum_disk <= disk and health["diskBytes"] <= disk, (health, maximum_disk)
            assert not health["historyError"] and not health["contentError"], health
            if not health["historyPending"]:
                break
            assert time.monotonic() < deadline, health
            time.sleep(.01)
        assert health["packets"] == before["packets"] and health["capturedBytes"] == before["capturedBytes"], health
        assert health["droppedPackets"] == 0 and health["recordCount"] > 0, health
        check = session.query(op="integrity")
        assert check["integrity"] == "ok" and check["foreignKeyViolations"] == 0, check
        with sqlite3.connect(f"file:{args.directory / 'capture.sqlite'}?mode=ro", uri=True) as db:
            skips = dict(db.execute("SELECT key,value FROM meta WHERE key='analysisCapacitySkips'")).get("analysisCapacitySkips", 0)
            retained = dict(db.execute("SELECT priority,count(*) FROM packets GROUP BY priority"))
            query = "SELECT count(*) FROM packets p WHERE encrypted=1 AND decoded=0 AND EXISTS(SELECT 1 FROM known_keys k WHERE k.bssid=p.bssid AND k.mac=p.mac)"
            undecoded = db.execute(query).fetchone()[0]
        assert undecoded == 0, "Retained known-context packets remained undecoded after replay"
        assert health["analysisCapacitySkips"] == skips, "Capacity skips were absent from health"
        session.close()
        session = Native(library, args.directory, disk, 8 * 1024 * 1024)
        reopened = session.wait_history()
        assert reopened["packets"] == health["packets"] and reopened["recordCount"] == health["recordCount"], reopened
        print(json.dumps(dict(status="passed", scope="quota and integrity under rolling late-credential replay; not complete-record parity",
            elapsedSeconds=time.perf_counter() - started, maximumSampledDiskBytes=maximum_disk, queryMaxMillis=maximum_query * 1000,
            analysisCapacitySkips=skips, retainedKnownContextUndecodedPackets=undecoded, retainedByPriority=retained, before=before, after=reopened), sort_keys=True))
    finally:
        session.close()


if __name__ == "__main__":
    main()
