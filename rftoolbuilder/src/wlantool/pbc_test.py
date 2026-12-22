#!/usr/bin/env python3
"""Standalone WPS PBC enrollee used to inspect M1-M8 behavior.

The script owns the selected managed interface, associates with the strongest
active PBC registrar through nl80211, exchanges EAP-WSC frames without
wpa_supplicant, prints complete protocol diagnostics, and exits at the selected
WPS message.  The default stop point is M8, after decrypting the credential and
before WSC_Done is sent.
"""

import argparse
import datetime
import errno
import fcntl
import hashlib
import hmac
import os
import secrets
import select
import signal
import socket
import struct
import subprocess
import sys
import time
import traceback
import uuid

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import scan


STARTED = time.monotonic()
PROTOCOL_TIMEOUT_SECONDS = 120.0
ETH_P_PAE = 0x888E
PAE_GROUP_ADDRESS = bytes.fromhex("0180c2000003")

EAP_REQUEST = 1
EAP_RESPONSE = 2
EAP_SUCCESS = 3
EAP_FAILURE = 4
EAP_TYPE_IDENTITY = 1
EAP_TYPE_EXPANDED = 254
EAP_VENDOR_WFA = 0x00372A
EAP_VENDOR_TYPE_WSC = 1

WSC_START = 1
WSC_ACK = 2
WSC_NACK = 3
WSC_MSG = 4
WSC_DONE = 5
WSC_FRAG_ACK = 6
WSC_FLAG_MORE_FRAGMENTS = 0x01
WSC_FLAG_LENGTH_FIELD = 0x02

WPS_M1 = 0x04
WPS_M2 = 0x05
WPS_M2D = 0x06
WPS_M3 = 0x07
WPS_M4 = 0x08
WPS_M5 = 0x09
WPS_M6 = 0x0A
WPS_M7 = 0x0B
WPS_M8 = 0x0C

ATTR_AP_CHANNEL = 0x1001
ATTR_ASSOC_STATE = 0x1002
ATTR_AUTH_TYPE = 0x1003
ATTR_AUTH_TYPE_FLAGS = 0x1004
ATTR_AUTHENTICATOR = 0x1005
ATTR_CONFIG_METHODS = 0x1008
ATTR_CONFIG_ERROR = 0x1009
ATTR_CONN_TYPE_FLAGS = 0x100D
ATTR_CREDENTIAL = 0x100E
ATTR_DEVICE_NAME = 0x1011
ATTR_DEVICE_PWD_ID = 0x1012
ATTR_E_HASH1 = 0x1014
ATTR_E_HASH2 = 0x1015
ATTR_E_SNONCE1 = 0x1016
ATTR_E_SNONCE2 = 0x1017
ATTR_ENCR_SETTINGS = 0x1018
ATTR_ENCR_TYPE = 0x100F
ATTR_ENCR_TYPE_FLAGS = 0x1010
ATTR_ENROLLEE_NONCE = 0x101A
ATTR_KEY_WRAP_AUTH = 0x101E
ATTR_MAC_ADDR = 0x1020
ATTR_MANUFACTURER = 0x1021
ATTR_MSG_TYPE = 0x1022
ATTR_MODEL_NAME = 0x1023
ATTR_MODEL_NUMBER = 0x1024
ATTR_NETWORK_INDEX = 0x1026
ATTR_NETWORK_KEY = 0x1027
ATTR_NETWORK_KEY_INDEX = 0x1028
ATTR_OS_VERSION = 0x102D
ATTR_PUBLIC_KEY = 0x1032
ATTR_REGISTRAR_NONCE = 0x1039
ATTR_REQUEST_TYPE = 0x103A
ATTR_RESPONSE_TYPE = 0x103B
ATTR_RF_BANDS = 0x103C
ATTR_R_HASH1 = 0x103D
ATTR_R_HASH2 = 0x103E
ATTR_R_SNONCE1 = 0x103F
ATTR_R_SNONCE2 = 0x1040
ATTR_SELECTED_REGISTRAR = 0x1041
ATTR_SERIAL_NUMBER = 0x1042
ATTR_WPS_STATE = 0x1044
ATTR_SSID = 0x1045
ATTR_UUID_E = 0x1047
ATTR_UUID_R = 0x1048
ATTR_VENDOR_EXT = 0x1049
ATTR_VERSION = 0x104A
ATTR_SELECTED_REGISTRAR_CONFIG_METHODS = 0x1053
ATTR_PRIMARY_DEV_TYPE = 0x1054
ATTR_AP_SETUP_LOCKED = 0x1057

ATTRIBUTE_NAMES = {
    ATTR_AP_CHANNEL: "AP Channel",
    ATTR_ASSOC_STATE: "Association State",
    ATTR_AUTH_TYPE: "Authentication Type",
    ATTR_AUTH_TYPE_FLAGS: "Authentication Type Flags",
    ATTR_AUTHENTICATOR: "Authenticator",
    ATTR_CONFIG_METHODS: "Configuration Methods",
    ATTR_CONFIG_ERROR: "Configuration Error",
    ATTR_CONN_TYPE_FLAGS: "Connection Type Flags",
    ATTR_CREDENTIAL: "Credential",
    ATTR_DEVICE_NAME: "Device Name",
    ATTR_DEVICE_PWD_ID: "Device Password ID",
    ATTR_E_HASH1: "E-Hash1",
    ATTR_E_HASH2: "E-Hash2",
    ATTR_E_SNONCE1: "E-SNonce1",
    ATTR_E_SNONCE2: "E-SNonce2",
    ATTR_ENCR_SETTINGS: "Encrypted Settings",
    ATTR_ENCR_TYPE: "Encryption Type",
    ATTR_ENCR_TYPE_FLAGS: "Encryption Type Flags",
    ATTR_ENROLLEE_NONCE: "Enrollee Nonce",
    ATTR_KEY_WRAP_AUTH: "Key Wrap Authenticator",
    ATTR_MAC_ADDR: "MAC Address",
    ATTR_MANUFACTURER: "Manufacturer",
    ATTR_MSG_TYPE: "Message Type",
    ATTR_MODEL_NAME: "Model Name",
    ATTR_MODEL_NUMBER: "Model Number",
    ATTR_NETWORK_INDEX: "Network Index",
    ATTR_NETWORK_KEY: "Network Key",
    ATTR_NETWORK_KEY_INDEX: "Network Key Index",
    ATTR_OS_VERSION: "OS Version",
    ATTR_PUBLIC_KEY: "Public Key",
    ATTR_REGISTRAR_NONCE: "Registrar Nonce",
    ATTR_REQUEST_TYPE: "Request Type",
    ATTR_RESPONSE_TYPE: "Response Type",
    ATTR_RF_BANDS: "RF Bands",
    ATTR_R_HASH1: "R-Hash1",
    ATTR_R_HASH2: "R-Hash2",
    ATTR_R_SNONCE1: "R-SNonce1",
    ATTR_R_SNONCE2: "R-SNonce2",
    ATTR_SELECTED_REGISTRAR: "Selected Registrar",
    ATTR_SERIAL_NUMBER: "Serial Number",
    ATTR_SSID: "SSID",
    ATTR_UUID_E: "UUID-E",
    ATTR_UUID_R: "UUID-R",
    ATTR_VENDOR_EXT: "Vendor Extension",
    ATTR_VERSION: "Version",
    ATTR_WPS_STATE: "WPS State",
    ATTR_SELECTED_REGISTRAR_CONFIG_METHODS: "Selected Registrar Config Methods",
    ATTR_PRIMARY_DEV_TYPE: "Primary Device Type",
    ATTR_AP_SETUP_LOCKED: "AP Setup Locked",
}

