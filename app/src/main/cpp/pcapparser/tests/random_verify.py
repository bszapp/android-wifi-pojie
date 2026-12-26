#!/usr/bin/env python3
"""Check the generated environment against its independently recorded manifest."""

import argparse
import collections
import json
import os
from pathlib import Path
import resource
import sqlite3
import time

from native_reference import Native, load_library


def counts(directory):
    with sqlite3.connect(f"file:{directory / 'capture.sqlite'}?mode=ro", uri=True) as db:
        return collections.Counter({(ssid, mac, kind): count for ssid, mac, kind, count in db.execute(
            "SELECT json_extract(metadata,'$.ssid'),mac,kind,count(*) FROM records WHERE kind!='wpa_handshake' GROUP BY 1,2,3")})


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("library", type=Path)
    parser.add_argument("environment", type=Path)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--credentials-before-input", action="store_true")
    args = parser.parse_args()
    if args.directory.exists():
        parser.error("Choose a new session directory")
    manifest = json.loads((args.environment / "manifest.json").read_text())
    library = load_library(args.library)
    session = Native(library, args.directory, 256 * 1024 * 1024, 32 * 1024 * 1024)
    credential_seconds = []
    try:
        for credential in manifest["credentials"]:
            if credential["phase"] == "known" or args.credentials_before_input:
                began = time.perf_counter()
                session.credential(credential["ssid"].encode(), credential["password"])
                credential_seconds.append(time.perf_counter() - began)
        session.wait_history()
        started = time.perf_counter()
        session.invoke(library.pcapparser_import, 1, os.fsencode(args.environment / "environment.pcap"))
        before = session.wait_history()
        imported = time.perf_counter() - started
        session.invoke(library.pcapparser_flush)
        initial = counts(args.directory)
        summaries = session.query(op="records", kind="wpa_handshake")["count"]
        assert summaries > 0 and before["recordCount"] == sum(initial.values()) + summaries
        delayed_ssids = {c["ssid"] for c in manifest["credentials"] if c["phase"] == "delayed"}
        if not args.credentials_before_input:
            assert not any(key[0] in delayed_ssids for key in initial), "Unknown credentials decoded protected data"
        started = time.perf_counter()
        for credential in manifest["credentials"]:
            if credential["phase"] == "delayed" and not args.credentials_before_input:
                began = time.perf_counter()
                session.credential(credential["ssid"].encode(), credential["password"])
                credential_seconds.append(time.perf_counter() - began)
        after = session.wait_history()
        session.invoke(library.pcapparser_flush)
        replayed = time.perf_counter() - started
        actual = counts(args.directory)
        expected = collections.Counter({(row["ssid"], row["mac"], row["kind"]): row["count"] for row in manifest["expected"]})
        if actual != expected:
            raise AssertionError(json.dumps(dict(missing=list((expected - actual).items()), extra=list((actual - expected).items())), ensure_ascii=True))
        assert after["packets"] == before["packets"] == manifest["packets"]
        assert session.query(op="records", kind="wpa_handshake")["count"] == summaries
        assert after["recordCount"] == sum(expected.values()) + summaries
        assert after["capturedBytes"] == manifest["capturedBytes"]
        assert after["droppedPackets"] == after["evictedPackets"] == 0
        assert after["diskBytes"] <= after["diskLimitBytes"]
        records = session.query(op="records", kind="http", limit=10)
        assert records["values"], "Generated HTTP records are missing"
        for record in records["values"]:
            assert record["complete"], f"HTTP request/response incomplete: {record}"
            head = session.query(op="detail", id=record["id"], channel="requestBody", limit=64)
            assert head["nextCursor"] - head["cursor"] <= 64
            session.query(op="detail", id=record["id"], channel="responseBody", limit=64)
        deadline = time.monotonic() + 30
        while True:
            health = session.query(op="health")
            assert not health["contentError"], health
            if not health["contentPending"]:
                break
            assert time.monotonic() < deadline, "Content jobs did not finish"
            time.sleep(0.005)
        for record in records["values"]:
            request = session.query(op="detail", id=record["id"], channel="requestBody", limit=65536)
            response = session.query(op="detail", id=record["id"], channel="responseBody", limit=65536)
            assert not response["loading"]
            assert request["dataBase64"] == response["dataBase64"], "Generated gzip response differs from request fixture"
        assert session.query(op="integrity")["integrity"] == "ok"
        assert session.query(op="integrity")["foreignKeyViolations"] == 0
        session.close()
        session = Native(library, args.directory, 256 * 1024 * 1024, 32 * 1024 * 1024)
        assert counts(args.directory) == expected, "Restart changed generated communication records"
        print(json.dumps(dict(seed=manifest["seed"], packets=manifest["packets"], expectedRecords=sum(expected.values()),
            credentialMode="before-input" if args.credentials_before_input else "delayed",
            credentialUpdateMaxSeconds=max(credential_seconds, default=0),
            importSeconds=imported, historyReplaySeconds=replayed, health=session.query(op="health"),
            peakRssKiB=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss), sort_keys=True))
    finally:
        session.close()


if __name__ == "__main__":
    main()
