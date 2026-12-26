#!/usr/bin/env python3
"""Run the existing parser unchanged, with the HC22000 encoder disabled."""

import argparse
import base64
import collections
import importlib
import json
import os
from pathlib import Path
import resource
import sys
import time


def placeholder(record, ssid):
    if record["validation"] is None or not ssid or len(ssid) > 32:
        return None
    return "TODO"


class Sink:
    def __init__(self, store):
        self.store = store
        self.events = collections.Counter()

    def write(self, event):
        self.events[event["type"]] += 1
        if event["type"] == "communication":
            self.store.record(event)
        elif event["type"] == "communicationPart":
            self.store.append(event)

    def record_handshake(self, metadata, validation):
        self.store.handshake(metadata, validation)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("pcap", type=Path)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--legacy", type=Path, required=True)
    credentials_group = parser.add_mutually_exclusive_group(required=True)
    credentials_group.add_argument("--ssid")
    credentials_group.add_argument("--credentials-manifest", type=Path)
    parser.add_argument("--password-env", default="PCAPPARSER_TEST_PASSWORD")
    args = parser.parse_args()
    if args.directory.exists():
        parser.error("The output directory must not exist; choose a new run directory")
    if args.credentials_manifest:
        credentials = json.loads(args.credentials_manifest.read_text())["credentials"]
    else:
        password = os.environ.get(args.password_env)
        if password is None:
            parser.error("The password environment variable must be set")
        credentials = [dict(ssid=args.ssid, password=password)]
    sys.path.insert(0, str(args.legacy.resolve()))
    legacy = importlib.import_module("monitor_stats")
    legacy.build_hc22000 = placeholder
    for credential in credentials:
        legacy.CREDENTIALS.update(dict(ssidBase64=base64.b64encode(credential["ssid"].encode()).decode(),
                                      password=credential["password"], rawPsk=False, credentialEpoch=0))
    target_ssids = {credential["ssid"] for credential in credentials}
    store = legacy.MonitorCommunicationStore(str(args.directory))
    sink = Sink(store)
    analysis = legacy.CaptureAnalysis()
    reader = legacy.GrowingPcapReader(str(args.pcap))
    count = captured_bytes = 0
    last_timestamp = 0.0
    started = time.perf_counter()
    while records := reader.read_available(max_packets=128, max_bytes=1024 * 1024):
        for record in records:
            packet = legacy.decode_packet(record[0], record[2])
            if packet is not None:
                packet.time = record[5]
            analysis.consume(record, packet, reader.global_header, sink)
            count += 1
            captured_bytes += len(record[0])
            last_timestamp = record[5]
        analysis.publish(reader.global_header, sink, last_timestamp)
        store.commit()
    analysis.decoder.flush_details(sink, force=True)
    analysis.publish(reader.global_header, sink, last_timestamp + 11)
    store.commit()
    elapsed = time.perf_counter() - started
    kinds = collections.Counter()
    readable_bytes = collections.Counter()
    for (metadata,) in store.db.execute("SELECT metadata FROM records"):
        value = json.loads(metadata)
        kinds[value["kind"]] += 1
        readable_bytes[value["kind"]] += value.get("uploadBytes", 0) + value.get("downloadBytes", 0)
    statuses = collections.Counter()
    protocols = collections.Counter()
    target_devices = []
    for point in analysis.access_points.values():
        for device in point["devices"].values():
            protocols[device["protocol"]] += 1
            statuses[device["decryptionStatus"]] += 1
            if point["ssid"] in target_ssids:
                target_devices.append(dict(bssid=point["bssid"], mac=device["mac"],
                    protocol=device["protocol"], status=device["decryptionStatus"],
                    handshakeCount=len(device["handshakes"])))
    result = dict(implementation="legacy-python", scope="ordinary-protocol baseline; HC22000 encoding excluded", hc22000="TODO", packets=count,
                  capturedBytes=captured_bytes, elapsedSeconds=elapsed,
                  packetsPerSecond=count / elapsed, peakRssKiB=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
                  accessPointCount=len(analysis.access_points), protocols=protocols,
                  decryptionStatuses=statuses, records=kinds, recordBytes=readable_bytes,
                  targetDevices=target_devices, events=sink.events)
    print(json.dumps(result, ensure_ascii=False, sort_keys=True))
    reader.close()
    store.close()


if __name__ == "__main__":
    main()