MESSAGE_NAMES = {
    WPS_M1: "M1",
    WPS_M2: "M2",
    WPS_M2D: "M2D",
    WPS_M3: "M3",
    WPS_M4: "M4",
    WPS_M5: "M5",
    WPS_M6: "M6",
    WPS_M7: "M7",
    WPS_M8: "M8",
}

# RFC 3526 group 5, the 1536-bit MODP group required by WPS.
DH_GROUP5_PRIME = int(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1"
    "29024E088A67CC74020BBEA63B139B22514A08798E3404DD"
    "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245"
    "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D"
    "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"
    "83655D23DCA3AD961C62F356208552BB9ED529077096966D"
    "670C354E4ABC9804F1746C08CA237327FFFFFFFFFFFFFFFF",
    16,
)


def log(area, message, **fields):
    now = datetime.datetime.now().astimezone().isoformat(timespec="milliseconds")
    elapsed = (time.monotonic() - STARTED) * 1000.0
    suffix = "".join(" %s=%r" % (name, value) for name, value in fields.items())
    print("%s +%09.3fms [%s] %s%s" % (now, elapsed, area, message, suffix), flush=True)


def log_hex(area, name, value):
    log(area, name, length=len(value), hex=value.hex())


def printable(value):
    try:
        text = value.decode("utf-8")
    except UnicodeDecodeError:
        return None
    if all(character.isprintable() or character in "\r\n\t" for character in text):
        return text
    return None


def tlv(kind, value):
    return struct.pack("!HH", kind, len(value)) + value


def parse_tlvs(data):
    result = []
    offset = 0
    while offset < len(data):
        if offset + 4 > len(data):
            raise ValueError("truncated WPS attribute header at offset %d" % offset)
        kind, length = struct.unpack_from("!HH", data, offset)
        end = offset + 4 + length
        if end > len(data):
            raise ValueError(
                "truncated WPS attribute 0x%04x at offset %d: need %d bytes, have %d"
                % (kind, offset, length, len(data) - offset - 4)
            )
        result.append((kind, data[offset + 4:end], offset, end))
        offset = end
    return result


def first_attr(entries, kind, required=True):
    for current, value, _start, _end in entries:
        if current == kind:
            return value
    if required:
        raise ValueError("missing WPS attribute %s" % ATTRIBUTE_NAMES.get(kind, "0x%04x" % kind))
    return None


def dump_tlvs(area, title, data):
    entries = parse_tlvs(data)
    log(area, title, attributes=len(entries), length=len(data))
    for kind, value, start, end in entries:
        log(
            area,
            "attribute",
            offset=start,
            end=end,
            type="0x%04x" % kind,
            name=ATTRIBUTE_NAMES.get(kind, "unknown"),
            length=len(value),
            hex=value.hex(),
            text=printable(value),
        )
    return entries


def hmac_sha256(key, *parts):
    digest = hmac.new(key, digestmod=hashlib.sha256)
    for part in parts:
        digest.update(part)
    return digest.digest()


def wps_kdf(key, label, length):
    output = bytearray()
    bits = struct.pack("!I", length * 8)
    iteration = 1
    while len(output) < length:
        output.extend(hmac_sha256(key, struct.pack("!I", iteration), label, bits))
        iteration += 1
    return bytes(output[:length])


