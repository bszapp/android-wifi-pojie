"""Linux edge of a dedicated radio. Address ownership and forwarding live in Kotlin."""
import contextlib
from collections import deque
import fcntl
import http.server
import ipaddress
import json
import os
import queue
import re
import select
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
import uuid
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape

IP = ipaddress.ip_address
NET = ipaddress.ip_network
clock = time.monotonic
SERVICE = 'urn:schemas-upnp-org:service:WANIPConnection:1'
DEVICE = 'urn:schemas-upnp-org:device:'
started = clock()


class Channel:
    def __init__(self, path):
        self.path = path
        with open(path + '/control') as stream:
            self.cfg = json.loads(stream.readline())
        self.forward = self.cfg.get('forward', True)
        self.rx = open(path + '/rx', 'wb', buffering=0)
        self.tx = open(path + '/tx', 'rb', buffering=0)
        self.lock = threading.Lock()
        self.pending = {}
        self.sequence = 0
        self.frames = queue.Queue(512)
        self.wake, self.notify = socket.socketpair()
        self.notify.setblocking(False)
        self.actions = queue.Queue()
        self.policy = active_policy(self.cfg.get('access', {}))

    def write(self, payload):
        with self.lock:
            block = memoryview(struct.pack('!H', len(payload)) + payload)
            while block:
                block = block[self.rx.write(block):]

    def ask(self, op, **args):
        answer = queue.Queue(1)
        with self.lock:
            self.sequence += 1
            key = self.sequence
            self.pending[key] = answer
        try:
            self.write(json.dumps(dict(args, op=op, id=key)).encode())
            reply = answer.get(timeout=3)
            if 'error' in reply:
                raise ValueError(reply['error'])
            return reply
        finally:
            self.pending.pop(key, None)

    def read(self):
        buf = bytearray()
        while data := self.tx.read(65536):
            buf.extend(data)
            at = 0
            queued = False
            while len(buf) >= at + 2:
                size = struct.unpack_from('!H', buf, at)[0]
                if len(buf) < at + 2 + size:
                    break
                frame = bytes(buf[at+2:at+2+size])
                at += size + 2
                if frame[:1] == b'{':
                    event = json.loads(frame)
                    if event.get('op') in ('pbc', 'access'):
                        self.actions.put(event)
                        continue
                    if event.get('op') == 'forward':
                        self.forward = event['active']
                        queued = True
                        continue
                    wait = self.pending.get(event['id'])
                    if wait:
                        wait.put_nowait(event)
                else:
                    try:
                        self.frames.put_nowait(frame)
                        queued = True
                    except queue.Full:
                        pass
            del buf[:at]
            if queued:
                with contextlib.suppress(BlockingIOError):
                    self.notify.send(b"x")


def background(fn):
    threading.Thread(target=fn, daemon=True).start()


def bound(sock, iface):
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, iface.encode() + b'\0')
    return sock


def pmp(bus, addr, data):
    if len(data) < 2 or data[1] >= 128:
        return
    version, op = data[:2]
    def response(code, body=b''):
        return struct.pack('!BBHI', 0, op + 128, code, int(clock()-started)) + body
    if version:
        return response(1)
    if op == 0 and len(data) == 2:
        ip = bus.ask('public')['ip']
        return response(0 if ip != '0.0.0.0' else 3, socket.inet_aton(ip))
    if op not in (1, 2):
        return response(5)
    if len(data) != 12:
        return
    _, inside, preferred, lifetime = struct.unpack('!HHHI', data[2:])
    proto = 17 if op == 1 else 6
    rules = [r for r in bus.ask('list', ip=addr)['rules']
             if r['protocol'] == proto and (inside == 0 or r['internal'] == inside)]
    chosen = rules[0]['external'] if rules else (preferred or inside)
    ok = True
    if not lifetime:
        for rule in rules:
            bus.ask('remove', ip=addr, external=rule['external'], protocol=proto)
        chosen = 0
    else:
        ok = bool(inside) and bus.ask('add', ip=addr, protocol=proto, internal=inside,
                                     external=chosen, seconds=lifetime)['ok']
    return response(0 if ok else 4, struct.pack('!HHI', inside, chosen if ok else 0, lifetime if ok else 0))


class SoapError(Exception):
    pass


