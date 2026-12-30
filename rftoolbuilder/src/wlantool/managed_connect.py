#!/usr/bin/env python3
"""Managed Wi-Fi connection controller backed by wpa_supplicant.

Supports a legacy one-shot JSON-lines stdin protocol and a persistent FIFO session.
Uses wpa_supplicant for Wi-Fi authentication/association and performs DHCP locally.
Never changes Android saved configurations.
Structured English event headlines remain on stdout in both modes.
"""
import argparse
import errno
import fcntl
import json
import os
import select
import signal
import socket
import struct
import sys
import time
import traceback
import threading
import queue
import subprocess
import tempfile
import shutil
import codecs
import pathlib
import csv
import re
from datetime import datetime
from contextlib import closing as close_resource
from types import SimpleNamespace

sys.path.insert(0, '/wlantool')
import scan
from managed_diagnostic_log import format_event

def flags(interface, value=None):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        req = struct.pack('16sH', interface.encode(), 0) + bytes(22)
        before = struct.unpack_from('H', fcntl.ioctl(sock, 0x8913, req), 16)[0]
        if value is not None:
            fcntl.ioctl(sock, 0x8914,
                        struct.pack('16sH', interface.encode(), value) + bytes(22))
        return before


def set_mac(interface, value):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        request = struct.pack('16sH6s', interface.encode(), 1, value) + bytes(16)
        fcntl.ioctl(sock, 0x8924, request)


def read_mac(nl):
    return scan.first_attr(nl.command(5, name='read interface MAC', reply=True)[0], 6)


class Netlink(scan.Nl80211Scanner):
    def _ensure_interface_up(self):
        # Resolving the family/querying interface state also works while DOWN.
        pass

    def command(self, command, attrs=b'', name='', reply=False):
        attrs = scan.pack_u32_attr(3, self.ifindex) + attrs
        seq = self._send(self.command_socket, self.family_id, command, 5, attrs)
        replies = []
        while True:
            data = self.command_socket.recv(1024 * 1024)
            for kind, _, sequence, payload in scan.iter_netlink_messages(data):
                if sequence != seq:
                    continue
                if kind == 2:
                    try:
                        self._raise_netlink_error(payload)
                    except OSError as error:
                        report('netlinkError', command=command, name=name,
                               errno=error.errno, error=str(error))
                        raise
                    report('netlinkAccepted', command=command, name=name)
                    return replies
                if kind == self.family_id:
                    replies.append(scan.parse_attrs(payload[4:]))

    def events_socket(self):
        seq = self._send(self.command_socket, 16, 3, 1,
                         scan.pack_attr(2, b'nl80211\0'))
        response = self._receive_single(self.command_socket, seq)
        attrs = scan.parse_attrs(response[4:])
        groups = scan.first_attr(attrs, 7)
        sock = self._open_socket(5)
        for entries in scan.parse_attrs(groups).values():
            for entry in entries:
                group = scan.parse_attrs(entry)
                name = scan.first_attr(group, 1).rstrip(b'\0').decode()
                if name in ('mlme', 'scan'):
                    index = struct.unpack('=I', scan.first_attr(group, 2))[0]
                    sock.setsockopt(270, 1, index)
                    report('subscribed', group=name, id=index)
        sock.setblocking(False)
        return sock

    def disconnect_existing(self):
        attrs = scan.pack_attr(54, struct.pack('=H', 3))
        try:
            self.command(48, attrs, 'disconnect existing connection')
            return
        except OSError as error:
            if error.errno != errno.EPERM:
                raise
        raise PermissionError(errno.EPERM, 'Selected interface is controlled by another program')


log_file = None
overall_deadline = None
handshake_deadline = None
stop_requested = threading.Event()
fifo_log_sink = None
retained_connection = None
target_cache = {}
scan_result_cache = {}


# IEEE 802.11 status/reason values used by wpa_supplicant's ieee802_11_defs.h.
STATUS_NAMES = {1: 'Unspecified rejection', 13: 'Unsupported authentication algorithm', 15: 'Authentication challenge failed',
                16: 'Authentication timed out', 17: 'AP cannot accept more stations', 18: 'Unsupported rates',
                30: 'AP temporarily rejected association', 31: 'Management frame protection policy not satisfied',
                40: 'Invalid information element', 41: 'Group cipher mismatch', 42: 'Pairwise cipher mismatch',
                43: 'Authentication/key management mismatch', 45: 'RSN capabilities mismatch', 46: 'Cipher policy rejected'}
class OverallTimeoutError(TimeoutError):
    pass


def ensure_running():
    if stop_requested.is_set():
        raise InterruptedError('Stop requested')
    if overall_deadline is not None and time.monotonic() >= overall_deadline:
        raise OverallTimeoutError('Operation reached timeoutMillis deadline')


def stage(value, message):
    report('stage', stage=value, message=message)


def report(event, **fields):
    global fifo_log_sink
    lines = format_event(event, fields)
    headline = lines[0] if lines else ''
    if headline:
        print(headline, flush=True)
        if fifo_log_sink is not None:
            try:
                fifo_log_sink(event, fields, headline)
            except OSError:
                # Keep interface cleanup possible even after losing the consumer.
                fifo_log_sink = None
                stop_requested.set()
    for line in lines:
        if log_file:
            log_file.write(line + '\n')
    if log_file:
        log_file.flush()


def read_events(nl, events):
    data = events.recv(1024 * 1024)
    result = []
    for kind, _, _, payload in scan.iter_netlink_messages(data):
        if kind != nl.family_id or len(payload) < 4:
            continue
        attrs = scan.parse_attrs(payload[4:])
        ifindex = scan.first_attr(attrs, 3)
        if ifindex and struct.unpack('=I', ifindex)[0] != nl.ifindex:
            continue
        command = payload[0]
        report('netlinkEvent', command=command,
               attributes={str(k): [v.hex() for v in vals]
                           for k, vals in attrs.items()})
        result.append((command, attrs))
    return result


def obtain_dhcp(interface, own, hostname=None, hostname_encoding='utf-8', task_deadline=None):
    encoded_hostname = hostname.encode(hostname_encoding) if hostname else None
    if encoded_hostname is not None and not 1 <= len(encoded_hostname) <= 255:
        raise ValueError('DHCP hostname must encode to 1-255 bytes')
    deadline = time.monotonic() + 15
    if task_deadline is not None:
        deadline = min(deadline, task_deadline)
    remaining = max(0.0, deadline - time.monotonic())
    if remaining <= 0:
        return None
    client = shutil.which('udhcpc')
    if client is None:
        raise RuntimeError('BusyBox udhcpc is unavailable in the container')
    directory = tempfile.mkdtemp(prefix='managed-dhcp-')
    hook = os.path.join(directory, 'lease.py')
    lease_file = os.path.join(directory, 'lease.json')
    with open(hook, 'w', encoding='utf-8') as output:
        output.write("""#!/usr/bin/env python3
import json
import os
import sys

event = sys.argv[1] if len(sys.argv) > 1 else ''
if event in ('bound', 'renew', 'nak', 'leasefail'):
    value = {'event': event}
    for name in ('ip', 'subnet', 'mask', 'serverid', 'router', 'dns', 'lease'):
        value[name] = os.environ.get(name)
    with open(%r, 'w', encoding='utf-8') as target:
        json.dump(value, target, ensure_ascii=False)
""" % lease_file)
    os.chmod(hook, 0o700)
    attempts = max(1, int(remaining / 3) + 1)
    command = [
        client, '-f', '-n', '-q', '-i', interface, '-s', hook,
        '-t', str(attempts), '-T', '3', '-A', '0',
    ]
    if encoded_hostname is not None:
        command += ['-x', '0x0c:' + encoded_hostname.hex()]
    report('dhcpClientStarted', interface=interface, clientMac=own.hex(':'),
           hostname=hostname, hostnameEncoding=hostname_encoding,
           hostnameHex=encoded_hostname.hex() if encoded_hostname else None)
    process = subprocess.Popen(
        command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        text=True, encoding='utf-8', errors='replace', bufsize=1,
    )
    output_lines = queue.Queue()

    def read_output():
        for line in process.stdout:
            output_lines.put(line.rstrip('\r\n'))
        output_lines.put(None)

    reader = threading.Thread(target=read_output, name='managed-dhcp-output', daemon=True)
    reader.start()
    try:
        while process.poll() is None:
            ensure_running()
            now = time.monotonic()
            if now >= deadline:
                process.terminate()
                break
            try:
                line = output_lines.get(timeout=min(.2, deadline-now))
            except queue.Empty:
                continue
            if line:
                report('dhcpClientLog', message=line)
        try:
            process.wait(timeout=1)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=1)
        while True:
            try:
                line = output_lines.get_nowait()
            except queue.Empty:
                break
            if line:
                report('dhcpClientLog', message=line)
        if not os.path.exists(lease_file):
            report('dhcpClientFinished', exitCode=process.returncode, leaseObtained=False)
            return None
        with open(lease_file, encoding='utf-8') as source:
            lease = json.load(source)
        if lease.get('event') not in ('bound', 'renew'):
            report('dhcpClientFinished', exitCode=process.returncode, leaseObtained=False,
                   reason=lease.get('event'))
            return None
        ip = socket.inet_aton(lease['ip'])
        subnet = socket.inet_aton(lease['subnet'])
        mask_number = int.from_bytes(subnet, 'big')
        prefix = bin(mask_number).count('1')
        if mask_number != ((0xffffffff << (32-prefix)) & 0xffffffff):
            raise RuntimeError('DHCP subnet mask is not contiguous')
        server_text = lease.get('serverid') or (lease.get('router') or '').split(' ')[0]
        if not server_text:
            raise RuntimeError('DHCP lease is missing the server identifier')
        server = socket.inet_aton(server_text)
        report('dhcpLease', ip=lease['ip'], prefix=prefix, server=server_text,
               leaseSeconds=lease.get('lease'))
        return ip, prefix, {1: subnet, 54: server, 3: (lease.get('router') or '').split(' ')[0],
                            6: lease.get('dns') or ''}
    except BaseException:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=1)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=1)
        raise
    finally:
        reader.join(timeout=.5)
        shutil.rmtree(directory, ignore_errors=True)


def route_address(ifindex, ip, prefix, add):
    with socket.socket(socket.AF_NETLINK, socket.SOCK_RAW, 0) as sock:
        sock.bind((0, 0))
        sock.settimeout(3)
        seq = 1
        flags_value = 5 | (0x400 | 0x200 if add else 0)
        payload = struct.pack('=BBBBI', socket.AF_INET, prefix, 0, 0, ifindex)
        payload += scan.pack_attr(1, ip) + scan.pack_attr(2, ip)
        packet = struct.pack('=IHHII', 16+len(payload), 20 if add else 21,
                             flags_value, seq, sock.getsockname()[0]) + payload
        sock.sendto(packet, (0, 0))
        while True:
            for kind, _, sequence, data in scan.iter_netlink_messages(sock.recv(65536)):
                if sequence == seq and kind == 2:
                    scan.Nl80211Scanner._raise_netlink_error(data)
                    return


