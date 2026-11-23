#!/usr/bin/env python3
"""Managed WPA2-PSK/CCMP diagnostic; one submitted password per valid M1.

Supports a legacy one-shot JSON-lines stdin protocol and a persistent FIFO session.
Uses nl80211/EAPOL/DHCP directly; never changes Android saved configurations.
Detailed English text logs remain on stdout in both modes.
"""
import argparse
import errno
import fcntl
import hashlib
import hmac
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
from cryptography.hazmat.primitives.keywrap import aes_key_unwrap

SSID = b''
CCMP = 0x000fac04
PSK = 0x000fac02
RSN = bytes.fromhex('0100000fac040100000fac040100000fac020000')
ASSOC_IE = bytes([48, len(RSN)]) + RSN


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
pcap_file = None
overall_deadline = None
handshake_deadline = None
stop_requested = threading.Event()
fifo_log_sink = None
# Selected BSS metadata belongs to this script session, not to a password attempt.
target_cache = {}
retained_connection = None

# IEEE 802.11 status/reason values used by wpa_supplicant's ieee802_11_defs.h.
STATUS_NAMES = {1: 'Unspecified rejection', 13: 'Unsupported authentication algorithm', 15: 'Authentication challenge failed',
                16: 'Authentication timed out', 17: 'AP cannot accept more stations', 18: 'Unsupported rates',
                30: 'AP temporarily rejected association', 31: 'Management frame protection policy not satisfied',
                40: 'Invalid information element', 41: 'Group cipher mismatch', 42: 'Pairwise cipher mismatch',
                43: 'Authentication/key management mismatch', 45: 'RSN capabilities mismatch', 46: 'Cipher policy rejected'}
REASON_NAMES = {1: 'Unspecified reason', 2: 'Previous authentication invalid', 3: 'Station leaving',
                4: 'Inactivity timeout', 5: 'AP busy', 6: 'Class 2 frame from an unauthenticated station',
                7: 'Class 3 frame from an unassociated station', 8: 'Station has left', 13: 'Invalid information element',
                14: 'MIC integrity failure', 15: 'Four-way handshake timed out (does not alone prove an incorrect password)',
                16: 'Group key update timed out', 17: 'Handshake information elements mismatch', 18: 'Group cipher mismatch',
                19: 'Pairwise cipher mismatch', 20: 'Authentication/key management mismatch', 23: '802.1X authentication failed',
                24: 'Cipher policy rejected', 34: 'Too few acknowledgements', 39: 'Connection timed out'}


def ensure_running():
    if stop_requested.is_set():
        raise InterruptedError('Stop requested')
    now = time.monotonic()
    if (handshake_deadline is not None and now >= handshake_deadline
            and (overall_deadline is None or handshake_deadline <= overall_deadline)):
        raise TimeoutError('Handshake timeout measured from the first M1')
    if overall_deadline is not None and now >= overall_deadline:
        raise TimeoutError('Overall task timeout; no explicit failure frame was received to establish an incorrect password')
    if handshake_deadline is not None and now >= handshake_deadline:
        raise TimeoutError('Handshake timeout measured from the first M1')


def stage(value, message):
    report('stage', stage=value, message=message)


class HandshakeRestart(Exception):
    def __init__(self, packet):
        super().__init__('Received a new valid M1; continuing with the next password line')
        self.packet = packet


class AssociationTerminated(RuntimeError):
    def __init__(self, command, reason, by_ap):
        super().__init__('Association terminated; command=%s reason=%s' % (command, reason))
        self.reason = reason
        self.by_ap = by_ap


def report(event, **fields):
    global fifo_log_sink
    for line in format_event(event, fields):
        print(line, flush=True)
        if fifo_log_sink is not None:
            try:
                fifo_log_sink(event, fields, line)
            except OSError:
                # Keep interface cleanup possible even after losing the consumer.
                fifo_log_sink = None
                stop_requested.set()
        if log_file:
            log_file.write(line + '\n')
    if log_file:
        log_file.flush()


def record_frame(raw):
    if pcap_file is None:
        return
    seconds, fraction = divmod(time.time(), 1)
    pcap_file.write(struct.pack('<IIII', int(seconds), int(fraction * 1e6),
                                len(raw), len(raw)) + raw)
    pcap_file.flush()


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