class WpsEnrollee:
    def __init__(self, mac_address, rf_band):
        self.mac = mac_address
        self.rf_band = rf_band
        self.uuid_e = uuid.uuid4().bytes
        self.nonce_e = secrets.token_bytes(16)
        self.private_key = secrets.randbelow(DH_GROUP5_PRIME - 3) + 2
        self.public_key = pow(2, self.private_key, DH_GROUP5_PRIME).to_bytes(192, "big")
        self.nonce_r = None
        self.public_key_r = None
        self.auth_key = None
        self.key_wrap_key = None
        self.emsk = None
        self.e_snonce1 = secrets.token_bytes(16)
        self.e_snonce2 = secrets.token_bytes(16)
        self.psk1 = None
        self.psk2 = None
        self.r_hash1 = None
        self.r_hash2 = None
        self.last_tx = None
        self.last_rx = None
        self.credentials = []
        log_hex("CRYPTO", "UUID-E", self.uuid_e)
        log_hex("CRYPTO", "Enrollee nonce", self.nonce_e)
        log_hex("CRYPTO", "DH private key", self.private_key.to_bytes(192, "big"))
        log_hex("CRYPTO", "DH public key PKE", self.public_key)
        log_hex("CRYPTO", "E-SNonce1", self.e_snonce1)
        log_hex("CRYPTO", "E-SNonce2", self.e_snonce2)

    @staticmethod
    def wfa_extension():
        return tlv(ATTR_VENDOR_EXT, bytes.fromhex("00372a000120"))

    def build_m1(self):
        primary_device = struct.pack("!H4sH", 1, bytes.fromhex("0050f204"), 1)
        message = b"".join(
            (
                tlv(ATTR_VERSION, b"\x10"),
                tlv(ATTR_MSG_TYPE, bytes((WPS_M1,))),
                tlv(ATTR_UUID_E, self.uuid_e),
                tlv(ATTR_MAC_ADDR, self.mac),
                tlv(ATTR_ENROLLEE_NONCE, self.nonce_e),
                tlv(ATTR_PUBLIC_KEY, self.public_key),
                tlv(ATTR_AUTH_TYPE_FLAGS, struct.pack("!H", 0x003F)),
                tlv(ATTR_ENCR_TYPE_FLAGS, struct.pack("!H", 0x000F)),
                tlv(ATTR_CONN_TYPE_FLAGS, b"\x01"),
                tlv(ATTR_CONFIG_METHODS, struct.pack("!H", 0x0280)),
                tlv(ATTR_WPS_STATE, b"\x01"),
                tlv(ATTR_MANUFACTURER, b"WiFiToolbox"),
                tlv(ATTR_MODEL_NAME, b"PBC Test"),
                tlv(ATTR_MODEL_NUMBER, b"1"),
                tlv(ATTR_SERIAL_NUMBER, self.uuid_e.hex()[:16].encode("ascii")),
                tlv(ATTR_PRIMARY_DEV_TYPE, primary_device),
                tlv(ATTR_DEVICE_NAME, b"WiFiToolbox PBC Test"),
                tlv(ATTR_RF_BANDS, bytes((self.rf_band,))),
                tlv(ATTR_ASSOC_STATE, b"\x00\x00"),
                tlv(ATTR_DEVICE_PWD_ID, b"\x00\x04"),
                tlv(ATTR_CONFIG_ERROR, b"\x00\x00"),
                tlv(ATTR_OS_VERSION, b"\x80\x00\x00\x00"),
                self.wfa_extension(),
            )
        )
        self.last_tx = message
        dump_tlvs("WPS-TX", "M1", message)
        return message

    def derive_keys(self):
        peer_number = int.from_bytes(self.public_key_r, "big")
        if peer_number <= 1 or peer_number >= DH_GROUP5_PRIME - 1:
            raise ValueError("registrar DH public key is outside the valid group-5 range")
        shared = pow(peer_number, self.private_key, DH_GROUP5_PRIME).to_bytes(192, "big")
        dh_key = hashlib.sha256(shared).digest()
        kdk = hmac_sha256(dh_key, self.nonce_e, self.mac, self.nonce_r)
        keys = wps_kdf(kdk, b"Wi-Fi Easy and Secure Key Derivation", 80)
        self.auth_key = keys[:32]
        self.key_wrap_key = keys[32:48]
        self.emsk = keys[48:80]
        pin = b"00000000"
        self.psk1 = hmac_sha256(self.auth_key, pin[:4])[:16]
        self.psk2 = hmac_sha256(self.auth_key, pin[4:])[:16]
        log_hex("CRYPTO", "DH shared secret", shared)
        log_hex("CRYPTO", "DHKey", dh_key)
        log_hex("CRYPTO", "KDK", kdk)
        log_hex("CRYPTO", "AuthKey", self.auth_key)
        log_hex("CRYPTO", "KeyWrapKey", self.key_wrap_key)
        log_hex("CRYPTO", "EMSK", self.emsk)
        log_hex("CRYPTO", "PBC PSK1", self.psk1)
        log_hex("CRYPTO", "PBC PSK2", self.psk2)

    def verify_incoming_authenticator(self, message, name):
        entries = parse_tlvs(message)
        kind, received, start, end = entries[-1]
        if kind != ATTR_AUTHENTICATOR or len(received) != 8 or end != len(message):
            raise ValueError("%s does not end with an 8-byte Authenticator" % name)
        expected = hmac_sha256(self.auth_key, self.last_tx, message[:start])[:8]
        log(
            "CRYPTO",
            "%s Authenticator" % name,
            received=received.hex(),
            expected=expected.hex(),
            valid=hmac.compare_digest(received, expected),
        )
        if not hmac.compare_digest(received, expected):
            raise ValueError("%s Authenticator validation failed" % name)
        self.last_rx = message
        return entries

    def add_outgoing_authenticator(self, partial, name):
        authenticator = hmac_sha256(self.auth_key, self.last_rx, partial)[:8]
        message = partial + tlv(ATTR_AUTHENTICATOR, authenticator)
        log_hex("CRYPTO", "%s Authenticator" % name, authenticator)
        self.last_tx = message
        dump_tlvs("WPS-TX", name, message)
        return message

    def process_m2(self, message):
        entries = dump_tlvs("WPS-RX", "M2", message)
        if first_attr(entries, ATTR_MSG_TYPE) != bytes((WPS_M2,)):
            raise ValueError("expected M2")
        if first_attr(entries, ATTR_ENROLLEE_NONCE) != self.nonce_e:
            raise ValueError("M2 contains a different Enrollee Nonce")
        self.nonce_r = first_attr(entries, ATTR_REGISTRAR_NONCE)
        self.public_key_r = first_attr(entries, ATTR_PUBLIC_KEY)
        if len(self.nonce_r) != 16 or len(self.public_key_r) != 192:
            raise ValueError("M2 contains an invalid registrar nonce or public key length")
        log_hex("CRYPTO", "Registrar nonce", self.nonce_r)
        log_hex("CRYPTO", "DH public key PKR", self.public_key_r)
        self.derive_keys()
        self.verify_incoming_authenticator(message, "M2")

    def build_m3(self):
        e_hash1 = hmac_sha256(
            self.auth_key,
            self.e_snonce1,
            self.psk1,
            self.public_key,
            self.public_key_r,
        )
        e_hash2 = hmac_sha256(
            self.auth_key,
            self.e_snonce2,
            self.psk2,
            self.public_key,
            self.public_key_r,
        )
        log_hex("CRYPTO", "E-Hash1", e_hash1)
        log_hex("CRYPTO", "E-Hash2", e_hash2)
        partial = b"".join(
            (
                tlv(ATTR_VERSION, b"\x10"),
                tlv(ATTR_MSG_TYPE, bytes((WPS_M3,))),
                tlv(ATTR_REGISTRAR_NONCE, self.nonce_r),
                tlv(ATTR_E_HASH1, e_hash1),
                tlv(ATTR_E_HASH2, e_hash2),
                self.wfa_extension(),
            )
        )
        return self.add_outgoing_authenticator(partial, "M3")

    def decrypt_settings(self, encrypted, name):
        if len(encrypted) < 32 or len(encrypted) % 16:
            raise ValueError("%s Encrypted Settings has invalid length %d" % (name, len(encrypted)))
        iv, ciphertext = encrypted[:16], encrypted[16:]
        log_hex("CRYPTO", "%s AES-CBC IV" % name, iv)
        log_hex("CRYPTO", "%s AES-CBC ciphertext" % name, ciphertext)
        decryptor = Cipher(algorithms.AES(self.key_wrap_key), modes.CBC(iv)).decryptor()
        padded = decryptor.update(ciphertext) + decryptor.finalize()
        pad = padded[-1]
        if pad < 1 or pad > 16 or padded[-pad:] != bytes((pad,)) * pad:
            raise ValueError("%s Encrypted Settings has invalid PKCS#7 padding" % name)
        plain = padded[:-pad]
        log_hex("CRYPTO", "%s decrypted settings" % name, plain)
        entries = dump_tlvs("WPS-DECRYPT", name, plain)
        kind, received, start, end = entries[-1]
        if kind != ATTR_KEY_WRAP_AUTH or len(received) != 8 or end != len(plain):
            raise ValueError("%s decrypted settings do not end with KWA" % name)
        expected = hmac_sha256(self.auth_key, plain[:start])[:8]
        log(
            "CRYPTO",
            "%s Key Wrap Authenticator" % name,
            received=received.hex(),
            expected=expected.hex(),
            valid=hmac.compare_digest(received, expected),
        )
        if not hmac.compare_digest(received, expected):
            raise ValueError("%s Key Wrap Authenticator validation failed" % name)
        return entries[:-1]

    def encrypt_settings(self, plain, name):
        kwa = hmac_sha256(self.auth_key, plain)[:8]
        complete = plain + tlv(ATTR_KEY_WRAP_AUTH, kwa)
        pad = 16 - len(complete) % 16
        padded = complete + bytes((pad,)) * pad
        iv = secrets.token_bytes(16)
        encryptor = Cipher(algorithms.AES(self.key_wrap_key), modes.CBC(iv)).encryptor()
        ciphertext = encryptor.update(padded) + encryptor.finalize()
        log_hex("CRYPTO", "%s plaintext settings" % name, complete)
        log_hex("CRYPTO", "%s Key Wrap Authenticator" % name, kwa)
        log_hex("CRYPTO", "%s AES-CBC IV" % name, iv)
        log_hex("CRYPTO", "%s AES-CBC ciphertext" % name, ciphertext)
        return iv + ciphertext

    def process_m4(self, message):
        entries = dump_tlvs("WPS-RX", "M4", message)
        if first_attr(entries, ATTR_ENROLLEE_NONCE) != self.nonce_e:
            raise ValueError("M4 contains a different Enrollee Nonce")
        self.verify_incoming_authenticator(message, "M4")
        self.r_hash1 = first_attr(entries, ATTR_R_HASH1)
        self.r_hash2 = first_attr(entries, ATTR_R_HASH2)
        log_hex("CRYPTO", "R-Hash1", self.r_hash1)
        log_hex("CRYPTO", "R-Hash2", self.r_hash2)
        decrypted = self.decrypt_settings(first_attr(entries, ATTR_ENCR_SETTINGS), "M4")
        r_snonce1 = first_attr(decrypted, ATTR_R_SNONCE1)
        expected = hmac_sha256(
            self.auth_key,
            r_snonce1,
            self.psk1,
            self.public_key_r,
            self.public_key,
        )
        log(
            "CRYPTO",
            "R-Hash1 validation",
            received=self.r_hash1.hex(),
            expected=expected.hex(),
            valid=hmac.compare_digest(self.r_hash1, expected),
        )
        if not hmac.compare_digest(self.r_hash1, expected):
            raise ValueError("R-Hash1 validation failed")

    def build_m5(self):
        encrypted = self.encrypt_settings(tlv(ATTR_E_SNONCE1, self.e_snonce1), "M5")
        partial = b"".join(
            (
                tlv(ATTR_VERSION, b"\x10"),
                tlv(ATTR_MSG_TYPE, bytes((WPS_M5,))),
                tlv(ATTR_REGISTRAR_NONCE, self.nonce_r),
                tlv(ATTR_ENCR_SETTINGS, encrypted),
                self.wfa_extension(),
            )
        )
        return self.add_outgoing_authenticator(partial, "M5")

    def process_m6(self, message):
        entries = dump_tlvs("WPS-RX", "M6", message)
        if first_attr(entries, ATTR_ENROLLEE_NONCE) != self.nonce_e:
            raise ValueError("M6 contains a different Enrollee Nonce")
        self.verify_incoming_authenticator(message, "M6")
        decrypted = self.decrypt_settings(first_attr(entries, ATTR_ENCR_SETTINGS), "M6")
        r_snonce2 = first_attr(decrypted, ATTR_R_SNONCE2)
        expected = hmac_sha256(
            self.auth_key,
            r_snonce2,
            self.psk2,
            self.public_key_r,
            self.public_key,
        )
        log(
            "CRYPTO",
            "R-Hash2 validation",
            received=self.r_hash2.hex(),
            expected=expected.hex(),
            valid=hmac.compare_digest(self.r_hash2, expected),
        )
        if not hmac.compare_digest(self.r_hash2, expected):
            raise ValueError("R-Hash2 validation failed")

    def build_m7(self):
        encrypted = self.encrypt_settings(tlv(ATTR_E_SNONCE2, self.e_snonce2), "M7")
        partial = b"".join(
            (
                tlv(ATTR_VERSION, b"\x10"),
                tlv(ATTR_MSG_TYPE, bytes((WPS_M7,))),
                tlv(ATTR_REGISTRAR_NONCE, self.nonce_r),
                tlv(ATTR_ENCR_SETTINGS, encrypted),
                self.wfa_extension(),
            )
        )
        return self.add_outgoing_authenticator(partial, "M7")

    def process_m8(self, message):
        entries = dump_tlvs("WPS-RX", "M8", message)
        if first_attr(entries, ATTR_ENROLLEE_NONCE) != self.nonce_e:
            raise ValueError("M8 contains a different Enrollee Nonce")
        self.verify_incoming_authenticator(message, "M8")
        decrypted = self.decrypt_settings(first_attr(entries, ATTR_ENCR_SETTINGS), "M8")
        credential_values = [value for kind, value, _start, _end in decrypted if kind == ATTR_CREDENTIAL]
        if not credential_values:
            log("CREDENTIAL", "M8 has no Credential wrapper; treating decrypted settings as one credential")
            credential_values = [b"".join(tlv(kind, value) for kind, value, _start, _end in decrypted)]
        for index, credential in enumerate(credential_values, 1):
            attributes = dump_tlvs("CREDENTIAL", "Credential %d" % index, credential)
            result = {
                "networkIndex": (first_attr(attributes, ATTR_NETWORK_INDEX, False) or b"").hex(),
                "ssid": printable(first_attr(attributes, ATTR_SSID, False) or b""),
                "authType": (first_attr(attributes, ATTR_AUTH_TYPE, False) or b"").hex(),
                "encryptionType": (first_attr(attributes, ATTR_ENCR_TYPE, False) or b"").hex(),
                "networkKeyIndex": (first_attr(attributes, ATTR_NETWORK_KEY_INDEX, False) or b"").hex(),
                "networkKey": printable(first_attr(attributes, ATTR_NETWORK_KEY, False) or b""),
                "networkKeyHex": (first_attr(attributes, ATTR_NETWORK_KEY, False) or b"").hex(),
                "macAddress": (first_attr(attributes, ATTR_MAC_ADDR, False) or b"").hex(":"),
            }
            self.credentials.append(result)
            log("CREDENTIAL", "decoded network configuration", index=index, **result)