def read_addresses(ifindex):
    result = []
    with socket.socket(socket.AF_NETLINK, socket.SOCK_RAW, 0) as sock:
        sock.bind((0, 0))
        sock.settimeout(3)
        payload = struct.pack('=BBBBI', socket.AF_INET, 0, 0, 0, 0)
        sock.sendto(struct.pack('=IHHII', 24, 22, 0x301, 1, sock.getsockname()[0])+payload, (0, 0))
        while True:
            for kind, _, sequence, data in scan.iter_netlink_messages(sock.recv(65536)):
                if sequence != 1:
                    continue
                if kind == 3:
                    return result
                if kind == 2:
                    scan.Nl80211Scanner._raise_netlink_error(data)
                if kind == 20 and len(data) >= 8:
                    family, prefix, _, _, index = struct.unpack_from('=BBBBI', data)
                    if family == socket.AF_INET and index == ifindex:
                        attrs = scan.parse_attrs(data[8:])
                        ip = scan.first_attr(attrs, 2) or scan.first_attr(attrs, 1)
                        if ip:
                            result.append((ip, prefix))


def _supplicant_quote(value):
    return '"' + value.replace('\\', '\\\\').replace('"', '\\"').replace('\r', '\\r').replace('\n', '\\n') + '"'


class ManagedSupplicant:
    def __init__(self, interface):
        self.interface = interface
        self.directory = tempfile.mkdtemp(prefix='managed-wpa-')
        self.control_directory = os.path.join(self.directory, 'control')
        self.control_path = os.path.join(self.control_directory, interface)
        self.client_path = os.path.join(self.directory, 'client-%s' % os.getpid())
        self.config_path = os.path.join(self.directory, 'wpa_supplicant.conf')
        self.process = None
        self.reader = None
        self.output = queue.Queue()
        self.capture_output = threading.Event()
        self.control = None
        os.mkdir(self.control_directory, 0o700)
        with open(self.config_path, 'w', encoding='utf-8') as config:
            config.write('ctrl_interface=%s\n' % self.control_directory)
            config.write('ctrl_interface_group=root\n')
            config.write('update_config=0\n')

    def start(self):
        if self.process is not None and self.process.poll() is None:
            return
        if self.process is not None:
            raise RuntimeError('The owned wpa_supplicant process has already exited')
        command = [
            'wpa_supplicant', '-dd', '-t', '-Dnl80211,wext',
            '-i' + self.interface, '-c' + self.config_path,
        ]
        self.process = subprocess.Popen(
            command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, encoding='utf-8', errors='replace', bufsize=1,
        )
        self.reader = threading.Thread(target=self._read_output, name='managed-wpa-output', daemon=True)
        self.reader.start()
        report('supplicantStarted', interface=self.interface, pid=self.process.pid)
        while not os.path.exists(self.control_path):
            ensure_running()
            self.forward_available(.1)
            if self.process.poll() is not None:
                raise RuntimeError('wpa_supplicant exited before creating its control socket: %s' % self.process.returncode)
        self.control = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
        self.control.bind(self.client_path)
        self.control.settimeout(2)

    def _read_output(self):
        try:
            for line in self.process.stdout:
                if self.capture_output.is_set():
                    self.output.put(line.rstrip('\r\n'))
        finally:
            self.output.put(None)

    def begin_request(self):
        while True:
            try:
                self.output.get_nowait()
            except queue.Empty:
                break
        self.capture_output.set()

    def end_request(self):
        self.capture_output.clear()
        while True:
            try:
                self.output.get_nowait()
            except queue.Empty:
                break

    def forward_available(self, timeout=0):
        try:
            line = self.output.get(timeout=timeout)
        except queue.Empty:
            return None
        if line is None:
            if self.process is not None and self.process.poll() is not None:
                raise RuntimeError('wpa_supplicant exited unexpectedly: %s' % self.process.returncode)
            return None
        return line

    def command(self, value, timeout=2):
        if self.control is None:
            raise RuntimeError('wpa_supplicant control socket is not ready')
        self.control.settimeout(timeout)
        self.control.sendto(value.encode('utf-8'), self.control_path)
        return self.control.recv(65535).decode('utf-8', 'replace').strip()

    def set_network(self, network_id, key, value):
        response = self.command('SET_NETWORK %s %s %s' % (network_id, key, value))
        if response != 'OK':
            raise RuntimeError('wpa_supplicant rejected network field %s: %s' % (key, response))

    def set_first_supported(self, network_id, key, values):
        for value in values:
            response = self.command('SET_NETWORK %s %s %s' % (network_id, key, value))
            if response == 'OK':
                report('supplicantConfiguration', field=key, value=value)
                return value
        raise RuntimeError('wpa_supplicant rejected every %s configuration: %s' % (key, ', '.join(values)))

    def reset_network(self):
        if self.process is None or self.control is None:
            return
        if self.process.poll() is not None:
            raise RuntimeError('The owned wpa_supplicant process exited before cleanup: %s' % self.process.returncode)
        for value in ('DISCONNECT', 'REMOVE_NETWORK all', 'PMKSA_FLUSH'):
            response = self.command(value)
            if response not in ('OK', 'FAIL'):
                raise RuntimeError('wpa_supplicant rejected cleanup command %s: %s' % (value, response))

    def configure(self, ssid, credential, target=None):
        self.reset_network()
        network_id = self.command('ADD_NETWORK')
        if not network_id.isdigit():
            raise RuntimeError('wpa_supplicant could not add a network: %s' % network_id)
        self.set_network(network_id, 'ssid', ssid.encode('utf-8').hex())
        self.set_network(network_id, 'scan_ssid', '1')
        if target is not None:
            self.set_network(network_id, 'bssid', target['bssid'])
            if target.get('frequency'):
                self.set_network(network_id, 'scan_freq', str(target['frequency']))
            report('targetCache', bssid=target['bssid'], frequency=target.get('frequency'),
                   signalDbm=target.get('level'), selectionSource='cache')
        credential_bytes = credential.encode('utf-8')
        if not credential:
            self.set_first_supported(network_id, 'key_mgmt', ['NONE OWE', 'NONE'])
            self.command('SET_NETWORK %s ieee80211w 1' % network_id)
        elif len(credential) == 64 and all(character in '0123456789abcdefABCDEF' for character in credential):
            self.set_first_supported(network_id, 'key_mgmt', [
                'WPA-PSK WPA-PSK-SHA256 FT-PSK', 'WPA-PSK WPA-PSK-SHA256', 'WPA-PSK',
            ])
            self.set_network(network_id, 'psk', credential)
        elif 8 <= len(credential_bytes) <= 63:
            selected = self.set_first_supported(network_id, 'key_mgmt', [
                'WPA-PSK WPA-PSK-SHA256 SAE FT-PSK FT-SAE',
                'WPA-PSK WPA-PSK-SHA256 SAE', 'WPA-PSK SAE', 'WPA-PSK',
            ])
            self.set_network(network_id, 'psk', _supplicant_quote(credential))
            if 'SAE' in selected:
                self.command('SET_NETWORK %s ieee80211w 1' % network_id)
        elif 1 <= len(credential_bytes) <= 63:
            self.set_first_supported(network_id, 'key_mgmt', ['SAE FT-SAE', 'SAE'])
            self.set_network(network_id, 'sae_password', _supplicant_quote(credential))
            self.command('SET_NETWORK %s ieee80211w 2' % network_id)
        else:
            raise ValueError('Wi-Fi password must be empty, a 1-63 byte SAE password, or a 64 digit hexadecimal PSK')
        self.set_network(network_id, 'disabled', '0')
        if self.command('SELECT_NETWORK %s' % network_id) != 'OK':
            raise RuntimeError('wpa_supplicant could not select the configured network')
        return network_id

    def status(self):
        response = self.command('STATUS')
        return dict(line.split('=', 1) for line in response.splitlines() if '=' in line)

    def describe_bss(self, bssid):
        response = self.command('BSS ' + bssid)
        if response == 'FAIL':
            return None
        return dict(line.split('=', 1) for line in response.splitlines() if '=' in line)

    def stop(self):
        self.capture_output.clear()
        if self.control is not None:
            try:
                self.command('DISCONNECT', .5)
            except (OSError, socket.timeout, RuntimeError):
                pass
            try:
                self.command('TERMINATE', .5)
            except (OSError, socket.timeout, RuntimeError):
                pass
        if self.process is not None and self.process.poll() is None:
            try:
                self.process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                self.process.terminate()
                try:
                    self.process.wait(timeout=1)
                except subprocess.TimeoutExpired:
                    self.process.kill()
                    self.process.wait(timeout=1)
        if self.reader is not None and self.reader.is_alive():
            self.reader.join(timeout=.5)
        if self.control is not None:
            self.control.close()
            self.control = None
        shutil.rmtree(self.directory, ignore_errors=True)


def _supplicant_bssid(line):
    match = re.search(r'(?i)(?:with|bssid=)\s*([0-9a-f]{2}(?::[0-9a-f]{2}){5})', line)
    return match.group(1).lower() if match else None


def _credential_kind(credential):
    return 'secured' if credential else 'open'


def _target_key(interface, ssid, credential):
    return interface, ssid, _credential_kind(credential)


def _network_matches_credential(network, credential):
    capabilities = network.get('capabilities', '').upper()
    if credential:
        return ('PSK' in capabilities or 'SAE' in capabilities or
                ('WPA' in capabilities and 'OWE' not in capabilities))
    secured = any(marker in capabilities for marker in ('WPA', 'RSN', 'PSK', 'SAE', 'WEP'))
    return not secured or 'OWE' in capabilities


def _remember_scan_results(interface, networks):
    grouped = {}
    for network in networks:
        ssid = network.get('SSID')
        bssid = network.get('BSSID')
        frequency = network.get('frequency')
        if not ssid or not bssid or not frequency:
            continue
        grouped.setdefault(ssid, []).append(network)
    for ssid, candidates in grouped.items():
        scan_result_cache[(interface, ssid)] = sorted(
            candidates, key=lambda value: value.get('level', -100), reverse=True)


def _cached_target(interface, ssid, credential):
    remembered = target_cache.get(_target_key(interface, ssid, credential))
    if remembered is not None:
        return remembered
    for network in scan_result_cache.get((interface, ssid), ()):
        if not _network_matches_credential(network, credential):
            continue
        return dict(bssid=network['BSSID'].lower(), frequency=network.get('frequency'),
                    level=network.get('level'))
    return None


def _remember_supplicant_target(supplicant, interface, ssid, credential, bssid):
    details = supplicant.describe_bss(bssid) or {}
    try:
        frequency = int(details.get('freq', '0')) or None
    except ValueError:
        frequency = None
    level = None
    for network in scan_result_cache.get((interface, ssid), ()):
        if network.get('BSSID', '').lower() == bssid:
            frequency = frequency or network.get('frequency')
            level = network.get('level')
            break
    target = dict(bssid=bssid, frequency=frequency, level=level)
    target_cache[_target_key(interface, ssid, credential)] = target
    return target


