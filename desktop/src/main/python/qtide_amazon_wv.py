"""Widevine L3 protocol subset used by Qtide's Amazon Music bridge.

A Python port of the Amazon Music addon's Widevine subsystem
(https://github.com/itsmeadarsh2008/amazon-music-addon, MIT): protobuf wire
codecs for the license protocol, the PSSH box / Widevine Cenc Header parser,
AES-CMAC key derivation, the ``.wvd`` device loader and the CDM that turns a
PSSH into a license challenge and back into a content key.

The bundled L3 device blob is embedded below as base64 so no binary asset has
to ship in the repository. It is a community L3 device; see ``docs/SETUP.md``
("Amazon Music" -> device update) for what to do when Google/Amazon revoke it:
replace ``_WVD_B64`` with the base64 of a working v2 ``.wvd`` file.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import os
import struct
import time

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding as asym_padding
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes


class WvError(Exception):
    """Base error for the Widevine subsystem."""


class ProtoError(WvError):
    pass


class PsshError(WvError):
    pass


class CdmError(WvError):
    pass


class DecryptError(WvError):
    pass


# ---------------------------------------------------------------------------
# Byte helpers
# ---------------------------------------------------------------------------

def b64encode(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def b64decode(text: str) -> bytes:
    if isinstance(text, (bytes, bytearray)):
        return bytes(text)
    normalized = str(text).replace("-", "+").replace("_", "/")
    padded = normalized + "=" * ((4 - len(normalized) % 4) % 4)
    try:
        return base64.b64decode(padded)
    except Exception:
        return b""


def b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def from_hex(text: str) -> bytes:
    clean = str(text).strip()
    if len(clean) % 2 != 0:
        raise ValueError(f"odd-length hex string: {text}")
    try:
        return bytes.fromhex(clean)
    except ValueError:
        # Node's Buffer.from(hex) stops at the first non-hex pair.
        out = bytearray()
        for i in range(0, len(clean) - 1, 2):
            pair = clean[i:i + 2]
            try:
                out.append(int(pair, 16))
            except ValueError:
                break
        return bytes(out)


def is_hex(text: str) -> bool:
    return bool(text) and all(c in "0123456789abcdefABCDEF" for c in text)


def to_hex(data: bytes) -> str:
    return bytes(data).hex()


def timing_safe_equal(a: bytes, b: bytes) -> bool:
    return hmac.compare_digest(bytes(a), bytes(b))


# ---------------------------------------------------------------------------
# Minimal protobuf wire format
# ---------------------------------------------------------------------------

WIRE_VARINT = 0
WIRE_FIXED64 = 1
WIRE_LENGTH_DELIMITED = 2
WIRE_FIXED32 = 5


def encode_varint(value) -> bytes:
    v = int(value)
    if v < 0:
        v += 1 << 64
    out = bytearray()
    while v >= 0x80:
        out.append((v & 0x7F) | 0x80)
        v >>= 7
    out.append(v)
    return bytes(out)


class ProtoWriter:
    def __init__(self) -> None:
        self._chunks: list[bytes] = []

    def varint(self, field: int, value) -> "ProtoWriter":
        if isinstance(value, bool):
            value = 1 if value else 0
        self._chunks.append(encode_varint((field << 3) | WIRE_VARINT))
        self._chunks.append(encode_varint(value))
        return self

    def bytes(self, field: int, value: bytes) -> "ProtoWriter":
        value = bytes(value)
        self._chunks.append(encode_varint((field << 3) | WIRE_LENGTH_DELIMITED))
        self._chunks.append(encode_varint(len(value)))
        self._chunks.append(value)
        return self

    def message(self, field: int, writer: "ProtoWriter") -> "ProtoWriter":
        return self.bytes(field, writer.finish())

    def string(self, field: int, value: str) -> "ProtoWriter":
        return self.bytes(field, str(value).encode("utf-8"))

    def raw(self, value: bytes) -> "ProtoWriter":
        self._chunks.append(bytes(value))
        return self

    def finish(self) -> bytes:
        return b"".join(self._chunks)


class ProtoField:
    __slots__ = ("field", "wire", "varint", "bytes")

    def __init__(self, field: int, wire: int, varint=None, data=None) -> None:
        self.field = field
        self.wire = wire
        self.varint = varint
        self.bytes = data


def _read_varint(data: bytes, start: int):
    value = 0
    shift = 0
    off = start
    while True:
        if off >= len(data):
            raise ProtoError("varint overruns message")
        byte = data[off]
        value |= (byte & 0x7F) << shift
        off += 1
        if (byte & 0x80) == 0:
            break
        shift += 7
        if shift > 63:
            raise ProtoError("varint too long")
    return value, off - start


def decode_fields(data: bytes) -> list[ProtoField]:
    data = bytes(data)
    fields: list[ProtoField] = []
    off = 0
    while off < len(data):
        tag, tag_len = _read_varint(data, off)
        off += tag_len
        field = tag >> 3
        wire = tag & 0x7
        if field == 0:
            raise ProtoError("field number 0 is invalid")
        if wire == WIRE_VARINT:
            value, length = _read_varint(data, off)
            off += length
            fields.append(ProtoField(field, wire, varint=value))
        elif wire == WIRE_LENGTH_DELIMITED:
            size, length = _read_varint(data, off)
            off += length
            end = off + size
            if end > len(data):
                raise ProtoError("length-delimited field overruns message")
            fields.append(ProtoField(field, wire, data=data[off:end]))
            off = end
        elif wire == WIRE_FIXED64:
            if off + 8 > len(data):
                raise ProtoError("fixed64 field overruns message")
            fields.append(ProtoField(field, wire, data=data[off:off + 8]))
            off += 8
        elif wire == WIRE_FIXED32:
            if off + 4 > len(data):
                raise ProtoError("fixed32 field overruns message")
            fields.append(ProtoField(field, wire, data=data[off:off + 4]))
            off += 4
        else:
            raise ProtoError(f"unsupported wire type {wire}")
    return fields


def field_varint(fields: list[ProtoField], field: int):
    for f in fields:
        if f.field == field and f.wire == WIRE_VARINT:
            return f.varint
    return None


def field_bytes(fields: list[ProtoField], field: int):
    for f in fields:
        if f.field == field and f.wire == WIRE_LENGTH_DELIMITED:
            return f.bytes
    return None


def field_string(fields: list[ProtoField], field: int):
    raw = field_bytes(fields, field)
    if raw is None:
        return None
    return raw.decode("utf-8", errors="replace")


def field_messages(fields: list[ProtoField], field: int) -> list[bytes]:
    return [f.bytes for f in fields if f.field == field and f.wire == WIRE_LENGTH_DELIMITED]


# ---------------------------------------------------------------------------
# license_protocol.proto enum values
# ---------------------------------------------------------------------------

LICENSE_TYPE = {"STREAMING": 1, "OFFLINE": 2, "AUTOMATIC": 3}
REQUEST_TYPE = {"NEW": 1, "RENEWAL": 2, "RELEASE": 3}
PROTOCOL_VERSION = {"VERSION_2_0": 20, "VERSION_2_1": 21, "VERSION_2_2": 22}
MESSAGE_TYPE = {
    "LICENSE_REQUEST": 1,
    "LICENSE": 2,
    "ERROR_RESPONSE": 3,
    "SERVICE_CERTIFICATE_REQUEST": 4,
    "SERVICE_CERTIFICATE": 5,
    "SUB_LICENSE": 6,
    "CAS_LICENSE_REQUEST": 7,
    "CAS_LICENSE": 8,
    "EXTERNAL_LICENSE_REQUEST": 9,
    "EXTERNAL_LICENSE": 10,
}
SESSION_KEY_TYPE = {"UNDEFINED": 0, "WRAPPED_AES_KEY": 1, "EPHERMERAL_ECC_PUBLIC_KEY": 2}
KEY_TYPE = {
    "SIGNING": 1,
    "CONTENT": 2,
    "KEY_CONTROL": 3,
    "OPERATOR_SESSION": 4,
    "ENTITLEMENT": 5,
    "OEM_CONTENT": 6,
}
PSSH_ALGORITHM = {"UNENCRYPTED": 0, "AESCTR": 1}
TOKEN_TYPE = {
    "KEYBOX": 0,
    "DRM_DEVICE_CERTIFICATE": 1,
    "REMOTE_ATTESTATION_CERTIFICATE": 2,
    "OEM_DEVICE_CERTIFICATE": 3,
}


def _enum_name(values: dict, value: int) -> str:
    for key, number in values.items():
        if number == value:
            return key
    return f"UNKNOWN_{value}"


def key_type_name(value: int) -> str:
    return _enum_name(KEY_TYPE, value)


def message_type_name(value: int) -> str:
    return _enum_name(MESSAGE_TYPE, value)


# ---------------------------------------------------------------------------
# LicenseRequest / SignedMessage / License / WidevinePsshData
# ---------------------------------------------------------------------------

def encode_license_request(
    client_id: bytes,
    pssh_init_data: bytes,
    request_id: bytes,
    key_control_nonce: int,
    license_type: int | None = None,
    request_type: int | None = None,
    request_time: int | None = None,
    protocol_version: int | None = None,
) -> bytes:
    content_id = ProtoWriter().message(
        1,
        ProtoWriter()
        .bytes(1, pssh_init_data)
        .varint(2, LICENSE_TYPE["STREAMING"] if license_type is None else license_type)
        .bytes(3, request_id),
    )
    return (
        ProtoWriter()
        .bytes(1, client_id)
        .message(2, content_id)
        .varint(3, REQUEST_TYPE["NEW"] if request_type is None else request_type)
        .varint(4, int(time.time()) if request_time is None else request_time)
        .varint(6, PROTOCOL_VERSION["VERSION_2_1"] if protocol_version is None else protocol_version)
        .varint(7, key_control_nonce)
        .finish()
    )


def encode_signed_message(
    type=None,
    msg=None,
    signature=None,
    session_key=None,
    remote_attestation=None,
    metric_data=None,
    service_version_info=None,
    session_key_type=None,
    oemcrypto_core_message=None,
) -> bytes:
    writer = ProtoWriter()
    if type is not None:
        writer.varint(1, type)
    if msg is not None:
        writer.bytes(2, msg)
    if signature is not None:
        writer.bytes(3, signature)
    if session_key is not None:
        writer.bytes(4, session_key)
    if remote_attestation is not None:
        writer.bytes(5, remote_attestation)
    for metric in metric_data or []:
        writer.bytes(6, metric)
    if service_version_info is not None:
        writer.bytes(7, service_version_info)
    if session_key_type is not None:
        writer.varint(8, session_key_type)
    if oemcrypto_core_message is not None:
        writer.bytes(9, oemcrypto_core_message)
    return writer.finish()


def decode_signed_message(data: bytes) -> dict:
    fields = decode_fields(data)
    decoded: dict = {
        "msg": field_bytes(fields, 2) or b"",
        "metricData": field_messages(fields, 6),
    }
    value = field_varint(fields, 1)
    if value is not None:
        decoded["type"] = value
    for key, field, is_varint in (
        ("signature", 3, False),
        ("sessionKey", 4, False),
        ("remoteAttestation", 5, False),
        ("serviceVersionInfo", 7, False),
        ("sessionKeyType", 8, True),
        ("oemcryptoCoreMessage", 9, False),
    ):
        if is_varint:
            val = field_varint(fields, field)
            if val is not None:
                decoded[key] = val
        else:
            val = field_bytes(fields, field)
            if val:
                decoded[key] = val
    return decoded


def decode_license(data: bytes) -> dict:
    fields = decode_fields(data)
    license_id = field_messages(fields, 1)
    decoded: dict = {"keys": []}
    if license_id:
        request_id = field_bytes(decode_fields(license_id[0]), 1)
        if request_id:
            decoded["requestId"] = request_id
    for container_bytes in field_messages(fields, 3):
        container = decode_fields(container_bytes)
        key: dict = {}
        for name, field in (("id", 1), ("iv", 2), ("key", 3)):
            val = field_bytes(container, field)
            if val:
                key[name] = val
        type_value = field_varint(container, 4)
        if type_value is not None:
            key["type"] = type_value
        level = field_varint(container, 5)
        if level is not None:
            key["level"] = level
        decoded["keys"].append(key)
    return decoded


def encode_license(request_id=None, keys=None) -> bytes:
    writer = ProtoWriter()
    if request_id is not None:
        writer.message(1, ProtoWriter().bytes(1, request_id))
    for key in keys or []:
        container = ProtoWriter()
        if key.get("id") is not None:
            container.bytes(1, key["id"])
        if key.get("iv") is not None:
            container.bytes(2, key["iv"])
        if key.get("key") is not None:
            container.bytes(3, key["key"])
        if key.get("type") is not None:
            container.varint(4, key["type"])
        if key.get("level") is not None:
            container.varint(5, key["level"])
        writer.message(3, container)
    return writer.finish()


def decode_widevine_pssh_data(data: bytes) -> dict:
    fields = decode_fields(data)
    decoded: dict = {
        "keyIds": field_messages(fields, 2),
        "groupIds": field_messages(fields, 13),
    }
    algorithm = field_varint(fields, 1)
    if algorithm is not None:
        decoded["algorithm"] = algorithm
    provider = field_string(fields, 3)
    if provider is not None:
        decoded["provider"] = provider
    content_id = field_bytes(fields, 4)
    if content_id:
        decoded["contentId"] = content_id
    for name, field in (("protectionScheme", 9), ("psshType", 11), ("keySequence", 12)):
        value = field_varint(fields, field)
        if value is not None:
            decoded[name] = value
    video_feature = field_string(fields, 15)
    if video_feature is not None:
        decoded["videoFeature"] = video_feature
    return decoded


def encode_widevine_pssh_data(algorithm=None, key_ids=None, provider=None, content_id=None, **rest) -> bytes:
    writer = ProtoWriter()
    if algorithm is not None:
        writer.varint(1, algorithm)
    for key_id in key_ids or []:
        writer.bytes(2, key_id)
    if provider is not None:
        writer.string(3, provider)
    if content_id is not None:
        writer.bytes(4, content_id)
    if rest.get("protection_scheme") is not None:
        writer.varint(9, rest["protection_scheme"])
    if rest.get("pssh_type") is not None:
        writer.varint(11, rest["pssh_type"])
    if rest.get("key_sequence") is not None:
        writer.varint(12, rest["key_sequence"])
    for group_id in rest.get("group_ids") or []:
        writer.bytes(13, group_id)
    if rest.get("video_feature") is not None:
        writer.string(15, rest["video_feature"])
    return writer.finish()


def reencode_canonical(data: bytes) -> bytes:
    writer = ProtoWriter()
    for field in decode_fields(data):
        if field.wire == WIRE_VARINT:
            writer.varint(field.field, field.varint)
        elif field.wire == WIRE_LENGTH_DELIMITED:
            writer.bytes(field.field, field.bytes)
        else:
            writer.raw(encode_varint((field.field << 3) | field.wire))
            writer.raw(field.bytes)
    return writer.finish()


def decode_client_identification(data: bytes) -> dict:
    fields = decode_fields(data)
    client_info = []
    for entry in field_messages(fields, 3):
        entry_fields = decode_fields(entry)
        client_info.append({"name": field_string(entry_fields, 1), "value": field_string(entry_fields, 2)})
    decoded: dict = {
        "clientInfo": client_info,
        "deviceCredentials": field_messages(fields, 8),
    }
    type_value = field_varint(fields, 1)
    if type_value is not None:
        decoded["type"] = type_value
    for name, field in (("token", 2), ("clientCapabilities", 6), ("vmpData", 7)):
        value = field_bytes(fields, field)
        if value:
            decoded[name] = value
    return decoded


# ---------------------------------------------------------------------------
# AES helpers + RFC 4493 CMAC
# ---------------------------------------------------------------------------

BLOCK_SIZE = 16
_RB = 0x87


def _check_key(key: bytes) -> None:
    if len(key) not in (16, 24, 32):
        raise ValueError(f"Invalid AES key length {len(key)}, expected 16, 24 or 32 bytes")


def ecb_encrypt_block(key: bytes, block: bytes) -> bytes:
    _check_key(key)
    encryptor = Cipher(algorithms.AES(bytes(key)), modes.ECB()).encryptor()
    return encryptor.update(bytes(block)) + encryptor.finalize()


def aes_cbc_encrypt(key: bytes, iv: bytes, data: bytes) -> bytes:
    _check_key(key)
    encryptor = Cipher(algorithms.AES(bytes(key)), modes.CBC(bytes(iv))).encryptor()
    return encryptor.update(bytes(data)) + encryptor.finalize()


def aes_cbc_decrypt(key: bytes, iv: bytes, data: bytes) -> bytes:
    _check_key(key)
    if len(data) == 0:
        return b""
    decryptor = Cipher(algorithms.AES(bytes(key)), modes.CBC(bytes(iv))).decryptor()
    return decryptor.update(bytes(data)) + decryptor.finalize()


def pkcs7_pad(data: bytes, block_size: int = BLOCK_SIZE) -> bytes:
    pad_length = block_size - (len(data) % block_size)
    return bytes(data) + bytes([pad_length]) * pad_length


def pkcs7_unpad(data: bytes, block_size: int = BLOCK_SIZE) -> bytes:
    if len(data) == 0 or len(data) % block_size != 0:
        raise CdmError("Padding is incorrect.")
    pad_length = data[-1]
    if pad_length == 0 or pad_length > block_size:
        raise CdmError("Padding is incorrect.")
    for byte in data[-pad_length:]:
        if byte != pad_length:
            raise CdmError("Padding is incorrect.")
    return bytes(data[:-pad_length])


def _double_subkey(block: bytes) -> bytes:
    out = bytearray(BLOCK_SIZE)
    carry = 0
    for i in range(BLOCK_SIZE - 1, -1, -1):
        value = block[i]
        out[i] = ((value << 1) | carry) & 0xFF
        carry = value >> 7
    if carry:
        out[BLOCK_SIZE - 1] ^= _RB
    return bytes(out)


def _xor(a: bytes, b: bytes) -> bytes:
    if len(a) != len(b):
        raise ValueError("Cannot XOR blocks of different lengths")
    return bytes(x ^ y for x, y in zip(a, b))


def aes_cmac(key: bytes, data: bytes) -> bytes:
    data = bytes(data)
    k1 = _double_subkey(ecb_encrypt_block(key, bytes(BLOCK_SIZE)))
    k2 = _double_subkey(k1)
    block_count = max(1, (len(data) + BLOCK_SIZE - 1) // BLOCK_SIZE)
    complete = len(data) != 0 and len(data) % BLOCK_SIZE == 0
    last_start = (block_count - 1) * BLOCK_SIZE
    if complete:
        last_block = _xor(data[last_start:], k1)
    else:
        padded = bytearray(BLOCK_SIZE)
        tail = data[last_start:]
        padded[: len(tail)] = tail
        padded[len(tail)] = 0x80
        last_block = _xor(bytes(padded), k2)
    state = bytes(BLOCK_SIZE)
    for i in range(block_count - 1):
        block = data[i * BLOCK_SIZE:(i + 1) * BLOCK_SIZE]
        state = ecb_encrypt_block(key, _xor(state, block))
    return ecb_encrypt_block(key, _xor(state, last_block))


def derive_context(message: bytes):
    key_size = struct.pack(">I", 16 * 8)
    enc_context = b"ENCRYPTION\x00" + bytes(message) + key_size
    key_size = struct.pack(">I", 32 * 8 * 2)
    mac_context = b"AUTHENTICATION\x00" + bytes(message) + key_size
    return enc_context, mac_context


def derive_keys(enc_context: bytes, mac_context: bytes, key: bytes) -> dict:
    def derive(context: bytes, counter: int) -> bytes:
        return aes_cmac(key, bytes([counter]) + context)

    return {
        "encKey": derive(enc_context, 1),
        "macKeyServer": derive(mac_context, 1) + derive(mac_context, 2),
        "macKeyClient": derive(mac_context, 3) + derive(mac_context, 4),
    }


# ---------------------------------------------------------------------------
# PSSH
# ---------------------------------------------------------------------------

WIDEVINE_SYSTEM_ID = "edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
PLAYREADY_SYSTEM_ID = "9a04f079-9840-4286-ab92-e65be0885f95"
_PLAYREADY_HEADER_END = "</WRMHEADER>".encode("utf-16le")


def _uuid_from_bytes(data: bytes) -> str:
    h = to_hex(data)
    return f"{h[0:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:]}"


def _uuid_to_bytes(uuid: str) -> bytes:
    h = str(uuid).replace("-", "")
    if len(h) != 32 or not is_hex(h):
        raise PsshError(f"Invalid System ID {uuid}")
    return from_hex(h)


def _parse_pssh_box(data: bytes):
    if len(data) < 8:
        return None
    size = struct.unpack(">I", data[0:4])[0]
    if size < 8 or size > len(data):
        return None
    if data[4:8] != b"pssh":
        return None
    offset = 8
    if offset + 4 > size:
        return None
    version = data[offset]
    flags = (data[offset + 1] << 16) | (data[offset + 2] << 8) | data[offset + 3]
    offset += 4
    if flags != 0:
        return None
    if offset + 16 > size:
        return None
    system_id = _uuid_from_bytes(data[offset:offset + 16])
    offset += 16
    key_ids = []
    if version == 1:
        if offset + 4 > size:
            return None
        count = struct.unpack(">I", data[offset:offset + 4])[0]
        offset += 4
        if offset + count * 16 > size:
            return None
        for _ in range(count):
            key_ids.append(data[offset:offset + 16])
            offset += 16
    if offset + 4 > size:
        return None
    init_length = struct.unpack(">I", data[offset:offset + 4])[0]
    offset += 4
    if offset + init_length > size:
        return None
    return {
        "version": version,
        "flags": flags,
        "systemId": system_id,
        "keyIds": key_ids,
        "initData": data[offset:offset + init_length],
    }


def _normalize_key_id(key_id: bytes) -> bytes:
    if len(key_id) == 16:
        return key_id
    text = key_id.decode("utf-8", errors="replace")
    if len(key_id) == 32 and is_hex(text):
        return from_hex(text)
    if len(key_id) > 16:
        raise PsshError(f"Key ID is too long to be interpreted as a number ({len(key_id)} bytes)")
    return b"\x00" * (16 - len(key_id)) + key_id


class Pssh:
    WIDEVINE_SYSTEM_ID = WIDEVINE_SYSTEM_ID
    PLAYREADY_SYSTEM_ID = PLAYREADY_SYSTEM_ID

    def __init__(self, data, strict: bool = False) -> None:
        if isinstance(data, str):
            if len(data) == 0:
                raise PsshError("Data must not be empty.")
            raw = b64decode(data)
        else:
            raw = bytes(data)
            if len(raw) == 0:
                raise PsshError("Data must not be empty.")
        box = _parse_pssh_box(raw)
        if box is None:
            is_widevine = False
            try:
                is_widevine = reencode_canonical(raw) == raw
            except Exception:
                is_widevine = False
            if is_widevine:
                box = {"version": 0, "flags": 0, "systemId": WIDEVINE_SYSTEM_ID, "keyIds": [], "initData": raw}
            elif _PLAYREADY_HEADER_END in raw:
                box = {"version": 0, "flags": 0, "systemId": PLAYREADY_SYSTEM_ID, "keyIds": [], "initData": raw}
            elif strict:
                raise PsshError("Could not parse data as a PSSH box nor a WidevinePsshData.")
            else:
                box = {"version": 0, "flags": 0, "systemId": WIDEVINE_SYSTEM_ID, "keyIds": [], "initData": raw}
        self.version = box["version"]
        self.flags = box["flags"]
        self.system_id = box["systemId"]
        self._box_key_ids = box["keyIds"]
        self.init_data = box["initData"]

    @property
    def key_ids(self) -> list[bytes]:
        if self.version == 1 and self._box_key_ids:
            return list(self._box_key_ids)
        if self.system_id == WIDEVINE_SYSTEM_ID:
            try:
                key_ids = decode_widevine_pssh_data(self.init_data)["keyIds"]
            except Exception as error:
                raise PsshError(f"Could not parse the PSSH init data as a WidevineCencHeader, {error}") from error
            return [_normalize_key_id(k) for k in key_ids]
        raise PsshError(f"This PSSH is not supported by the keyIds property, {self.dumps()}")

    def dump(self) -> bytes:
        box_key_ids = self._box_key_ids if self.version == 1 and self._box_key_ids else None
        chunks = [
            bytes([
                1 if box_key_ids else 0,
                (self.flags >> 16) & 0xFF,
                (self.flags >> 8) & 0xFF,
                self.flags & 0xFF,
            ]),
            _uuid_to_bytes(self.system_id),
        ]
        if box_key_ids:
            chunks.append(struct.pack(">I", len(box_key_ids)))
            chunks.extend(box_key_ids)
        chunks.append(struct.pack(">I", len(self.init_data)))
        chunks.append(self.init_data)
        body = b"".join(chunks)
        return struct.pack(">I", 8 + len(body)) + b"pssh" + body

    def dumps(self) -> str:
        return b64encode(self.dump())


# ---------------------------------------------------------------------------
# Device (.wvd)
# ---------------------------------------------------------------------------

DEVICE_CHROME = 1
DEVICE_ANDROID = 2


class WidevineDevice:
    __slots__ = ("type", "security_level", "flags", "private_key", "client_id")

    def __init__(self, type_, security_level, flags, private_key, client_id) -> None:
        self.type = type_
        self.security_level = security_level
        self.flags = flags
        self.private_key = private_key
        self.client_id = client_id


def _read_u16(data: bytes, offset: int) -> int:
    if offset + 2 > len(data):
        raise WvError("WVD data is truncated")
    return (data[offset] << 8) | data[offset + 1]


def _parse_private_key(der: bytes):
    errors = []
    for name in ("pkcs1", "pkcs8"):
        try:
            return serialization.load_der_private_key(der, password=None)
        except Exception as error:  # noqa: BLE001 - both encodings are tried
            errors.append(f"{name}: {error}")
    raise WvError(f"Failed to parse the device Private Key ({'; '.join(errors)})")


def parse_device(data: bytes) -> WidevineDevice:
    data = bytes(data)
    if len(data) < 9:
        raise WvError(f"WVD data is too small to be a device file ({len(data)} bytes)")
    if data[:3] != b"WVD":
        raise WvError("Invalid WVD magic, expected the file to start with 'WVD'")
    version = data[3]
    if version != 2:
        raise WvError(
            f"Unsupported WVD version {version}, only v2 devices can be loaded; "
            "migrate v1 devices with pywidevine's Device.migrate first"
        )
    type_byte = data[4]
    if type_byte not in (DEVICE_CHROME, DEVICE_ANDROID):
        raise WvError(f"Unknown WVD device type {type_byte}, expected 1 (CHROME) or 2 (ANDROID)")
    security_level = data[5]
    flags = data[6]
    offset = 7
    key_length = _read_u16(data, offset)
    offset += 2
    if offset + key_length > len(data):
        raise WvError("WVD private key field is truncated")
    key_der = data[offset:offset + key_length]
    offset += key_length
    client_length = _read_u16(data, offset)
    offset += 2
    if offset + client_length > len(data):
        raise WvError("WVD client ID field is truncated")
    client_id = data[offset:offset + client_length]
    if key_length == 0:
        raise WvError("Private Key is required, the WVD does not contain one or is malformed.")
    if client_length == 0:
        raise WvError("Client ID is required, the WVD does not contain one or is malformed.")
    private_key = _parse_private_key(key_der)
    try:
        decode_client_identification(client_id)
    except Exception as error:
        raise WvError(f"Failed to parse client_id as a ClientIdentification, {error}") from error
    return WidevineDevice(type_byte, security_level, flags, private_key, client_id)


# Community L3 device blob (WVD v2, ANDROID, security level 3), base64.
_WVD_B64 = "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8GM8B/81uRI9QZlTbJ/EIw3rMNEQoEcJazMn8wArPtl9YaZsGvbN6msuqSWYYEGbhrpegvdQaElvm3OxANfKqZJ1EqE9EKDx6Femt9adaGWriVN5b4QApBYiDVAZ2nSIiJAnPfP2bQGXfn4ZhGXrPcIv3yAFEK7vIiYItf8y7B0NS6mAgbPCrrWL0jQYK2ZXM0yuROLl5xbk3OsTPDaTbJkENPdxGP1xYJHknHO0UdlKvejSOFV5oV8cMTtIDwgtXKnVIoMKgLKcVxoWCgxjb21wYW55X25hbWUSBkdvb2dsZRogCgptb2RlbF9uYW1lEhJzZGtfZ3Bob25lNjRfYXJtNjQaHgoRYXJjaGl0ZWN0dXJlX25hbWUSCWFybTY0LXY4YRoVCgtkZXZpY2VfbmFtZRIGZW11NjRhGiIKDHByb2R1Y3RfbmFtZRISc2RrX2dwaG9uZTY0X2FybTY0Gl0KCmJ1aWxkX2luZm8ST2dvb2dsZS9zZGtfZ3Bob25lNjRfYXJtNjQvZW11NjRhOjE2L0JFNEIuMjUxMjEwLjAwNS8xNDU3NDA5NTp1c2VyZGVidWcvZGV2LWtleXMaLgoUd2lkZXZpbmVfY2RtX3ZlcnNpb24SFjE5LjUuMEBCVjFBLjI1MDIyNi4wMDEaJAofb2VtX2NyeXB0b19zZWN1cml0eV9wYXRjaF9sZXZlbBIBMBrvAwocb2VtX2NyeXB0b19idWlsZF9pbmZvcm1hdGlvbhLOA3sKInNvY192ZW5kb3IiOiAiV2lkZXZpbmUiLAoic29jX21vZGVsIjogIlNvZnR3YXJlIiwKInRhX3ZlciI6ICJOL0EiLAoidXNlc19vcGsiOiBmYWxzZSwKInRlZV9vcyI6ICJOL0EiLAoidGVlX29zX3ZlciI6ICJOL0EiLAoiaXNfZGVidWciOiBmYWxzZSwKImdpdF9jb21taXQiOiAiIiwKImJ1aWxkX3RpbWVzdGFtcCI6ICJGZWIgMjUgMjAyNSAwMDoxNDoxOCIsCiJtb2RlIjogIkhBWVNUQUNLX09OTFkiLAoicmlrZXJzIjoge30sCiJoYXlzdGFjayI6IHsic29jX3ZlbmRvciI6IkwzXzMzMDk4Iiwic29jX21vZGVsIjoiQVJNIDY0IGJpdCIsInRhX3ZlciI6IjE4LjEuMCtNYXkgMTQgMjAyNF8xOTowNDo1Ml8iLCJ1c2VzX29wayI6ZmFsc2UsInRlZV9vcyI6Im5vbmUiLCJ0ZWVfb3NfdmVyIjoiMC4wLjAiLCJmb3JtX2ZhY3RvciI6IkwzIiwiaW1wbGVtZW50ZXIiOiJXaWRldmluZSIsImZ1c2VkIjpmYWxzZX0KfTIWCAEQASAAKBIwAEAASABQAVgAYAFwAQ=="

_DEVICE_CACHE: WidevineDevice | None = None


def load_device(path: str | None = None) -> WidevineDevice:
    global _DEVICE_CACHE
    if path:
        try:
            with open(path, "rb") as handle:
                contents = handle.read()
        except OSError as error:
            raise WvError(f"Could not read the Widevine device file at {path}, {error}") from error
        return parse_device(contents)
    if _DEVICE_CACHE is None:
        _DEVICE_CACHE = parse_device(base64.b64decode(_WVD_B64))
    return _DEVICE_CACHE


# ---------------------------------------------------------------------------
# CDM
# ---------------------------------------------------------------------------

MAX_NUM_OF_SESSIONS = 16


def _kid_to_bytes(kid) -> bytes:
    if not kid:
        return b"\x00" * 16
    kid = bytes(kid)
    text = kid.decode("utf-8", errors="replace")
    if text and all("0" <= c <= "9" for c in text):
        value = int(text)
        if value >= (1 << 128):
            raise CdmError("Key ID is not a valid 128-bit value")
        return value.to_bytes(16, "big")
    if len(kid) < 16:
        return kid + b"\x00" * (16 - len(kid))
    if len(kid) > 16:
        raise CdmError(f"Key ID is longer than 16 bytes ({len(kid)})")
    return kid


class Cdm:
    def __init__(self, device: WidevineDevice) -> None:
        self.device = device
        self._sessions: dict[str, dict] = {}

    @classmethod
    def from_device(cls, device: WidevineDevice) -> "Cdm":
        return cls(device)

    def open(self) -> str:
        if len(self._sessions) > MAX_NUM_OF_SESSIONS:
            raise CdmError(f"Too many Sessions open ({MAX_NUM_OF_SESSIONS}).")
        session_id = to_hex(os.urandom(16))
        self._sessions[session_id] = {
            "number": len(self._sessions) + 1,
            "contexts": {},
            "keys": [],
        }
        return session_id

    def close(self, session_id: str) -> None:
        if session_id not in self._sessions:
            raise CdmError(f"Session identifier {session_id} is invalid.")
        del self._sessions[session_id]

    def get_license_challenge(self, session_id: str, pssh, license_type: str = "STREAMING") -> bytes:
        session = self._sessions.get(session_id)
        if session is None:
            raise CdmError(f"Session identifier {session_id} is invalid.")
        if not isinstance(pssh, Pssh):
            raise CdmError("A Pssh must be provided.")
        license_type_value = LICENSE_TYPE.get(license_type)
        if license_type_value is None:
            available = ", ".join(LICENSE_TYPE.keys())
            raise CdmError(f"Invalid license_type value of '{license_type}'. Available values: {available}")

        if self.device.type == DEVICE_ANDROID:
            counter = bytes(4) + struct.pack("<Q", session["number"])
            raw_id = os.urandom(4) + counter
            request_id = to_hex(raw_id).upper().encode("ascii")
        else:
            request_id = os.urandom(16)
        key_control_nonce = (int.from_bytes(os.urandom(4), "big") % (2 ** 31 - 1)) + 1

        request = encode_license_request(
            client_id=self.device.client_id,
            pssh_init_data=pssh.init_data,
            request_id=request_id,
            key_control_nonce=key_control_nonce,
            license_type=license_type_value,
            request_type=REQUEST_TYPE["NEW"],
            request_time=int(time.time()),
            protocol_version=PROTOCOL_VERSION["VERSION_2_1"],
        )
        signature = self.device.private_key.sign(
            request,
            asym_padding.PSS(mgf=asym_padding.MGF1(hashes.SHA1()), salt_length=20),
            hashes.SHA1(),
        )
        signed = encode_signed_message(
            type=MESSAGE_TYPE["LICENSE_REQUEST"],
            msg=request,
            signature=signature,
        )
        enc_context, mac_context = derive_context(request)
        session["contexts"][to_hex(request_id)] = {
            "encContext": enc_context,
            "macContext": mac_context,
            "request": request,
        }
        return signed

    def parse_license(self, session_id: str, license_data) -> None:
        session = self._sessions.get(session_id)
        if session is None:
            raise CdmError(f"Session identifier {session_id} is invalid.")
        if isinstance(license_data, str):
            if len(license_data) == 0:
                raise CdmError("Cannot parse an empty license_message")
            license_bytes = b64decode(license_data)
        else:
            license_bytes = bytes(license_data)
            if len(license_bytes) == 0:
                raise CdmError("Cannot parse an empty license_message")

        try:
            signed = decode_signed_message(license_bytes)
        except Exception as error:
            raise CdmError(f"Could not parse license_message as a SignedMessage, {error}") from error
        try:
            canonical = reencode_canonical(license_bytes)
        except Exception:
            canonical = None
        if canonical != license_bytes:
            raise CdmError("Could not parse license_message as a SignedMessage, it did not round-trip")
        if signed.get("type") != MESSAGE_TYPE["LICENSE"]:
            type_name = "UNDEFINED" if signed.get("type") is None else message_type_name(signed["type"])
            raise CdmError(f"Expecting a LICENSE message, not a '{type_name}' message.")
        try:
            license_message = decode_license(signed["msg"])
        except Exception as error:
            raise CdmError(f"Could not parse the SignedMessage's msg as a License, {error}") from error

        request_id = license_message.get("requestId") or b""
        context = session["contexts"].get(to_hex(request_id))
        if context is None:
            raise CdmError("Cannot parse a license message without first making a license request")
        session_key = signed.get("sessionKey")
        if not session_key:
            raise CdmError("The License's SignedMessage has no session_key to decrypt")
        try:
            aes_key = self.device.private_key.decrypt(
                session_key,
                asym_padding.OAEP(mgf=asym_padding.MGF1(algorithm=hashes.SHA1()), algorithm=hashes.SHA1(), label=None),
            )
        except Exception as error:
            raise CdmError(f"Failed to decrypt the License's session_key with the device RSA key, {error}") from error

        keys = derive_keys(context["encContext"], context["macContext"], aes_key)
        enc_key = keys["encKey"]
        mac_key_server = keys["macKeyServer"]
        computed = hmac.new(
            mac_key_server,
            (signed.get("oemcryptoCoreMessage") or b"") + signed["msg"],
            hashlib.sha256,
        ).digest()
        signature = signed.get("signature")
        if not signature or not timing_safe_equal(computed, signature):
            raise CdmError("Signature Mismatch on License Message, rejecting license")

        session["keys"] = [
            {
                "type": key_type_name(container.get("type") or 0),
                "kid": _kid_to_bytes(container.get("id")),
                "key": pkcs7_unpad(
                    aes_cbc_decrypt(enc_key, container.get("iv") or b"", container.get("key") or b"")
                ),
            }
            for container in license_message["keys"]
        ]
        del session["contexts"][to_hex(request_id)]

    def get_keys(self, session_id: str, type_=None) -> list[dict]:
        session = self._sessions.get(session_id)
        if session is None:
            raise CdmError(f"Session identifier {session_id} is invalid.")
        if isinstance(type_, str):
            if type_ not in KEY_TYPE:
                raise CdmError(f"Could not parse type_ as a KeyType, '{type_}' is not a valid name")
            wanted = KEY_TYPE[type_]
            return [key for key in session["keys"] if key["type"] == key_type_name(wanted)]
        if isinstance(type_, int) and not isinstance(type_, bool):
            if type_ not in KEY_TYPE.values():
                raise CdmError(f"Could not parse type_ as a KeyType, {type_} is not a valid value")
            return [key for key in session["keys"] if key["type"] == key_type_name(type_)]
        return list(session["keys"])


def get_content_key(pssh_text: str, fetch_license) -> str:
    """One-shot license exchange; returns the first content key as ``kid:key`` hex.

    ``fetch_license`` receives the base64 challenge and returns the base64 license.
    """
    pssh = Pssh(pssh_text)
    device = load_device()
    cdm = Cdm.from_device(device)
    session_id = cdm.open()
    try:
        challenge = cdm.get_license_challenge(session_id, pssh)
        license_response = fetch_license(b64encode(challenge))
        if not license_response:
            raise CdmError("Failed to communicate with the license server")
        cdm.parse_license(session_id, license_response)
        keys = cdm.get_keys(session_id)
        content_keys = [key for key in keys if key["type"] == "CONTENT"]
        selected = content_keys if content_keys else keys
        if not selected:
            raise CdmError("The license did not contain any keys")
        first = selected[0]
        return f"{to_hex(first['kid'])}:{to_hex(first['key'])}"
    finally:
        try:
            cdm.close(session_id)
        except CdmError:
            pass