def check_events(nl, events):
    for command, attrs in read_events(nl, events):
        frame = scan.first_attr(attrs, 51)
        if frame and len(frame) >= 24:
            control = struct.unpack_from('<H', frame)[0]
            subtype = (control >> 4) & 15
            if control & 0x400f == 0:  # Unprotected IEEE 802.11 management frame.
                if subtype in (1, 3, 11) and len(frame) >= 30:
                    offset = 28 if subtype == 11 else 26
                    status_code = struct.unpack_from('<H', frame, offset)[0]
                    report('managementResponse', subtype=subtype, statusCode=status_code,
                           description=STATUS_NAMES.get(status_code, 'Success' if status_code == 0 else 'Unmapped status code'),
                           raw=frame.hex())
                    if status_code:
                        raise RuntimeError('Authentication/association response rejected access: status=%s %s' %
                                           (status_code, STATUS_NAMES.get(status_code, 'Unmapped status code')))
        if command == 46:
            status = scan.first_attr(attrs, 72)
            if status and struct.unpack('=H', status)[0]:
                code = struct.unpack('=H', status)[0]
                report('associationRejected', statusCode=code,
                       description=STATUS_NAMES.get(code, 'Unmapped status code'))
                raise RuntimeError('AP rejected association: status=%s %s' %
                                   (code, STATUS_NAMES.get(code, 'Unmapped status code')))
            if 65 in attrs:
                raise RuntimeError('Driver reported association timeout')
            report('routerAssociated', bssid=scan.first_attr(attrs, 6).hex(':')
                   if scan.first_attr(attrs, 6) else None)
        if command in (39, 40, 48):
            reason = scan.first_attr(attrs, 54)
            code = struct.unpack('=H', reason)[0] if reason else None
            frame = scan.first_attr(attrs, 51)
            # AUTH/ASSOC reject status and DEAUTH/DISASSOC reason in raw 802.11 frames.
            if frame and len(frame) >= 26 and not struct.unpack_from('<H', frame)[0] & 0x4000:
                subtype = (frame[0] >> 4) & 15
                if subtype in (10, 12):
                    code = struct.unpack_from('<H', frame, 24)[0]
            report('connectionTerminated', command=command, reasonCode=code,
                   description=REASON_NAMES.get(code, 'Unmapped reason code'),
                   disconnectedByAp=71 in attrs, frame=frame.hex() if frame else None)
            raise AssociationTerminated(command, code, 71 in attrs)