def run(args, supplicant=None):
    global log_file, overall_deadline, handshake_deadline, retained_connection
    ssid_bytes = args.ssid.encode('utf-8')
    if not 1 <= len(ssid_bytes) <= 32:
        raise ValueError('SSID must be 1-32 bytes')
    if len(args.passwords) != 1:
        raise ValueError('Exactly one Wi-Fi credential must be supplied')
    credential = args.passwords[0]
    encoded_name = args.hostname.encode(args.hostname_encoding)
    if not 1 <= len(encoded_name) <= 255:
        raise ValueError('Hostname must encode to 1-255 bytes')
    requested_mac = bytes.fromhex(args.mac.replace(':', '')) if args.mac else None
    if requested_mac is not None and (len(requested_mac) != 6 or requested_mac[0] & 1 or requested_mac == bytes(6)):
        raise ValueError('Requested MAC must be a valid six-byte unicast address')
    if args.timeout_millis <= 0:
        raise ValueError('Overall timeout must be greater than zero')
    if args.max_attempts is not None and args.max_attempts <= 0:
        raise ValueError('Maximum handshake attempts must be greater than zero')
    if args.handshake_timeout is not None and args.handshake_timeout <= 0:
        raise ValueError('Handshake timeout must be greater than zero')
    if args.output:
        os.makedirs(args.output, exist_ok=True)
        os.umask(0o077)
        log_file = open(args.output + '/diagnostic.log', 'w', encoding='utf-8')
    overall_deadline = time.monotonic() + args.timeout_millis / 1000
    handshake_deadline = None
    original_flags = None
    original_mac = None
    nl = None
    owns_supplicant = supplicant is None
    if supplicant is None:
        supplicant = ManagedSupplicant(args.interface)
    success = restore_mac = False
    added_address = None
    lease = None
    cleanup_failed = False
    own = None
    connected_bssid = None
    m2_transmissions = 0
    outcome = None
    failure_type = None
    failure_reason = None
    rejection_description = None

    def interrupted(signum, frame):
        raise InterruptedError('Received termination signal %s' % signum)

    def finish_connection(result, kind, reason, rejection=None):
        nonlocal outcome, failure_type, failure_reason, rejection_description
        outcome = result
        failure_type = kind
        failure_reason = reason
        rejection_description = rejection
        report('connectionResult', outcome=result, failureType=kind, reason=reason,
               rejectionDescription=rejection)

    def expired_connection_condition():
        now = time.monotonic()
        if (handshake_deadline is not None and now >= handshake_deadline
                and (overall_deadline is None or handshake_deadline <= overall_deadline)):
            return ('FAILED', 'HANDSHAKE_TIMEOUT',
                    'WPA handshake timed out after %s ms' % args.handshake_timeout)
        if overall_deadline is not None and now >= overall_deadline:
            return ('TIMEOUT', 'TOTAL_TIMEOUT',
                    'Connection timed out after %s ms' % args.timeout_millis)
        return None

    for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(sig, interrupted)
    supplicant.begin_request()
    try:
        if retained_connection and retained_connection.get('interface') == args.interface:
            _disconnect_request(args.interface, supplicant)
        original_flags = flags(args.interface)
        report('begin', interface=args.interface, ssid=args.ssid, passwordCount=1,
               timeoutMillis=args.timeout_millis, hostname=args.hostname,
               hostnameEncoding=args.hostname_encoding, maxHandshakeAttempts=args.max_attempts,
               handshakeTimeoutMillis=args.handshake_timeout, passwordErrorFlag=args.password_error)
        stage('ROUTER_COMMUNICATION', 'Communicating with router')
        nl = Netlink(args.interface)
        info = nl.command(5, name='read interface', reply=True)[0]
        mode = struct.unpack('=I', scan.first_attr(info, 5))[0]
        if mode != 2:
            raise RuntimeError('Interface is not managed: iftype=%s' % mode)
        own = original_mac = scan.first_attr(info, 6)
        report('interface', interface=args.interface, mode=mode, mac=own.hex(':'))
        initial_addresses = read_addresses(nl.ifindex)
        report('initialAddresses', addresses=[socket.inet_ntoa(ip) + '/' + str(prefix)
                                              for ip, prefix in initial_addresses])
        try:
            nl.disconnect_existing()
        except OSError as error:
            if error.errno not in (errno.ENOTCONN, errno.ENETDOWN):
                raise
        if requested_mac is not None:
            restore_mac = True
            flags(args.interface, original_flags & ~1)
            set_mac(args.interface, requested_mac)
            own = read_mac(nl)
            report('macSet', requested=requested_mac.hex(':'), actual=own.hex(':'), original=original_mac.hex(':'))
            if own != requested_mac:
                raise RuntimeError('Driver did not retain the requested MAC')
        flags(args.interface, original_flags | 1)
        if read_mac(nl) != own:
            raise RuntimeError('MAC changed after bringing the interface up')
        supplicant.start()
        cached_target = _cached_target(args.interface, args.ssid, credential)
        supplicant.configure(args.ssid, credential, cached_target)
        while True:
            if stop_requested.is_set():
                raise InterruptedError('Stop requested')
            expired = expired_connection_condition()
            if expired is not None:
                finish_connection(*expired)
                break
            line = supplicant.forward_available(.1)
            if not line:
                continue
            bssid = _supplicant_bssid(line)
            if bssid and bssid != connected_bssid and any(marker in line for marker in (
                    'Trying to authenticate with', 'Trying to associate with', 'Associated with', 'CTRL-EVENT-CONNECTED')):
                connected_bssid = bssid
                target = _remember_supplicant_target(
                    supplicant, args.interface, args.ssid, credential, bssid)
                report('target', bssid=bssid, frequency=target.get('frequency'),
                       signalDbm=target.get('level'),
                       selectionSource='cache' if cached_target and cached_target.get('bssid') == bssid
                       else 'wpa_supplicant')
            if 'RX message 1 of 4-Way Handshake' in line:
                stage('WPA_HANDSHAKE_1_OF_4', 'WPA handshake M1 (1/4)')
                if args.handshake_timeout is not None and handshake_deadline is None:
                    handshake_deadline = time.monotonic() + args.handshake_timeout / 1000
                if args.max_attempts is not None and m2_transmissions >= args.max_attempts:
                    finish_connection(
                        'FAILED', 'HANDSHAKE_ATTEMPTS_EXCEEDED',
                        'WPA handshake attempt limit exceeded: %s/%s' %
                        (m2_transmissions + 1, args.max_attempts),
                    )
                    break
            elif 'Sending EAPOL-Key 2/4' in line:
                m2_transmissions += 1
                stage('WPA_HANDSHAKE_2_OF_4', 'WPA handshake M2 (2/4)')
                report('handshakeCount', count=m2_transmissions, maximum=args.max_attempts,
                       message='%s/%s' % (m2_transmissions,
                                          args.max_attempts if args.max_attempts is not None else 'null'))
            elif 'RX message 3 of 4-Way Handshake' in line:
                stage('WPA_HANDSHAKE_3_OF_4', 'WPA handshake M3 (3/4)')
            elif 'Sending EAPOL-Key 4/4' in line:
                stage('WPA_HANDSHAKE_4_OF_4', 'WPA handshake M4 (4/4)')
                handshake_deadline = None
            if 'CTRL-EVENT-ASSOC-REJECT' in line:
                status_match = re.search(r'status_code=(\d+)', line)
                status_code = int(status_match.group(1)) if status_match else 0
                report('associationRejected', statusCode=status_code,
                       description=STATUS_NAMES.get(status_code, 'wpa_supplicant association rejection'))
                rejection_description = STATUS_NAMES.get(
                    status_code, 'wpa_supplicant association rejection')
                finish_connection(
                    'REJECTED', 'ASSOCIATION_REJECTED',
                    'Association rejected by access point: status=%s' % status_code,
                    rejection_description,
                )
                break
            wrong_key = ('WRONG_KEY' in line or 'pre-shared key may be incorrect' in line or
                         '4-Way Handshake failed' in line or 'reason=AUTH_FAILED' in line)
            if wrong_key:
                report('passwordError', message=line)
                if args.password_error:
                    finish_connection(
                        'FAILED', 'PASSWORD_ERROR',
                        'Password or authentication failure reported by wpa_supplicant',
                    )
                    break
            if 'CTRL-EVENT-NETWORK-NOT-FOUND' in line:
                report('networkNotFound', ssid=args.ssid)
            if 'CTRL-EVENT-CONNECTED' not in line:
                continue
            status = supplicant.status()
            connected_bssid = status.get('bssid', connected_bssid)
            report('supplicantConnected', bssid=connected_bssid, keyManagement=status.get('key_mgmt'),
                   pairwiseCipher=status.get('pairwise_cipher'), wpaState=status.get('wpa_state'))
            if args.handshake_only:
                report('handshakeOnlyCompleted', message='wpa_supplicant completed authentication and association')
                success = True
                outcome = 'SUCCESS'
                break
            stage('IP_NEGOTIATION', 'DHCP address acquisition')
            lease = obtain_dhcp(
                args.interface, own, args.hostname, args.hostname_encoding, overall_deadline)
            if lease is None:
                if overall_deadline is not None and time.monotonic() >= overall_deadline:
                    finish_connection(
                        'TIMEOUT', 'TOTAL_TIMEOUT',
                        'Connection timed out after %s ms' % args.timeout_millis,
                    )
                else:
                    finish_connection(
                        'FAILED', 'DHCP_TIMEOUT',
                        'DHCP did not obtain an IP address within 15 seconds',
                    )
                break
            ip, prefix, options = lease
            if (ip, prefix) not in initial_addresses:
                route_address(nl.ifindex, ip, prefix, True)
                added_address = (ip, prefix)
            if (ip, prefix) not in read_addresses(nl.ifindex):
                raise RuntimeError('DHCP address could not be confirmed by reading it back from the interface')
            if read_mac(nl) != own:
                raise RuntimeError('Another interface controller changed the MAC after IP acquisition')
            report('completed', ip=socket.inet_ntoa(ip), prefix=prefix,
                   server=socket.inet_ntoa(options[54]), mac=own.hex(':'),
                   hostname=args.hostname, hostnameEncoding=args.hostname_encoding,
                   message='wpa_supplicant connection completed and DHCP address obtained')
            success = True
            outcome = 'SUCCESS'
            break
    except InterruptedError as error:
        finish_connection('FAILED', 'CANCELLED', str(error))
    except OverallTimeoutError:
        finish_connection(
            'TIMEOUT', 'TOTAL_TIMEOUT',
            'Connection timed out after %s ms' % args.timeout_millis,
        )
    except Exception as error:
        outcome = 'ERROR'
        failure_type = 'BACKEND_FAILURE'
        failure_reason = repr(error)
        report('failed', error=repr(error), trace=traceback.format_exc())
    finally:
        keep_connection = success and args.retain_connection
        if keep_connection:
            retained_connection = dict(
                interface=args.interface, ssid=args.ssid, bssid=connected_bssid,
                mac=own.hex(':') if own else None,
                ip=socket.inet_ntoa(lease[0]) if lease else None,
                prefix=lease[1] if lease else None, addedAddress=added_address,
                gateway=lease[2][3] if lease else '', owned=bool(added_address),
                dns=lease[2][6] if lease else '',
                originalFlags=original_flags, originalMac=original_mac, changedMac=restore_mac,
                supplicant=supplicant,
            )
        elif supplicant is not None:
            try:
                supplicant.reset_network()
                report('disconnected')
            except Exception as error:
                cleanup_failed = True
                report('cleanupError', operation='reset wpa_supplicant connection', error=repr(error))
            if owns_supplicant:
                try:
                    supplicant.stop()
                except Exception as error:
                    cleanup_failed = True
                    report('cleanupError', operation='stop wpa_supplicant process', error=repr(error))
        if added_address and nl and not keep_connection:
            try:
                route_address(nl.ifindex, *added_address, False)
                report('temporaryAddressRemoved', ip=socket.inet_ntoa(added_address[0]))
            except Exception as error:
                cleanup_failed = True
                report('cleanupError', operation='remove temporary IPv4', error=repr(error))
        if restore_mac and original_mac and not keep_connection:
            try:
                flags(args.interface, flags(args.interface) & ~1)
                set_mac(args.interface, original_mac)
                if nl and read_mac(nl) != original_mac:
                    raise RuntimeError('Original MAC could not be confirmed by reading it back')
                report('macRestored', mac=original_mac.hex(':'))
            except Exception as error:
                cleanup_failed = True
                report('cleanupError', operation='restore MAC', error=repr(error))
        if original_flags is not None and not keep_connection:
            try:
                flags(args.interface, original_flags)
                report('flagsRestored', flags=hex(original_flags))
            except Exception as error:
                cleanup_failed = True
                report('cleanupError', operation='restore interface flags', error=repr(error))
        if nl:
            nl.close()
        try:
            if cleanup_failed:
                outcome = 'ERROR'
                failure_type = 'BACKEND_FAILURE'
                failure_reason = failure_reason or 'Connection cleanup failed'
            report('end', success=success, cleanupCompleted=not cleanup_failed,
                   outcome=outcome, failureType=failure_type, failureReason=failure_reason)
        finally:
            supplicant.end_request()
        if log_file:
            log_file.close()
            log_file = None
    exit_code = 0 if outcome != 'ERROR' and not cleanup_failed else 1
    return dict(exitCode=exit_code, success=success, cleanupCompleted=not cleanup_failed,
                retained=bool(success and not cleanup_failed and args.retain_connection), ssid=args.ssid,
                outcome=outcome or 'ERROR', failureType=failure_type,
                failureReason=failure_reason, rejectionDescription=rejection_description)



