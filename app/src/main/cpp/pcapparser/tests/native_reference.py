#!/usr/bin/env python3
"""Exercise the native C ABI using the supplied capture and an explicit credential."""

import argparse
import ctypes
import json
import os
from pathlib import Path
import resource
import sqlite3
import time


class Native:
    def __init__(self, library, directory, disk, memory):
        self.lib = library
        error = ctypes.c_void_p()
        self.handle = self.lib.pcapparser_open(os.fsencode(directory), disk, memory, ctypes.byref(error))
        self.check(0 if self.handle else -1, error)

    def check(self, status, error):
        message = ctypes.string_at(error).decode() if error.value else "native operation failed"
        self.lib.pcapparser_free(error)
        if status:
            raise RuntimeError(message)

    def invoke(self, method, *args):
        error = ctypes.c_void_p()
        status = method(self.handle, *args, ctypes.byref(error))
        self.check(status, error)

    def query(self, **request):
        error = ctypes.c_void_p()
        value = self.lib.pcapparser_query(self.handle, json.dumps(request).encode(), ctypes.byref(error))
        self.check(0 if value else -1, error)
        try:
            return json.loads(ctypes.string_at(value))
        finally:
            self.lib.pcapparser_free(value)

    def export(self, path, **filters):
        with path.open("xb") as output:
            self.invoke(self.lib.pcapparser_export, output.fileno(), json.dumps(filters).encode())

    def credential(self, ssid, password):
        self.invoke(self.lib.pcapparser_credential, ssid, len(ssid), password.encode(), 0)

    def wait_history(self, timeout=180):
        deadline = time.monotonic() + timeout
        while True:
            state = self.query(op="health")
            if state["historyError"]:
                raise RuntimeError(state["historyError"])
            if state["metadataError"]:
                raise RuntimeError(state["metadataError"])
            if not state["historyPending"] and not state["metadataPending"]:
                return state
            if time.monotonic() >= deadline:
                raise TimeoutError(f"History replay did not finish: {state}")
            time.sleep(0.01)

    def close(self):
        if self.handle:
            self.lib.pcapparser_close(self.handle)
            self.handle = None


def load_library(path):
    lib = ctypes.CDLL(str(path.resolve()))
    handle = ctypes.c_void_p
    error = ctypes.POINTER(ctypes.c_void_p)
    lib.pcapparser_open.argtypes = [ctypes.c_char_p, ctypes.c_uint64, ctypes.c_uint64, error]
    lib.pcapparser_open.restype = handle
    lib.pcapparser_import.argtypes = [handle, ctypes.c_uint64, ctypes.c_char_p, error]
    lib.pcapparser_import.restype = ctypes.c_int
    lib.pcapparser_flush.argtypes = [handle, error]
    lib.pcapparser_flush.restype = ctypes.c_int
    lib.pcapparser_credential.argtypes = [handle, ctypes.c_void_p, ctypes.c_size_t, ctypes.c_char_p, ctypes.c_int, error]
    lib.pcapparser_credential.restype = ctypes.c_int
    lib.pcapparser_query.argtypes = [handle, ctypes.c_char_p, error]
    lib.pcapparser_query.restype = ctypes.c_void_p
    lib.pcapparser_export.argtypes = [handle, ctypes.c_int, ctypes.c_char_p, error]
    lib.pcapparser_export.restype = ctypes.c_int
    lib.pcapparser_close.argtypes = [handle]
    lib.pcapparser_free.argtypes = [ctypes.c_void_p]
    return lib


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("library", type=Path)
    parser.add_argument("pcap", type=Path)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--ssid", required=True)
    parser.add_argument("--password-env", default="PCAPPARSER_TEST_PASSWORD")
    parser.add_argument("--credentials-before-input", action="store_true")
    args = parser.parse_args()
    if args.directory.exists():
        parser.error("Choose a new output directory for this test run")
    password = os.environ.get(args.password_env)
    if password is None:
        parser.error("The test password environment variable is required")
    library = load_library(args.library)
    native = Native(library, args.directory, 128 * 1024 * 1024, 64 * 1024 * 1024)
    try:
        if args.credentials_before_input:
            native.credential(args.ssid.encode(), password)
            native.wait_history()
        start = time.perf_counter()
        native.invoke(library.pcapparser_import, 1, os.fsencode(args.pcap))
        before = native.wait_history() if args.credentials_before_input else native.query(op="health")
        imported = time.perf_counter() - start
        start = time.perf_counter()
        if not args.credentials_before_input:
            native.credential(args.ssid.encode(), password)
        native.invoke(library.pcapparser_flush)
        after = native.wait_history()
        replayed = time.perf_counter() - start
        assert after["packets"] == before["packets"], "History replay changed recording counters"
        assert after["recordCount"] > 0, "Known credential did not decode communication records"
        if not args.credentials_before_input:
            assert after["recordCount"] > before["recordCount"], "Known credential did not decode retained history"
        start = time.perf_counter()
        native.credential(args.ssid.encode(), password)
        repeated = native.wait_history()
        assert repeated["recordCount"] == after["recordCount"], "Repeated credential duplicated communication records"
        first = native.query(op="records", limit=10)
        assert len(first["values"]) <= 10
        page = native.query(op="detail", id=first["values"][0]["id"], channel="detail", limit=128)
        assert page["nextCursor"] - page["cursor"] <= 128
        assert native.query(op="integrity")["foreignKeyViolations"] == 0
        native.close()
        native = Native(library, args.directory, 128 * 1024 * 1024, 64 * 1024 * 1024)
        reopened = native.query(op="health")
        assert reopened["recordCount"] == after["recordCount"]
        assert reopened["sessionGeneration"] == after["sessionGeneration"]
        with sqlite3.connect(f"file:{args.directory / 'capture.sqlite'}?mode=ro", uri=True) as db:
            kinds = dict(db.execute("SELECT kind,count(*) FROM records GROUP BY kind"))
            readable_bytes = dict(db.execute("SELECT kind,sum(COALESCE(json_extract(metadata,'$.uploadBytes'),0)+COALESCE(json_extract(metadata,'$.downloadBytes'),0)) FROM records GROUP BY kind"))
            states = [json.loads(row[0]) for row in db.execute("SELECT metadata FROM devices WHERE bssid IN(SELECT bssid FROM aps WHERE ssid=?)", (args.ssid.encode(),))]
        print(json.dumps(dict(scope="known-credential-history-replay; protocol parity still pending",
            credentialMode="before-input" if args.credentials_before_input else "delayed",
            importSeconds=imported, historyReplaySeconds=replayed,
            peakRssKiB=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
            before=before, after=after, records=kinds, recordBytes=readable_bytes, devices=states), ensure_ascii=False, sort_keys=True))
    finally:
        native.close()


if __name__ == "__main__":
    main()