class CommandNetlink(scan.Nl80211Scanner):
    def _ensure_interface_up(self):
        pass

    def __enter__(self):
        return self

    def __exit__(self, _error_type, _error, _traceback):
        self.close()

    def command(self, command, attrs=b"", name=""):
        attrs = scan.pack_u32_attr(scan.NL80211_ATTR_IFINDEX, self.ifindex) + attrs
        sequence = self._send(
            self.command_socket,
            self.family_id,
            command,
            scan.NLM_F_REQUEST | scan.NLM_F_ACK,
            attrs,
        )
        log("NL80211", "command sent", command=command, name=name, sequence=sequence, attributes=attrs.hex())
        while True:
            data = self.command_socket.recv(1024 * 1024)
            for kind, flags, current_sequence, payload in scan.iter_netlink_messages(data):
                log(
                    "NL80211",
                    "command response",
                    messageType=kind,
                    flags=flags,
                    sequence=current_sequence,
                    expectedSequence=sequence,
                    payload=payload.hex(),
                )
                if current_sequence != sequence:
                    continue
                if kind == scan.NLMSG_ERROR:
                    scan.Nl80211Scanner._raise_netlink_error(payload)
                    log("NL80211", "command accepted", command=command, name=name)
                    return


def interface_flags(interface, value=None):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as control:
        request = struct.pack("16sH", interface.encode("ascii"), 0) + bytes(22)
        before = struct.unpack_from("H", fcntl.ioctl(control, 0x8913, request), 16)[0]
        if value is not None:
            fcntl.ioctl(
                control,
                0x8914,
                struct.pack("16sH", interface.encode("ascii"), value) + bytes(22),
            )
            log("INTERFACE", "flags changed", interface=interface, before="0x%04x" % before, after="0x%04x" % value)
        return before