# WPS engine is part of the unified managed session.
RESTART_AFTER_EXCLUDED_AP = object()
# �յ� WSC_NACK �� wpa_supplicant �Ի��ӡ CONFIG_ERROR ��������ԣ�
# �ڸô����ڼ��������������õ�����ľܾ�ԭ��
NACK_DIAGNOSTIC_WINDOW = 0.2
# Selected AP metadata belongs to the script session, as in py.
# PINs, credentials and WPS handshake state are never cached.
wps_target_cache = {}


def get_hex(line):
    a = line.split(':', 3)
    return a[2].replace(' ', '').upper()


class ConnectionStatus:
    # WPS ���ֹؼ����ݣ�hex ��д�������ڷ�������߼��������ȱ��©�� PIN��
    HANDSHAKE_FIELDS = ('pke', 'pkr', 'e_nonce', 'authkey', 'e_hash1', 'e_hash2')

    CONFIG_ERROR_RE = re.compile(r'CONFIG_ERROR[^0-9A-Fa-fxX]*(0x[0-9A-Fa-f]+|\d+)', re.IGNORECASE)
    # WSC �淶�� Configuration Error ֻ�Ǽǿ�ֱ���ж��ļ�����ఴԭʼ���ֻش���
    CONFIG_ERROR_LABELS = {
        0: 'no error',
        1: 'protocol timeout',
        2: 'device password auth failure',
    }

    def __init__(self):
        self.status = ''
        self.first_half_valid = False
        self.essid = ''
        self.wpa_psk = ''
        self.bssid = ''
        self.wsc_done_built = False
        self.wps_success_received = False
        self.protocol_completed = False
        self.pke = ''
        self.pkr = ''
        self.e_nonce = ''
        self.authkey = ''
        self.e_hash1 = ''
        self.e_hash2 = ''
        self.max_m_message = 0
        self.failure_code = ''
        self.failure_detail = ''
        self.nack_seen = False
        self.nack_refined = False
        self.nack_drain_until = 0.0

    def isFirstHalfValid(self):
        return self.first_half_valid

    def got_all(self):
        return all(getattr(self, name) for name in self.HANDSHAKE_FIELDS)

    def handshake(self):
        if not self.got_all():
            return None
        return dict(pke=self.pke, pkr=self.pkr, eNonce=self.e_nonce,
                    authKey=self.authkey, eHash1=self.e_hash1,
                    eHash2=self.e_hash2, essid=self.essid)

    def note_m_message(self, number, sent):
        try:
            number = int(number)
        except (TypeError, ValueError):
            return
        if number < 1 or number > 8:
            return
        self.max_m_message = max(self.max_m_message, number)
        # M5 �� AP ������ M4���� PIN ǰ������ģ���ȷ�ϣ��յ���ǰ�����ȷ��
        if number >= 5 and not sent:
            self.first_half_valid = True

    def mark_nack(self):
        """��¼ WSC_NACK���Ȱ� M ��Ϣλ�ö��ԣ��������������� CONFIG_ERROR ϸ����"""
        self.status = 'WSC_NACK'
        if self.nack_seen:
            return
        self.nack_seen = True
        self.nack_drain_until = time.monotonic() + NACK_DIAGNOSTIC_WINDOW
        self.failure_code = 'WSC_NACK_SECOND_HALF' if self.first_half_valid else 'WSC_NACK_FIRST_HALF'
        self.failure_detail = 'WPS registrar rejected this PIN'

    def fail(self, code, detail=''):
        """��¼������ֹԭ�����յ� NACK ʱ����������ľܾ����ۡ�"""
        if self.nack_seen:
            if detail and not self.failure_detail:
                self.failure_detail = detail
            return
        self.failure_code = code
        self.failure_detail = detail

    def observe_failure_line(self, line):
        """���� NACK ֮������������Ѿ���� CONFIG_ERROR д��ʧ��ԭ��"""
        if not self.nack_seen or self.nack_refined:
            return
        match = self.CONFIG_ERROR_RE.search(line)
        if match is None:
            return
        raw = match.group(1)
        value = int(raw, 16) if raw.lower().startswith('0x') else int(raw, 10)
        label = self.CONFIG_ERROR_LABELS.get(value, 'config error %d' % value)
        self.nack_refined = True
        self.failure_code = 'WSC_NACK_CONFIG_%d' % value
        self.failure_detail = '%s (%s)' % (label, line.strip())

    def draining_nack_diagnostics(self):
        return self.nack_seen and time.monotonic() < self.nack_drain_until

    def failure(self):
        if not self.failure_code:
            return None
        return dict(code=self.failure_code, detail=self.failure_detail,
                    maxMMessage=self.max_m_message)

    def clear(self):
        self.__init__()


