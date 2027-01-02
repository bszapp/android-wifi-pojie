#!/usr/bin/env python3
"""Generic monitor-mode controller: channel control and tcpdump capture only."""

import argparse
import json
import os
import re
import select
import struct
import subprocess
import sys
import threading
import time

import scan as managed


PCAP_GLOBAL_HEADER_SIZE = 24
PCAP_PACKET_HEADER_SIZE = 16
MAX_CAPTURED_PACKET_SIZE = 16 * 1024 * 1024
WIDE_CHANNEL_VERIFY_SECONDS = 2.0


def diagnostic(event, **fields):
    try:
        print(
            "[MonitorDiagnostic] "
            + json.dumps(
                dict(
                    timeUnixMillis=int(time.time() * 1000),
                    pid=os.getpid(),
                    source="monitor",
                    event=event,
                    **fields,
                ),
                ensure_ascii=False,
                separators=(",", ":"),
            ),
            file=sys.stderr,
            flush=True,
        )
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
    current = re.search(r"channel \d+ \((\d+(?:\.\d+)?) MHz\)", info)
    return channels, int(float(current[1])) if current else None


def read_current_channel(interface):
    """读取当前监听信道与频宽，设备不报告时返回 None。"""
    try:
        info = subprocess.check_output(["iw", "dev", interface, "info"], text=True)
    except (OSError, subprocess.SubprocessError):
        return None
    current = re.search(r"channel \d+ \((\d+(?:\.\d+)?) MHz\)", info)
    if current is None:
        return None
    width_match = re.search(r"width: (\d+) MHz", info)
    center_match = re.search(r"center1: (\d+) MHz", info)
    width_mhz = int(width_match[1]) if width_match else 20
    width = {20: 0, 40: 1, 80: 2, 160: 3, 320: 5}.get(width_mhz, 0)
    frequency = int(float(current[1]))
    center = int(center_match[1]) if center_match else frequency
    return (frequency, width, center, 0)


class EventWriter:
    def __init__(self, stream):
        self.stream = stream
        self.lock = threading.Lock()

    def write(self, value):
        with self.lock:
            self.stream.write(json.dumps(value, ensure_ascii=False, separators=(",", ":")) + "\n")
            self.stream.flush()