def run_command(arguments, check=True):
    started = time.monotonic()
    completed = subprocess.run(arguments, text=True, encoding="utf-8", errors="replace", capture_output=True)
    log(
        "PROCESS",
        "command finished",
        argv=arguments,
        exitCode=completed.returncode,
        elapsedMillis=int((time.monotonic() - started) * 1000),
        stdout=completed.stdout,
        stderr=completed.stderr,
    )
    if check and completed.returncode:
        raise RuntimeError("command failed: %r" % arguments)
    return completed


def interface_mode(interface):
    completed = run_command(["iw", "dev", interface, "info"], check=False)
    for line in completed.stdout.splitlines():
        stripped = line.strip()
        if stripped.startswith("type "):
            return stripped.split(None, 1)[1]
    return None


def process_state(pid):
    try:
        with open("/proc/%d/status" % pid, encoding="utf-8", errors="replace") as source:
            for line in source:
                if line.startswith("State:"):
                    return line.split(":", 1)[1].strip()
    except OSError:
        return None
    return None


def supplicant_processes():
    result = []
    for name in os.listdir("/proc"):
        if not name.isdigit():
            continue
        pid = int(name)
        if pid == os.getpid():
            continue
        try:
            with open("/proc/%s/cmdline" % name, "rb") as source:
                arguments = [value for value in source.read().split(b"\0") if value]
        except OSError:
            continue
        if not arguments:
            continue
        command = b" ".join(arguments).decode("utf-8", errors="replace")
        executable_names = {os.path.basename(os.fsdecode(arguments[0]))}
        try:
            executable_names.add(os.path.basename(os.readlink("/proc/%s/exe" % name)))
        except OSError:
            pass
        if "wpa_supplicant" in executable_names:
            result.append((pid, command, process_state(pid)))
    return result


class InterfaceOwner:
    def __init__(self, interface):
        self.interface = interface
        self.original_flags = None
        self.original_mode = None
        self.paused = []

    def prepare(self):
        self.original_flags = interface_flags(self.interface)
        self.original_mode = interface_mode(self.interface)
        log(
            "INTERFACE",
            "preparing interface",
            interface=self.interface,
            originalFlags="0x%04x" % self.original_flags,
            originalMode=self.original_mode,
            ifindex=socket.if_nametoindex(self.interface),
        )
        for pid, command, state in supplicant_processes():
            if state and state.startswith("T"):
                log("INTERFACE", "supplicant already stopped", pid=pid, state=state, command=command)
                continue
            try:
                os.kill(pid, signal.SIGSTOP)
                self.paused.append(pid)
                log("INTERFACE", "supplicant paused", pid=pid, state=state, command=command)
            except ProcessLookupError:
                log("INTERFACE", "supplicant exited before pause", pid=pid, command=command)
        if self.original_mode != "managed":
            interface_flags(self.interface, self.original_flags & ~1)
            run_command(["iw", "dev", self.interface, "set", "type", "managed"])
        interface_flags(self.interface, interface_flags(self.interface) | 1)
        with CommandNetlink(self.interface) as nl:
            try:
                nl.command(48, scan.pack_attr(54, struct.pack("=H", 3)), "disconnect existing connection")
            except OSError as error:
                if error.errno not in (errno.ENOTCONN, errno.EINVAL, errno.ENOENT, errno.EPERM):
                    raise
                log("NL80211", "disconnect existing connection ignored", errno=error.errno, error=str(error))

    def cleanup(self):
        log("CLEANUP", "interface cleanup begin", interface=self.interface)
        try:
            with CommandNetlink(self.interface) as nl:
                try:
                    nl.command(48, scan.pack_attr(54, struct.pack("=H", 3)), "disconnect test connection")
                except OSError as error:
                    log("CLEANUP", "disconnect result", errno=error.errno, error=str(error))
        except BaseException as error:
            log("CLEANUP", "could not open nl80211 for disconnect", error=repr(error))
        if self.original_mode and self.original_mode != "managed":
            try:
                current = interface_flags(self.interface)
                interface_flags(self.interface, current & ~1)
                run_command(["iw", "dev", self.interface, "set", "type", self.original_mode])
            except BaseException as error:
                log("CLEANUP", "mode restore failed", mode=self.original_mode, error=repr(error))
        if self.original_flags is not None:
            try:
                interface_flags(self.interface, self.original_flags)
            except BaseException as error:
                log("CLEANUP", "flag restore failed", flags=self.original_flags, error=repr(error))
        for pid in self.paused:
            try:
                os.kill(pid, signal.SIGCONT)
                log("CLEANUP", "supplicant resumed", pid=pid)
            except ProcessLookupError:
                log("CLEANUP", "supplicant exited before resume", pid=pid)
        log("CLEANUP", "interface cleanup complete", interface=self.interface)