def wait_eapol(nl, events, eth, ap, own, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        ensure_running()
        wait_until = min([deadline] + [value for value in (overall_deadline, handshake_deadline) if value is not None])
        readable, _, _ = select.select([events, eth], [], [], min(.25, max(0, wait_until-time.monotonic())))
        if events in readable:
            check_events(nl, events)
        if eth not in readable:
            continue
        raw, address = eth.recvfrom(65536)
        if len(raw) < 18 or raw[12:14] != b'\x88\x8e':
            continue
        # Ignore PACKET_OUTGOING and unrelated peers before logging/capture.
        if address[2] == 4 or raw[6:12] != ap or raw[:6] != own:
            continue
        record_frame(raw)
        length = struct.unpack_from('>H', raw, 16)[0]
        if len(raw) < 18 + length:
            report('eapolDropped', reason='Truncated EAPOL frame', raw=raw.hex())
            continue
        key = raw[14:18+length]
        if key[1] != 3 or len(key) < 99:
            report('otherEapol', raw=key.hex())
            continue
        info = struct.unpack_from('>H', key, 5)[0]
        if key[4] != 2 or info & 7 != 2 or not info & 8 or not info & 0x80 or info & 0xc00:
            report('eapolDropped', reason='Not a WPA2-PSK/CCMP pairwise ACK descriptor, or ERROR/REQUEST is set', raw=key.hex())
            continue
        if len(key) != 99 + struct.unpack_from('>H', key, 97)[0]:
            report('eapolDropped', reason='Invalid EAPOL-Key Data length', raw=key.hex())
            continue
        stage = 'M3' if info & 0x100 and info & 0x80 else 'M1' if info & 0x80 else 'other'
        report('rxEapol', stage=stage, keyInfo=hex(info),
               bssid=ap.hex(':'), station=own.hex(':'),
               replayCounter=int.from_bytes(key[9:17], 'big'),
               nonce=key[17:49].hex(), mic=key[81:97].hex(), raw=key.hex(),
               install=bool(info & 0x40), ack=bool(info & 0x80),
               micPresent=bool(info & 0x100), secure=bool(info & 0x200),
               encrypted=bool(info & 0x1000), keyData=key[99:].hex())
        return key, info, stage
    ensure_running()
    raise TimeoutError('Timed out waiting for EAPOL from the target AP')


def derive(pmk, ap, own, anonce, snonce):
    context = min(ap, own) + max(ap, own) + min(anonce, snonce) + max(anonce, snonce)
    return b''.join(hmac.new(pmk, b'Pairwise key expansion\0' + context + bytes([i]),
                             hashlib.sha1).digest() for i in range(4))[:64]


def response(key, info, nonce, data, kck):
    body = key[4:5] + struct.pack('>HH', info, 0) + key[9:17] + nonce
    body += bytes(16 + 8 + 8 + 16) + struct.pack('>H', len(data)) + data
    frame = key[:1] + b'\x03' + struct.pack('>H', len(body)) + body
    mic = hmac.new(kck, frame, hashlib.sha1).digest()[:16]
    return frame[:81] + mic + frame[97:]


def send_eapol(eth, ap, own, frame, stage, **fields):
    raw = ap + own + b'\x88\x8e' + frame
    size = eth.send(raw)
    record_frame(raw)
    # An outgoing PCAP record is local submission evidence, not a radio ACK.
    report('txEapolSubmitted', stage=stage, bytes=size,
           bssid=ap.hex(':'), station=own.hex(':'),
           replayCounter=int.from_bytes(frame[9:17], 'big'),
           nonce=frame[17:49].hex(), mic=frame[81:97].hex(), raw=frame.hex(), **fields)


def install_key(nl, index, key, pairwise, ap, sequence):
    attrs = scan.pack_attr(8, bytes([index])) + scan.pack_attr(7, key)
    attrs += scan.pack_u32_attr(9, CCMP) + scan.pack_attr(10, sequence)
    attrs += scan.pack_u32_attr(55, 1 if pairwise else 0)
    if pairwise:
        attrs += scan.pack_attr(6, ap)
    nl.command(11, attrs, 'install PTK' if pairwise else 'install GTK')
    report('keyInstalled', kind='PTK' if pairwise else 'GTK', index=index,
           keyBytes=len(key), sequence=sequence.hex())


def gtk_from_m3(key, ptk):
    size = struct.unpack_from('>H', key, 97)[0]
    if len(key) != 99 + size:
        raise RuntimeError('M3 Key Data length mismatch')
    info = struct.unpack_from('>H', key, 5)[0]
    if not info & 0x1000:
        raise RuntimeError('M3 GTK Key Data is not encrypted')
    plain = aes_key_unwrap(ptk[16:32], key[99:])
    report('m3KeyDataDecrypted', bytes=len(plain))
    result = None
    for eid, data in scan.parse_information_elements(plain):
        if eid == 48:
            report('m3Rsn', data=data.hex())
            if len(data) < 8 or data[:2] != b'\x01\x00' or data[2:6] != bytes.fromhex('000fac04'):
                raise RuntimeError('M3 RSN group cipher does not match negotiated CCMP')
        if eid == 221 and data[:4] == bytes.fromhex('000fac01'):
            if len(data) != 22:
                raise RuntimeError('M3 GTK length does not match CCMP')
            result = (data[4] & 3, data[6:])
    if result is None:
        raise RuntimeError('M3 is missing GTK KDE')
    return result


def checksum(data):
    if len(data) % 2:
        data += b'\0'
    total = sum(struct.unpack('!%dH' % (len(data)//2), data))
    while total >> 16:
        total = (total & 65535) + (total >> 16)
    return (~total) & 65535


def dhcp_packet(own, xid, message_type, requested=None, server=None, hostname=None,
                hostname_encoding='utf-8'):
    bootp = struct.pack('!BBBBIHH4s4s4s4s16s64s128s', 1, 1, 6, 0, xid,
                        0, 0x8000, bytes(4), bytes(4), bytes(4), bytes(4),
                        own + bytes(10), bytes(64), bytes(128))
    options = b'\x63\x82\x53\x63' + bytes([53, 1, message_type])
    options += bytes([61, 7, 1]) + own
    if hostname is not None:
        encoded = hostname.encode(hostname_encoding)
        if not 1 <= len(encoded) <= 255:
            raise ValueError('DHCP hostname must encode to 1-255 bytes')
        options += bytes([12, len(encoded)]) + encoded
    options += bytes([55, 5, 1, 3, 6, 51, 54])
    if requested is not None:
        options += bytes([50, 4]) + requested
    if server is not None:
        options += bytes([54, 4]) + server
    payload = bootp + options + b'\xff'
    payload += bytes(max(0, 300-len(payload)))
    udp = struct.pack('!HHHH', 68, 67, len(payload)+8, 0) + payload
    ip = struct.pack('!BBHHHBBH4s4s', 0x45, 0, len(udp)+20, xid & 65535,
                     0, 64, 17, 0, bytes(4), b'\xff'*4)
    ip = ip[:10] + struct.pack('!H', checksum(ip)) + ip[12:]
    return b'\xff'*6 + own + b'\x08\x00' + ip + udp


def parse_dhcp(raw, xid, own):
    if len(raw) < 14+20+8+240 or raw[12:14] != b'\x08\x00':
        return None
    ip = raw[14:]
    ihl = (ip[0] & 15)*4
    if ip[0] >> 4 != 4 or ihl < 20 or ip[9] != 17:
        return None
    udp = ip[ihl:]
    if len(udp) < 8 or struct.unpack_from('!HH', udp) != (67, 68):
        return None
    length = struct.unpack_from('!H', udp, 4)[0]
    if len(udp) < length or length < 248:
        return None
    bootp = udp[8:length]
    if bootp[0:3] != b'\x02\x01\x06' or struct.unpack_from('!I', bootp, 4)[0] != xid:
        return None
    if bootp[28:34] != own or bootp[236:240] != b'\x63\x82\x53\x63':
        return None
    options, pos = {}, 240
    while pos < len(bootp):
        code = bootp[pos]
        pos += 1
        if code == 255:
            break
        if code == 0:
            continue
        if pos >= len(bootp):
            return None
        size = bootp[pos]
        pos += 1
        if pos+size > len(bootp):
            return None
        options[code] = bootp[pos:pos+size]
        pos += size
    return bootp[16:20], options


def obtain_dhcp(interface, own, hostname=None, hostname_encoding='utf-8', nl=None, events=None,
                eth=None, retransmission=None):
    xid = int.from_bytes(os.urandom(4), 'big')
    with socket.socket(socket.AF_PACKET, socket.SOCK_RAW, socket.htons(0x0800)) as sock:
        sock.bind((interface, 0))
        sock.setblocking(False)
        offered = server = None
        message_type = 1
        next_send = 0
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            ensure_running()
            if events is not None and select.select([events], [], [], 0)[0]:
                check_events(nl, events)
            if eth is not None and select.select([eth], [], [], 0)[0]:
                retransmission()
            if time.monotonic() >= next_send:
                raw = dhcp_packet(own, xid, message_type, offered, server, hostname,
                                  hostname_encoding)
                submitted = sock.send(raw)
                record_frame(raw)
                report('dhcpTxSubmitted', message='DISCOVER' if message_type == 1 else 'REQUEST',
                       xid=xid, bytes=submitted, hostname=hostname,
                       hostnameEncoding=hostname_encoding,
                       hostnameHex=hostname.encode(hostname_encoding).hex() if hostname else None,
                       clientMac=own.hex(':'), raw=raw.hex())
                next_send = time.monotonic()+3
            if not select.select([sock], [], [], .2)[0]:
                continue
            raw, address = sock.recvfrom(65536)
            if address[2] == 4:
                continue
            result = parse_dhcp(raw, xid, own)
            if result is None:
                continue
            ip, options = result
            record_frame(raw)
            kind = options.get(53, b'\0')[0]
            report('dhcpRx', type=kind, offeredIp=socket.inet_ntoa(ip), xid=xid,
                   options={str(k): v.hex() for k, v in options.items()}, raw=raw.hex())
            if kind == 2 and message_type == 1:
                if ip == bytes(4) or len(options.get(54, b'')) != 4:
                    raise RuntimeError('DHCP OFFER is missing an address or server identifier')
                offered, server = ip, options[54]
                message_type, next_send = 3, 0
            elif kind == 5 and message_type == 3:
                if ip != offered or options.get(54) != server:
                    report('dhcpIgnored', reason='ACK does not match the selected lease')
                    continue
                mask = options.get(1)
                if mask is None or len(mask) != 4:
                    raise RuntimeError('DHCP ACK is missing the subnet mask')
                mask_number = int.from_bytes(mask, 'big')
                prefix = bin(mask_number).count('1')
                if mask_number != ((0xffffffff << (32-prefix)) & 0xffffffff):
                    raise RuntimeError('DHCP subnet mask is not contiguous')
                return ip, prefix, options
            elif kind == 6 and message_type == 3:
                raise RuntimeError('DHCP server rejected the address request (NAK)')
        raise TimeoutError('DHCP did not obtain an IP address within 15 seconds')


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


def compatible_rsn(data):
    """Require advertised PSK + pairwise/group CCMP; reject mandatory PMF."""
    try:
        if len(data) < 8 or data[:2] != b'\x01\x00' or data[2:6] != bytes.fromhex('000fac04'):
            return False
        count = struct.unpack_from('<H', data, 6)[0]
        offset = 8
        pairwise = [data[offset+i*4:offset+(i+1)*4] for i in range(count)]
        offset += count*4
        akm_count = struct.unpack_from('<H', data, offset)[0]
        offset += 2
        akms = [data[offset+i*4:offset+(i+1)*4] for i in range(akm_count)]
        offset += akm_count*4
        if offset > len(data):
            return False
        capabilities = struct.unpack_from('<H', data, offset)[0] if len(data) >= offset+2 else 0
        return bytes.fromhex('000fac04') in pairwise and bytes.fromhex('000fac02') in akms and not capabilities & 0x40
    except (struct.error, IndexError):
        return False


def run(args):
    global log_file, pcap_file, SSID, overall_deadline, handshake_deadline, retained_connection
    SSID = args.ssid.encode('utf-8')
    if not 1 <= len(SSID) <= 32:
        raise ValueError('SSID must be 1-32 bytes')
    if not args.passwords or any(not 8 <= len(p.encode('utf-8')) <= 63 for p in args.passwords):
        raise ValueError('Each WPA2 password line must be 8-63 bytes')
    encoded_name = args.hostname.encode(args.hostname_encoding)
    if not 1 <= len(encoded_name) <= 255:
        raise ValueError('Hostname must encode to 1-255 bytes')
    requested_mac = bytes.fromhex(args.mac.replace(':', '')) if args.mac else None
    if requested_mac is not None and (len(requested_mac) != 6 or requested_mac[0] & 1 or requested_mac == bytes(6)):
        raise ValueError('Test MAC must be a valid six-byte unicast address')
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
        pcap_file = open(args.output + '/eapol.pcap', 'wb')
        pcap_file.write(struct.pack('<IHHIIII', 0xa1b2c3d4, 2, 4, 0, 0, 65535, 1))
    overall_deadline = time.monotonic() + args.timeout_millis/1000
    handshake_deadline = None
    original_flags = None
    original_mac = None
    nl = events = eth = None
    connecting = success = restore_mac = False
    added_address = None
    cleanup_failed = False
    attempts = 0
    handshake_completed = False

    def interrupted(signum, frame):
        raise InterruptedError('Received termination signal %s' % signum)

    for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(sig, interrupted)
    try:
        original_flags = flags(args.interface)
        report('begin', interface=args.interface, ssid=args.ssid, passwordCount=len(args.passwords),
               timeoutMillis=args.timeout_millis, hostname=args.hostname, hostnameEncoding=args.hostname_encoding,
               maxHandshakeAttempts=args.max_attempts, handshakeTimeoutMillis=args.handshake_timeout,
               passwordErrorFlag=args.password_error)
        stage('ROUTER_COMMUNICATION', 'Communicating with router')
        nl = Netlink(args.interface)
        info = nl.command(5, name='read interface', reply=True)[0]
        mode = struct.unpack('=I', scan.first_attr(info, 5))[0]
        if mode != 2:
            raise RuntimeError('Interface is not managed: iftype=%s' % mode)
        info = nl.command(5, name='read interface after controller preparation', reply=True)[0]
        mode = struct.unpack('=I', scan.first_attr(info, 5))[0]
        if mode != 2:
            raise RuntimeError('Interface is no longer managed after controller preparation: iftype=%s' % mode)
        own = original_mac = scan.first_attr(info, 6)
        report('interface', interface=args.interface, mode=mode, mac=own.hex(':'))
        initial_addresses = read_addresses(nl.ifindex)
        report('initialAddresses', addresses=[socket.inet_ntoa(ip)+'/'+str(prefix)
                                              for ip, prefix in initial_addresses])
        events = nl.events_socket()
        # A virtual interface can be DOWN between attempts while its BSS cache
        # still marks the previous AP as associated. There is no live link to
        # disconnect in that case.
        associated = bool(flags(args.interface) & 1) and any(
            scan.first_attr(scan.parse_attrs(bss), 9) == struct.pack('=I', 1)
            for bss in nl.read_results())
        if associated:
            report('disconnectingExistingConnection', message='Disconnect the current interface connection without changing saved configurations')
            try:
                nl.disconnect_existing()
            except OSError as error:
                if error.errno != errno.ENETDOWN:
                    raise
                # The link went DOWN after the flag check. Continue with the
                # existing bring-UP path instead of failing this password.
                associated = False
            if associated:
                while any(scan.first_attr(scan.parse_attrs(bss), 9) == struct.pack('=I', 1)
                          for bss in nl.read_results()):
                    ensure_running()
                    if select.select([events], [], [], .1)[0]:
                        read_events(nl, events)
                report('existingConnectionDisconnected')
        # Consume only pre-test disconnect events before requesting a new association.
        while select.select([events], [], [], 0)[0]:
            read_events(nl, events)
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
        ensure_running()
        target_key = (args.interface, SSID)
        cached_target = target_cache.get(target_key)
        if cached_target is None:
            while True:
                ensure_running()
                report('scanStarted', scope='scan only; association limited to submitted SSID')
                scan_busy = False
                try:
                    nl._trigger_scan()
                except scan.ScanTooFrequent:
                    scan_busy = True
                except OSError as error:
                    if error.errno != errno.EBUSY:
                        raise
                    scan_busy = True
                if scan_busy:
                    report('scanBusy', message='Waiting for the existing scan and reading cached results')
                else:
                    scan_deadline = min(overall_deadline, time.monotonic()+3)
                    while time.monotonic() < scan_deadline:
                        ensure_running()
                        if select.select([events], [], [], .1)[0]:
                            if any(cmd in (34, 35) for cmd, _ in read_events(nl, events)):
                                break
                candidates = []
                target_seen = False
                for entry in nl.read_results():
                    bss = scan.parse_attrs(entry)
                    ies = scan.first_attr(bss, 6) or scan.first_attr(bss, 11) or b''
                    elements = scan.parse_information_elements(ies)
                    if not any(eid == 0 and data == SSID for eid, data in elements):
                        continue
                    target_seen = True
                    target_rsn = next((data for eid, data in elements if eid == 48), None)
                    if target_rsn is None or not compatible_rsn(target_rsn):
                        report('unsupportedBss', bssid=scan.first_attr(bss, 1).hex(':'), rsn=target_rsn.hex() if target_rsn else None)
                        continue
                    signal_value = scan.first_attr(bss, 7)
                    strength = struct.unpack('=i', signal_value)[0] if signal_value else -10000
                    candidates.append((strength, bss, target_rsn))
                if candidates:
                    break
                if target_seen:
                    raise RuntimeError('Target does not support this WPA2-PSK/CCMP test without mandatory PMF')
                ensure_running()
                time.sleep(min(.2, max(0, overall_deadline-time.monotonic())))
            strength, bss, target_rsn = max(candidates, key=lambda item: item[0])
            ap = scan.first_attr(bss, 1)
            frequency = struct.unpack('=I', scan.first_attr(bss, 2))[0]
            target_cache[target_key] = (ap, frequency, strength, target_rsn)
        else:
            ap, frequency, strength, target_rsn = cached_target
        report('target', bssid=ap.hex(':'), frequency=frequency,
               signalDbm=strength / 100,
               advertisedRsn=target_rsn.hex(), associationRsn=RSN.hex(),
               selectionSource='cache' if cached_target is not None else 'scan')
        pmks = []
        for password in args.passwords:
            ensure_running()
            pmks.append(hashlib.pbkdf2_hmac('sha1', password.encode('utf-8'), SSID, 4096, 32))
        eth = socket.socket(socket.AF_PACKET, socket.SOCK_RAW, socket.htons(0x888e))
        eth.bind((args.interface, 0))
        eth.setblocking(False)
        attrs = scan.pack_attr(6, ap) + scan.pack_u32_attr(38, frequency)
        attrs += scan.pack_attr(52, SSID) + scan.pack_u32_attr(53, 0)
        attrs += scan.pack_attr(42, ASSOC_IE) + scan.pack_attr(68, b'')
        attrs += scan.pack_attr(70, b'') + scan.pack_u32_attr(73, CCMP)
        attrs += scan.pack_u32_attr(74, CCMP) + scan.pack_u32_attr(75, 2)
        attrs += scan.pack_u32_attr(76, PSK)
        ensure_running()
        # Interface MAC/UP changes may enqueue events for the previous link.
        # Only events produced after submitting this CONNECT belong to this attempt.
        while select.select([events], [], [], 0)[0]:
            ensure_running()
            read_events(nl, events)
        connecting = True
        nl.command(46, attrs, 'CONNECT WPA2-PSK without handshake offload')
        last_m1_replay = None
        ptk = anonce = None
        snonce = os.urandom(32)
        pending_packet = None
        while True:
            ensure_running()
            if pending_packet is not None:
                key, info, message = pending_packet
                pending_packet = None
            else:
                key, info, message = wait_eapol(nl, events, eth, ap, own, max(.01, overall_deadline-time.monotonic()))
            replay = int.from_bytes(key[9:17], 'big')
            if message == 'M1':
                if info & 0x40 or info & 0x200 or key[17:49] == bytes(32):
                    report('eapolDropped', reason='Invalid M1 INSTALL/SECURE flags or ANonce')
                    continue
                if last_m1_replay is not None and replay < last_m1_replay:
                    report('eapolDropped', reason='M1 Replay Counter moved backwards', replayCounter=replay)
                    continue
                stage('WPA_HANDSHAKE_1_OF_4', 'WPA handshake M1 (1/4)')
                if args.handshake_timeout is not None and handshake_deadline is None:
                    handshake_deadline = time.monotonic()+args.handshake_timeout/1000
                if args.max_attempts is not None and attempts >= args.max_attempts:
                    raise RuntimeError('Handshake attempt limit exceeded: %s/%s; aborting immediately' %
                                       (attempts+1, args.max_attempts))
                if attempts >= len(pmks) and len(pmks) != 1:
                    raise RuntimeError('Password lines exhausted: received valid M1 #%s with only %s password lines configured; aborting immediately' %
                                       (attempts+1, len(pmks)))
                password_index = 0 if len(pmks) == 1 else attempts
                handshake_completed = False
                anonce = key[17:49]
                ptk = derive(pmks[password_index], ap, own, anonce, snonce)
                last_m1_replay = replay
                attempts += 1
                stage('WPA_HANDSHAKE_2_OF_4', 'WPA handshake M2 (2/4)')
                report('handshakeCount', count=attempts, maximum=args.max_attempts,
                       message='%s/%s' % (attempts, args.max_attempts if args.max_attempts is not None else 'null'))
                report('tryingPsk', password=args.passwords[password_index])
                send_eapol(eth, ap, own, response(key, 0x010a, snonce, ASSOC_IE, ptk[:16]),
                           'M2', passwordLine=password_index+1)
                continue
            if message != 'M3' or ptk is None:
                report('eapolDropped', reason='No matching M2 exists, or message type does not match')
                continue
            if key[17:49] != anonce or replay <= last_m1_replay:
                report('eapolDropped', reason='M3 ANonce or Replay Counter does not match')
                continue
            expected = hmac.new(ptk[:16], key[:81]+bytes(16)+key[97:], hashlib.sha1).digest()[:16]
            if not hmac.compare_digest(key[81:97], expected):
                report('eapolDropped', reason='WPA: Invalid EAPOL-Key MIC - dropping packet')
                continue
            stage('WPA_HANDSHAKE_3_OF_4', 'WPA handshake M3 (3/4)')
            report('m3Verified', passwordLine=password_index+1, install=bool(info & 0x40), secure=bool(info & 0x200))
            index, gtk = gtk_from_m3(key, ptk)
            if not info & 0x40 or not info & 0x200:
                raise RuntimeError('M3 is missing INSTALL/SECURE flags')
            stage('WPA_HANDSHAKE_4_OF_4', 'WPA handshake M4 (4/4)')
            send_eapol(eth, ap, own, response(key, 0x030a, bytes(32), b'', ptk[:16]), 'M4')
            install_key(nl, 0, ptk[32:48], True, ap, bytes(6))
            install_key(nl, index, gtk, False, ap, key[65:71])
            authorized = struct.pack('=II', 1 << 1, 1 << 1)
            nl.command(18, scan.pack_attr(6, ap)+scan.pack_attr(67, authorized), 'authorize controlled port')
            if not any(scan.first_attr(scan.parse_attrs(entry), 1) == ap and
                       scan.first_attr(scan.parse_attrs(entry), 9) == struct.pack('=I', 1)
                       for entry in nl.read_results()):
                raise RuntimeError('Kernel does not report association with the target after key installation')
            report('handshakeCompletedLocally', associationRetained=True, m3MicVerified=True,
                   ptkInstalled=True, gtkInstalled=True, controlledPortAuthorized=True)
            handshake_completed = True
            handshake_deadline = None
            if read_mac(nl) != own:
                raise RuntimeError('MAC changed after handshake completion')
            if getattr(args, 'handshake_only', False):
                report('handshakeOnlyCompleted', message='Four-way handshake completed; IP acquisition is not required for this security audit')
                success = True
                break
            stage('IP_NEGOTIATION', 'DHCP address acquisition')
            accepted_replay = replay

            def handle_retransmission():
                nonlocal accepted_replay
                try:
                    retry_key, retry_info, retry_message = wait_eapol(nl, events, eth, ap, own, .5)
                except TimeoutError:
                    ensure_running()
                    return
                retry_replay = int.from_bytes(retry_key[9:17], 'big')
                if retry_message == 'M1':
                    if retry_replay <= accepted_replay:
                        report('eapolDropped', reason='M1 Replay Counter did not increase after key installation')
                        return
                    raise HandshakeRestart((retry_key, retry_info, retry_message))
                if retry_message != 'M3':
                    report('eapolDropped', reason='Unmatched EAPOL message received during DHCP')
                    return
                retry_mic = hmac.new(ptk[:16], retry_key[:81]+bytes(16)+retry_key[97:], hashlib.sha1).digest()[:16]
                if retry_key[17:49] != anonce or retry_replay < accepted_replay or not hmac.compare_digest(retry_key[81:97], retry_mic):
                    report('eapolDropped', reason='Retransmitted M3 failed ANonce/Replay/MIC checks during DHCP')
                    return
                if not retry_info & 0x40 or not retry_info & 0x200 or gtk_from_m3(retry_key, ptk) != (index, gtk):
                    raise RuntimeError('M3 key material changed during DHCP')
                # A lost M4 may cause retransmitted M3. Never reinstall keys/reset packet numbers.
                report('m3Retransmission', message='Resending M4; preserving installed keys and packet numbers')
                send_eapol(eth, ap, own, response(retry_key, 0x030a, bytes(32), b'', ptk[:16]), 'M4', retransmission=True)
                accepted_replay = retry_replay

            try:
                ip, prefix, options = obtain_dhcp(args.interface, own, args.hostname,
                                                  args.hostname_encoding, nl, events, eth, handle_retransmission)
            except HandshakeRestart as restart:
                pending_packet = restart.packet
                snonce = os.urandom(32)
                handshake_deadline = None
                report('handshakeRestarted', message=str(restart), passwordsUsed=attempts)
                continue
            if (ip, prefix) not in initial_addresses:
                route_address(nl.ifindex, ip, prefix, True)
                added_address = (ip, prefix)
            if (ip, prefix) not in read_addresses(nl.ifindex):
                raise RuntimeError('DHCP address could not be confirmed by reading it back from the interface')
            if read_mac(nl) != own:
                raise RuntimeError('Another interface controller changed the MAC after IP acquisition')
            ensure_running()
            report('completed', ip=socket.inet_ntoa(ip), prefix=prefix,
                   server=socket.inet_ntoa(options[54]), mac=own.hex(':'),
                   hostname=args.hostname, hostnameEncoding=args.hostname_encoding,
                   message='Connection completed: handshake completed and IP obtained')
            success = True
            break
    except Exception as error:
        detail = repr(error)
        if (args.password_error and attempts > 0 and not handshake_completed and isinstance(error, AssociationTerminated)
                and error.by_ap and error.reason in (15, 23)):
            detail = 'Password error: WPA four-way handshake failed; pre-shared key may be incorrect; reason=%s' % error.reason
        report('failed', error=detail, trace=traceback.format_exc())
    finally:
        keep_connection = success and args.retain_connection
        if keep_connection:
            retained_connection = dict(
                interface=args.interface,
                ssid=args.ssid,
                bssid=ap.hex(':') if 'ap' in locals() else None,
                mac=own.hex(':') if 'own' in locals() else None,
                ip=socket.inet_ntoa(added_address[0]) if added_address else None,
                prefix=added_address[1] if added_address else None,
                addedAddress=added_address,
                originalFlags=original_flags,
                originalMac=original_mac,
                changedMac=restore_mac,
            )
        if added_address and nl and not keep_connection:
            try:
                route_address(nl.ifindex, *added_address, False)
                report('temporaryAddressRemoved', ip=socket.inet_ntoa(added_address[0]))
            except Exception as error:
                cleanup_failed = True
                report('cleanupError', operation='remove temporary IPv4', error=repr(error))
        if connecting and nl and not keep_connection:
            try:
                nl.command(48, scan.pack_attr(54, struct.pack('=H', 3)), 'disconnect test connection')
                report('disconnected')
            except Exception as error:
                cleanup_failed = True
                report('cleanupError', operation='disconnect', error=repr(error))
        for sock in (eth, events):
            if sock:
                sock.close()
        if restore_mac and original_mac and not keep_connection:
            try:
                flags(args.interface, flags(args.interface) & ~1)
                set_mac(args.interface, original_mac)
                if read_mac(nl) != original_mac:
                    raise RuntimeError('Original MAC could not be confirmed by reading it back')
                report('macRestored', mac=original_mac.hex(':'))
            except Exception as error:
                cleanup_failed = True
                report('cleanupError', operation='restore MAC', error=repr(error))
        if original_flags is not None and not keep_connection:
            try:
                flags(args.interface, original_flags)
                if nl and original_mac and read_mac(nl) != original_mac:
                    raise RuntimeError('MAC changed after restoring interface flags')
                report('flagsRestored', flags=hex(original_flags))
            except Exception as error:
                cleanup_failed = True
                report('cleanupError', operation='restore interface flags', error=repr(error))
        if nl:
            nl.close()
        report('end', success=success, cleanupCompleted=not cleanup_failed)
        if pcap_file:
            pcap_file.close()
        if log_file:
            log_file.close()
    exit_code = 0 if success and not cleanup_failed else 1
    return dict(exitCode=exit_code, success=success, cleanupCompleted=not cleanup_failed,
                retained=bool(success and not cleanup_failed and args.retain_connection), ssid=args.ssid)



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
                break
            elif status == 'GOT_PSK' and not self.complete_protocol:
                break
            elif status == 'WPS_SUCCESS':
                break
            elif status == 'WPS_FAIL':
                break
            elif status == 'EXCLUDED_AP':
                break

        if self.connection_status.status == 'WSC_NACK':
            print('[-] WPS NACK: {} ({})'.format(
                self.connection_status.failure_code, self.connection_status.failure_detail))

        if self.connection_status.status == 'EXCLUDED_AP':
            # Do not let an excluded AP reach WSC_Done. Confirm cancellation,
            # then discard the entire process and its buffered handshake output.
            self.sendAndReceive('WPS_CANCEL')
            return RESTART_AFTER_EXCLUDED_AP

        self.__cache_selected_target()

        # In the historical/incomplete mode, stop immediately after M8 exposes
        # the Network Key. In complete mode wpa_supplicant must be allowed to
        # build and transmit WSC_Done; WPS-SUCCESS confirms that protocol end.
        if not self.connection_status.protocol_completed:
            # The process can be cleaned up immediately after this method
            # returns, so do not merely queue WPS_CANCEL. Waiting for its reply
            # guarantees wpa_supplicant handled the incomplete termination.
            self.sendAndReceive('WPS_CANCEL')

        if self.connection_status.wpa_psk:
            final_bssid = bssid
            if pbc_mode and self.connection_status.bssid:
                final_bssid = self.connection_status.bssid

            display_pin = pin if not pbc_mode else '<PBC mode>'

            self.__credentialPrint(display_pin, self.connection_status.wpa_psk, self.connection_status.essid)
            if self.save_result:
                self.__saveResult(final_bssid, self.connection_status.essid, display_pin, self.connection_status.wpa_psk)
            return not self.complete_protocol or self.connection_status.protocol_completed
        return False

    def __print_with_indicators(self, level, msg):
        print('[{}] [{}] {}'.format(level, self.lastPwr, msg))

    def cleanup(self):
        if self.cleaned:
            return
        self.cleaned = True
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
                    with session_state['lock']:
                        if session_state['activeRequestId'] == request_id:
                            stop_requested.set()
                        elif request_id in session_state['pending']:
                            session_state['cancelled'].add(request_id)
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




def _run_wps_request(request, interface, event_writer):
    global overall_deadline
    request_id = request['requestId']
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
        state = companion.connection_status
        success = companion.single_connection(bssid=bssid, pin=pin, pbc_mode=mode == 'pbc')
        state = companion.connection_status
        final_mac = (state.bssid or bssid or '').lower()
        if state.wpa_psk and state.essid and valid_mac(final_mac):
            network = dict(ssid=state.essid, mac=final_mac, password=state.wpa_psk)
        message = state.status
    except BaseException as error:
        message = str(error)
        timed_out = isinstance(error, TimeoutError)
        if state is not None:
            state.fail('EXCEPTION', message)
        print('[-] WPS request failed: %s' % message, flush=True)
    finally:
        if companion is not None:
            try:
                companion.cleanup()
            except BaseException as error:
                cleanup_completed = False
                print('[-] WPS request cleanup failed: %r' % error, flush=True)
        if restore_mac and original_mac is not None:
            try:
                flags(interface, flags(interface) & ~1)
                set_mac(interface, original_mac)
                if read_mac(request_nl) != original_mac:
                    raise RuntimeError('Original local MAC could not be confirmed')
            except BaseException as error:
                cleanup_completed = False
                print('[-] Restore local MAC failed: %r' % error, flush=True)
        if original_flags is not None:
            try:
                flags(interface, original_flags)
            except BaseException as error:
                cleanup_completed = False
                print('[-] Restore interface flags failed: %r' % error, flush=True)
        if request_nl is not None:
            request_nl.close()
        sys.stdout.finish(); sys.stderr.finish()
        sys.stdout, sys.stderr = original_stdout, original_stderr
    return dict(success=bool(success), network=network, message=message, cleanupCompleted=cleanup_completed,
                timedOut=timed_out,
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
    connection = retained_connection if retained_connection and retained_connection.get('interface') == interface else None
    return dict(networks=networks, scanning=False, connection=connection)


def _disconnect_request(interface):
    global retained_connection
    current = retained_connection if retained_connection and retained_connection.get('interface') == interface else None
    with close_resource(Netlink(interface)) as nl:
        try:
            nl.disconnect_existing()
        except OSError as error:
            if error.errno not in (errno.ENOTCONN, errno.ENETDOWN):
                raise
        if current and current.get('addedAddress'):
            route_address(nl.ifindex, *current['addedAddress'], False)
    if current and current.get('changedMac') and current.get('originalMac') is not None:
        flags(interface, flags(interface) & ~1)
        set_mac(interface, current['originalMac'])
    if current and current.get('originalFlags') is not None:
        flags(interface, current['originalFlags'])
    retained_connection = None
    return dict(disconnected=True)

def persistent_fifo_main(command_pipe, event_pipe, interface='wlan0'):
    global fifo_log_sink, overall_deadline, handshake_deadline
    requests = queue.Queue()
    session_state = dict(lock=threading.Lock(), active=threading.Event(), closing=threading.Event(),
                         activeRequestId=None, cancelled=set(), pending=set())
    reader = threading.Thread(
        target=_read_fifo_commands, args=(command_pipe, requests, session_state),
        name='managed-connect-command-fifo', daemon=True,
    )
    event_writer = None
    request_id = None
    cleanup_completed = True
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
        report('ready', protocol=4)
        _write_fifo_event(event_writer, 'ready', protocol=4)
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
                    pin_result = _run_wps_request(request, interface, event_writer)
                    cleanup_completed = pin_result.get('cleanupCompleted') is True
                    exit_code = 0 if pin_result.get('success') else 1
                elif operation in ('scan', 'state'):
                    pin_result = _scan_request(interface, operation == 'scan')
                    exit_code = 0
                elif operation == 'disconnect':
                    pin_result = _disconnect_request(interface)
                    exit_code = 0
                elif operation in ('storeCredential', 'forget'):
                    pin_result = dict(accepted=True)
                    exit_code = 0
                elif operation == 'connect':
                    args = _arguments_from_request(request, interface)
                    pin_result = run(args)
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
        if event_writer is not None:
            try:
                _write_fifo_event(event_writer, 'stopped', cleanupCompleted=True)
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

    report('ready', protocol=1)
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