def soap(bus, peer, action, args):
    if action == 'GetExternalIPAddress':
        return {'NewExternalIPAddress': bus.ask('public')['ip']}
    if action == 'GetStatusInfo':
        return dict(NewConnectionStatus='Connected', NewLastConnectionError='ERROR_NONE',
                    NewUptime=int(clock()-started))
    if action == 'GetNATRSIPStatus':
        return dict(NewRSIPAvailable=0, NewNATEnabled=1)
    if action == 'GetConnectionTypeInfo':
        return dict(NewConnectionType='IP_Routed', NewPossibleConnectionTypes='IP_Routed')
    if action not in ('AddPortMapping', 'DeletePortMapping', 'GetSpecificPortMappingEntry',
                      'GetGenericPortMappingEntry'):
        raise SoapError(401, 'Invalid Action')
    if args.get('NewRemoteHost'):
        raise SoapError(726, 'RemoteHostOnlySupportsWildcard')
    if action == 'GetGenericPortMappingEntry':
        rules = bus.ask('list', ip=peer)['rules']
        index = int(args['NewPortMappingIndex'])
        if not 0 <= index < len(rules):
            raise SoapError(713, 'SpecifiedArrayIndexInvalid')
        entry = rules[index]
        result = dict(NewRemoteHost='', NewExternalPort=entry['external'],
                      NewProtocol='TCP' if entry['protocol'] == 6 else 'UDP')
    else:
        proto = {'TCP': 6, 'UDP': 17}[args['NewProtocol']]
        number = int(args['NewExternalPort'])
        if not 1 <= number <= 65535:
            raise SoapError(716, 'WildCardNotPermittedInExtPort')
        if action == 'AddPortMapping':
            if args['NewInternalClient'] != peer or args['NewEnabled'].lower() not in ('1', 'true', 'yes'):
                raise SoapError(402, 'Invalid Args')
            if not bus.ask('add', ip=peer, protocol=proto, external=number,
                           internal=int(args['NewInternalPort']), seconds=int(args['NewLeaseDuration']))['ok']:
                raise SoapError(718, 'ConflictInMappingEntry')
            return {}
        if action == 'DeletePortMapping':
            if not bus.ask('remove', ip=peer, protocol=proto, external=number)['ok']:
                raise SoapError(714, 'NoSuchEntryInArray')
            return {}
        entry = next((r for r in bus.ask('list', ip=peer)['rules']
                      if r['protocol'] == proto and r['external'] == number), None)
        if not entry:
            raise SoapError(714, 'NoSuchEntryInArray')
        result = {}
    return dict(result, NewInternalClient=peer, NewInternalPort=entry['internal'],
                NewEnabled=1, NewPortMappingDescription='WiFiToolbox', NewLeaseDuration=entry['seconds'])


def igd(bus, iface, gateway, resources):
    uid = 'uuid:' + str(uuid.uuid5(uuid.NAMESPACE_DNS, 'wifitoolbox.' + iface))
    def device(kind, sub, identifier):
        return (f'<device><deviceType>{DEVICE}{kind}:1</deviceType><friendlyName>{kind}</friendlyName>'
                f'<manufacturer>WiFiToolbox</manufacturer><modelName>Hotspot</modelName>'
                f'<UDN>{identifier}</UDN>{sub}</device>')
    service = (f'<serviceList><service><serviceType>{SERVICE}</serviceType>'
               '<serviceId>urn:upnp-org:serviceId:WANIPConn1</serviceId><SCPDURL>/service.xml</SCPDURL>'
               '<controlURL>/control</controlURL><eventSubURL>/events</eventSubURL></service></serviceList>')
    desc = device('WANConnectionDevice', service, 'uuid:' + str(uuid.uuid4()))
    desc = device('WANDevice', '<deviceList>'+desc+'</deviceList>', 'uuid:' + str(uuid.uuid4()))
    desc = device('InternetGatewayDevice', '<deviceList>'+desc+'</deviceList>', uid)
    spec = '<specVersion><major>1</major><minor>0</minor></specVersion>'
    desc = '<root xmlns="urn:schemas-upnp-org:device-1-0">'+spec+desc+'</root>'
    actions = ('GetExternalIPAddress', 'GetStatusInfo', 'GetNATRSIPStatus', 'GetConnectionTypeInfo',
               'AddPortMapping', 'DeletePortMapping', 'GetSpecificPortMappingEntry', 'GetGenericPortMappingEntry')
    scpd = ('<scpd xmlns="urn:schemas-upnp-org:service-1-0">'+spec+'<actionList>' +
            ''.join('<action><name>'+a+'</name></action>' for a in actions) +
            '</actionList><serviceStateTable/></scpd>')

    class Handler(http.server.BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(4)
            super().setup()

        def xml(self, text, status=200):
            body = ('<?xml version="1.0"?>'+text).encode()
            self.send_response(status)
            self.send_header('Content-Type', 'text/xml; charset="utf-8"')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.path in ('/root.xml', '/service.xml'):
                self.xml(desc if self.path == '/root.xml' else scpd)
            else:
                self.send_error(404)

        def do_POST(self):
            if self.path != '/control':
                return self.send_error(404)
            try:
                size = int(self.headers.get('Content-Length', '0'))
                if not 0 < size <= 16384:
                    raise ValueError()
                payload = self.rfile.read(size)
                if b'<!' in payload or b'\x00' in payload:
                    raise ValueError()
                body = ET.fromstring(payload).find('{http://schemas.xmlsoap.org/soap/envelope/}Body')
                request = body[0]
                action = request.tag.split('}')[-1]
                if request.tag != '{'+SERVICE+'}'+action or action not in actions:
                    raise SoapError(401, 'Invalid Action')
                args = {item.tag.split('}')[-1]: item.text or '' for item in request}
                values = soap(bus, self.client_address[0], action, args)
                content = ''.join(f'<{k}>{escape(str(v))}</{k}>' for k, v in values.items())
                result = f'<u:{action}Response xmlns:u="{SERVICE}">{content}</u:{action}Response>'
                code = 200
            except Exception as exc:
                num, reason = exc.args if isinstance(exc, SoapError) else (402, 'Invalid Args')
                code = 500
                result = ('<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring>'
                          '<detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0">'
                          f'<errorCode>{num}</errorCode><errorDescription>{reason}</errorDescription>'
                          '</UPnPError></detail></s:Fault>')
            self.xml('<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
                     's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>' +
                     result + '</s:Body></s:Envelope>', code)

    server = http.server.ThreadingHTTPServer((gateway, 0), Handler, bind_and_activate=False)
    bound(server.socket, iface)
    server.server_bind()
    server.server_activate()
    resources.callback(server.server_close)
    background(server.serve_forever)
    location = f'http://{gateway}:{server.server_port}/root.xml'
    def udp(port):
        sock = resources.enter_context(bound(socket.socket(socket.AF_INET, socket.SOCK_DGRAM), iface))
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((gateway if port == 5351 else '', port))
        return sock
    ssdp, nat = udp(1900), udp(5351)
    ssdp.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP,
                    socket.inet_aton('239.255.255.250') + socket.inet_aton(gateway) + struct.pack('=I', socket.if_nametoindex(iface)))
    targets = ['upnp:rootdevice', DEVICE+'InternetGatewayDevice:1', SERVICE, uid]
    def loop():
        while True:
            for sock in select.select([ssdp, nat], [], [])[0]:
                data, source = sock.recvfrom(4096)
                try:
                    if sock == nat:
                        answer = pmp(bus, source[0], data)
                        if answer:
                            sock.sendto(answer, source)
                    elif data.startswith(b'M-SEARCH '):
                        fields = {k.lower(): v.strip() for k, _, v in
                                  (line.partition(':') for line in data.decode('ascii').splitlines()[1:])}
                        for target in targets:
                            if fields.get('st') in ('ssdp:all', target):
                                usn = uid if target == uid else uid+'::'+target
                                sock.sendto(('HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=120\r\nEXT:\r\n'
                                    f'LOCATION: {location}\r\nSERVER: Linux/1 UPnP/1.0 WiFiToolbox/1\r\n'
                                    f'ST: {target}\r\nUSN: {usn}\r\n\r\n').encode(), source)
                except (ValueError, KeyError, queue.Empty, OSError):
                    continue
    background(loop)