def parse_scan_target(payload):
    attrs = scan.parse_attrs(payload)
    bssid = scan.first_attr(attrs, scan.NL80211_BSS_BSSID)
    frequency_data = scan.first_attr(attrs, scan.NL80211_BSS_FREQUENCY)
    capability_data = scan.first_attr(attrs, scan.NL80211_BSS_CAPABILITY)
    if bssid is None or len(bssid) != 6 or frequency_data is None:
        return None
    information_elements = []
    for attr_type in (scan.NL80211_BSS_INFORMATION_ELEMENTS, scan.NL80211_BSS_BEACON_IES):
        for blob in attrs.get(attr_type, []):
            information_elements.extend(scan.parse_information_elements(blob))
    ssid = next((value for kind, value in information_elements if kind == scan.WLAN_EID_SSID), b"")
    wps_entries = []
    for kind, value in information_elements:
        if kind == scan.WLAN_EID_VENDOR_SPECIFIC and value.startswith(scan.WPS_VENDOR_TYPE):
            wps_entries.extend(parse_tlvs(value[len(scan.WPS_VENDOR_TYPE):]))
    if not wps_entries:
        return None
    selected = first_attr(wps_entries, ATTR_SELECTED_REGISTRAR, False)
    device_password = first_attr(wps_entries, ATTR_DEVICE_PWD_ID, False)
    methods = first_attr(wps_entries, ATTR_SELECTED_REGISTRAR_CONFIG_METHODS, False)
    signal_data = scan.first_attr(attrs, scan.NL80211_BSS_SIGNAL_MBM)
    signal_mbm = struct.unpack("=i", signal_data)[0] if signal_data and len(signal_data) >= 4 else -10000
    capability = struct.unpack("=H", capability_data)[0] if capability_data and len(capability_data) >= 2 else 0
    return {
        "bssid": bssid,
        "ssid": ssid,
        "frequency": struct.unpack("=I", frequency_data)[0],
        "privacy": bool(capability & scan.WLAN_CAPABILITY_PRIVACY),
        "signalMbm": signal_mbm,
        "selectedRegistrar": bool(selected and selected[0]),
        "devicePasswordId": int.from_bytes(device_password, "big") if device_password else None,
        "selectedMethods": int.from_bytes(methods, "big") if methods else None,
        "uuidR": (first_attr(wps_entries, ATTR_UUID_R, False) or b"").hex(),
    }


def select_pbc_target(interface):
    scanner = scan.Nl80211Scanner(interface)
    try:
        log("SCAN", "active scan begin", interface=interface)
        entries = scanner.scan(
            on_started=lambda: log("SCAN", "kernel accepted scan request"),
            on_update=lambda current: log("SCAN", "intermediate scan update", entries=len(current)),
        )
    finally:
        scanner.close()
    targets = []
    for payload in entries:
        try:
            target = parse_scan_target(payload)
        except BaseException as error:
            log("SCAN", "could not parse one BSS", error=repr(error), payload=payload.hex())
            continue
        if target is None:
            continue
        log(
            "SCAN",
            "WPS access point",
            bssid=target["bssid"].hex(":"),
            ssid=target["ssid"].decode("utf-8", errors="replace"),
            frequency=target["frequency"],
            signalDbm=target["signalMbm"] / 100.0,
            selectedRegistrar=target["selectedRegistrar"],
            devicePasswordId=target["devicePasswordId"],
            selectedMethods=target["selectedMethods"],
            uuidR=target["uuidR"],
            privacy=target["privacy"],
        )
        if target["selectedRegistrar"] and target["devicePasswordId"] == 4:
            targets.append(target)
    if not targets:
        raise RuntimeError("no access point currently advertises an active PBC registrar")
    targets.sort(key=lambda value: value["signalMbm"], reverse=True)
    chosen = targets[0]
    if len(targets) > 1:
        log(
            "SCAN",
            "multiple active PBC BSS entries found; selecting the strongest",
            candidates=[value["bssid"].hex(":") for value in targets],
        )
    log(
        "SCAN",
        "selected PBC target",
        bssid=chosen["bssid"].hex(":"),
        ssid=chosen["ssid"].decode("utf-8", errors="replace"),
        frequency=chosen["frequency"],
        signalDbm=chosen["signalMbm"] / 100.0,
    )
    return chosen


def associate(interface, target):
    request_type = 1
    wps = (
        scan.WPS_VENDOR_TYPE
        + tlv(ATTR_VERSION, b"\x10")
        + tlv(ATTR_REQUEST_TYPE, bytes((request_type,)))
        + bytes.fromhex("1049000600372a000120")
    )
    association_ie = bytes((scan.WLAN_EID_VENDOR_SPECIFIC, len(wps))) + wps
    attrs = scan.pack_attr(6, target["bssid"])
    attrs += scan.pack_u32_attr(38, target["frequency"])
    attrs += scan.pack_attr(52, target["ssid"])
    attrs += scan.pack_u32_attr(53, 0)
    attrs += scan.pack_attr(42, association_ie)
    if target["privacy"]:
        attrs += scan.pack_attr(70, b"")
    with CommandNetlink(interface) as nl:
        nl.command(46, attrs, "associate with active WPS PBC registrar")
    deadline = time.monotonic() + 10.0
    while time.monotonic() < deadline:
        link = run_command(["iw", "dev", interface, "link"], check=False)
        if "connected to " + target["bssid"].hex(":") in link.stdout.lower():
            log("ASSOC", "association confirmed", output=link.stdout)
            return
        time.sleep(0.2)
    raise TimeoutError("nl80211 association did not become connected within 10 seconds")


