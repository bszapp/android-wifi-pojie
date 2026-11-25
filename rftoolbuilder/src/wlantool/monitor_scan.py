#!/usr/bin/env python3
"""Three-second monitor scan: management-frame discovery, never associates."""
import argparse
import json
import math
import os
import re
import select
import socket
import struct
import sys
import subprocess
import time

from scapy.layers.dot11 import RadioTap
import scan as managed
from monitor_diagnostics import interface_snapshot


def emit(value):
    print(json.dumps(value, ensure_ascii=False, separators=(",", ":")), flush=True)


def diagnostic(event, **fields):
    try:
        print("[MonitorDiagnostic] " + json.dumps(dict(
            timeUnixMillis=int(time.time() * 1000), pid=os.getpid(),
            source="monitor-scan", event=event, **fields),
            ensure_ascii=False, separators=(",", ":")), file=sys.stderr, flush=True)
    except (OSError, ValueError):
        pass


def supported_channels(interface):
    info = subprocess.check_output(["iw", "dev", interface, "info"], text=True)
    phy = re.search(r"wiphy (\d+)", info)
    if phy is None:
        raise RuntimeError("无法读取无线物理设备")
    output = subprocess.check_output(["iw", "phy", "phy" + phy[1], "info"], text=True)
    channels = []
    for line in output.splitlines():
        match = re.search(r"\* (\d+(?:\.\d+)?) MHz \[(\d+)\]", line)
        if match and "disabled" not in line:
            channels.append({"channel": int(match[2]), "frequencyMhz": int(float(match[1]))})
    if not channels:
        raise RuntimeError("没有可接收的信道")
    # Stay within a band before switching bands to reduce radio settling overhead.
    channel = re.search(r"channel \d+ \((\d+(?:\.\d+)?) MHz\)", info)
    return channels, int(float(channel[1])) if channel else None


def supported_frequencies(interface):
    channels, original = supported_channels(interface)
    return [channel["frequencyMhz"] for channel in channels], original


def decode_result(raw, frequency):
    if len(raw) < 8:
        return None
    radio_length = struct.unpack_from("<H", raw, 2)[0]
    if radio_length < 8 or len(raw) < radio_length + 36:
        return None
    frame = raw[radio_length:]
    if frame[0] & 0xfc not in (0x80, 0x50):
        return None
    bssid = frame[16:22]
    if bssid == bytes(6) or bssid[0] & 1:
        return None
    radio = RadioTap(raw[:radio_length])
    signal = getattr(radio, "dBm_AntSignal", None)
    attrs = managed.pack_attr(managed.NL80211_BSS_BSSID, bssid)
    attrs += managed.pack_attr(managed.NL80211_BSS_INFORMATION_ELEMENTS, frame[36:])
    attrs += managed.pack_attr(managed.NL80211_BSS_CAPABILITY, frame[34:36])
    received_frequency = getattr(radio, "ChannelFrequency", None) or frequency
    # Radiotap describes the receiver channel. Adjacent-channel beacons announce
    # the AP's actual primary channel through DS Parameter Set / HT Operation.
    elements = managed.parse_information_elements(frame[36:])
    primary_channel = next((value[0] for kind, value in elements if kind == 3 and value), None)
    if primary_channel is None:
        primary_channel = next((value[0] for kind, value in elements if kind == 61 and value), None)
    if received_frequency < 5955 and primary_channel is not None:
        if 1 <= primary_channel <= 13:
            received_frequency = 2407 + primary_channel * 5
        elif primary_channel == 14:
            received_frequency = 2484
        elif 36 <= primary_channel <= 177:
            received_frequency = 5000 + primary_channel * 5
    attrs += managed.pack_attr(managed.NL80211_BSS_FREQUENCY, struct.pack("=I", received_frequency))
    if signal is not None:
        attrs += managed.pack_attr(managed.NL80211_BSS_SIGNAL_MBM, struct.pack("=i", int(signal) * 100))
    result = managed.parse_bss(attrs)
    if result is None:
        return None
    if signal is None:
        result["level"] = 0
    return result