def run(*cmd):
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode:
        detail = result.stderr.strip() or result.stdout.strip()
        raise RuntimeError(f'{" ".join(cmd)} 执行失败({result.returncode})：{detail}')
    return result.stdout


def cleanup(*cmd):
    with contextlib.suppress(OSError, RuntimeError):
        run(*cmd)


def hostapd_config(cfg):
    auth = cfg['auth']
    band = cfg['band']
    channel = int(cfg['channel'])
    valid = range(1, 14) if band == 'g' else (*range(36, 65, 4), *range(100, 145, 4), *range(149, 178, 4))
    if band not in ('a', 'g') or channel not in valid:
        raise ValueError('信道与频段不匹配')
    if auth not in ('OPEN', 'WPA', 'WPA2', 'WPA3', 'WPA_WPA2', 'WPA2_WPA3', 'WPA_WPA2_WPA3'):
        raise ValueError('认证方式无效')
    lines = ['interface='+cfg['iface'], 'driver=nl80211', 'hw_mode='+band, 'channel='+str(channel),
             'ssid2='+cfg['ssid'].encode().hex(), 'auth_algs=1']
    if auth == 'OPEN':
        return '\n'.join(lines + ['wpa=0', ''])
    modes = auth.split('_')
    password = cfg['password']
    if not 8 <= len(password) <= 63 or not all(' ' <= char <= '~' for char in password):
        raise ValueError('热点口令无效')
    versions = int('WPA' in modes) + 2 * int('WPA2' in modes or 'WPA3' in modes)
    lines.extend(['wpa='+str(versions), 'wpa_passphrase='+password])
    key_mgmt = []
    if 'WPA' in modes or 'WPA2' in modes:
        key_mgmt.append('WPA-PSK')
    if 'WPA' in modes:
        lines.append('wpa_pairwise=CCMP TKIP')
    if versions & 2:
        lines.append('rsn_pairwise=CCMP')
    if 'WPA3' in modes:
        key_mgmt.append('SAE')
        lines.extend(['ieee80211w=2' if auth == 'WPA3' else 'ieee80211w=1',
                      'sae_require_mfp=1', 'sae_pwe=2'])
    lines.append('wpa_key_mgmt='+' '.join(key_mgmt))
    if cfg.get('wps'):
        if 'WPA2' not in modes:
            raise ValueError('WPS需要WPA2')
        lines += ['eap_server=1', 'wps_state=2', 'device_name=Router', 'manufacturer=WiFiToolbox',
                  'model_name=Router', 'model_number=1', 'serial_number=1', 'device_type=6-0050F204-1',
                  'config_methods=label push_button']
        if cfg.get('pin'):
            if not re.fullmatch('[0-9]{8}', cfg['pin']):
                raise ValueError('WPS PIN无效')
            lines.append('ap_pin=' + cfg['pin'])
    return '\n'.join(lines)+'\n'


def hostapd_command(bus, command):
    with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as sock:
        sock.settimeout(2)
        sock.bind('\0wft-' + uuid.uuid4().hex)
        sock.connect(bus.path + '/ctrl/' + bus.cfg['iface'])
        sock.send(command.encode())
        return sock.recv(4096).decode().strip()


def active_policy(policy):
    if policy.get('whitelist'):
        return dict(whitelist=True, allowed=policy.get('allowed', []))
    return dict(blocked=policy.get('blocked', []), names=policy.get('names', []))


def update_access(bus, policy):
    policy = active_policy(policy)
    old = bus.policy
    for key, cmd in [('blocked', 'DENY_ACL'), ('allowed', 'ACCEPT_ACL')]:
        before, after = set(old.get(key, [])), set(policy.get(key, []))
        for op, values in [('ADD_MAC', after-before), ('DEL_MAC', before-after)]:
            for addr in values:
                if hostapd_command(bus, cmd + ' ' + op + ' ' + addr) != 'OK':
                    raise ValueError('更新访问控制失败')
    bus.policy = policy


