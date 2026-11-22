"""管理一个网卡接口的前台 wpa_supplicant 及其控制和事件通道。"""

import argparse
from contextlib import ExitStack
from collections import deque
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import queue
import selectors
import shutil
import signal
import socket
import subprocess
import threading
import time


def exchange(sock, command):
    sock.send(command.encode())
    return sock.recv(65536).decode(errors="replace").rstrip("\n\r")


def expect_ok(sock, command):
    if exchange(sock, command) != "OK":
        raise RuntimeError("wpa_supplicant拒绝" + command.partition(" ")[0])


class CardManager:
    def __init__(self, control):
        self.control = control
        self.scan_until = 0.0
        self.failure = None
        self.running = True
        self.temporary = set()
        self.events = deque(maxlen=2048)
        self.event_id = 0
        self.logs = deque(maxlen=8192)
        self.log_id = 0

    def log_event(self, message):
        self.event_id += 1
        self.events.append({"id": self.event_id, "time": int(time.time() * 1000), "text": message[:4096]})

    def log_line(self, message):
        self.log_id += 1
        self.logs.append({"id": self.log_id, "time": int(time.time() * 1000), "text": message[:4096]})

    def event(self, message):
        self.log_event(message.rstrip("\r\n"))
        if "CTRL-EVENT-SCAN-RESULTS" in message or "CTRL-EVENT-SCAN-FAILED" in message:
            self.scan_until = 0.0
        if "CTRL-EVENT-CONNECTED" in message:
            self.failure = None
        for event, reason in (("ASSOC-REJECT", "接入点拒绝关联"), ("AUTH-REJECT", "接入点拒绝认证"),
                              ("SSID-TEMP-DISABLED", "连接失败，网络已暂时停用")):
            if "CTRL-EVENT-" + event in message:
                self.failure = "密码错误" if "reason=WRONG_KEY" in message else reason

    def connect(self, ssid, password):
        if not ssid.strip() or len(ssid.encode()) > 32:
            raise ValueError("无效的网络名称")
        raw_psk = re.fullmatch(r"[0-9a-fA-F]{64}", password)
        if password and not raw_psk and not 8 <= len(password.encode()) <= 63:
            raise ValueError("无效的WiFi密码长度")
        if any(c in password for c in "\x00\r\n"):
            raise ValueError("WiFi密码包含无效字符")
        network = exchange(self.control, "ADD_NETWORK")
        if not network.isdecimal():
            raise RuntimeError("无法创建网卡网络配置")
        try:
            expect_ok(self.control, f"SET_NETWORK {network} ssid {ssid.encode().hex()}")
            if password:
                # wpa_supplicant 控制协议接受已派生的64位十六进制PSK。
                psk = password if raw_psk else hashlib.pbkdf2_hmac("sha1", password.encode(), ssid.encode(), 4096, 32).hex()
                expect_ok(self.control, f"SET_NETWORK {network} psk {psk}")
            else:
                expect_ok(self.control, f"SET_NETWORK {network} key_mgmt NONE")
            expect_ok(self.control, f"SELECT_NETWORK {network}")
        except Exception:
            exchange(self.control, f"REMOVE_NETWORK {network}")
            raise
        self.failure = None
        return int(network)

    def command(self, data):
        action = data["action"]
        if action == "state":
            status = dict(line.split("=", 1) for line in exchange(self.control, "STATUS").splitlines() if "=" in line)
            return dict(status=status, rows=exchange(self.control, "SCAN_RESULTS"), scanning=time.monotonic() < self.scan_until,
                        failure=self.failure)
        if action == "events":
            after = int(data.get("after", "0"))
            return {"events": [item for item in self.events if item["id"] > after], "latest": self.event_id,
                    "oldest": self.events[0]["id"] if self.events else self.event_id + 1}
        if action == "logs":
            after = int(data.get("after", "0"))
            return {"logs": [item for item in self.logs if item["id"] > after], "latest": self.log_id,
                    "oldest": self.logs[0]["id"] if self.logs else self.log_id + 1}
        if action == "scan":
            if time.monotonic() >= self.scan_until:
                if exchange(self.control, "SCAN") not in ("OK", "FAIL-BUSY"):
                    raise RuntimeError("wpa_supplicant未受理扫描")
                self.scan_until = time.monotonic() + 30
                self.log_event("扫描请求已提交")
        elif action == "connect":
            return {"id": self.connect(data["ssid"], data["password"])}
        elif action == "test":
            network = self.connect(data["ssid"], data["password"])
            self.temporary.add(network)
            return {"id": network}
        elif action == "finish_test":
            network = int(data["id"])
            if network in self.temporary:
                expect_ok(self.control, f"REMOVE_NETWORK {network}")
                self.temporary.remove(network)
        elif action == "disconnect":
            expect_ok(self.control, "DISCONNECT")
        elif action == "close":
            self.running = False
        else:
            raise ValueError("未知的网卡管理命令")
        return {}