class ChannelState:
    """信道控制线程记录最后一次被内核 ACK 确认的频率。"""
    def __init__(self):
        self.frequency_mhz = None
        self.layouts = {}

    def observe(self, result):
        frequency = result["frequency"]
        layout = (result.get("channelWidth", 0), result.get("centerFreq0", frequency), result.get("centerFreq1", 0))
        # Operation IEs describe the occupied bandwidth; capabilities do not.
        previous = self.layouts.get(frequency)
        if previous is None or layout[0] >= previous[0]:
            self.layouts[frequency] = layout


def set_frequency(scanner, frequency, channel_state, capture=False):
    attributes = managed.pack_attr(3, struct.pack("=I", scanner.ifindex))
    attributes += managed.pack_attr(38, struct.pack("=I", frequency))
    width, center0, center1 = channel_state.layouts.get(frequency, (0, frequency, 0)) if capture else (0, frequency, 0)
    # nl80211 channel-width enum differs from Android ScanResult's enum.
    if width == 0:
        attributes += managed.pack_attr(39, struct.pack("=I", 1))
    else:
        attributes += managed.pack_attr(159, struct.pack("=I", {1: 2, 2: 3, 3: 5, 4: 4, 5: 13}[width]))
        attributes += managed.pack_attr(160, struct.pack("=I", center0 or frequency))
        if center1:
            attributes += managed.pack_attr(161, struct.pack("=I", center1))
    sequence = scanner._send(scanner.command_socket, scanner.family_id, 2,
                             managed.NLM_F_REQUEST | managed.NLM_F_ACK, attributes)
    scanner._receive_ack(scanner.command_socket, sequence)
    channel_state.frequency_mhz = frequency
    if capture:
        diagnostic("captureChannelAck", frequencyMhz=frequency, channelWidth=width,
                   centerFreq0=center0, centerFreq1=center1)
    emit({"action": "channel_changed", "frequencyMhz": frequency})


def publish(found, scanning):
    emit({"action": "update_wifi_state", "state": {
        "type": "enabled", "scanning": scanning, "wifilist": list(found.values())}})


class PcapOutput:
    def __init__(self, path):
        self.fd = os.open(path, os.O_WRONLY | os.O_NONBLOCK)
        self.pending = bytearray(struct.pack("<IHHIIII", 0xa1b2c3d4, 2, 4, 0, 0, 65535, 127))
        self.flush()

    def write(self, raw):
        if len(self.pending) > 8 * 1024 * 1024:
            return
        timestamp = time.time()
        seconds = int(timestamp)
        micros = int((timestamp - seconds) * 1000000)
        self.pending += struct.pack("<IIII", seconds, micros, len(raw), len(raw))
        self.pending += raw
        self.flush()

    def flush(self):
        while self.pending:
            try:
                count = os.write(self.fd, self.pending)
            except BlockingIOError:
                return
            if count <= 0:
                return
            del self.pending[:count]

    def close(self):
        os.close(self.fd)