class EapolTransport:
    def __init__(self, interface, source, destination):
        self.interface = interface
        self.source = source
        self.destination = destination
        self.socket = socket.socket(socket.AF_PACKET, socket.SOCK_RAW, socket.htons(ETH_P_PAE))
        self.socket.bind((interface, 0))
        self.socket.setblocking(False)
        self.responses = {}
        self.fragments = None
        log(
            "EAPOL",
            "packet socket opened",
            interface=interface,
            source=source.hex(":"),
            destination=destination.hex(":"),
            fd=self.socket.fileno(),
        )

    def close(self):
        self.socket.close()
        log("EAPOL", "packet socket closed", interface=self.interface)

    def send_eapol(self, packet_type, payload=b""):
        eapol = struct.pack("!BBH", 1, packet_type, len(payload)) + payload
        frame = self.destination + self.source + struct.pack("!H", ETH_P_PAE) + eapol
        sent = self.socket.send(frame)
        log(
            "EAPOL-TX",
            "frame sent",
            bytes=sent,
            destination=self.destination.hex(":"),
            source=self.source.hex(":"),
            packetType=packet_type,
            eapolLength=len(payload),
            frameHex=frame.hex(),
        )

    def send_start(self):
        self.destination = PAE_GROUP_ADDRESS
        self.send_eapol(1)

    def send_eap(self, code, identifier, body, cache_key=None):
        packet = struct.pack("!BBH", code, identifier, 4 + len(body)) + body
        self.send_eapol(0, packet)
        if cache_key is not None:
            self.responses[cache_key] = packet
        return packet

    def send_identity(self, identifier, request_key):
        identity = b"WFA-SimpleConfig-Enrollee-1-0"
        log("EAP-TX", "Identity Response", identifier=identifier, identity=identity.decode("ascii"))
        return self.send_eap(EAP_RESPONSE, identifier, bytes((EAP_TYPE_IDENTITY,)) + identity, request_key)

    def send_wsc(self, identifier, opcode, payload=b"", flags=0, request_key=None):
        expanded = (
            bytes((EAP_TYPE_EXPANDED,))
            + EAP_VENDOR_WFA.to_bytes(3, "big")
            + EAP_VENDOR_TYPE_WSC.to_bytes(4, "big")
            + bytes((opcode, flags))
            + payload
        )
        log(
            "EAP-TX",
            "EAP-WSC Response",
            identifier=identifier,
            opcode=opcode,
            flags="0x%02x" % flags,
            payloadLength=len(payload),
            payloadHex=payload.hex(),
        )
        return self.send_eap(EAP_RESPONSE, identifier, expanded, request_key)

    def resend(self, packet):
        self.send_eapol(0, packet)
        log("EAP-TX", "cached response retransmitted", eapHex=packet.hex())

    def receive(self, timeout):
        readable, _writable, _exceptional = select.select([self.socket], [], [], timeout)
        if not readable:
            return None
        frame, address = self.socket.recvfrom(65535)
        packet_type = address[2] if len(address) > 2 else None
        if packet_type == getattr(socket, "PACKET_OUTGOING", 4):
            return None
        if len(frame) < 18 or struct.unpack_from("!H", frame, 12)[0] != ETH_P_PAE:
            return None
        destination, source = frame[:6], frame[6:12]
        version, eapol_type, payload_length = struct.unpack_from("!BBH", frame, 14)
        payload = frame[18:18 + payload_length]
        log(
            "EAPOL-RX",
            "frame received",
            interfaceAddress=address,
            destination=destination.hex(":"),
            source=source.hex(":"),
            version=version,
            packetType=eapol_type,
            declaredLength=payload_length,
            actualLength=len(payload),
            frameHex=frame.hex(),
        )
        if source != self.destination and self.destination != PAE_GROUP_ADDRESS:
            log("EAPOL-RX", "frame ignored because source differs from selected AP", selected=self.destination.hex(":"))
            return None
        if eapol_type != 0 or len(payload) < 4:
            return None
        code, identifier, eap_length = struct.unpack_from("!BBH", payload)
        if eap_length < 4 or eap_length > len(payload):
            raise ValueError("invalid EAP length %d in %d-byte EAPOL payload" % (eap_length, len(payload)))
        eap = payload[:eap_length]
        body = eap[4:]
        request_key = hashlib.sha256(eap).digest()
        log(
            "EAP-RX",
            "packet",
            code=code,
            identifier=identifier,
            length=eap_length,
            bodyHex=body.hex(),
        )
        if code == EAP_REQUEST and request_key in self.responses:
            log("EAP-RX", "duplicate request; retransmitting cached response", identifier=identifier)
            self.resend(self.responses[request_key])
            return None
        return code, identifier, body, request_key


def read_mac(interface):
    with open("/sys/class/net/%s/address" % interface, encoding="ascii") as source:
        value = source.read().strip()
    data = bytes.fromhex(value.replace(":", ""))
    if len(data) != 6:
        raise ValueError("interface has an invalid MAC address: %s" % value)
    return data


def expanded_wsc(body):
    if len(body) < 10 or body[0] != EAP_TYPE_EXPANDED:
        raise ValueError("truncated or invalid EAP Expanded body")
    vendor = int.from_bytes(body[1:4], "big")
    vendor_type = int.from_bytes(body[4:8], "big")
    if vendor != EAP_VENDOR_WFA or vendor_type != EAP_VENDOR_TYPE_WSC:
        raise ValueError("unexpected EAP Expanded vendor 0x%06x type %d" % (vendor, vendor_type))
    opcode, flags = body[8], body[9]
    offset = 10
    total = None
    if flags & WSC_FLAG_LENGTH_FIELD:
        if len(body) < 12:
            raise ValueError("EAP-WSC length flag has no length field")
        total = struct.unpack_from("!H", body, 10)[0]
        offset = 12
    payload = body[offset:]
    log(
        "EAP-RX",
        "EAP-WSC Request",
        vendor="0x%06x" % vendor,
        vendorType=vendor_type,
        opcode=opcode,
        flags="0x%02x" % flags,
        messageLength=total,
        fragmentLength=len(payload),
        payloadHex=payload.hex(),
    )
    return opcode, flags, total, payload


def receive_wsc_message(transport, identifier, request_key, opcode, flags, total, payload):
    if flags & WSC_FLAG_MORE_FRAGMENTS:
        if transport.fragments is None:
            if total is None:
                raise ValueError("first EAP-WSC fragment has no total length")
            transport.fragments = {"opcode": opcode, "total": total, "data": bytearray(payload)}
        else:
            if transport.fragments["opcode"] != opcode:
                raise ValueError("EAP-WSC fragment changed opcode")
            transport.fragments["data"].extend(payload)
        log(
            "EAP-RX",
            "fragment retained",
            received=len(transport.fragments["data"]),
            total=transport.fragments["total"],
        )
        transport.send_wsc(identifier, WSC_FRAG_ACK, request_key=request_key)
        return None
    if transport.fragments is not None:
        if transport.fragments["opcode"] != opcode:
            raise ValueError("final EAP-WSC fragment changed opcode")
        transport.fragments["data"].extend(payload)
        complete = bytes(transport.fragments["data"])
        expected = transport.fragments["total"]
        transport.fragments = None
        if len(complete) != expected:
            raise ValueError("reassembled EAP-WSC length %d differs from declared %d" % (len(complete), expected))
        log_hex("EAP-RX", "reassembled EAP-WSC message", complete)
        return complete
    return payload


