#!/usr/bin/env python3
"""Compare passive entity snapshots using one local, unencrypted PCAP fixture."""

import argparse
import importlib
import json
import os
from pathlib import Path
import sys

from scapy.all import ARP, BOOTP, DHCP, DNS, DNSRR, Dot11, Dot11AssoReq, Dot11Beacon, Dot11Elt, Dot11ProbeReq, Dot11ProbeResp, IP, LLC, PcapWriter, RadioTap, SNAP, UDP

from native_reference import Native, load_library
from python_baseline import Sink, placeholder


AP = "02:00:00:00:00:01"
OTHER_AP = "02:00:00:00:00:09"
PROBE_ONLY_AP = "02:00:00:00:00:0a"
NO_SSID_AP = "02:00:00:00:00:0b"
CLIENT = "02:00:00:00:00:02"
PROBE_CLIENT = "02:00:00:00:00:04"
BROADCAST = "ff:ff:ff:ff:ff:ff"


def fixture(path):
    timestamp = 1_800_300_000.0
    count = 0
    with PcapWriter(str(path), linktype=127, sync=True) as writer:
        def emit(packet, signal=-60):
            nonlocal timestamp, count
            timestamp += 0.02
            value = RadioTap(present="dBm_AntSignal", dBm_AntSignal=signal) / packet
            value.time = timestamp
            writer.write(value)
            count += 1

        def passive(attributes):
            data = b"\x00\x50\xf2\x04" + b"".join(kind.to_bytes(2, "big") + len(value).to_bytes(2, "big") + value for kind, value in attributes)
            emit(Dot11(type=0, subtype=4, addr1=BROADCAST, addr2=CLIENT, addr3=BROADCAST) / Dot11ProbeReq() / Dot11Elt(ID=221, info=data))

        def data(payload, ap=AP, download=False, signal=-60):
            emit(Dot11(type=2, subtype=0, FCfield="from-DS" if download else "to-DS", addr1=CLIENT if download else ap,
                       addr2=ap if download else CLIENT, addr3="02:00:00:00:00:08") / LLC() / SNAP() / payload, signal)

        def mdns(name, download=False, ap=AP):
            data(IP(src="192.0.2.2", dst="224.0.0.251") / UDP(sport=5353, dport=5353) /
                 DNS(qr=1, an=DNSRR(rrname=name + ".local", type="A", rdata="192.0.2.2")), ap=ap, download=download)

        def dhcp(name):
            data(IP(src="0.0.0.0", dst="255.255.255.255") / UDP(sport=68, dport=67) /
                 BOOTP(chaddr=bytes.fromhex(CLIENT.replace(":", "")), htype=1, hlen=6) /
                 DHCP(options=[("message-type", "discover"), ("hostname", name), "end"]))

        passive([(0x1021, b"Fixture"), (0x1023, b"Model"), (0x1024, b"7")])
        emit(Dot11(type=0, subtype=8, addr1=BROADCAST, addr2=AP, addr3=AP) / Dot11Beacon(cap="ESS") / Dot11Elt(ID=0, info=b"passive-fixture"), -31)
        emit(Dot11(type=0, subtype=0, addr1=AP, addr2=CLIENT, addr3=AP) / Dot11AssoReq(cap="ESS") / Dot11Elt(ID=0, info=b"passive-fixture"))
        mdns("mdns-phone")
        dhcp("dhcp-phone")
        passive([(0x1011, b"Owner device")])
        dhcp("lower-priority-name")
        mdns("remote-name", download=True)
        emit(Dot11(type=0, subtype=5, addr1=PROBE_CLIENT, addr2=AP, addr3=AP) / Dot11ProbeResp(cap="ESS") / Dot11Elt(ID=0, info=b"passive-fixture"), -32)
        emit(Dot11(type=0, subtype=8, addr1=BROADCAST, addr2=OTHER_AP, addr3=OTHER_AP) / Dot11Beacon(cap="ESS") / Dot11Elt(ID=0, info=b""), -40)
        mdns("mdns-phone", ap=OTHER_AP)
        data(ARP(op=1, psrc="192.0.2.2", pdst="192.0.2.1", hwsrc=CLIENT), signal=-51)
        data(ARP(op=1, psrc="192.0.2.2", pdst="192.0.2.1", hwsrc=CLIENT), signal=-50)
        emit(Dot11(type=0, subtype=5, addr1=PROBE_CLIENT, addr2=PROBE_ONLY_AP, addr3=PROBE_ONLY_AP) /
             Dot11ProbeResp(cap="ESS") / Dot11Elt(ID=0, info=b"probe-only-name"), -36)
        emit(Dot11(type=0, subtype=5, addr1=PROBE_CLIENT, addr2=OTHER_AP, addr3=OTHER_AP) /
             Dot11ProbeResp(cap="ESS") / Dot11Elt(ID=0, info=b"revealed-hidden-name"), -41)
        emit(Dot11(type=0, subtype=5, addr1=PROBE_CLIENT, addr2=AP, addr3=AP) /
             Dot11ProbeResp(cap="ESS") / Dot11Elt(ID=0, info=b""), -33)
        emit(Dot11(type=0, subtype=8, addr1=BROADCAST, addr2=NO_SSID_AP, addr3=NO_SSID_AP) /
             Dot11Beacon(cap="ESS") / Dot11Elt(ID=1, info=b"\x82"), -44)
    return count