def apply_local_mac(interface, address, search):
    if not re.fullmatch(r"(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}", address):
        raise ValueError("本机MAC格式无效")
    device = Path("/sys/class/net") / interface
    original = (device / "address").read_text().strip()
    if original.lower() == address.lower():
        return
    ip = shutil.which("ip", path=search)
    command = [ip] if ip else ["/bin/busybox", "ip"]
    def link(*args):
        subprocess.run(command + ["link", "set", "dev", interface, *args], check=True,
                       capture_output=True, text=True, timeout=3)
    was_up = int((device / "flags").read_text().strip(), 16) & 1
    link("down")
    try:
        link("address", address)
        if (device / "address").read_text().strip().lower() != address.lower():
            raise RuntimeError("驱动未应用请求的本机MAC")
        link("up")
    except Exception:
        link("address", original)
        if was_up:
            link("up")
        raise


def serve(directory, interface, local_mac):
    search = os.pathsep.join((os.environ.get("PATH", ""), "/sbin", "/usr/sbin", "/bin", "/usr/bin", "/usr/local/sbin"))
    executable = shutil.which("wpa_supplicant", path=search)
    if not executable:
        raise FileNotFoundError("容器内找不到可执行的wpa_supplicant")
    if local_mac:
        apply_local_mac(interface, local_mac, search)
    ctrl_dir = directory / "supplicant"
    ctrl_dir.mkdir()
    config = directory / "config"
    config.write_text(f"ctrl_interface={ctrl_dir}\nupdate_config=0\n", encoding="utf-8")
    parent_pid = os.getpid()
    libc = ctypes.CDLL(None, use_errno=True)

    def tie_lifetime_to_manager():
        # Linux PR_SET_PDEATHSIG；终端强制退出也会结束附属的网卡会话。
        if libc.prctl(1, signal.SIGTERM, 0, 0, 0) != 0 or os.getppid() != parent_pid:
            os._exit(1)

    daemon = subprocess.Popen([executable, "-d", "-D", "nl80211", "-i", interface, "-c", str(config)],
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, preexec_fn=tie_lifetime_to_manager)
    debug_lines = queue.Queue(maxsize=4096)
    dropped = threading.Event()

    def read_debug_output():
        for raw in daemon.stdout:
            line = raw.decode("utf-8", errors="replace").strip()
            if not line:
                continue
            try:
                debug_lines.put_nowait(line[:4096])
            except queue.Full:
                dropped.set()

    reader = threading.Thread(target=read_debug_output, daemon=True)
    reader.start()
    try:
        peer = ctrl_dir / interface
        with ExitStack() as stack:
            def own_socket(name, kind):
                path = directory / name
                sock = stack.enter_context(socket.socket(socket.AF_UNIX, kind))
                sock.bind(str(path))
                stack.callback(path.unlink, missing_ok=True)
                sock.settimeout(1.5)
                return sock
            control = own_socket("control", socket.SOCK_DGRAM)
            deadline = time.monotonic() + 8
            while True:
                if daemon.poll() is not None:
                    raise RuntimeError(f"wpa_supplicant启动失败，退出码{daemon.returncode}")
                try:
                    control.connect(str(peer))
                    break
                except (FileNotFoundError, ConnectionRefusedError):
                    if time.monotonic() >= deadline:
                        raise RuntimeError("等待网卡控制接口超时")
                    time.sleep(0.05)
            if exchange(control, "PING") != "PONG":
                raise RuntimeError("网卡控制接口未响应")
            events = own_socket("events", socket.SOCK_DGRAM)
            events.connect(str(peer))
            expect_ok(events, "ATTACH")
            server = own_socket("manager", socket.SOCK_STREAM)
            server.listen(4)
            ready = directory / "ready"
            ready.touch()
            stack.callback(ready.unlink, missing_ok=True)
            manager = CardManager(control)
            selector = stack.enter_context(selectors.DefaultSelector())
            selector.register(events, selectors.EVENT_READ)
            selector.register(server, selectors.EVENT_READ)
            while manager.running:
                if daemon.poll() is not None:
                    raise RuntimeError(f"wpa_supplicant已退出，退出码{daemon.returncode}")
                if dropped.is_set():
                    manager.log_line("网卡调试输出过多，部分日志丢失")
                    dropped.clear()
                while True:
                    try:
                        manager.log_line(debug_lines.get_nowait())
                    except queue.Empty:
                        break
                for key, _ in selector.select(0.5):
                    if key.fileobj is events:
                        manager.event(events.recv(65536).decode(errors="replace"))
                        continue
                    client, _ = server.accept()
                    with client:
                        client.settimeout(2)
                        try:
                            with client.makefile("rb") as reader:
                                request = json.loads(reader.readline(8192))
                            result = manager.command(request)
                            response = {"result": result}
                        except (OSError, ValueError, KeyError, RuntimeError) as error:
                            response = {"error": str(error)}
                        try:
                            client.sendall(json.dumps(response, ensure_ascii=False).encode() + b"\n")
                        except (BrokenPipeError, ConnectionResetError):
                            pass
    finally:
        if daemon.poll() is None:
            daemon.terminate()
            try:
                daemon.wait(timeout=2)
            except subprocess.TimeoutExpired:
                daemon.kill()
                daemon.wait()
        reader.join(timeout=2)
        daemon.stdout.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--interface", required=True)
    parser.add_argument("--directory", required=True, type=Path)
    parser.add_argument("--local-mac", default="")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        serve(args.directory, args.interface, args.local_mac)
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        (args.directory / "startup-error").write_text(str(error), encoding="utf-8")
        raise


if __name__ == "__main__":
    main()