class Companion:
    """Main application part"""
    def __init__(self, interface, save_result=False, print_debug=False, bssid=None,
                 exclude_macs=None, complete_protocol=False, check_running=None):
        self.interface = interface
        self.save_result = save_result
        self.print_debug = print_debug
        self.exclude_macs = exclude_macs or []
        self.complete_protocol = complete_protocol
        self.check_running = check_running or (lambda: None)
        self.cleaned = False
        self.cached_target = wps_target_cache.get((interface, (bssid or '').lower()))
        if (bssid or '').upper() in self.exclude_macs:
            self.cached_target = None
        self.cached_nl = None
        self.cached_association_started = False
        print('[WPS] companion created interface=%s target=%s completeProtocol=%s excluded=%s' % (
            interface, bssid or '<automatic>', complete_protocol, len(self.exclude_macs)), flush=True)

        self.tempdir = tempfile.mkdtemp()
        with tempfile.NamedTemporaryFile(mode='w', suffix='.conf', delete=False) as temp:
            temp.write('ctrl_interface={}\nctrl_interface_group=root\nupdate_config=1\n'.format(self.tempdir))
            if self.cached_target is not None:
                # The script owns association; this process only handles EAP/WPS.
                temp.write('ap_scan=0\n')
            self.tempconf = temp.name
        self.wpas_ctrl_path = f"{self.tempdir}/{interface}"
        self.__init_wpa_supplicant()

        self.res_socket_file = f"{tempfile.gettempdir()}/{next(tempfile._get_candidate_names())}"
        self.retsock = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
        self.retsock.bind(self.res_socket_file)
        self.retsock.settimeout(.2)

        self.connection_status = ConnectionStatus()

        self.reports_dir = os.path.dirname(os.path.realpath(__file__)) + '/reports/'

        self.bssid = bssid or ""
        self.lastPwr = 0

    def __init_wpa_supplicant(self):
        print('[*] Running wpa_supplicant��')
        cmd = [
            'wpa_supplicant',
            '-K',
            '-d',
            '-Dnl80211,wext,hostapd,wired',
            '-i{}'.format(self.interface),
            '-c{}'.format(self.tempconf),
        ]
        if self.cached_target is not None:
            # Receive externally initiated CONNECT events and ordinary EAPOL
            # packets, matching the Netlink connection/control-port path below.
            cmd.append('-pforce_connect_cmd=1 control_port=0')
        self.wpas = subprocess.Popen(cmd, stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, encoding='utf-8', errors='replace')
        self.output_lines = queue.Queue()
        process = self.wpas
        output_lines = self.output_lines

        def receive_output():
            try:
                for line in process.stdout:
                    output_lines.put(line)
            finally:
                output_lines.put(None)

        self.output_thread = threading.Thread(target=receive_output, name='wps-supplicant-output', daemon=True)
        self.output_thread.start()
        # Waiting for wpa_supplicant control interface initialization
        deadline = time.monotonic() + 10
        while True:
            self.check_running()
            ret = self.wpas.poll()
            if ret is not None:
                raise ValueError('wpa_supplicant exited before control interface was ready: %s' % ret)
            if os.path.exists(self.wpas_ctrl_path):
                break
            if time.monotonic() >= deadline:
                raise TimeoutError('wpa_supplicant control interface initialization timed out')
            time.sleep(.1)

    def __stop_wpa_supplicant(self):
        if not hasattr(self, 'wpas'):
            return
        if self.wpas.poll() is None:
            self.wpas.terminate()
            try:
                self.wpas.wait(timeout=1)
            except subprocess.TimeoutExpired:
                self.wpas.kill()
                self.wpas.wait()
        if self.wpas.stdout is not None:
            self.output_thread.join(timeout=1)
            self.wpas.stdout.close()

    def __restart_wpa_supplicant(self):
        # An excluded AP may already have WPS messages buffered in the old
        # process. Never reuse that process after it was selected.
        self.__stop_wpa_supplicant()
        try:
            os.remove(self.wpas_ctrl_path)
        except FileNotFoundError:
            pass
        self.__init_wpa_supplicant()

    def sendOnly(self, command):
        """Sends command to wpa_supplicant"""
        self.retsock.sendto(command.encode(), self.wpas_ctrl_path)

    def sendAndReceive(self, command):
        """Sends command to wpa_supplicant and returns the reply"""
        self.retsock.sendto(command.encode(), self.wpas_ctrl_path)
        deadline = time.monotonic() + 5
        while True:
            self.check_running()
            try:
                b, address = self.retsock.recvfrom(4096)
                return b.decode('utf-8', errors='replace')
            except socket.timeout:
                if time.monotonic() >= deadline:
                    raise TimeoutError('wpa_supplicant control reply timed out: %s' % command)

    def __cache_selected_target(self):
        bssid = (self.connection_status.bssid or self.bssid).lower()
        key = (self.interface, bssid)
        if not bssid or key in wps_target_cache or bssid.upper() in self.exclude_macs:
            return

        try:
            ap = bytes.fromhex(bssid.replace(':', ''))
            # GET_SCAN reads the existing kernel BSS table; it does not scan.
            with close_resource(Netlink(self.interface)) as nl:
                for entry in nl.read_results():
                    bss = scan.parse_attrs(entry)
                    if scan.first_attr(bss, 1) != ap:
                        continue
                    ies = (scan.first_attr(bss, 6) or
                           scan.first_attr(bss, 11) or b'')
                    ssid = next((value for eid, value in
                                 scan.parse_information_elements(ies)
                                 if eid == 0), b'')
                    frequency = scan.first_attr(bss, 2)
                    if not 1 <= len(ssid) <= 32 or not frequency:
                        continue
                    frequency = struct.unpack('=I', frequency)[0]
                    if frequency <= 0:
                        continue
                    signal_value = scan.first_attr(bss, 7)
                    strength = struct.unpack('=i', signal_value)[0] if signal_value else -10000
                    capability = scan.first_attr(bss, 5)
                    privacy = bool(struct.unpack('=H', capability)[0] & 0x10) if capability else True
                    wps_target_cache[key] = dict(ap=ap, ssid=ssid, frequency=frequency,
                                             strength=strength, privacy=privacy)
                    print('[*] Cached WPS AP: %s frequency=%s' % (bssid, frequency))
                    return
        except (OSError, ValueError, struct.error) as error:
            print('[!] Could not cache WPS AP: %s' % error)

    def __connect_cached_target(self, pbc_mode):

        target = self.cached_target
        self.check_running()
        self.connection_status.bssid = target['ap'].hex(':').upper()
        self.connection_status.essid = target['ssid'].decode('utf-8', errors='replace')
        self.lastPwr = target['strength'] / 100
        print('[*] Reusing cached WPS AP: %s frequency=%s; skipping scan' % (
            self.connection_status.bssid, target['frequency']))
        # Match wps_build_assoc_req_ie(): Version, Request Type and WFA Version2.
        request_type = 1 if pbc_mode else 2
        wps = (b'\x00\x50\xf2\x04' +
               struct.pack('!HHB', 0x104a, 1, 0x10) +
               struct.pack('!HHB', 0x103a, 1, request_type) +
               struct.pack('!HH', 0x1049, 6) + b'\x00\x37\x2a\x00\x01\x20')
        assoc_ie = bytes([221, len(wps)]) + wps
        attrs = scan.pack_attr(6, target['ap'])
        attrs += scan.pack_u32_attr(38, target['frequency'])
        attrs += scan.pack_attr(52, target['ssid'])
        attrs += scan.pack_u32_attr(53, 0)  # Open-system authentication.
        attrs += scan.pack_attr(42, assoc_ie)
        attrs += scan.pack_attr(68, b'')  # CONTROL_PORT.
        attrs += scan.pack_attr(102, struct.pack('=H', 0x888e))
        attrs += scan.pack_attr(103, b'')  # CONTROL_PORT_NO_ENCRYPT.
        if target['privacy']:
            attrs += scan.pack_attr(70, b'')  # PRIVACY.
        self.cached_nl = Netlink(self.interface)
        self.check_running()
        self.connection_status.status = 'associating'
        self.__print_with_indicators('*', 'Associating with AP��')
        self.cached_association_started = True
        self.cached_nl.command(46, attrs, 'CONNECT WPS using cached AP without scanning')

    @staticmethod
    def _explain_wpas_not_ok_status(command: str, respond: str):
        if command.startswith(('WPS_REG', 'WPS_PBC')):
            if respond == 'UNKNOWN COMMAND':
                return ('[!] It looks like your wpa_supplicant is compiled without WPS protocol support. '
                        'Please build wpa_supplicant with WPS support ("CONFIG_WPS=y")')
        return '[!] Something went wrong �� check out debug log'

    def __handle_wpas(self, pbc_mode=False, verbose=None, bssid=""):
        if not verbose:
            verbose = self.print_debug
        while True:
            self.check_running()
            try:
                line = self.output_lines.get(timeout=.1)
                break
            except queue.Empty:
                continue
        if not line:
            self.wpas.wait()
            return False

        if verbose:
            sys.stdout.write(line)
            sys.stdout.flush()

        line = line.rstrip('\n')

        if line.startswith('WPS: '):
            if 'Building Message WSC_Done' in line:
                self.connection_status.wsc_done_built = True
                self.__print_with_indicators('*', 'Sending WPS Message WSC_Done��')
            elif 'Building Message M' in line:
                n = int(line.split('Building Message M')[1].replace('D', ''))
                self.connection_status.note_m_message(n, sent=True)
                self.__print_with_indicators('*', 'Sending WPS Message M{}��'.format(n))
            elif 'Received M2D' in line:
                self.__print_with_indicators('*', 'Received WPS Message M2D')
            elif 'Received M' in line:
                n = int(line.split('Received M')[1])
                self.connection_status.note_m_message(n, sent=False)
                self.__print_with_indicators('*', 'Received WPS Message M{}'.format(n))
                if n == 5:
                    print('[+] The first half of the PIN is valid')
            elif 'Received WSC_NACK' in line:
                # ���ٵ����ж���wrong PIN������������һС��������õ�����ľܾ�ԭ��
                self.connection_status.mark_nack()
                self.__print_with_indicators('*', 'Received WSC NACK')
                self.__drain_nack_diagnostics(verbose)
            elif 'Enrollee Nonce' in line and 'hexdump' in line:
                self.connection_status.e_nonce = get_hex(line)
                print('[P] E-Nonce: {}'.format(self.connection_status.e_nonce))
            elif 'DH own Public Key' in line and 'hexdump' in line:
                self.connection_status.pkr = get_hex(line)
                print('[P] PKR: {}'.format(self.connection_status.pkr))
            elif 'DH peer Public Key' in line and 'hexdump' in line:
                self.connection_status.pke = get_hex(line)
                print('[P] PKE: {}'.format(self.connection_status.pke))
            elif 'AuthKey' in line and 'hexdump' in line:
                self.connection_status.authkey = get_hex(line)
                print('[P] AuthKey: {}'.format(self.connection_status.authkey))
            elif 'E-Hash1' in line and 'hexdump' in line:
                self.connection_status.e_hash1 = get_hex(line)
                print('[P] E-Hash1: {}'.format(self.connection_status.e_hash1))
            elif 'E-Hash2' in line and 'hexdump' in line:
                self.connection_status.e_hash2 = get_hex(line)
                print('[P] E-Hash2: {}'.format(self.connection_status.e_hash2))
            elif 'Network Key' in line and 'hexdump' in line:
                self.connection_status.status = 'GOT_PSK'
                self.connection_status.wpa_psk = bytes.fromhex(get_hex(line)).decode('utf-8', errors='replace')
                print('[WPS] network configuration received ssid=%r bssid=%s key=%r completeProtocol=%s' % (
                    self.connection_status.essid, self.connection_status.bssid,
                    self.connection_status.wpa_psk, self.complete_protocol), flush=True)
        elif ': State: ' in line:
            if '-> SCANNING' in line:
                self.connection_status.status = 'scanning'
                self.__print_with_indicators('*', 'Scanning��')
        elif 'WPS-SUCCESS' in line:
            self.connection_status.wps_success_received = True
        elif (
            'EAPOL: SUPP_BE entering state RECEIVE' in line
            and self.connection_status.wsc_done_built
            and self.connection_status.wps_success_received
        ):
            # This state is entered after eapol_send() returns, so the WSC_Done
            # response has reached the driver instead of merely being built.
            self.connection_status.status = 'WPS_SUCCESS'
            self.connection_status.protocol_completed = True
            print('[+] WPS protocol completed')
        elif 'WPS-TIMEOUT' in line:
            self.connection_status.status = 'WPS_FAIL'
            self.connection_status.fail('WPS_TIMEOUT', line.strip())
            print('[-] wpa_supplicant returned WPS-TIMEOUT')
        elif 'WPS-OVERLAP-DETECTED' in line:
            self.connection_status.status = 'WPS_FAIL'
            self.connection_status.fail('WPS_OVERLAP', line.strip())
            print('[-] wpa_supplicant detected WPS PBC overlap')
        elif ('WPS-FAIL' in line) and (self.connection_status.status != ''):
            self.connection_status.status = 'WPS_FAIL'
            self.connection_status.fail('WPS_FAIL', line.strip())
            print('[-] wpa_supplicant returned WPS-FAIL')
        elif pbc_mode and ('selected BSS ' in line):
            found_bssid = line.split('selected BSS ')[-1].split()[0].upper()
            if found_bssid in self.exclude_macs:
                print(f'[*] Ignored excluded AP: {found_bssid}. Aborting this WPS session...')
                self.connection_status.status = 'EXCLUDED_AP'
                self.connection_status.fail('EXCLUDED_AP', 'selected AP {} is excluded'.format(found_bssid))
                return True

            self.connection_status.bssid = found_bssid
            self.__cache_selected_target()
            print('[*] Selected AP: {}'.format(found_bssid))
        elif 'Trying to authenticate with' in line:
            target_bssid = line.split('Trying to authenticate with ')[-1].split()[0].upper()
            if target_bssid in self.exclude_macs:
                print(f'[*] Excluded AP {target_bssid} is authenticating. Aborting this WPS session...')
                self.connection_status.status = 'EXCLUDED_AP'
                self.connection_status.fail('EXCLUDED_AP', 'authenticating AP {} is excluded'.format(target_bssid))
                return True

            self.connection_status.status = 'authenticating'
            self.connection_status.bssid = target_bssid
            self.__cache_selected_target()
            if 'SSID' in line:
                self.connection_status.essid = codecs.decode("'".join(line.split("'")[1:-1]), 'unicode-escape').encode('latin1').decode('utf-8', errors='replace')
            self.__print_with_indicators('*', 'Authenticating��')
        elif 'Authentication response' in line:
            self.__print_with_indicators('*', 'Authenticated')
        elif 'Trying to associate with' in line:
            self.connection_status.status = 'associating'
            if 'SSID' in line:
                self.connection_status.essid = codecs.decode("'".join(line.split("'")[1:-1]), 'unicode-escape').encode('latin1').decode('utf-8', errors='replace')
            self.__print_with_indicators('*', 'Associating with AP��')
        elif ('Associated with' in line) and (self.interface in line):
            match = re.search(r'Associated with ((?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2})', line)
            if match is None:
                return True
            associated_bssid = match.group(1).upper()
            self.connection_status.bssid = associated_bssid
            if self.connection_status.essid:
                self.__print_with_indicators('+', 'Associated with {} (ESSID: {})'.format(associated_bssid, self.connection_status.essid))
            else:
                self.__print_with_indicators('+', 'Associated with {}'.format(associated_bssid))
        elif 'EAPOL: txStart' in line:
            self.connection_status.status = 'eapol_start'
            self.__print_with_indicators('*', 'Sending EAPOL Start��')
        elif 'EAP entering state IDENTITY' in line:
            self.__print_with_indicators('*', 'Received Identity Request')
        elif 'using real identity' in line:
            self.__print_with_indicators('*', 'Sending Identity Response��')
        elif self.bssid in line and 'level=' in line:
            self.lastPwr = line.split("level=")[1].split(" ")[0]
        elif bssid in line and 'level=' in line:
            signal = line.split("level=")[1].split(" ")[0]
            if 'noise=' in line:
                noise = line.split("noise=")[1].split(" ")[0]
                print ("[i] Current signal: {}, noise: {}".format(signal, noise))
            else:
                print ("[i] Current signal: {}".format(signal))

        # NACK ���������ڽ��� CONFIG_ERROR���Ѿ���ľܾ�ԭ��д��ʧ��ԭ��
        self.connection_status.observe_failure_line(line)

        return True

    def __drain_nack_diagnostics(self, verbose):
        """NACK ֮�� wpa_supplicant �Ի��ӡ CONFIG_ERROR���ڶ̴������н�ز�����Щ����С�

        ���ڳ�ʱ��������̽�������β��ȡ��ָ���ճ��� check_running ��Ч��
        """
        deadline = self.connection_status.nack_drain_until
        while self.connection_status.draining_nack_diagnostics():
            try:
                line = self.output_lines.get(timeout=max(.01, min(.1, deadline - time.monotonic())))
            except queue.Empty:
                continue
            self.check_running()
            if not line:
                break
            if verbose:
                sys.stdout.write(line)
                sys.stdout.flush()
            self.connection_status.observe_failure_line(line.rstrip('\n'))

    def __credentialPrint(self, wps_pin=None, wpa_psk=None, essid=None):
        print(f"[+] WPS PIN: '{wps_pin}'")
        print(f"[+] WPA PSK: '{wpa_psk}'")
        print(f"[+] AP SSID: '{essid}'")

    def __saveResult(self, bssid, essid, wps_pin, wpa_psk):
        if not os.path.exists(self.reports_dir):
            os.makedirs(self.reports_dir)
        filename = self.reports_dir + 'stored'
        dateStr = datetime.now().strftime("%d.%m.%Y %H:%M")
        with open(filename + '.txt', 'a', encoding='utf-8') as file:
            file.write('{}\nBSSID: {}\nESSID: {}\nWPS PIN: {}\nWPA PSK: {}\n\n'.format(
                        dateStr, bssid, essid, wps_pin, wpa_psk
                    )
            )
        writeTableHeader = not os.path.isfile(filename + '.csv')
        with open(filename + '.csv', 'a', newline='', encoding='utf-8') as file:
            csvWriter = csv.writer(file, delimiter=';', quoting=csv.QUOTE_ALL)
            if writeTableHeader:
                csvWriter.writerow(['Date', 'BSSID', 'ESSID', 'WPS PIN', 'WPA PSK'])
            csvWriter.writerow([dateStr, bssid, essid, wps_pin, wpa_psk])
        print(f'[i] Credentials saved to {filename}.txt, {filename}.csv')

    def single_connection(self, bssid=None, pin=None, pbc_mode=False, verbose=None):
        while True:
            result = self.__single_connection_attempt(
                bssid=bssid,
                pin=pin,
                pbc_mode=pbc_mode,
                verbose=verbose,
            )
            if result is not RESTART_AFTER_EXCLUDED_AP:
                return result
            print('[*] Recreating wpa_supplicant before retrying PBC selection��')
            self.__restart_wpa_supplicant()
            time.sleep(0.5)

    def __single_connection_attempt(self, bssid=None, pin=None, pbc_mode=False, verbose=None):
        self.connection_status.clear()
        attempt_started = time.monotonic()
        print('[WPS] attempt begin mode=%s target=%s completeProtocol=%s' % (
            'pbc' if pbc_mode else 'pin', bssid or '<automatic>', self.complete_protocol), flush=True)

        if pbc_mode:
            # Consume each reply before WPS_PBC so a stale blacklist reply
            # cannot be mistaken for the WPS_PBC response.
            for mac in self.exclude_macs:
                self.sendAndReceive(f'BLACKLIST {mac}')
                self.sendAndReceive(f'BSSID_IGNORE {mac}')

            if bssid:
                print(f"[*] Starting WPS push button connection to {bssid}��")
                cmd = f'WPS_PBC {bssid}'
            else:
                if self.exclude_macs:
                    print(f"[*] Starting WPS push button connection (excluding {len(self.exclude_macs)} MACs)��")
                else:
                    print("[*] Starting WPS push button connection��")
                cmd = 'WPS_PBC'
        else:
            print(f"[*] Trying PIN '{pin}'��")
            cmd = f'WPS_REG {bssid} {pin}'

        r = self.sendAndReceive(cmd)
        print('[WPS] start command response command=%s response=%r elapsedMs=%d' % (
            cmd.split()[0], r.strip(), int((time.monotonic() - attempt_started) * 1000)), flush=True)
        if 'OK' not in r:
            self.connection_status.status = 'WPS_FAIL'
            self.connection_status.fail('SUPPPLICANT_REJECT', r.strip())
            print(self._explain_wpas_not_ok_status(cmd, r))
            return False

        if self.cached_target is not None:
            # WPS_REG/WPS_PBC first initializes the normal WPS state machine.
            # ap_scan=0 keeps its scheduled scan from triggering a driver scan.
            self.__connect_cached_target(pbc_mode)

        while True:
            target_bssid = bssid.lower() if bssid else ""
            res = self.__handle_wpas(pbc_mode=pbc_mode, verbose=verbose, bssid=target_bssid)
            if not res:
                break
            status = self.connection_status.status
            if status == 'WSC_NACK':
                print('[WPS] terminal status WSC_NACK', flush=True)
                break
            elif status == 'GOT_PSK' and not self.complete_protocol:
                print('[WPS] configuration received; incomplete protocol mode requests immediate stop', flush=True)
                break
            elif status == 'WPS_SUCCESS':
                print('[WPS] terminal status WPS_SUCCESS', flush=True)
                break
            elif status == 'WPS_FAIL':
                print('[WPS] terminal status WPS_FAIL', flush=True)
                break
            elif status == 'EXCLUDED_AP':
                print('[WPS] terminal status EXCLUDED_AP', flush=True)
                break

        if self.connection_status.status == 'WSC_NACK':
            print('[-] WPS NACK: {} ({})'.format(
                self.connection_status.failure_code, self.connection_status.failure_detail))

        if self.connection_status.status == 'EXCLUDED_AP':
            # Do not let an excluded AP reach WSC_Done. Confirm cancellation,
            # then discard the entire process and its buffered handshake output.
            cancel_started = time.monotonic()
            print('[WPS] sending WPS_CANCEL reason=excluded-ap', flush=True)
            cancel_reply = self.sendAndReceive('WPS_CANCEL')
            print('[WPS] WPS_CANCEL response=%r elapsedMs=%d' % (
                cancel_reply.strip(), int((time.monotonic() - cancel_started) * 1000)), flush=True)
            return RESTART_AFTER_EXCLUDED_AP

        self.__cache_selected_target()

        # In the historical/incomplete mode, stop immediately after M8 exposes
        # the Network Key. In complete mode wpa_supplicant must be allowed to
        # build and transmit WSC_Done; WPS-SUCCESS confirms that protocol end.
        if not self.connection_status.protocol_completed:
            # The process can be cleaned up immediately after this method
            # returns, so do not merely queue WPS_CANCEL. Waiting for its reply
            # guarantees wpa_supplicant handled the incomplete termination.
            cancel_started = time.monotonic()
            reason = 'configuration-received-incomplete-mode' if self.connection_status.wpa_psk else 'attempt-ended-before-protocol-completion'
            print('[WPS] sending WPS_CANCEL reason=%s status=%s' % (
                reason, self.connection_status.status), flush=True)
            cancel_reply = self.sendAndReceive('WPS_CANCEL')
            print('[WPS] WPS_CANCEL response=%r elapsedMs=%d' % (
                cancel_reply.strip(), int((time.monotonic() - cancel_started) * 1000)), flush=True)
        else:
            print('[WPS] protocol completed; WPS_CANCEL is not required', flush=True)

        if self.connection_status.wpa_psk:
            final_bssid = bssid
            if pbc_mode and self.connection_status.bssid:
                final_bssid = self.connection_status.bssid

            display_pin = pin if not pbc_mode else '<PBC mode>'

            self.__credentialPrint(display_pin, self.connection_status.wpa_psk, self.connection_status.essid)
            if self.save_result:
                self.__saveResult(final_bssid, self.connection_status.essid, display_pin, self.connection_status.wpa_psk)
            result = not self.complete_protocol or self.connection_status.protocol_completed
            print('[WPS] attempt result success=%s gotConfiguration=true protocolCompleted=%s elapsedMs=%d' % (
                result, self.connection_status.protocol_completed,
                int((time.monotonic() - attempt_started) * 1000)), flush=True)
            return result
        print('[WPS] attempt result success=false gotConfiguration=false protocolCompleted=%s status=%s elapsedMs=%d' % (
            self.connection_status.protocol_completed, self.connection_status.status,
            int((time.monotonic() - attempt_started) * 1000)), flush=True)
        return False

    def __print_with_indicators(self, level, msg):
        print('[{}] [{}] {}'.format(level, self.lastPwr, msg))

    def cleanup(self):
        if self.cleaned:
            return
        self.cleaned = True
        cleanup_started = time.monotonic()
        print('[WPS] cleanup begin interface=%s status=%s' % (
            self.interface, self.connection_status.status), flush=True)
        if hasattr(self, 'retsock'):
            self.retsock.close()
        try:
            self.__stop_wpa_supplicant()
        finally:
            if self.cached_nl is not None:
                try:
                    if self.cached_association_started:
                        try:
                            attrs = scan.pack_attr(54, struct.pack('=H', 3))
                            self.cached_nl.command(48, attrs, 'disconnect cached WPS connection')
                        except OSError as error:
                            if error.errno != errno.ENOTCONN:
                                raise
                finally:
                    self.cached_nl.close()
                    self.cached_nl = None
        for name in ('res_socket_file', 'tempconf'):
            path = getattr(self, name, None)
            if path and os.path.exists(path):
                os.remove(path)
        if hasattr(self, 'tempdir'):
            shutil.rmtree(self.tempdir, ignore_errors=True)
        print('[WPS] cleanup end elapsedMs=%d' % (
            int((time.monotonic() - cleanup_started) * 1000)), flush=True)

    def __del__(self):
        try:
            self.cleanup()
        except (ImportError, AttributeError, TypeError):
            pass