def ap_actions(bus, stop):
    while not stop.is_set():
        try:
            event = bus.actions.get(timeout=.25)
        except queue.Empty:
            continue
        if event['op'] == 'pbc':
            try:
                ok = bus.cfg.get('wps', False) and hostapd_command(bus, 'WPS_PBC') == 'OK'
            except OSError:
                ok = False
            bus.write(json.dumps(dict(op='pbcResult', token=event['token'], ok=ok)).encode())
        else:
            try:
                update_access(bus, event['access'])
            except (ValueError, OSError):
                bus.write(json.dumps(dict(op='error', reason='更新访问控制失败')).encode())


def start_ap(cfg, path, resources, bus):
    dev = cfg['iface']
    lease = resources.enter_context(open('/tmp/wlantool-if-%d.lock' % socket.if_nametoindex(dev), 'a'))
    fcntl.flock(lease, fcntl.LOCK_EX | fcntl.LOCK_NB)
    if 'type managed' not in run('iw', 'dev', dev, 'info') or 'Not connected' not in run('iw', 'dev', dev, 'link'):
        raise ValueError('热点需要空闲的managed网卡')
    net = NET(cfg['v4'])
    gateway = str(net[-2])
    name = path + '/hostapd.conf'
    content = hostapd_config(cfg) + 'ctrl_interface=' + path + '/ctrl\n'
    policy = bus.policy
    allow = policy.get('whitelist', False)
    for key, members in [('deny', set(policy.get('blocked', []))),
                         ('accept', set(policy.get('allowed', [])))]:
        filename = path + '/' + key
        with open(filename, 'x') as stream:
            for addr in sorted(members):
                if not re.fullmatch('([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}', addr):
                    raise ValueError('MAC地址无效')
                stream.write(addr + '\n')
        resources.callback(os.unlink, filename)
        content += key + '_mac_file=' + filename + '\n'
    content += 'macaddr_acl=' + ('1' if allow else '0') + '\n'
    with open(name, 'x', encoding='utf8') as conf:
        conf.write(content)
    resources.callback(os.unlink, name)
    was_up = 'UP' in run('ip', 'link', 'show', 'dev', dev).split('<', 1)[-1].split('>')[0].split(',')
    if was_up:
        resources.callback(cleanup, 'ip', 'link', 'set', dev, 'up')
    resources.callback(cleanup, 'iw', 'dev', dev, 'set', 'type', 'managed')
    resources.callback(cleanup, 'ip', 'link', 'set', dev, 'down')
    if cfg.get('mac'):
        with open('/sys/class/net/' + dev + '/address') as stream:
            old_mac = stream.read().strip()
        run('ip', 'link', 'set', dev, 'down')
        run('ip', 'link', 'set', dev, 'address', cfg['mac'])
        resources.callback(cleanup, 'ip', 'link', 'set', dev, 'address', old_mac)
        resources.callback(cleanup, 'ip', 'link', 'set', dev, 'down')
    process = subprocess.Popen(['hostapd', '-d', name] if allow else ['hostapd', name],
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    messages = deque(maxlen=16)

    def read_hostapd():
        for raw in process.stdout:
            text = raw.decode(errors='replace').rstrip()
            line = text.lower()
            if allow and ('not allowed' in line or 'not in accept' in line or 'denied' in line):
                match = re.search(r'(?:[0-9a-f]{2}:){5}[0-9a-f]{2}', line)
                if match:
                    bus.write(json.dumps(dict(op='rejected', mac=match.group())).encode())
            if not allow or any(word in line for word in ('ap-enabled', 'ap-disabled', 'error',
                                                            'failed', 'unknown configuration', 'invalid')):
                messages.append(text)
                print(text, flush=True)

    reader = threading.Thread(target=read_hostapd, daemon=True)
    reader.start()

    def stop():
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=1)
        reader.join(timeout=1)
    resources.callback(stop)
    # The control socket can exist while nl80211 is still setting up the radio.
    deadline = clock() + 15
    dfs_deadline = clock() + 660
    state = '未就绪'
    while True:
        if process.poll() is not None:
            reader.join(timeout=1)
            raise RuntimeError(f'hostapd启动失败({process.returncode})：' + '\n'.join(messages))
        try:
            status = hostapd_command(bus, 'STATUS')
            state = next((s[6:] for s in status.splitlines() if s.startswith('state=')), state)
        except OSError:
            pass
        if state == 'ENABLED':
            break
        if state == 'DFS':
            # Channel availability checks may take several minutes.
            deadline = max(deadline, dfs_deadline)
        if clock() >= deadline:
            raise RuntimeError(f'hostapd启动超时({state})：' + '\n'.join(messages.copy()))
        time.sleep(.1)
    addr = gateway+'/'+str(net.prefixlen)
    addresses = run('ip', '-4', 'addr', 'show', 'dev', dev)
    if addr not in re.findall(r'\binet\s+(\S+)', addresses):
        run('ip', 'addr', 'add', addr, 'dev', dev)
    resources.callback(cleanup, 'ip', 'addr', 'del', addr, 'dev', dev)
    return process