class MonitorRuntime:
    def __init__(self, interface, duration, capture_pipe):
        self.interface = interface
        self.duration = duration
        self.channels, original = supported_channels(interface)
        self.frequencies = [channel["frequencyMhz"] for channel in self.channels]
        self.channel_state = ChannelState()
        self.channel_state.frequency_mhz = original
        self.scanner = managed.Nl80211Scanner(interface)
        self.receiver = None
        self.output = PcapOutput(capture_pipe)
        self.input_buffer = b""
        self.receiving = False
        self.plan = {"type": "stopped"}
        self.hopping = False
        self.hop_index = 0
        self.hop_dwells = {}
        self.next_hop = 0.0
        self.scan = None
        self.awaiting_resume = False

    def open_receiver(self):
        if self.receiver is not None:
            return
        receiver = socket.socket(socket.AF_PACKET, socket.SOCK_RAW, socket.htons(3))
        receiver.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
        receiver.bind((self.interface, 0))
        receiver.setblocking(False)
        self.receiver = receiver

    def close_receiver(self):
        receiver, self.receiver = self.receiver, None
        if receiver is not None:
            receiver.close()

    def change_frequency(self, frequency, receive_after, capture):
        was_receiving = self.receiver is not None
        self.close_receiver()
        try:
            started = time.monotonic()
            set_frequency(self.scanner, frequency, self.channel_state, capture=capture)
            diagnostic("frequencyAck", frequencyMhz=frequency,
                       elapsedMillis=int((time.monotonic() - started) * 1000), capture=capture)
        except Exception:
            if was_receiving:
                self.open_receiver()
            raise
        if receive_after:
            self.open_receiver()

    def begin_scan(self, request_id):
        if self.scan is not None or self.awaiting_resume:
            emit({"action": "start_scan_callback", "requestId": request_id,
                  "ok": False, "message": "上次扫描尚未恢复"})
            return
        started = time.monotonic()
        diagnostic("scanInterfaceBefore", reportedFrequencyMhz=self.channel_state.frequency_mhz,
                   lastAcknowledgedFrequencyMhz=self.channel_state.frequency_mhz, requestId=request_id,
                   requestedDurationSeconds=self.duration, interfaceState=interface_snapshot(self.interface))
        self.hopping = False
        self.scan = dict(request_id=request_id, started=started, deadline=started + self.duration,
                         dwell=self.duration / len(self.frequencies), index=0, visited=0,
                         channel_deadline=started, found={}, received=0, channel_packets=0,
                         next_update=started)
        self.awaiting_resume = True
        emit({"action": "start_scan_callback", "requestId": request_id, "ok": True})
        self.advance_scan_channel(started)

    def advance_scan_channel(self, now):
        current = self.scan
        if current is None:
            return
        if current["visited"]:
            diagnostic("scanChannelFinished", frequencyMhz=self.channel_state.frequency_mhz,
                       receivedPackets=current["channel_packets"], networks=len(current["found"]))
        current["channel_packets"] = 0
        while current["index"] < len(self.frequencies) and now < current["deadline"]:
            index = current["index"]
            frequency = self.frequencies[index]
            current["index"] += 1
            try:
                self.change_frequency(frequency, True, False)
                current["visited"] += 1
                current["channel_deadline"] = min(current["deadline"], current["started"] + (index + 1) * current["dwell"])
                return
            except Exception as error:
                diagnostic("scanFrequencyRejected", frequencyMhz=frequency,
                           errorType=type(error).__name__, errno=getattr(error, "errno", None), error=str(error))
        if current["index"] >= len(self.frequencies):
            current["channel_deadline"] = current["deadline"]

    def finish_scan(self):
        current, self.scan = self.scan, None
        if current is None:
            return
        self.close_receiver()
        code = 0 if current["visited"] else 1
        if code:
            emit({"action": "update_wifi_state", "state": {
                "type": "error", "message": "驱动拒绝所有 monitor 扫描信道"}})
        else:
            publish(current["found"], True)
        diagnostic("scanFinished", requestId=current["request_id"], code=code,
                   receivedPackets=current["received"], networks=len(current["found"]),
                   interfaceState=interface_snapshot(self.interface))
        emit({"action": "scan_completed", "requestId": current["request_id"], "code": code})

    def receive_packets(self):
        for _ in range(64):
            try:
                raw = self.receiver.recv(65536)
            except BlockingIOError:
                return
            self.output.write(raw)
            current = self.scan
            if current is None:
                continue
            current["received"] += 1
            current["channel_packets"] += 1
            try:
                result = decode_result(raw, self.channel_state.frequency_mhz or 0)
            except (ValueError, IndexError, struct.error):
                continue
            if result:
                self.channel_state.observe(result)
                previous = current["found"].get(result["BSSID"])
                if previous and not result["SSID"]:
                    result["SSID"] = previous["SSID"]
                current["found"][result["BSSID"]] = result

    def apply_resume(self, command):
        request_id = command.get("requestId")
        try:
            plan = command["capturePlan"]
            kind = plan["type"]
            if kind not in ("stopped", "fixed", "hopping"):
                raise ValueError("未知恢复计划")
            receiving = bool(command.get("receiving"))
            diagnostic("resumeBegin", requestId=request_id, capturePlan=plan, receiving=receiving)
            self.hopping = False
            self.receiving = receiving
            self.plan = plan
            if kind == "fixed":
                frequency = plan["frequencyMhz"]
                if frequency not in self.frequencies:
                    raise ValueError("所选频率不可用")
                self.change_frequency(frequency, receiving, True)
            elif kind == "hopping":
                entries = plan["channelDwells"]
                dwells = {entry["frequencyMhz"]: float(entry["dwellMillis"]) / 1000 for entry in entries}
                if (len(entries) != len(self.frequencies) or set(dwells) != set(self.frequencies)
                        or any(not math.isfinite(value) or value < 0.1 for value in dwells.values())):
                    raise ValueError("跳频停留时间表无效")
                self.hop_dwells = dwells
                self.close_receiver()
                if receiving:
                    self.hopping = True
                    self.hop_once()
            else:
                self.close_receiver()
                if receiving:
                    self.open_receiver()
            self.awaiting_resume = False
            diagnostic("resumeAck", requestId=request_id, capturePlan=plan, receiving=receiving,
                       lastAcknowledgedFrequencyMhz=self.channel_state.frequency_mhz,
                       interfaceState=interface_snapshot(self.interface))
            emit({"action": "resume_completed", "requestId": request_id, "ok": True})
        except Exception as error:
            self.hopping = False
            self.close_receiver()
            self.awaiting_resume = False
            diagnostic("resumeFailed", requestId=request_id,
                       errorType=type(error).__name__, error=str(error))
            emit({"action": "resume_completed", "requestId": request_id,
                  "ok": False, "message": str(error)})

    def hop_once(self):
        for _ in self.frequencies:
            frequency = self.frequencies[self.hop_index]
            self.hop_index = (self.hop_index + 1) % len(self.frequencies)
            try:
                self.change_frequency(frequency, True, True)
                self.next_hop = time.monotonic() + self.hop_dwells[frequency]
                return
            except Exception as error:
                diagnostic("captureChannelRejected", frequencyMhz=frequency,
                           lastAcknowledgedFrequencyMhz=self.channel_state.frequency_mhz,
                           errorType=type(error).__name__, errno=getattr(error, "errno", None), error=str(error))
        self.hopping = False
        self.close_receiver()
        emit({"action": "hopping_failed", "message": "驱动拒绝所有跳频录制信道"})

    def command(self, value):
        action = value.get("action")
        if action == "scan":
            self.begin_scan(value.get("requestId"))
        elif action == "resume":
            self.apply_resume(value)

    def run(self):
        emit({"action": "ready", "channels": self.channels,
              "frequencyMhz": self.channel_state.frequency_mhz or 0})
        while True:
            now = time.monotonic()
            deadlines = []
            if self.scan is not None:
                deadlines.extend((self.scan["channel_deadline"], self.scan["deadline"], self.scan["next_update"]))
            if self.hopping:
                deadlines.append(self.next_hop)
            timeout = max(0, min(deadlines) - now) if deadlines else None
            readers = [sys.stdin]
            if self.receiver is not None:
                readers.append(self.receiver)
            ready = select.select(readers, [], [], timeout)[0]
            if sys.stdin in ready:
                data = os.read(sys.stdin.fileno(), 4096)
                if not data:
                    break
                self.input_buffer += data
                while b"\n" in self.input_buffer:
                    line, self.input_buffer = self.input_buffer.split(b"\n", 1)
                    try:
                        self.command(json.loads(line))
                    except ValueError:
                        continue
            if self.receiver is not None and self.receiver in ready:
                self.receive_packets()
            now = time.monotonic()
            current = self.scan
            if current is not None and now >= current["next_update"]:
                publish(current["found"], True)
                current["next_update"] = now + 0.1
            current = self.scan
            if current is not None and now >= current["deadline"]:
                self.finish_scan()
            elif current is not None and now >= current["channel_deadline"]:
                self.advance_scan_channel(now)
            if self.hopping and time.monotonic() >= self.next_hop:
                self.hop_once()
            self.output.flush()

    def close(self):
        self.close_receiver()
        self.scanner.close()
        self.output.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("-i", "--interface", default="wlan0")
    parser.add_argument("--duration", type=float, default=3.0)
    parser.add_argument("--listen", action="store_true")
    parser.add_argument("--capture-pipe", required=True)
    args = parser.parse_args()
    if not args.listen:
        raise SystemExit("monitor_scan.py只支持监听控制模式")
    runtime = MonitorRuntime(args.interface, args.duration, args.capture_pipe)
    try:
        runtime.run()
    finally:
        runtime.close()
