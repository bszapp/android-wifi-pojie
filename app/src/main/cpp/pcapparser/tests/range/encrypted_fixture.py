"""Deterministic, offline-only interoperability vectors. No packet input or network I/O."""
from hashlib import pbkdf2_hmac
from hmac import digest
from pathlib import Path
from struct import pack, unpack

from Crypto.Cipher import AES

COUNT = 4800
RADIOTAP = bytes.fromhex("0000080000000000")
LLC = bytes.fromhex("aaaa03000000")


def lab(number):
    # Two isolated test networks. Fixed nonces are exclusively for reproducible test data.
    legacy = number == 1
    ssid = b"fixture-wpa" if legacy else b"fixture-rsn"
    password = b"sample-one" if legacy else b"sample-two"
    ap = bytes([2, 0, 0, 0, 1, number])
    client = bytes([2, 0, 0, 0, 2, number])
    target = bytes([2, 0, 0, 0, 3, number])
    oui = bytes.fromhex("0050f2" if legacy else "000fac")
    ccmp = oui + b"\4"
    body = b"\1\0" + ccmp + b"\1\0" + ccmp + b"\1\0" + oui + b"\2"
    body = oui + b"\1" + body if legacy else body + bytes(2)
    ie = bytes([221 if legacy else 48, len(body)]) + body
    tags = bytes([0, len(ssid)]) + ssid + ie
    yield b"\x80\0\0\0" + b"\xff"*6 + ap + ap + bytes(10) + pack("<HH", 100, 0x11) + tags
    yield bytes(4) + ap + client + ap + bytes(2) + pack("<HH", 0x11, 10) + tags
    yield b"\x10\0\0\0" + client + ap + ap + bytes(2) + pack("<HHH", 0x11, 0, 0xc001)

    anonce = bytes([number])*32
    snonce = bytes([number+16])*32
    master = pbkdf2_hmac("sha1", password, ssid, 4096, 32)
    context = b"Pairwise key expansion\0" + ap + client + anonce + snonce
    session = b"".join(digest(master, context + bytes([i]), "sha1") for i in range(4))
    for seq, (flags, nonce, extra) in enumerate([
        (0x008a, anonce, b""), (0x010a, snonce, ie),
        (0x01ca if legacy else 0x03ca, anonce, b""),
        (0x030a, bytes(32), b"")
    ]):
        down = seq % 2 == 0
        header = (b"\x08\x02\0\0" + client + ap if down else b"\x08\x01\0\0" + ap + client)
        header += ap + pack("<H", (seq+1)*16)
        content = pack("!BHHQ", 254 if legacy else 2, flags, 16, 1 + seq//2) + nonce
        content += bytes(48) + pack("!H", len(extra)) + extra
        auth = pack("!BBH", 1 if legacy else 2, 3, len(content)) + content
        if seq:
            auth = auth[:81] + digest(session[:16], auth, "sha1")[:16] + auth[97:]
        yield header + LLC + b"\x88\x8e" + auth

    # The UI groups by remote peer within five seconds. Use separate benchmark addresses.
    for index in range(1, COUNT+1):
        msg = (ssid + pack("!H", index)).ljust(1200, b".")
        udp = pack("!HHHH", 10000+index, 9998, len(msg)+8, 0) + msg
        ip = pack("!BBHHHBBH4s4s", 69, 0, len(udp)+20, index, 0, 64, 17, 0,
                  bytes([192, 0, 2, number]), bytes([198, 18, index // 250, index % 250 + 1]))
        total = sum(unpack("!10H", ip))
        while total > 65535:
            total = (total & 65535) + (total >> 16)
        ip = ip[:10] + pack("!H", total ^ 65535) + ip[12:]
        header = bytes.fromhex("08410000") + ap + client + target + pack("<H", (index % 4096)*16)
        pn = index.to_bytes(6, "big")
        cipher = AES.new(session[32:48], AES.MODE_CCM, nonce=b"\0"+client+pn, mac_len=8)
        cipher.update(header[:2]+header[4:22]+bytes(2))
        ciphertext, tag = cipher.encrypt_and_digest(LLC + b"\x08\0" + ip + udp)
        yield header + pn[5:3:-1] + b"\0\x20" + pn[3::-1] + ciphertext + tag


if __name__ == "__main__":
    with Path("encrypted-lab.pcap").open("wb") as out:
        out.write(pack("<IHHIIII", 0xa1b2c3d4, 2, 4, 0, 0, 65535, 127))
        for tick, pair in enumerate(zip(lab(1), lab(2), strict=True)):
            for n, packet in enumerate(pair):
                frame = RADIOTAP + packet
                out.write(pack("<IIII", 1700000000 + tick//1000, tick%1000*1000 + n, len(frame), len(frame)))
                out.write(frame)