class CaptureSession:
    """tcpdump owns packet capture; complete records are appended to one manager PCAP."""

    def __init__(self, interface, path, events):
        self.interface = interface
        self.path = path
        self.events = events
        self.process = None
        self.worker = None
        self.ready = threading.Event()
        self.stop_event = threading.Event()
        self.start_error = None
        self.lock = threading.Lock()

    @staticmethod
    def _terminate(process):
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=1.0)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=1.0)

    def _read_exact(self, process, size, allow_idle=False):
        data = bytearray()
        while len(data) < size and not self.stop_event.is_set():
            if not select.select([process.stdout], [], [], 0.1)[0]:
                if allow_idle and not data:
                    continue
                continue
            chunk = os.read(process.stdout.fileno(), size - len(data))
            if not chunk:
                break
            data.extend(chunk)
        return bytes(data)

    def _copy(self, process):
        try:
            header = self._read_exact(process, PCAP_GLOBAL_HEADER_SIZE)
            if len(header) != PCAP_GLOBAL_HEADER_SIZE:
                raise IOError("tcpdump没有返回完整PCAP文件头")
            magic = header[:4]
            if magic in (b"\xd4\xc3\xb2\xa1", b"\x4d\x3c\xb2\xa1"):
                endian = "<"
            elif magic in (b"\xa1\xb2\xc3\xd4", b"\xa1\xb2\x3c\x4d"):
                endian = ">"
            else:
                raise IOError("tcpdump返回了未知PCAP格式")
            linktype = struct.unpack_from(endian + "I", header, 20)[0]
            if linktype != 127:
                raise IOError(f"监听源链路类型无效: {linktype}")
            with open(self.path, "ab", buffering=0) as output:
                if output.tell() == 0:
                    output.write(header)
                self.ready.set()
                while not self.stop_event.is_set():
                    record = self._read_exact(process, PCAP_PACKET_HEADER_SIZE, allow_idle=True)
                    if not record:
                        break
                    if len(record) != PCAP_PACKET_HEADER_SIZE:
                        raise IOError("tcpdump返回了不完整的PCAP记录头")
                    length = struct.unpack_from(endian + "I", record, 8)[0]
                    if length > MAX_CAPTURED_PACKET_SIZE:
                        raise IOError("tcpdump返回异常包长度")
                    payload = self._read_exact(process, length)
                    if len(payload) != length:
                        raise IOError("tcpdump返回了不完整的包体")
                    output.write(record)
                    output.write(payload)
            self._terminate(process)
            with self.lock:
                unexpected = self.process is process
                if unexpected:
                    self.process = None
            if unexpected:
                self.events.write(
                    {
                        "type": "capture_failed",
                        "message": f"tcpdump意外退出，退出码{process.returncode}",
                    }
                )
        except Exception as error:
            self.start_error = str(error) or error.__class__.__name__
            self.ready.set()
            self._terminate(process)
            with self.lock:
                unexpected = self.process is process
                if unexpected:
                    self.process = None
            if unexpected:
                self.events.write({"type": "capture_failed", "message": self.start_error})
        finally:
            self.ready.set()
            if process.stdout is not None:
                process.stdout.close()

    def start(self):
        with self.lock:
            if self.process is not None:
                return
            if self.worker is not None and self.worker.is_alive():
                raise RuntimeError("上次tcpdump线程尚未退出")
            self.ready.clear()
            self.stop_event.clear()
            self.start_error = None
            process = subprocess.Popen(
                ["tcpdump", "-U", "-i", self.interface, "-w", "-"],
                stdout=subprocess.PIPE,
                stderr=None,
                bufsize=0,
            )
            self.process = process
            self.worker = threading.Thread(
                target=self._copy,
                args=(process,),
                name="monitor-tcpdump-copy",
                daemon=True,
            )
            self.worker.start()
        diagnostic("captureStarted", tcpdumpPid=process.pid)
        if not self.ready.wait(3.0):
            self.stop()
            raise TimeoutError("等待tcpdump文件头超时")
        if self.start_error is not None or process.poll() is not None:
            message = self.start_error or "tcpdump启动后已退出"
            self.stop()
            raise IOError(message)

    def stop(self):
        with self.lock:
            process = self.process
            self.process = None
        self.stop_event.set()
        if process is not None:
            diagnostic("captureStopBegin", tcpdumpPid=process.pid)
            self._terminate(process)
        worker = self.worker
        if worker is not None:
            worker.join(timeout=2.0)
            if worker.is_alive():
                raise TimeoutError("tcpdump复制线程停止超时")
        diagnostic("captureStopped", tcpdumpPid=process.pid if process else None)

    def active(self):
        with self.lock:
            return self.process is not None

    def file_size(self):
        try:
            return os.path.getsize(self.path)
        except OSError:
            return 0

    def wait_for_growth(self, previous_size, timeout):
        deadline = time.monotonic() + timeout
        while self.active() and time.monotonic() < deadline:
            if self.file_size() > previous_size:
                return True
            time.sleep(0.02)
        return self.file_size() > previous_size