def run_protocol(interface, target, stop_at):
    own = read_mac(interface)
    transport = EapolTransport(interface, own, target["bssid"])
    try:
        associate(interface, target)
        transport.destination = target["bssid"]
        enrollee = WpsEnrollee(own, 1 if target["frequency"] < 3000 else 2)
        deadline = time.monotonic() + PROTOCOL_TIMEOUT_SECONDS
        last_start = 0.0
        state = "WAIT_IDENTITY"
        while time.monotonic() < deadline:
            now = time.monotonic()
            if state == "WAIT_IDENTITY" and now - last_start >= 3.0:
                transport.send_start()
                transport.destination = target["bssid"]
                last_start = now
            packet = transport.receive(min(1.0, deadline - now))
            if packet is None:
                continue
            code, identifier, body, request_key = packet
            if code == EAP_FAILURE:
                raise RuntimeError("registrar sent EAP-Failure while state=%s" % state)
            if code == EAP_SUCCESS:
                log("EAP-RX", "EAP-Success received", state=state)
                continue
            if code != EAP_REQUEST or not body:
                log("EAP-RX", "packet ignored", state=state, code=code, bodyLength=len(body))
                continue
            if body[0] == EAP_TYPE_IDENTITY:
                transport.send_identity(identifier, request_key)
                state = "WAIT_WSC_START"
                continue
            opcode, flags, total, fragment = expanded_wsc(body)
            message = receive_wsc_message(
                transport,
                identifier,
                request_key,
                opcode,
                flags,
                total,
                fragment,
            )
            if message is None:
                continue
            if opcode == WSC_START:
                if state != "WAIT_WSC_START":
                    raise RuntimeError("WSC_Start received while state=%s" % state)
                m1 = enrollee.build_m1()
                transport.send_wsc(identifier, WSC_MSG, m1, request_key=request_key)
                log("PROTOCOL", "M1 sent", stopAt=stop_at)
                if stop_at == "M1":
                    return enrollee.credentials
                state = "WAIT_M2"
                continue
            if opcode == WSC_NACK:
                dump_tlvs("WPS-RX", "WSC_NACK", message)
                raise RuntimeError("registrar sent WSC_NACK while state=%s" % state)
            if opcode != WSC_MSG:
                raise RuntimeError("unexpected WSC opcode %d while state=%s" % (opcode, state))
            entries = parse_tlvs(message)
            message_type = first_attr(entries, ATTR_MSG_TYPE)
            if len(message_type) != 1:
                raise ValueError("WPS Message Type has invalid length")
            name = MESSAGE_NAMES.get(message_type[0], "0x%02x" % message_type[0])
            log("PROTOCOL", "WPS message received", name=name, state=state, identifier=identifier)
            if name == "M2D":
                dump_tlvs("WPS-RX", "M2D", message)
                raise RuntimeError("registrar deferred the protocol with M2D")
            if state == "WAIT_M2" and name == "M2":
                enrollee.process_m2(message)
                if stop_at == "M2":
                    return enrollee.credentials
                response = enrollee.build_m3()
                transport.send_wsc(identifier, WSC_MSG, response, request_key=request_key)
                log("PROTOCOL", "M3 sent", stopAt=stop_at)
                if stop_at == "M3":
                    return enrollee.credentials
                state = "WAIT_M4"
            elif state == "WAIT_M4" and name == "M4":
                enrollee.process_m4(message)
                if stop_at == "M4":
                    return enrollee.credentials
                response = enrollee.build_m5()
                transport.send_wsc(identifier, WSC_MSG, response, request_key=request_key)
                log("PROTOCOL", "M5 sent", stopAt=stop_at)
                if stop_at == "M5":
                    return enrollee.credentials
                state = "WAIT_M6"
            elif state == "WAIT_M6" and name == "M6":
                enrollee.process_m6(message)
                if stop_at == "M6":
                    return enrollee.credentials
                response = enrollee.build_m7()
                transport.send_wsc(identifier, WSC_MSG, response, request_key=request_key)
                log("PROTOCOL", "M7 sent", stopAt=stop_at)
                if stop_at == "M7":
                    return enrollee.credentials
                state = "WAIT_M8"
            elif state == "WAIT_M8" and name == "M8":
                enrollee.process_m8(message)
                log(
                    "PROTOCOL",
                    "M8 processed; exiting without WSC_Done",
                    stopAt=stop_at,
                    credentialCount=len(enrollee.credentials),
                )
                return enrollee.credentials
            else:
                raise RuntimeError("unexpected %s while state=%s" % (name, state))
        raise TimeoutError("PBC protocol timed out after %.1f seconds while state=%s" % (PROTOCOL_TIMEOUT_SECONDS, state))
    finally:
        transport.close()


def main():
    parser = argparse.ArgumentParser(
        description="Run one standalone WPS PBC enrollee exchange and stop at a selected M1-M8 message.",
    )
    parser.add_argument(
        "-i",
        "--interface",
        default="wlan0",
        help="managed wireless interface (default: wlan0)",
    )
    parser.add_argument(
        "--stop-at",
        choices=("M1", "M2", "M3", "M4", "M5", "M6", "M7", "M8"),
        default="M8",
        help="exit immediately after sending or receiving this WPS message (default: M8)",
    )
    args = parser.parse_args()
    if os.geteuid() != 0:
        parser.error("pbc_test.py requires root")
    log(
        "START",
        "standalone PBC test begin",
        interface=args.interface,
        stopAt=args.stop_at,
        pid=os.getpid(),
        python=sys.version,
    )
    owner = InterfaceOwner(args.interface)
    try:
        owner.prepare()
        target = select_pbc_target(args.interface)
        credentials = run_protocol(args.interface, target, args.stop_at)
        log("RESULT", "test completed", stopAt=args.stop_at, credentials=credentials)
        return 0
    except KeyboardInterrupt:
        log("RESULT", "test interrupted by user")
        return 130
    except BaseException as error:
        log(
            "RESULT",
            "test failed",
            errorType=error.__class__.__name__,
            error=str(error),
            traceback=traceback.format_exc(),
        )
        return 1
    finally:
        owner.cleanup()


if __name__ == "__main__":
    raise SystemExit(main())