def read_control():
    for line in sys.stdin:
        try:
            if json.loads(line).get('type') == 'stop':
                stop_requested.set()
                return
        except (ValueError, AttributeError):
            report('controlRejected', message='Control request must be a JSON object')
    stop_requested.set()


def _validate_interface(interface):
    # IFNAMSIZ 为 16 字节，含结尾 NUL；名称里出现空格会让下面的 struct 打包直接失败。
    if not isinstance(interface, str) or not interface:
        raise ValueError('interface must be a non-empty interface name')
    if len(interface) > 15:
        raise ValueError('interface name is limited to 15 characters: %r' % interface)
    if any(character.isspace() for character in interface):
        raise ValueError('interface name must not contain whitespace: %r' % interface)
    return interface


def _arguments_from_request(request, interface='wlan0'):
    if not isinstance(request, dict):
        raise ValueError('Configuration must be a JSON object')
    return SimpleNamespace(
        interface=_validate_interface(interface), ssid=request['ssid'], passwords=request['passwords'],
        mac=request.get('mac'), hostname=request['hostname'],
        hostname_encoding=request.get('hostnameEncoding', 'gbk'),
        timeout_millis=request['timeoutMillis'], handshake_timeout=request.get('handshakeTimeoutMillis'),
        max_attempts=request.get('maxHandshakeAttempts'), password_error=request.get('passwordError', True),
        handshake_only=request.get('handshakeOnly', False),
        retain_connection=request.get('retainConnection', False),
        output=None,
    )