class MonitorController:
    def __init__(self, interface, pcap, events):
        self.interface = interface
        self.channels, self.frequency = supported_channels(interface)
        self.channel_by_frequency = {item["frequencyMhz"]: item["channel"] for item in self.channels}
        self.applied_channel = read_current_channel(interface)
        self.events = events
        self.capture = CaptureSession(interface, pcap, events)
        self.running = True

    def set_frequency(self, frequency, width=0, center0=0, center1=0):
        if frequency not in self.channel_by_frequency:
            raise ValueError("所选频率不可用")
        if width not in (0, 1, 2, 3, 4, 5):
            raise ValueError("未知监听频宽")
        if width in (1, 2, 3, 5) and not center0:
            raise ValueError("监听频宽缺少中心频率")
        if width == 4 and (not center0 or not center1):
            raise ValueError("80+80MHz频宽缺少中心频率")
        target_center0 = center0 or frequency
        # 本机 WCN6750 驱动对同一信道的重复下发会进入 monitor vdev up 完成事件
        # 等待并最终返回 -ETIMEDOUT，命令等价时直接沿用已应用的布局。
        if self.applied_channel == (frequency, width, target_center0, center1):
            self.frequency = frequency
            diagnostic(
                "frequencyUnchanged",
                frequencyMhz=frequency,
                channelWidth=width,
                centerFreq0=target_center0,
                centerFreq1=center1,
            )
            return width, target_center0, center1
        previous_size = self.capture.file_size() if width != 0 and self.capture.active() else None
        try:
            self._set_frequency_nl80211(frequency, width, center0, center1)
        except Exception as error:
            applied = read_current_channel(self.interface)
            if applied is not None and applied[0] == frequency:
                self.applied_channel = applied
                self.frequency = frequency
                diagnostic(
                    "frequencySetReportedErrorButApplied",
                    frequencyMhz=frequency,
                    requestedChannelWidth=width,
                    appliedChannelWidth=applied[1],
                    centerFreq0=applied[2],
                    error=str(error),
                )
                return applied[1], applied[2], applied[3]
            raise
        applied_width = width
        applied_center0 = target_center0
        applied_center1 = center1
        if previous_size is not None and not self.capture.wait_for_growth(
                previous_size, WIDE_CHANNEL_VERIFY_SECONDS):
            diagnostic(
                "channelWidthFallback",
                frequencyMhz=frequency,
                requestedChannelWidth=width,
                requestedCenterFreq0=center0 or frequency,
                requestedCenterFreq1=center1,
                reason="驱动确认宽信道后未产生包体",
            )
            self._set_frequency_nl80211(frequency, 0, frequency, 0)
            applied_width = 0
            applied_center0 = frequency
            applied_center1 = 0
        self.applied_channel = (frequency, applied_width, applied_center0, applied_center1)
        self.frequency = frequency
        diagnostic(
            "frequencyChanged",
            frequencyMhz=frequency,
            requestedChannelWidth=width,
            channelWidth=applied_width,
            centerFreq0=applied_center0,
            centerFreq1=applied_center1,
        )
        return applied_width, applied_center0, applied_center1

    def _set_frequency_nl80211(self, frequency, width, center0, center1):
        scanner = managed.Nl80211Scanner(self.interface)
        try:
            attributes = managed.pack_attr(3, struct.pack("=I", scanner.ifindex))
            attributes += managed.pack_attr(38, struct.pack("=I", frequency))
            # nl80211的频宽枚举与Android ScanResult枚举不同。
            if width == 0:
                attributes += managed.pack_attr(39, struct.pack("=I", 1))
            else:
                nl80211_width = {1: 2, 2: 3, 3: 5, 4: 4, 5: 13}[width]
                attributes += managed.pack_attr(159, struct.pack("=I", nl80211_width))
                attributes += managed.pack_attr(160, struct.pack("=I", center0 or frequency))
                if center1:
                    attributes += managed.pack_attr(161, struct.pack("=I", center1))
            sequence = scanner._send(
                scanner.command_socket,
                scanner.family_id,
                2,
                managed.NLM_F_REQUEST | managed.NLM_F_ACK,
                attributes,
            )
            scanner._receive_ack(scanner.command_socket, sequence)
        finally:
            scanner.close()

    def state(self):
        return {
            "channels": self.channels,
            "frequencyMhz": self.frequency or 0,
            "receiving": self.capture.active(),
        }

    def command(self, value):
        request_id = value.get("requestId")
        action = value.get("action")
        try:
            applied_channel = None
            if action == "set_frequency":
                applied_channel = self.set_frequency(
                    int(value["frequencyMhz"]),
                    int(value.get("channelWidth", 0)),
                    int(value.get("centerFreq0", 0)),
                    int(value.get("centerFreq1", 0)),
                )
            elif action == "set_receiving":
                if bool(value.get("enabled")):
                    self.capture.start()
                else:
                    self.capture.stop()
            elif action == "state":
                pass
            elif action == "shutdown":
                self.running = False
            else:
                raise ValueError("未知监听控制操作")
            response = {"type": "response", "requestId": request_id, "ok": True, **self.state()}
            if applied_channel is not None:
                response.update(
                    channelWidth=applied_channel[0],
                    centerFreq0=applied_channel[1],
                    centerFreq1=applied_channel[2],
                )
            self.events.write(response)
        except Exception as error:
            self.events.write(
                {
                    "type": "response",
                    "requestId": request_id,
                    "ok": False,
                    "message": str(error) or error.__class__.__name__,
                    **self.state(),
                }
            )

    def close(self):
        self.capture.stop()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("-i", "--interface", default="wlan0")
    parser.add_argument("--command-pipe", required=True)
    parser.add_argument("--event-pipe", required=True)
    parser.add_argument("--pcap", required=True)
    args = parser.parse_args()
    os.makedirs(os.path.dirname(args.pcap), exist_ok=True)
    open(args.pcap, "wb").close()
    with open(args.event_pipe, "w", encoding="utf-8", buffering=1) as event_pipe:
        events = EventWriter(event_pipe)
        controller = MonitorController(args.interface, args.pcap, events)
        try:
            events.write({"type": "ready", **controller.state()})
            with open(args.command_pipe, "r", encoding="utf-8") as command_pipe:
                for line in command_pipe:
                    if not controller.running:
                        break
                    if not line.strip():
                        continue
                    try:
                        controller.command(json.loads(line))
                        if not controller.running:
                            break
                    except Exception as error:
                        events.write({"type": "protocol_error", "message": str(error) or error.__class__.__name__})
        finally:
            controller.close()


if __name__ == "__main__":
    main()