def radio_monitor(bus, hw, leases, names, stop):
    """Read hostapd's own association table off the packet loop. Leases can outlive a station."""
    dev = bus.cfg['iface']
    local = bus.path + '/monitor'
    remote = bus.path + '/ctrl/' + dev

    def query(sock, command):
        sock.send(command.encode())
        return sock.recv(16384).decode('utf8', 'replace').splitlines()

    def fields(lines):
        return dict(line.split('=', 1) for line in lines if '=' in line)

    def report(sock):
        status = fields(query(sock, 'STATUS'))
        if 'state' not in status:
            raise ValueError('hostapd状态不可用')
        rows = {}
        seen = set()
        line = query(sock, 'STA-FIRST')
        while line and line[0] != 'FAIL' and not stop.is_set():
            mac = line[0].lower()
            if mac in seen or len(mac) != 17:
                raise ValueError('关联表已变化')
            seen.add(mac)
            info = fields(line[1:])
            if '[AUTHORIZED]' in info.get('flags', ''):
                rows[mac] = dict(online=True, seconds=info.get('connected_time'), signal=info.get('signal'), ips=[])
            line = query(sock, 'STA-NEXT ' + mac)
        for key, ip in leases.copy().items():
            mac = bytes.fromhex(key[:12]).hex(':')
            rows.setdefault(mac, dict(online=False, ips=[]))['ips'].append(ip)
        clients = []
        for mac, row in rows.items():
            clients.append(dict(row, mac=mac, name=names.get(mac, '')))
        # The channel uses a two-byte length. Publish only complete snapshots on the other side.
        header = dict(op='radio', iface=dev, state=status['state'], mac=status.get('bssid[0]', hw),
                      channel=status.get('channel'), freq=status.get('freq'))
        if bus.cfg.get('wps'):
            header['pbc'] = next((x.partition(': ')[2] for x in query(sock, 'WPS_GET_STATUS')
                                  if x.startswith('PBC Status:')), '')
        for i in range(0, max(1, len(clients)), 24):
            bus.write(json.dumps(dict(header, first=i == 0, last=i+24 >= len(clients),
                                      clients=clients[i:i+24]), ensure_ascii=False).encode())

    while not stop.is_set():
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as sock:
                sock.settimeout(1)
                sock.bind(local)
                sock.connect(remote)
                while not stop.is_set():
                    report(sock)
                    stop.wait(2)
        except (OSError, ValueError):
            stop.wait(1)
        finally:
            with contextlib.suppress(FileNotFoundError):
                os.unlink(local)