def _write_fifo_event(writer, event, **fields):
    writer.write(json.dumps(dict(type=event, **fields), ensure_ascii=False) + '\n')
    writer.flush()


def _close_fifo_session(requests, session_state):
    with session_state['lock']:
        first_close = not session_state['closing'].is_set()
        session_state['closing'].set()
        if session_state['active'].is_set():
            stop_requested.set()
    if first_close:
        requests.put(('shutdown', None))


def _read_fifo_commands(command_pipe, requests, session_state):
    try:
        with open(command_pipe, 'r', encoding='utf-8') as source:
            for raw in source:
                try:
                    request = json.loads(raw)
                    if not isinstance(request, dict):
                        raise ValueError('Command must be a JSON object')
                except (ValueError, TypeError) as error:
                    requests.put(('invalid', str(error)))
                    continue
                if request.get('type') == 'shutdown':
                    _close_fifo_session(requests, session_state)
                    return
                if request.get('type') == 'cancel':
                    request_id = request.get('requestId')
                    if not isinstance(request_id, str) or not request_id:
                        requests.put(('invalid', 'Cancel command requires a non-empty requestId'))
                        continue
                    companion = None
                    with session_state['lock']:
                        if session_state['activeRequestId'] == request_id:
                            companion = session_state['wpsCompanion']
                        elif request_id in session_state['pending']:
                            session_state['cancelled'].add(request_id)
                    if companion is not None:
                        try:
                            print('[WPS] external cancel received requestId=%s; sending WPS_CANCEL without waiting' % request_id,
                                  flush=True)
                            companion.sendOnly('WPS_CANCEL')
                        except BaseException:
                            pass
                    with session_state['lock']:
                        if session_state['activeRequestId'] == request_id:
                            stop_requested.set()
                    continue
                if request.get('type') != 'run':
                    requests.put(('invalid', 'Command type must be run, cancel or shutdown'))
                    continue
                request_id = request.get('requestId')
                if isinstance(request_id, str) and request_id:
                    with session_state['lock']:
                        session_state['pending'].add(request_id)
                requests.put(('run', request))
    except BaseException as error:
        requests.put(('readerError', repr(error)))
    finally:
        # Closing the command channel is equivalent to ending the owned session.
        _close_fifo_session(requests, session_state)




def _run_wps_request(request, interface, event_writer, session_state):
    global overall_deadline
    request_id = request['requestId']
    request_started = time.monotonic()
    emit_lock = threading.RLock()
    original_stdout, original_stderr = sys.stdout, sys.stderr

    def emit(kind, **fields):
        with emit_lock:
            _write_fifo_event(event_writer, kind, **fields)

    def forward_log(content):
        if not content.strip():
            return
        emit('wpsLog', requestId=request_id, text=content)
        packet = re.search(r'(Sending|Received) WPS Message (M[1-8]D?|WSC_Done)', content)
        if packet:
            emit('wpsProgress', requestId=request_id, stage='HANDSHAKE', packet=packet[2],
                 direction='SENDING' if packet[1] == 'Sending' else 'RECEIVED')
        elif 'Received WSC NACK' in content:
            emit('wpsProgress', requestId=request_id, stage='HANDSHAKE', packet='WSC_NACK', direction='RECEIVED')
        else:
            for value, progress in (
                ('Scanning��', 'SCANNING'), ('Authenticating��', 'AUTHENTICATING'),
                ('Associating with AP��', 'ASSOCIATING'), ('Associated with ', 'ASSOCIATED'),
                ('Sending EAPOL Start��', 'EAPOL_START'), ('Received Identity Request', 'IDENTITY_REQUEST'),
                ('Sending Identity Response��', 'IDENTITY_RESPONSE'), ('WPS protocol completed', 'PROTOCOL_COMPLETED'),
            ):
                if value in content:
                    emit('wpsProgress', requestId=request_id, stage=progress)
                    break

    class FifoConsole:
        def __init__(self, stream):
            self.stream = stream
            self.pending = ''
            self.lock = threading.RLock()
        def write(self, value):
            with self.lock:
                self.pending += value
                while '\n' in self.pending or len(self.pending) >= 8192:
                    newline = self.pending.find('\n')
                    end = newline if 0 <= newline < 8192 else 8192
                    line = self.pending[:end]
                    self.pending = self.pending[end + (1 if newline == end else 0):]
                    forward_log(line)
                self.stream.write(value)
            return len(value)
        def flush(self):
            self.stream.flush()
        def finish(self):
            with self.lock:
                if self.pending:
                    forward_log(self.pending)
                    self.pending = ''
                self.stream.flush()
        def __getattr__(self, name):
            return getattr(self.stream, name)

    companion = state = request_nl = None
    original_flags = original_mac = actual_mac = None
    restore_mac = success = False
    network = None
    message = ''
    timed_out = False
    cancelled = False
    cleanup_completed = True
    sys.stdout = FifoConsole(original_stdout)
    sys.stderr = FifoConsole(original_stderr)
    try:
        mode = request.get('mode')
        bssid = request.get('mac')
        pin = request.get('pin')
        excluded = request.get('excludeMacs', [])
        valid_mac = lambda value: isinstance(value, str) and re.fullmatch(r'(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}', value)
        if mode not in ('pin', 'pbc') or (bssid is not None and not valid_mac(bssid)):
            raise ValueError('Invalid WPS mode or target MAC')
        if mode == 'pin' and (not bssid or not isinstance(pin, str) or not re.fullmatch(r'(?:[0-9]{4}|[0-9]{8})', pin)):
            raise ValueError('PIN mode requires MAC and one 4/8-digit PIN')
        if not isinstance(excluded, list) or any(not valid_mac(mac) for mac in excluded):
            raise ValueError('Invalid excludeMacs')
        local_mac = request.get('localMac')
        local_mac = local_mac.strip() if isinstance(local_mac, str) and local_mac.strip() else None
        requested_mac = None
        if local_mac:
            if not valid_mac(local_mac):
                raise ValueError('Invalid localMac format')
            requested_mac = bytes.fromhex(local_mac.replace(':', ''))
            if requested_mac[0] & 1 or requested_mac == bytes(6):
                raise ValueError('localMac must be a valid unicast address')
        request_nl = Netlink(interface)
        timeout_millis = request.get('timeoutMillis', 0)
        if timeout_millis is not None and timeout_millis < 0:
            raise ValueError('timeoutMillis must be zero or greater')
        overall_deadline = time.monotonic() + timeout_millis / 1000 if timeout_millis else None
        print('[WPS] request begin requestId=%s mode=%s interface=%s target=%s pin=%r localMac=%s completeProtocol=%s timeoutMillis=%s excluded=%s' % (
            request_id, mode, interface, bssid or '<automatic>', pin,
            local_mac or '<device>', request.get('completeProtocol', True), timeout_millis,
            excluded), flush=True)
        original_flags = flags(interface)
        original_mac = read_mac(request_nl)
        actual_mac = original_mac
        if requested_mac is not None:
            restore_mac = True
            flags(interface, original_flags & ~1)
            set_mac(interface, requested_mac)
            actual_mac = read_mac(request_nl)
            if actual_mac != requested_mac:
                raise RuntimeError('Driver did not retain the requested local MAC')
        flags(interface, original_flags | 1)
        if read_mac(request_nl) != actual_mac:
            raise RuntimeError('Local MAC changed after bringing the interface up')
        emit('wpsAttemptStarted', requestId=request_id)

        companion = Companion(interface, bssid=bssid, exclude_macs=[mac.upper() for mac in excluded],
                              complete_protocol=request.get('completeProtocol', True), check_running=ensure_running)
        with session_state['lock']:
            if session_state['activeRequestId'] == request_id:
                session_state['wpsCompanion'] = companion
        ensure_running()
        state = companion.connection_status
        success = companion.single_connection(bssid=bssid, pin=pin, pbc_mode=mode == 'pbc')
        state = companion.connection_status
        final_mac = (state.bssid or bssid or '').lower()
        if state.wpa_psk and state.essid and valid_mac(final_mac):
            network = dict(ssid=state.essid, mac=final_mac, password=state.wpa_psk)
        message = state.status
    except InterruptedError as error:
        message = str(error)
        cancelled = True
        print('[WPS] request cancelled requestId=%s elapsedMs=%d reason=%s' % (
            request_id, int((time.monotonic() - request_started) * 1000), message), flush=True)
    except BaseException as error:
        message = str(error)
        timed_out = isinstance(error, TimeoutError)
        if state is not None:
            state.fail('EXCEPTION', message)
        print('[-] WPS request failed: %s' % message, flush=True)
    finally:
        with session_state['lock']:
            if session_state['wpsCompanion'] is companion:
                session_state['wpsCompanion'] = None
        if companion is not None:
            try:
                companion.cleanup()
            except BaseException as error:
                cleanup_completed = False
                print('[-] WPS request cleanup failed: %r' % error, flush=True)
        if restore_mac and original_mac is not None:
            try:
                print('[WPS] restoring local MAC to %s' % original_mac.hex(':'), flush=True)
                flags(interface, flags(interface) & ~1)
                set_mac(interface, original_mac)
                if read_mac(request_nl) != original_mac:
                    raise RuntimeError('Original local MAC could not be confirmed')
            except BaseException as error:
                cleanup_completed = False
                print('[-] Restore local MAC failed: %r' % error, flush=True)
        if original_flags is not None:
            try:
                print('[WPS] restoring interface flags value=%s' % original_flags, flush=True)
                flags(interface, original_flags)
            except BaseException as error:
                cleanup_completed = False
                print('[-] Restore interface flags failed: %r' % error, flush=True)
        if request_nl is not None:
            request_nl.close()
        print('[WPS] request end requestId=%s success=%s gotConfiguration=%s protocolCompleted=%s cancelled=%s timedOut=%s cleanupCompleted=%s elapsedMs=%d message=%r network=%r' % (
            request_id, bool(success), network is not None,
            bool(state.protocol_completed) if state is not None else False,
            cancelled, timed_out, cleanup_completed,
            int((time.monotonic() - request_started) * 1000), message, network), flush=True)
        sys.stdout.finish(); sys.stderr.finish()
        sys.stdout, sys.stderr = original_stdout, original_stderr
    return dict(success=bool(success), network=network, message=message, cleanupCompleted=cleanup_completed,
                timedOut=timed_out,
                cancelled=cancelled,
                localMac=actual_mac.hex(':') if actual_mac is not None else None,
                firstHalfValid=bool(state.isFirstHalfValid()) if state is not None else False,
                maxMMessage=state.max_m_message if state is not None else 0,
                failure=state.failure() if state is not None else None,
                handshake=state.handshake() if state is not None else None)