def legacy_snapshot(args, path):
    sys.path.insert(0, str(args.legacy.resolve()))
    legacy = importlib.import_module("monitor_stats")
    legacy.build_hc22000 = placeholder
    store = legacy.MonitorCommunicationStore(str(args.directory / "python"))
    reader = legacy.GrowingPcapReader(str(path))
    analysis = legacy.CaptureAnalysis()
    sink = Sink(store)
    last = 0.0
    try:
        while records := reader.read_available(max_packets=128, max_bytes=1024 * 1024):
            for record in records:
                packet = legacy.decode_packet(record[0], record[2])
                if packet is not None:
                    packet.time = record[5]
                analysis.consume(record, packet, reader.global_header, sink)
                last = record[5]
            analysis.publish(reader.global_header, sink, last)
            store.commit()
        result = {}
        for bssid, point in analysis.access_points.items():
            devices = {}
            for mac, device in point["devices"].items():
                value = legacy.device_snapshot(device, last)
                devices[mac] = {key: value[key] for key in ("name", "probeOnly", "protocol", "decryptionStatus", "frameGroups")}
                devices[mac]["realtime"] = {key: value[key] for key in ("signal", "uploadBytesPerSecond", "downloadBytesPerSecond")}
            result[bssid] = dict(ssid=point["ssid"], ssidVisibility=point["ssidVisibility"].upper(),
                                 securityProtocols=sorted(value.upper() for value in point["securityProtocols"]),
                                 signal=legacy.signal_snapshot(point["signal"], last), devices=devices)
        return result
    finally:
        reader.close()
        store.close()


def native_snapshot(args, path, packets):
    library = load_library(args.library)
    session = Native(library, args.directory / "native", 32 * 1024 * 1024, 16 * 1024 * 1024)
    try:
        session.invoke(library.pcapparser_import, 1, os.fsencode(path))
        state = session.wait_history()
        assert state["packets"] == packets and state["droppedPackets"] == state["evictedPackets"] == 0, state
        result = {}
        for point in session.query(op="accessPoints", limit=100)["values"]:
            bssid = point["bssid"]
            devices = {}
            for value in session.query(op="devices", bssid=bssid, limit=100)["values"]:
                devices[value["mac"]] = {key: value[key] for key in ("name", "probeOnly", "protocol", "decryptionStatus", "frameGroups", "realtime")}
            result[bssid] = {key: point[key] for key in ("ssid", "ssidVisibility", "securityProtocols", "signal")}
            result[bssid]["devices"] = devices
        check = session.query(op="integrity")
        assert check["integrity"] == "ok" and check["foreignKeyViolations"] == 0, check
        return result
    finally:
        session.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("library", type=Path)
    parser.add_argument("legacy", type=Path)
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    if args.directory.exists():
        parser.error("Choose a new fixture directory")
    args.directory.mkdir(parents=True)
    path = args.directory / "metadata.pcap"
    packets = fixture(path)
    old = legacy_snapshot(args, path)
    assert old[PROBE_ONLY_AP]["ssidVisibility"] == "UNKNOWN"
    assert old[OTHER_AP]["ssidVisibility"] == "HIDDEN" and old[OTHER_AP]["ssid"] == "revealed-hidden-name"
    assert old[AP]["ssidVisibility"] == "VISIBLE"
    assert old[NO_SSID_AP]["ssidVisibility"] == "UNKNOWN"
    native = native_snapshot(args, path, packets)
    for name, value in (("python", old), ("native", native)):
        (args.directory / (name + ".json")).write_text(json.dumps(value, ensure_ascii=True, indent=2, sort_keys=True), encoding="ascii")
    assert native == old, "Passive metadata differs; inspect python.json and native.json in the fixture directory"
    (args.directory / "expectations.json").write_text(json.dumps(dict(packets=packets, entities=old), ensure_ascii=True, sort_keys=True), encoding="ascii")
    print(json.dumps(dict(status="passed", packets=packets, accessPoints=len(native), devices=sum(len(value["devices"]) for value in native.values()),
                         scope="passive names, plaintext states, frame groups, transmitter signals and byte rates"), sort_keys=True))


if __name__ == "__main__":
    main()