def packet_loop(bus, resources):
    from scapy.layers.l2 import Ether, ARP
    from scapy.layers.inet import IP as V4, UDP
    from scapy.layers.inet6 import (IPv6, ICMPv6ND_RA, ICMPv6ND_RS, ICMPv6ND_NS, ICMPv6ND_NA,
                                   ICMPv6NDOptPrefixInfo, ICMPv6NDOptSrcLLAddr, ICMPv6NDOptDstLLAddr,
                                   ICMPv6NDOptRDNSS)
    from scapy.layers.dhcp import BOOTP, DHCP
    cfg = bus.cfg
    dev = cfg['iface']
    ap = cfg['mode'] == 'ap'
    forwarding = ap
    if ap:
        proc = start_ap(cfg, bus.path, resources, bus)
        net = NET(cfg['v4'])
        prefix = NET(cfg['v6'])
        own = str(net[-2])
        own6 = str(prefix[-1])
        igd(bus, dev, own, resources)
    else:
        proc = None
        own = cfg['ip']
        net = NET(own+'/'+str(cfg['prefix']), strict=False)
        own6 = None
        prefix = None
        addr = own+'/'+str(cfg['prefix'])

        def set_forwarding(active):
            nonlocal forwarding
            if forwarding == active:
                return
            if active:
                # DHCP可能续租网卡原有地址。转发期间统一交给包通道，避免内核同时响应。
                run('ip', 'addr', 'del', addr, 'dev', dev)
            elif not cfg['owned'] or 'Connected to' in run('iw', 'dev', dev, 'link'):
                # 断开下游时归还地址，原有地址在断网后也需要恢复。
                cleanup('ip', 'addr', 'add', addr, 'dev', dev)
            forwarding = active

        resources.callback(set_forwarding, False)
        set_forwarding(bus.forward)
        bus.ask('link', v4=own, dns=cfg['dns'])
    link = resources.enter_context(socket.socket(socket.AF_PACKET, socket.SOCK_RAW, socket.htons(3)))
    link.bind((dev, 0))
    with contextlib.suppress(OSError):
        link.setsockopt(263, 23, 1)  # SOL_PACKET, PACKET_IGNORE_OUTGOING
    local4 = socket.inet_aton(own)
    header4 = b'\x08\x00'
    mac = link.getsockname()[4]
    hw = mac.hex(':')
    ident = int.from_bytes(bytes([mac[0] ^ 2]) + mac[1:3] + b'\xff\xfe' + mac[3:], 'big')
    ll = str(IP(int(IP('fe80::')) + ident))
    nodes, routes, clients, expires, backlog = {}, {}, {}, {}, {}
    names = {}
    if ap:
        stop = threading.Event()
        monitor = threading.Thread(target=radio_monitor, args=(bus, hw, clients, names, stop), daemon=True)
        monitor.start()
        background(lambda: ap_actions(bus, stop))
        resources.callback(monitor.join, 1.5)
        resources.callback(stop.set)

    def emit(dst, payload, typ):
        link.send(dst + mac + typ + payload)

    def remember(addr, source):
        nodes[addr] = source
        for payload in backlog.pop(addr, ()):
            emit(source, payload, b'\x86\xdd' if ':' in addr else b'\x08\x00')

    def claim(source, requested='', v6=False, lifetime=3600, suffix=''):
        token = source.hex() + ('6'+suffix if v6 else '4')
        if v6 and requested and nodes.get(requested) == source:
            for existing, value in clients.items():
                if value == requested:
                    expires[existing] = clock()+lifetime
                    return requested
        if requested and clients.get(token) == requested:
            expires[token] = clock()+lifetime
            return requested
        assigned = bus.ask('address', client=token, ip=requested, v6=v6)['ip']
        assigned = str(IP(assigned))
        old = clients.get(token)
        if old and old != assigned:
            nodes.pop(old, None)
        clients[token] = assigned
        expires[token] = clock() + lifetime
        remember(assigned, source)
        return assigned

    def leave(token):
        addr = clients.pop(token, None)
        if addr:
            nodes.pop(addr, None)
            expires.pop(token, None)
            if not any(key.startswith(token[:12]) for key in clients):
                names.pop(bytes.fromhex(token[:12]).hex(':'), None)
            bus.ask('leave', client=token)

    def dhcp(frame, source):
        pkt = Ether(frame)
        if DHCP not in pkt or BOOTP not in pkt or bytes(pkt[BOOTP].chaddr)[:6] != source:
            return
        opts = dict((x[0], x[1]) for x in pkt[DHCP].options if isinstance(x, tuple) and len(x) > 1)
        message = opts.get('message-type')
        if opts.get('server_id', own) != own:
            return
        if message in (4, 7):
            return leave(source.hex()+'4')
        if message not in (1, 3):
            return
        hostname = opts.get('hostname')
        if isinstance(hostname, bytes):
            name = ''.join(c for c in hostname.decode('utf8', 'replace') if c.isprintable()).strip()
            if name:
                client_mac = source.hex(':')
                if name in bus.policy.get('names', []):
                    bus.write(json.dumps(dict(op='blockedName', mac=client_mac, name=name)).encode())
                    with contextlib.suppress(OSError):
                        hostapd_command(bus, 'DEAUTHENTICATE ' + client_mac)
                    return
                names[client_mac] = name[:64]
        asked = opts.get('requested_addr', pkt[BOOTP].ciaddr)
        wanted = '' if asked == '0.0.0.0' else asked
        try:
            answer = claim(source, wanted, lifetime=60 if message == 1 else 3600)
            kind = 'offer' if message == 1 else 'ack'
        except ValueError:
            if message == 1:
                answer, kind = claim(source, lifetime=60), 'offer'
            else:
                answer, kind = '0.0.0.0', 'nak'
        options = [('message-type', kind), ('server_id', own), ('lease_time', 3600),
                   ('subnet_mask', str(net.netmask)), ('router', own)]
        servers = [str(IP(ip)) for ip in bus.ask('dns')['servers'] if IP(ip).version == 4]
        if servers:
            options.append(('name_server', *servers[:4]))
        options.append('end')
        reply = V4(src=own, dst='255.255.255.255')/UDP(sport=67, dport=68)/BOOTP(
            op=2, xid=pkt[BOOTP].xid, chaddr=pkt[BOOTP].chaddr, yiaddr=answer,
            siaddr=own, flags=pkt[BOOTP].flags)/DHCP(options=options)
        emit(b'\xff'*6, bytes(reply), b'\x08\x00')

    def dhcp6(frame, source):
        # IA_NA的地址和租期由同一张Kotlin地址表核准。DUID-LL只标识当前网卡。
        packet = Ether(frame)
        payload = bytes(packet[UDP].payload)
        if len(payload) < 4 or payload[0] not in (1, 3, 4, 5, 6, 8, 9, 11):
            return
        def option(code, data):
            return struct.pack('!HH', code, len(data)) + data
        def options(data):
            fields = {}
            while data:
                code, size = struct.unpack('!HH', data[:4])
                if size > len(data)-4:
                    raise ValueError('Invalid option size')
                fields[code] = data[4:4+size]
                data = data[4+size:]
            return fields
        opts = options(payload[4:])
        server_id = struct.pack('!HH', 3, 1) + mac
        if opts.get(2, server_id) != server_id:
            return
        msg = payload[0]
        response = bytes([2 if msg == 1 else 7]) + payload[1:4] + option(2, server_id)
        if 1 in opts:
            response += option(1, opts[1])
        if msg in (8, 9):
            leave(source.hex()+'6')
            response += option(13, b'\x00\x00')
        elif 3 in opts and len(opts[3]) >= 12:
            iaid = opts[3][:4]
            hint = options(opts[3][12:]).get(5, b'')[:16]
            wanted = str(IP(hint)) if hint and any(hint) else ''
            if msg == 4:
                response += option(13, struct.pack('!H', 0 if wanted and IP(wanted) in prefix else 4))
            else:
                try:
                    addr = claim(source, wanted, True, 60 if msg == 1 else 3600)
                    address = option(5, IP(addr).packed + struct.pack('!II', 1800, 3600))
                except ValueError:
                    address = option(13, b'\x00\x02')
                response += option(3, iaid + struct.pack('!II', 900, 1500) + address)
        dns = b''.join(IP(ip).packed for ip in bus.ask('dns')['servers'] if IP(ip).version == 6)
        if dns:
            response += option(23, dns)
        reply = IPv6(src=ll, dst=packet[IPv6].src)/UDP(sport=547, dport=546)/response
        emit(source, bytes(reply), b'\x86\xdd')

    # 一条WiFi链路可能通告多个前缀，独立跟踪地址、默认路由和DNS的有效期。
    prefixes, gateways, resolvers = {}, {}, {}
    announced = (None, ())
    on_link = True
    refresh_at = float('inf')

    def refresh_ipv6():
        nonlocal prefix, own6, announced, on_link, refresh_at
        now = clock()
        for records in (prefixes, gateways, resolvers):
            for key, until in list(records.items()):
                if until <= now:
                    del records[key]
        if routes.get(6) not in gateways:
            routes[6] = next(iter(gateways), None)
        # 优先使用可路由的公网前缀。同一前缀的通告续期不改变地址。
        candidate = min(prefixes, key=lambda n: (not n[0].network_address.is_global, n[0] != prefix), default=None)
        if not candidate:
            prefix = own6 = None
        else:
            selected, on_link = candidate
            if selected != prefix:
                prefix = selected
                own6 = str(prefix.network_address + int.from_bytes(os.urandom(8), 'big'))
        refresh_at = min([*prefixes.values(), *gateways.values(), *resolvers.values()], default=float('inf'))
        current = (own6, tuple(resolvers) if own6 else ())
        if announced != current:
            bus.ask('link', v4=own, v6=own6 or '', dns=cfg['dns']+list(current[1]))
            announced = current

    def advertise():
        opts = ICMPv6NDOptSrcLLAddr(lladdr=hw)
        if ap:
            msg = IPv6(src=ll, dst='ff02::1', hlim=255)/ICMPv6ND_RA(routerlifetime=1800, M=1, O=1)/opts/ICMPv6NDOptPrefixInfo(
                prefix=str(prefix.network_address), prefixlen=prefix.prefixlen, L=1, A=int(prefix.prefixlen == 64), validlifetime=3600, preferredlifetime=1800)
            servers = [ip for ip in bus.ask('dns')['servers'] if IP(ip).version == 6]
            if servers:
                msg /= ICMPv6NDOptRDNSS(lifetime=90, dns=servers[:3])
            emit(b'\x33\x33\x00\x00\x00\x01', bytes(msg), b'\x86\xdd')
        elif own6 is None or not routes.get(6):
            msg = IPv6(src=ll, dst='ff02::2', hlim=255)/ICMPv6ND_RS()/opts
            emit(b'\x33\x33\x00\x00\x00\x02', bytes(msg), b'\x86\xdd')

    def neighbor(frame, source):
        packet = Ether(frame)
        src = packet[IPv6].src
        if packet[IPv6].hlim != 255:
            return
        if ap and ICMPv6ND_RS in packet:
            advertise()
        if not ap and ICMPv6ND_RA in packet and IP(src).is_link_local:
            now = clock()
            ra = packet[ICMPv6ND_RA]
            gateways[src] = now + ra.routerlifetime
            remember(src, source)
            option = ra.payload
            while option:
                if isinstance(option, ICMPv6NDOptPrefixInfo) and option.prefixlen == 64 and option.A:
                    subnet = NET(option.prefix+'/64', strict=False)
                    if not subnet.network_address.is_link_local and not subnet.network_address.is_multicast:
                        for key in list(prefixes):
                            if key[0] == subnet:
                                del prefixes[key]
                        prefixes[(subnet, bool(option.L))] = now + option.validlifetime
                elif isinstance(option, ICMPv6NDOptRDNSS):
                    for addr6 in option.dns:
                        ip = IP(addr6)
                        if not (ip.is_link_local or ip.is_multicast or ip.is_unspecified or ip.is_loopback):
                            resolvers[str(ip)] = now + option.lifetime
                option = option.payload
            refresh_ipv6()
            return
        if not ap and ICMPv6ND_NA in packet:
            target = packet[ICMPv6ND_NA].tgt
            if target in backlog:
                remember(target, source)
        if ICMPv6ND_NS not in packet:
            return
        target = packet[ICMPv6ND_NS].tgt
        if target not in (ll, own6):
            if not ap or IP(target) not in prefix:
                return
            if src == '::':
                try:
                    claim(source, target, True, suffix=target)
                    return
                except ValueError:
                    pass
            elif target in nodes or not bus.ask('local', ip=target)['found']:
                return
        dst = 'ff02::1' if src == '::' else src
        msg = IPv6(src=target, dst=dst, hlim=255)/ICMPv6ND_NA(tgt=target, R=int(ap), S=int(src!='::'), O=1)
        emit(b'\x33\x33\x00\x00\x00\x01' if src == '::' else source,
             bytes(msg/ICMPv6NDOptDstLLAddr(lladdr=hw)), b'\x86\xdd')

    def receive(frame):
        if not forwarding and not (len(frame) >= 55 and frame[12:14] == b'\x86\xdd' and frame[20] == 58 and frame[54] in (134, 135, 136)):
            return
        if len(frame) < 34 or frame[6:12] == mac:
            return
        source = frame[6:12]
        typ = frame[12:14]
        if typ == b'\x08\x06' and len(frame) >= 42:
            src, dst = socket.inet_ntoa(frame[28:32]), socket.inet_ntoa(frame[38:42])
            if ap and IP(src) in net and src != own:
                claim(source, src)
            if not ap and src in backlog:
                remember(src, source)
            if frame[20:22] != b'\x00\x01':
                return
            if ap:
                if dst == own or dst in nodes or IP(dst) not in net or not bus.ask('local', ip=dst)['found']:
                    return
            elif dst != own:
                return
            reply = ARP(op=2, hwsrc=hw, psrc=dst, hwdst=source.hex(':'), pdst=src)
            emit(source, bytes(reply), typ)
            return
        if typ == header4 and not ap:
            if frame[:6] == mac and frame[30:34] == local4:
                size = int.from_bytes(frame[16:18], 'big')
                if 20 <= size <= len(frame)-14:
                    bus.write(frame[14:14+size])
            return
        if typ == header4:
            off = 14 + (frame[14] & 15)*4
            if ap and frame[23] == 17 and frame[off:off+4] == b'\x00\x44\x00\x43':
                return dhcp(frame, source)
            src, dst = IP(frame[26:30]), IP(frame[30:34])
            v6, size, network, local = False, int.from_bytes(frame[16:18], 'big'), net, own
        elif typ == b'\x86\xdd' and len(frame) >= 55:
            if ap and frame[20] == 17 and frame[54:58] == b'\x02\x22\x02\x23':
                return dhcp6(frame, source)
            if frame[20] == 58 and frame[54] in (133, 134, 135, 136):
                return neighbor(frame, source)
            src, dst = IP(frame[22:38]), IP(frame[38:54])
            v6, size, network, local = True, 40 + int.from_bytes(frame[18:20], 'big'), prefix, own6
        else:
            return
        group = dst.is_multicast or (not v6 and dst in (net.broadcast_address, IP('255.255.255.255')))
        if group and ap:
            # ARP, DHCP and IPv6 neighbour discovery are handled above.
            if not frame[0] & 1 or frame[20 if v6 else 23] != 17:
                return
        elif frame[:6] != mac or group:
            return
        if not local or not 20 <= size <= len(frame)-14:
            return
        if ap:
            if src not in network or str(dst) == local or str(src) == local:
                return
            if nodes.get(str(src)) != source:
                claim(source, str(src), v6, suffix=str(src))
            token = source.hex()+('6' if v6 else '4')
            if v6 and clients.get(token) != str(src):
                token += str(src)
            expires[token] = clock()+3600
        elif str(dst) != local:
            return
        bus.write(frame[14:14+size])

    def send(data):
        v6 = data[0] >> 4 == 6
        if not v6 and forwarding:
            peer = nodes.get(socket.inet_ntoa(data[16:20]))
            if peer:
                emit(peer, data, header4)
                return
        target = IP(data[24:40] if v6 else data[16:20])
        addr = str(target)
        if not forwarding or (v6 and not own6):
            return
        if ap and target.is_multicast:
            dst = b'\x33\x33'+target.packed[-4:] if v6 else b'\x01\x00\x5e'+(int(target) & 0x7fffff).to_bytes(3, 'big')
            emit(dst, data, b'\x86\xdd' if v6 else b'\x08\x00')
            return
        if ap and not v6 and target in (net.broadcast_address, IP('255.255.255.255')):
            emit(b'\xff'*6, data, b'\x08\x00')
            return
        if not ap and (target not in (prefix if v6 else net) or (v6 and not on_link)):
            addr = routes.get(6) if v6 else cfg['gateway']
        if not addr:
            return
        if addr in nodes:
            emit(nodes[addr], data, b'\x86\xdd' if v6 else b'\x08\x00')
        elif not ap and len(backlog) < 256:
            pending = backlog.setdefault(addr, [])
            if len(pending) < 16:
                pending.append(data)
            if v6:
                tail = IP(addr).packed[-3:]
                group = str(IP(int(IP('ff02::1:ff00:0')) + int.from_bytes(tail, 'big')))
                ns = IPv6(src=own6, dst=group, hlim=255)/ICMPv6ND_NS(tgt=addr)/ICMPv6NDOptSrcLLAddr(lladdr=hw)
                emit(b'\x33\x33\xff'+tail, bytes(ns), b'\x86\xdd')
            else:
                emit(b'\xff'*6, bytes(ARP(op=1, hwsrc=hw, psrc=own, pdst=addr)), b'\x08\x06')

    next_ad = 0
    while True:
        if not ap:
            if bus.forward != forwarding:
                set_forwarding(bus.forward)
            if clock() >= refresh_at:
                refresh_ipv6()
        if proc and proc.poll() is not None:
            raise RuntimeError('hostapd启动失败或已退出')
        if clock() >= next_ad:
            advertise()
            next_ad = clock() + (30 if ap else 5)
            for token, until in list(expires.items()):
                if until < clock():
                    leave(token)
        readable = select.select([link, bus.wake], [], [], .05 if bus.frames.empty() else 0)[0]
        if bus.wake in readable:
            bus.wake.recv(65536)
        if link in readable:
            data, info = link.recvfrom(65536)
            if info[2] != socket.PACKET_OUTGOING:
                with contextlib.suppress(ValueError, KeyError, IndexError, struct.error, queue.Empty):
                    receive(data)
        for _ in range(32):
            try:
                data = bus.frames.get_nowait()
            except queue.Empty:
                break
            send(data)


if __name__ == '__main__':
    def finish(*_):
        raise SystemExit()
    for sig in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
        signal.signal(sig, finish)
    bus = Channel(sys.argv[1])
    background(bus.read)
    try:
        with contextlib.ExitStack() as resources:
            packet_loop(bus, resources)
    except Exception as error:
        bus.write(json.dumps(dict(op='error', reason=str(error))).encode())
        raise
