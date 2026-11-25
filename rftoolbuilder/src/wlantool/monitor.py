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


PCAP_GLOBAL_HEADER_SIZE = 24
PCAP_PACKET_HEADER_SIZE = 16
MAX_CAPTURED_PACKET_SIZE = 16 * 1024 * 1024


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


class MonitorController:
    def __init__(self, interface, pcap, events):
        self.interface = interface
        self.channels, self.frequency = supported_channels(interface)
        self.channel_by_frequency = {item["frequencyMhz"]: item["channel"] for item in self.channels}
        self.events = events
        self.capture = CaptureSession(interface, pcap, events)
        self.running = True

    def set_frequency(self, frequency, width=0, center0=0, center1=0):
        channel = self.channel_by_frequency.get(frequency)
        if channel is None:
            raise ValueError("所选频率不可用")
        command = ["iw", "dev", self.interface, "set", "freq", str(frequency)]
        if width == 0:
            command.append("HT20")
        elif width == 1:
            if not center0 or center0 == frequency:
                raise ValueError("40MHz频宽缺少中心频率")
            command.append("HT40+" if center0 > frequency else "HT40-")
        elif width == 2:
            command += ["80MHz", str(center0)]
        elif width == 3:
            command += ["160MHz", str(center0)]
        elif width == 4:
            command += ["80+80MHz", str(center0), str(center1)]
        elif width == 5:
            command += ["320MHz", str(center0)]
        else:
            raise ValueError("未知监听频宽")
        subprocess.run(command, check=True)
        self.frequency = frequency
        diagnostic(
            "frequencyChanged",
            frequencyMhz=frequency,
            channelWidth=width,
            centerFreq0=center0 or frequency,
            centerFreq1=center1,
        )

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
            if action == "set_frequency":
                self.set_frequency(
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
            self.events.write({"type": "response", "requestId": request_id, "ok": True, **self.state()})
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