def _scan_request(interface, trigger):
    global retained_connection
    with close_resource(Netlink(interface)) as nl:
        if trigger:
            try:
                nl._trigger_scan()
            except (scan.ScanTooFrequent, OSError) as error:
                if not isinstance(error, scan.ScanTooFrequent) and getattr(error, 'errno', None) != errno.EBUSY:
                    raise
            deadline = time.monotonic() + 3
            events = nl.events_socket()
            try:
                while time.monotonic() < deadline:
                    ensure_running()
                    if select.select([events], [], [], .1)[0] and any(command in (34, 35) for command, _ in read_events(nl, events)):
                        break
            finally:
                events.close()
        networks = [parsed for payload in nl.read_results() if (parsed := scan.parse_bss(payload)) is not None]
    _remember_scan_results(interface, networks)
    current = retained_connection if retained_connection and retained_connection.get('interface') == interface else None
    if current and current['supplicant'].status().get('wpa_state') != 'COMPLETED':
        current = None
    connection = ({key: current.get(key) for key in ('interface', 'ssid', 'bssid', 'mac', 'ip', 'prefix', 'gateway', 'owned', 'dns')}
                  if current else None)
    return dict(networks=networks, scanning=False, connection=connection)


def _disconnect_request(interface, supplicant=None, terminate_supplicant=False):
    global retained_connection
    current = retained_connection if retained_connection and retained_connection.get('interface') == interface else None
    errors = []
    active_supplicant = supplicant or (current.get('supplicant') if current else None)
    if active_supplicant is not None:
        try:
            active_supplicant.reset_network()
        except BaseException as error:
            errors.append('reset wpa_supplicant: %r' % error)
        if terminate_supplicant:
            try:
                active_supplicant.stop()
            except BaseException as error:
                errors.append('stop wpa_supplicant: %r' % error)
    try:
        nl = Netlink(interface)
    except BaseException as error:
        nl = None
        errors.append('open netlink: %r' % error)
    if nl is not None:
        try:
            nl.disconnect_existing()
        except OSError as error:
            if error.errno not in (errno.ENOTCONN, errno.ENETDOWN):
                errors.append('disconnect interface: %r' % error)
        if current and current.get('addedAddress'):
            try:
                if current['addedAddress'] in read_addresses(nl.ifindex):
                    route_address(nl.ifindex, *current['addedAddress'], False)
            except BaseException as error:
                errors.append('remove IPv4 address: %r' % error)
    if current and current.get('changedMac') and current.get('originalMac') is not None:
        try:
            flags(interface, flags(interface) & ~1)
            set_mac(interface, current['originalMac'])
            if nl is not None and read_mac(nl) != current['originalMac']:
                raise RuntimeError('Original MAC could not be confirmed by reading it back')
        except BaseException as error:
            errors.append('restore MAC: %r' % error)
    if current and current.get('originalFlags') is not None:
        try:
            flags(interface, current['originalFlags'])
        except BaseException as error:
            errors.append('restore interface flags: %r' % error)
    if nl is not None:
        nl.close()
    retained_connection = None
    if errors:
        raise RuntimeError('; '.join(errors))
    return dict(disconnected=True)

def persistent_fifo_main(command_pipe, event_pipe, interface='wlan0'):
    global fifo_log_sink, overall_deadline, handshake_deadline
    import fcntl
    device_lock = open('/tmp/wlantool-if-%d.lock' % socket.if_nametoindex(interface), 'a')
    fcntl.flock(device_lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    requests = queue.Queue()
    session_state = dict(lock=threading.Lock(), active=threading.Event(), closing=threading.Event(),
                         activeRequestId=None, cancelled=set(), pending=set(), wpsCompanion=None)
    reader = threading.Thread(
        target=_read_fifo_commands, args=(command_pipe, requests, session_state),
        name='managed-connect-command-fifo', daemon=True,
    )
    event_writer = None
    request_id = None
    cleanup_completed = True
    supplicant = None
    def forward_log(event, fields, line):
        nonlocal cleanup_completed
        if event == 'begin':
            cleanup_completed = False
        if event == 'end':
            cleanup_completed = fields.get('cleanupCompleted', False)
        lifecycle = {}
        if event in ('begin', 'failed', 'cleanupError'):
            lifecycle = dict(diagnosticEvent=event, diagnosticError=fields.get('error'),
                             cleanupCompleted=fields.get('cleanupCompleted'))
        _write_fifo_event(event_writer, 'output', requestId=request_id, text=line,
                          protocolEvent=event, protocolFields=fields, **lifecycle)

    try:
        event_writer = open(event_pipe, 'w', encoding='utf-8', buffering=1)
        fifo_log_sink = forward_log
        reader.start()
        report('ready')
        _write_fifo_event(event_writer, 'ready')
        while True:
            try:
                kind, payload = requests.get(timeout=.25)
            except queue.Empty:
                continue
            if kind == 'shutdown':
                break
            if kind == 'invalid':
                report('controlRejected', message=payload)
                _write_fifo_event(event_writer, 'error', message=payload)
                continue
            if kind == 'readerError':
                report('controlRejected', message='Command FIFO read failed: %s' % payload)
                _write_fifo_event(event_writer, 'error', message=payload)
                break

            request = payload
            request_id = request.get('requestId')
            if not isinstance(request_id, str) or not request_id:
                report('controlRejected', message='Run command requires a non-empty requestId')
                _write_fifo_event(event_writer, 'error', requestId=request_id, message='Invalid requestId')
                continue
            with session_state['lock']:
                if session_state['closing'].is_set():
                    break
                stop_requested.clear()
                session_state['wpsCompanion'] = None
                session_state['active'].set()
                session_state['activeRequestId'] = request_id
                session_state['pending'].discard(request_id)
                cancelled = request_id in session_state['cancelled']
                session_state['cancelled'].discard(request_id)
            cleanup_completed = True
            pin_result = None
            try:
                if cancelled:
                    raise InterruptedError('Request cancelled before execution')
                operation = request.get('operation', 'connect')
                if operation == 'wps':
                    cleanup_completed = False
                    if supplicant is not None:
                        _disconnect_request(interface, supplicant, terminate_supplicant=True)
                        supplicant = None
                    pin_result = _run_wps_request(request, interface, event_writer, session_state)
                    cleanup_completed = pin_result.get('cleanupCompleted') is True
                    # WPS协议结果由结构化字段表达。函数正常返回说明本次命令已完成，
                    # 即使对端在凭据已捕获后报告WPS失败，也必须让上层解码完整结果。
                    exit_code = 0
                elif operation in ('scan', 'state'):
                    pin_result = _scan_request(interface, operation == 'scan')
                    exit_code = 0
                elif operation == 'disconnect':
                    pin_result = _disconnect_request(interface, supplicant)
                    exit_code = 0
                elif operation in ('storeCredential', 'forget'):
                    pin_result = dict(accepted=True)
                    exit_code = 0
                elif operation == 'connect':
                    if supplicant is None:
                        supplicant = ManagedSupplicant(interface)
                    args = _arguments_from_request(request, interface)
                    pin_result = run(args, supplicant)
                    cleanup_completed = pin_result.get('cleanupCompleted') is True
                    exit_code = pin_result.get('exitCode', 1)
                else:
                    raise ValueError('Unknown managed operation: %s' % operation)
            except BaseException as error:
                report('failed', error=repr(error), trace=traceback.format_exc())
                exit_code = 1
            finally:
                with session_state['lock']:
                    session_state['active'].clear()
                    session_state['activeRequestId'] = None
                    session_state['wpsCompanion'] = None
                overall_deadline = handshake_deadline = None
            fields = {key: value for key, value in (pin_result or {}).items()
                      if key not in ('type', 'requestId', 'exitCode', 'cleanupCompleted')}
            _write_fifo_event(event_writer, 'result', requestId=request_id, exitCode=exit_code,
                              cleanupCompleted=cleanup_completed, **fields)
            request_id = None
            if not cleanup_completed:
                break
    except BaseException as error:
        report('failed', error=repr(error), trace=traceback.format_exc())
        if event_writer is not None:
            try:
                _write_fifo_event(event_writer, 'error', message=repr(error))
            except (BrokenPipeError, OSError):
                pass
        return 1
    finally:
        stop_requested.set()
        shutdown_cleanup_completed = True
        if supplicant is not None:
            try:
                _disconnect_request(interface, supplicant, terminate_supplicant=True)
            except BaseException as error:
                shutdown_cleanup_completed = False
                report('cleanupError', operation='shutdown managed supplicant', error=repr(error))
        if event_writer is not None:
            try:
                _write_fifo_event(event_writer, 'stopped', cleanupCompleted=shutdown_cleanup_completed)
            except (BrokenPipeError, OSError):
                pass
            fifo_log_sink = None
            event_writer.close()
        if reader.is_alive():
            reader.join(timeout=.5)
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--command-pipe')
    parser.add_argument('--event-pipe')
    # 一个脚本进程固定占一张网卡；多线程即由上层多开进程、各配各的 FIFO 通道。
    parser.add_argument('--interface', default='wlan0')
    options = parser.parse_args()
    if bool(options.command_pipe) != bool(options.event_pipe):
        raise ValueError('Both --command-pipe and --event-pipe are required for FIFO mode')
    interface = _validate_interface(options.interface)
    if options.command_pipe:
        return persistent_fifo_main(options.command_pipe, options.event_pipe, interface)

    report('ready')
    line = sys.stdin.readline()
    if not line:
        raise InterruptedError('No configuration JSON received; input channel closed')
    request = json.loads(line)
    if not isinstance(request, dict):
        raise ValueError('Configuration must be a JSON object')
    if request.get('type') == 'stop':
        report('end', success=False, cleanupCompleted=True, message='Stopped during preparation')
        return 1
    args = _arguments_from_request(request, interface)
    threading.Thread(target=read_control, daemon=True).start()
    return run(args).get('exitCode', 1)


if __name__ == '__main__':
    try:
        sys.exit(main())
    except Exception as error:
        report('failed', error=repr(error), trace=traceback.format_exc())
        sys.exit(1)
