"""CENC decrypt + remux for Amazon Music DASH tracks (Python port of the addon).

Port of the Amazon Music addon's ``src/remux/{mp4,decrypt,remux,index}.ts``
(https://github.com/itsmeadarsh2008/amazon-music-addon, MIT). The decrypted
fragmented MP4 is turned into one of:

* native FLAC (``fLaC`` + the ``dfLa`` metadata blocks + the audio samples),
* Ogg Opus (``OpusHead`` from ``dOps`` + Ogg pages with CRC-32),
* flattened MP4 (keeps the codec sample entry, rebuilds the sample tables),
* raw AC-4 elementary stream (``0xAC40`` sync frame + size per sample),
* raw E-AC-3 / AC-3 elementary stream (concatenated audio samples).
"""

from __future__ import annotations

import math
import struct

AUDIO_SAMPLE_ENTRY_HEADER = 36

TFHD_BASE_DATA_OFFSET = 0x000001
TFHD_SAMPLE_DESC_INDEX = 0x000002
TFHD_DEFAULT_DURATION = 0x000008
TFHD_DEFAULT_SIZE = 0x000010

TRUN_DATA_OFFSET = 0x000001
TRUN_FIRST_SAMPLE_FLAGS = 0x000004
TRUN_SAMPLE_DURATION = 0x000100
TRUN_SAMPLE_SIZE = 0x000200
TRUN_SAMPLE_FLAGS = 0x000400
TRUN_SAMPLE_CTO = 0x000800

SENC_SUBSAMPLES = 0x000002

PROTECTION_BOXES = (b"senc", b"saiz", b"saio")
CODEC_CONFIG_BOXES = (b"mhaC", b"dfLa", b"dOps", b"dec3", b"dac3", b"dac4", b"esds")

FLAC_MAGIC = b"fLaC"
STREAMINFO = 0

OGG_BOS = 0x02
OGG_EOS = 0x04
OGG_SERIAL = 0x0A2D4C00
OGG_CAPTURE = b"OggS"

AC4_SYNCWORD = b"\xac\x40"


class DecryptError(Exception):
    pass


class RemuxError(Exception):
    pass


# ---------------------------------------------------------------------------
# Box walking (mp4.ts)
# ---------------------------------------------------------------------------


class BoxInfo:
    __slots__ = ("type", "start", "content_start", "end")

    def __init__(self, type_: bytes, start: int, content_start: int, end: int):
        self.type = type_
        self.start = start
        self.content_start = content_start
        self.end = end

    def __repr__(self) -> str:  # pragma: no cover - debugging aid
        return f"BoxInfo({self.type!r}, {self.start}, {self.content_start}, {self.end})"


def read_u32(buf, off: int) -> int:
    if off < 0 or off + 4 > len(buf):
        raise struct.error(f"u32 read out of bounds at {off}")
    return struct.unpack_from(">I", buf, off)[0]


def read_i32(buf, off: int) -> int:
    if off < 0 or off + 4 > len(buf):
        raise struct.error(f"i32 read out of bounds at {off}")
    return struct.unpack_from(">i", buf, off)[0]


def read_u16(buf, off: int) -> int:
    if off < 0 or off + 2 > len(buf):
        raise struct.error(f"u16 read out of bounds at {off}")
    return struct.unpack_from(">H", buf, off)[0]


def read_i16(buf, off: int) -> int:
    if off < 0 or off + 2 > len(buf):
        raise struct.error(f"i16 read out of bounds at {off}")
    return struct.unpack_from(">h", buf, off)[0]


def read_u24(buf, off: int) -> int:
    if off < 0 or off + 3 > len(buf):
        raise struct.error(f"u24 read out of bounds at {off}")
    return (buf[off] << 16) | (buf[off + 1] << 8) | buf[off + 2]


def read_u64(buf, off: int) -> int:
    return read_u32(buf, off) * 0x100000000 + read_u32(buf, off + 4)


def write_u32(buf, off: int, value: int) -> None:
    if off < 0 or off + 4 > len(buf):
        raise struct.error(f"u32 write out of bounds at {off}")
    struct.pack_into(">I", buf, off, int(value) & 0xFFFFFFFF)


def write_u64(buf, off: int, value: int) -> None:
    value = int(value)
    write_u32(buf, off, value >> 32)
    write_u32(buf, off + 4, value & 0xFFFFFFFF)


def box_type(buf, off: int) -> bytes:
    if off < 0 or off + 4 > len(buf):
        raise struct.error(f"box type read out of bounds at {off}")
    return bytes(buf[off : off + 4])


def write_box_type(buf, off: int, type_: bytes) -> None:
    if off < 0 or off + 4 > len(buf):
        raise struct.error(f"box type write out of bounds at {off}")
    buf[off : off + 4] = type_


def iter_boxes(buf, start: int, end: int):
    off = start
    while off + 8 <= end:
        size = read_u32(buf, off)
        type_ = box_type(buf, off + 4)
        header = 8
        if size == 1:
            if off + 16 > end:
                break
            size = read_u64(buf, off + 8)
            header = 16
        elif size == 0:
            size = end - off
        if size < header or off + size > end:
            break
        yield BoxInfo(type_, off, off + header, off + size)
        off += size


def find_box(buf, start: int, end: int, target: bytes):
    for info in iter_boxes(buf, start, end):
        if info.type == target:
            return info
    return None


def find_path(buf, start: int, end: int, *path: bytes):
    cur = BoxInfo(b"", start, start, end)
    for target in path:
        found = find_box(buf, cur.content_start, cur.end, target)
        if found is None:
            return None
        cur = found
    return cur


class TfhdInfo:
    __slots__ = ("base_data_offset", "default_duration", "default_size")

    def __init__(self, base_data_offset, default_duration, default_size):
        self.base_data_offset = base_data_offset
        self.default_duration = default_duration
        self.default_size = default_size


def parse_tfhd(buf, content_start: int) -> TfhdInfo:
    flags = read_u24(buf, content_start + 1)
    base_data_offset = None
    default_duration = 0
    default_size = 0
    off = content_start + 8
    if flags & TFHD_BASE_DATA_OFFSET:
        base_data_offset = read_u64(buf, off)
        off += 8
    if flags & TFHD_SAMPLE_DESC_INDEX:
        off += 4
    if flags & TFHD_DEFAULT_DURATION:
        default_duration = read_u32(buf, off)
        off += 4
    if flags & TFHD_DEFAULT_SIZE:
        default_size = read_u32(buf, off)
        off += 4
    return TfhdInfo(base_data_offset, default_duration, default_size)


def parse_trun(buf, content_start: int, default_duration: int, default_size: int):
    flags = read_u24(buf, content_start + 1)
    count = read_u32(buf, content_start + 4)
    off = content_start + 8
    data_offset = None
    if flags & TRUN_DATA_OFFSET:
        data_offset = read_i32(buf, off)
        off += 4
    if flags & TRUN_FIRST_SAMPLE_FLAGS:
        off += 4
    samples = []
    for _ in range(count):
        duration = default_duration
        size = default_size
        if flags & TRUN_SAMPLE_DURATION:
            duration = read_u32(buf, off)
            off += 4
        if flags & TRUN_SAMPLE_SIZE:
            size = read_u32(buf, off)
            off += 4
        if flags & TRUN_SAMPLE_FLAGS:
            off += 4
        if flags & TRUN_SAMPLE_CTO:
            off += 4
        samples.append((size, duration))
    return samples, data_offset


# ---------------------------------------------------------------------------
# CENC decryption (decrypt.ts)
# ---------------------------------------------------------------------------


class TencInfo:
    __slots__ = ("iv_size", "constant_iv")

    def __init__(self, iv_size: int, constant_iv: bytes):
        self.iv_size = iv_size
        self.constant_iv = constant_iv


def _parse_tenc(buf, content_start: int, box_end: int) -> TencInfo:
    c = content_start
    if c + 8 + 16 > box_end:
        raise DecryptError("tenc box truncated")
    is_protected = buf[c + 6]
    iv_size = buf[c + 7]
    constant_iv = b""
    if iv_size == 0 and is_protected:
        off = c + 8 + 16
        if off < box_end:
            civ_size = buf[off]
            constant_iv = bytes(buf[off + 1 : off + 1 + civ_size])
    return TencInfo(iv_size, constant_iv)


def _prepare_moov(buf, moov_content: int, moov_end: int) -> TencInfo:
    stsd = find_path(buf, moov_content, moov_end, b"trak", b"mdia", b"minf", b"stbl", b"stsd")
    if stsd is None:
        raise DecryptError("no moov/trak/mdia/minf/stbl/stsd box")
    iv_size = None
    constant_iv = b""
    for entry in iter_boxes(buf, stsd.content_start + 8, stsd.end):
        child_start = entry.start + AUDIO_SAMPLE_ENTRY_HEADER
        if child_start >= entry.end:
            continue
        sinf = find_box(buf, child_start, entry.end, b"sinf")
        if sinf is None:
            continue
        frma = find_box(buf, sinf.content_start, sinf.end, b"frma")
        if frma is not None:
            buf[entry.start + 4 : entry.start + 8] = bytes(buf[frma.content_start : frma.content_start + 4])
        schm = find_box(buf, sinf.content_start, sinf.end, b"schm")
        if schm is not None:
            scheme = box_type(buf, schm.content_start + 4)
            if scheme != b"cenc":
                raise DecryptError(
                    f"unsupported protection scheme b'{scheme.decode('latin1')}'; only cenc (AES-CTR) is supported"
                )
        tenc = find_path(buf, sinf.content_start, sinf.end, b"schi", b"tenc")
        if tenc is not None:
            parsed = _parse_tenc(buf, tenc.content_start, tenc.end)
            iv_size = parsed.iv_size
            constant_iv = parsed.constant_iv
        write_box_type(buf, sinf.start + 4, b"free")
    if iv_size is None:
        raise DecryptError("no protected sample entry / tenc found in moov")
    return TencInfo(iv_size, constant_iv)


def _parse_senc(buf, content_start: int, box_end: int, iv_size: int):
    flags = read_u24(buf, content_start + 1)
    sample_count = read_u32(buf, content_start + 4)
    off = content_start + 8
    entries = []
    for _ in range(sample_count):
        iv = bytes(buf[off : off + iv_size]) if iv_size else b""
        off += iv_size
        subsamples = []
        if flags & SENC_SUBSAMPLES:
            subsample_count = read_u16(buf, off)
            off += 2
            for _j in range(subsample_count):
                clear = read_u16(buf, off)
                enc = read_u32(buf, off + 2)
                subsamples.append((clear, enc))
                off += 6
        entries.append((iv, subsamples))
    return entries


def _ctr_iv(iv: bytes, constant_iv: bytes) -> bytes:
    source = iv if len(iv) > 0 else constant_iv
    if len(source) == 16:
        return source
    if len(source) < 16:
        return source + b"\x00" * (16 - len(source))
    return source[:16]


def _decrypt_sample(buf, pos: int, size: int, iv16: bytes, subsamples, key: bytes) -> None:
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

    cipher = Cipher(algorithms.AES(key), modes.CTR(iv16)).decryptor()
    if not subsamples:
        data = bytes(buf[pos : pos + size])
        buf[pos : pos + size] = cipher.update(data) + cipher.finalize()
        return
    off = pos
    for clear, enc in subsamples:
        off += clear
        if enc:
            data = bytes(buf[off : off + enc])
            out = cipher.update(data)
            buf[off : off + enc] = out
            off += enc
    cipher.finalize()


def _process_traf(
    buf,
    traf_content: int,
    traf_end: int,
    moof_start: int,
    iv_size: int,
    constant_iv: bytes,
    key: bytes,
) -> None:
    tfhd = find_box(buf, traf_content, traf_end, b"tfhd")
    if tfhd is None:
        return
    tfhd_info = parse_tfhd(buf, tfhd.content_start)
    senc = find_box(buf, traf_content, traf_end, b"senc")
    if senc is None:
        return
    senc_entries = _parse_senc(buf, senc.content_start, senc.end, iv_size)
    if len(senc_entries) == 0:
        return
    base = tfhd_info.base_data_offset if tfhd_info.base_data_offset is not None else moof_start
    sample_index = 0
    for child in iter_boxes(buf, traf_content, traf_end):
        if child.type != b"trun":
            continue
        samples, data_offset = parse_trun(
            buf, child.content_start, tfhd_info.default_duration, tfhd_info.default_size
        )
        pos = base + (data_offset if data_offset is not None else 0)
        for size, _duration in samples:
            entry = senc_entries[sample_index] if sample_index < len(senc_entries) else None
            iv = entry[0] if entry else b""
            subsamples = entry[1] if entry else []
            if iv or constant_iv:
                _decrypt_sample(buf, pos, size, _ctr_iv(iv, constant_iv), subsamples, key)
            pos += size
            sample_index += 1
    for child in iter_boxes(buf, traf_content, traf_end):
        seig_group = (
            child.type in (b"sbgp", b"sgpd")
            and box_type(buf, child.content_start + 4) == b"seig"
        )
        if child.type in PROTECTION_BOXES or seig_group:
            write_box_type(buf, child.start + 4, b"free")


def _hex_key(key: str) -> bytes:
    text = str(key or "").split(":")[-1].strip()
    if len(text) % 2 != 0:
        raise DecryptError(f"odd-length hex key ({len(text)} chars)")
    try:
        return bytes.fromhex(text)
    except ValueError:
        # Node's Buffer.from(hex) stops at the first non-hex byte pair.
        out = bytearray()
        for i in range(0, len(text) - 1, 2):
            try:
                out.append(int(text[i : i + 2], 16))
            except ValueError:
                break
        return bytes(out)


def decrypt_mp4(encrypted: bytes, key: str) -> bytes:
    key_bytes = _hex_key(key)
    buf = bytearray(encrypted)
    end = len(buf)
    moov = find_box(buf, 0, end, b"moov")
    if moov is None:
        raise DecryptError("no moov box found")
    tenc = _prepare_moov(buf, moov.content_start, moov.end)
    fragment_count = 0
    pending_moof = None
    for box in iter_boxes(buf, 0, end):
        if box.type == b"moof":
            pending_moof = box
        elif box.type == b"mdat" and pending_moof is not None:
            for child in iter_boxes(buf, pending_moof.content_start, pending_moof.end):
                if child.type == b"traf":
                    _process_traf(
                        buf,
                        child.content_start,
                        child.end,
                        pending_moof.start,
                        tenc.iv_size,
                        tenc.constant_iv,
                        key_bytes,
                    )
            fragment_count += 1
            pending_moof = None
    if fragment_count == 0:
        raise DecryptError("no moof/mdat fragments found to decrypt")
    return bytes(buf)


# ---------------------------------------------------------------------------
# Sample walking shared by every remux target
# ---------------------------------------------------------------------------


class SampleInfo:
    __slots__ = ("pos", "size", "duration")

    def __init__(self, pos: int, size: int, duration: int):
        self.pos = pos
        self.size = size
        self.duration = duration


def _find_codec_box(buf, moov_content: int, moov_end: int, target: bytes):
    stsd = find_path(buf, moov_content, moov_end, b"trak", b"mdia", b"minf", b"stbl", b"stsd")
    if stsd is None:
        raise RemuxError("no moov/trak/mdia/minf/stbl/stsd box")
    for entry in iter_boxes(buf, stsd.content_start + 8, stsd.end):
        child_start = entry.start + AUDIO_SAMPLE_ENTRY_HEADER
        if child_start >= entry.end:
            continue
        found = find_box(buf, child_start, entry.end, target)
        if found is not None:
            return found
    return None


def _iter_traf_samples(buf, traf_content: int, traf_end: int, moof_start: int):
    tfhd = find_box(buf, traf_content, traf_end, b"tfhd")
    if tfhd is None:
        return
    info = parse_tfhd(buf, tfhd.content_start)
    base = info.base_data_offset if info.base_data_offset is not None else moof_start
    for child in iter_boxes(buf, traf_content, traf_end):
        if child.type != b"trun":
            continue
        samples, data_offset = parse_trun(buf, child.content_start, info.default_duration, info.default_size)
        pos = base + (data_offset if data_offset is not None else 0)
        for size, duration in samples:
            yield SampleInfo(pos, size, duration)
            pos += size


def iter_samples(buf, end: int):
    pending_moof = None
    for info in iter_boxes(buf, 0, end):
        if info.type == b"moof":
            pending_moof = info
        elif info.type == b"mdat" and pending_moof is not None:
            for child in iter_boxes(buf, pending_moof.content_start, pending_moof.end):
                if child.type == b"traf":
                    yield from _iter_traf_samples(buf, child.content_start, child.end, pending_moof.start)
            pending_moof = None


def _require_moov(buf, end: int):
    moov = find_box(buf, 0, end, b"moov")
    if moov is None:
        raise RemuxError("no moov box found")
    return moov


# ---------------------------------------------------------------------------
# FLAC
# ---------------------------------------------------------------------------


def _normalize_metadata(blocks) -> bytes:
    parsed = []
    off = 0
    n = len(blocks)
    while off + 4 <= n:
        type_ = blocks[off] & 0x7F
        length = read_u24(blocks, off + 1)
        parsed.append((type_, bytes(blocks[off + 4 : off + 4 + length])))
        off += 4 + length
    if not parsed or parsed[0][0] != STREAMINFO:
        raise RemuxError("dfLa box missing STREAMINFO")
    out = bytearray()
    for index, (type_, data) in enumerate(parsed):
        last = 0x80 if index == len(parsed) - 1 else 0
        out.append(last | type_)
        out.append((len(data) >> 16) & 0xFF)
        out.append((len(data) >> 8) & 0xFF)
        out.append(len(data) & 0xFF)
        out.extend(data)
    return bytes(out)


def remux_flac(src: bytes) -> bytes:
    buf = src
    end = len(buf)
    moov = _require_moov(buf, end)
    dfla = _find_codec_box(buf, moov.content_start, moov.end, b"dfLa")
    if dfla is None:
        raise RemuxError("no dfLa box found (track is not FLAC)")
    metadata = _normalize_metadata(buf[dfla.content_start + 4 : dfla.end])
    chunks = [FLAC_MAGIC, metadata]
    written = 0
    for sample in iter_samples(buf, end):
        chunks.append(bytes(buf[sample.pos : sample.pos + sample.size]))
        written += 1
    if written == 0:
        raise RemuxError("no audio samples found")
    return b"".join(chunks)


# ---------------------------------------------------------------------------
# Opus / Ogg
# ---------------------------------------------------------------------------


def _u16le(value: int) -> bytes:
    return struct.pack("<H", value & 0xFFFF)


def _u32le(value: int) -> bytes:
    return struct.pack("<I", value & 0xFFFFFFFF)


def _opus_head(dops) -> tuple[bytes, int]:
    if len(dops) < 11:
        raise RemuxError("dOps box too short")
    channels = dops[1]
    preskip = read_u16(dops, 2)
    input_rate = read_u32(dops, 4)
    gain = read_i16(dops, 8)
    mapping_family = dops[10]
    head = (
        b"OpusHead"
        + bytes([1, channels])
        + _u16le(preskip)
        + _u32le(input_rate)
        + _u16le(gain & 0xFFFF)
        + bytes([mapping_family])
    )
    if mapping_family != 0:
        head += bytes(dops[11 : 11 + 2 + channels])
    return head, preskip


def _opus_tags() -> bytes:
    vendor = b"amzdl"
    return b"OpusTags" + _u32le(len(vendor)) + vendor + _u32le(0)


def _build_ogg_crc_table():
    table = []
    for i in range(256):
        r = (i << 24) & 0xFFFFFFFF
        for _ in range(8):
            if r & 0x80000000:
                r = ((r << 1) ^ 0x04C11DB7) & 0xFFFFFFFF
            else:
                r = (r << 1) & 0xFFFFFFFF
        table.append(r)
    return table


_OGG_CRC_TABLE = _build_ogg_crc_table()


def ogg_crc(data: bytes) -> int:
    crc = 0
    for byte in data:
        crc = (((crc << 8) & 0xFFFFFFFF) ^ _OGG_CRC_TABLE[((crc >> 24) ^ byte) & 0xFF]) & 0xFFFFFFFF
    return crc


def _ogg_page(seq: int, granule: int, header_type: int, packets) -> bytes:
    segtable: list[int] = []
    body_len = 0
    for pkt in packets:
        full = len(pkt) // 255
        segtable.extend([255] * full)
        segtable.append(len(pkt) % 255)
        body_len += len(pkt)
    if len(segtable) > 255:
        raise RemuxError("page segment table overflow")
    page = bytearray(27 + len(segtable) + body_len)
    page[0:4] = OGG_CAPTURE
    page[4] = 0
    page[5] = header_type
    struct.pack_into("<q", page, 6, int(granule))
    struct.pack_into("<I", page, 14, OGG_SERIAL)
    struct.pack_into("<I", page, 18, seq & 0xFFFFFFFF)
    struct.pack_into("<I", page, 22, 0)
    page[26] = len(segtable)
    page[27 : 27 + len(segtable)] = bytes(segtable)
    off = 27 + len(segtable)
    for pkt in packets:
        page[off : off + len(pkt)] = pkt
        off += len(pkt)
    struct.pack_into("<I", page, 22, ogg_crc(bytes(page)))
    return bytes(page)


def _write_ogg_opus(head: bytes, preskip: int, samples) -> bytes:
    pages = [_ogg_page(0, 0, OGG_BOS, [head]), _ogg_page(1, 0, 0, [_opus_tags()])]
    seq = 2
    granule = preskip
    page_pkts: list[bytes] = []
    page_segs = 0
    page_granule = granule
    for data, duration in samples:
        nseg = len(data) // 255 + 1
        if page_pkts and page_segs + nseg > 255:
            pages.append(_ogg_page(seq, page_granule, 0, page_pkts))
            seq += 1
            page_pkts = []
            page_segs = 0
        page_pkts.append(data)
        page_segs += nseg
        granule += duration
        page_granule = granule
    pages.append(_ogg_page(seq, page_granule, OGG_EOS, page_pkts))
    return b"".join(pages)


def remux_opus(src: bytes) -> bytes:
    buf = src
    end = len(buf)
    moov = _require_moov(buf, end)
    dops = _find_codec_box(buf, moov.content_start, moov.end, b"dOps")
    if dops is None:
        raise RemuxError("no dOps box found (track is not Opus)")
    head, preskip = _opus_head(buf[dops.content_start : dops.end])
    samples = []
    for sample in iter_samples(buf, end):
        samples.append((bytes(buf[sample.pos : sample.pos + sample.size]), sample.duration))
    if not samples:
        raise RemuxError("no audio samples found")
    return _write_ogg_opus(head, preskip, samples)


# ---------------------------------------------------------------------------
# MP4 flatten
# ---------------------------------------------------------------------------


def _box(type_: bytes, *content: bytes) -> bytes:
    payload = b"".join(content)
    return _u32be(8 + len(payload)) + type_ + payload


def _u16be(value: int) -> bytes:
    return struct.pack(">H", value & 0xFFFF)


def _u24be(value: int) -> bytes:
    return struct.pack(">I", value & 0xFFFFFF)[1:]


def _u32be(value: int) -> bytes:
    return struct.pack(">I", int(value) & 0xFFFFFFFF)


def _full_box(type_: bytes, version: int, flags: int, *content: bytes) -> bytes:
    return _box(
        type_,
        bytes([version, (flags >> 16) & 0xFF, (flags >> 8) & 0xFF, flags & 0xFF]),
        *content,
    )


MP4_FTYP = _box(b"ftyp", b"isom", _u32be(0x200), b"isom", b"iso2", b"mp41")


def _rebuild(buf, content_start: int, end: int, transforms: dict, drop=()) -> bytes:
    chunks = []
    dropped = set(drop)
    for child in iter_boxes(buf, content_start, end):
        if child.type in dropped:
            continue
        replacement = transforms.get(child.type)
        chunks.append(replacement if replacement is not None else bytes(buf[child.start : child.end]))
    return b"".join(chunks)


def _box_timescale(buf, box_start: int) -> int:
    return read_u32(buf, box_start + 20 if buf[box_start + 8] == 0 else box_start + 28)


def _py_round(value: float) -> int:
    floor = math.floor(value)
    diff = value - floor
    if diff > 0.5:
        return floor + 1
    if diff < 0.5:
        return floor
    return floor if floor % 2 == 0 else floor + 1


def _patch_duration(box_bytes, off_v0: int, off_v1: int, duration: int) -> bytes:
    data = bytearray(box_bytes)
    if data[8] == 0:
        write_u32(data, off_v0, duration)
    else:
        write_u64(data, off_v1, duration)
    return bytes(data)


def _build_stts(durations) -> bytes:
    entries = []
    for duration in durations:
        if entries and entries[-1][1] == duration:
            entries[-1][0] += 1
        else:
            entries.append([1, duration])
    chunks = [_u32be(len(entries))]
    for count, delta in entries:
        chunks.append(_u32be(count) + _u32be(delta))
    return _full_box(b"stts", 0, 0, *chunks)


def _build_stsz(sizes) -> bytes:
    chunks = [_u32be(0), _u32be(len(sizes))]
    for size in sizes:
        chunks.append(_u32be(size))
    return _full_box(b"stsz", 0, 0, *chunks)


def _clean_sample_entry(buf, entry_start: int, entry_end: int):
    type_ = box_type(buf, entry_start + 4)
    audio_fields = bytes(buf[entry_start + 8 : entry_start + AUDIO_SAMPLE_ENTRY_HEADER])
    children = []
    has_config = False
    for child in iter_boxes(buf, entry_start + AUDIO_SAMPLE_ENTRY_HEADER, entry_end):
        if child.type == b"free":
            continue
        children.append(bytes(buf[child.start : child.end]))
        if child.type in CODEC_CONFIG_BOXES:
            has_config = True
    return _box(type_, audio_fields, *children), has_config


def _build_stsd(buf, stsd) -> bytes:
    for entry in iter_boxes(buf, stsd.content_start + 8, stsd.end):
        if entry.start + AUDIO_SAMPLE_ENTRY_HEADER >= entry.end:
            continue
        cleaned, has_config = _clean_sample_entry(buf, entry.start, entry.end)
        if has_config:
            return _full_box(b"stsd", 0, 0, _u32be(1), cleaned)
    raise RemuxError("no codec-config sample entry in stsd")


def remux_mp4(src: bytes) -> bytes:
    buf = src
    end = len(buf)
    moov = _require_moov(buf, end)
    mvhd = find_box(buf, moov.content_start, moov.end, b"mvhd")
    trak = find_box(buf, moov.content_start, moov.end, b"trak")
    if mvhd is None or trak is None:
        raise RemuxError("no mvhd/trak in moov")
    mdia = find_box(buf, trak.content_start, trak.end, b"mdia")
    tkhd = find_box(buf, trak.content_start, trak.end, b"tkhd")
    minf = find_box(buf, mdia.content_start, mdia.end, b"minf") if mdia is not None else None
    mdhd = find_box(buf, mdia.content_start, mdia.end, b"mdhd") if mdia is not None else None
    stbl = find_box(buf, minf.content_start, minf.end, b"stbl") if minf is not None else None
    stsd = find_box(buf, stbl.content_start, stbl.end, b"stsd") if stbl is not None else None
    if mdia is None or tkhd is None or minf is None or mdhd is None or stbl is None or stsd is None:
        raise RemuxError("incomplete moov structure for mp4 flatten")
    sizes = []
    durations = []
    for sample in iter_samples(buf, end):
        sizes.append(sample.size)
        durations.append(sample.duration)
    if not sizes:
        raise RemuxError("no audio samples found")
    media_duration = sum(durations)
    movie_timescale = _box_timescale(buf, mvhd.start)
    media_timescale = _box_timescale(buf, mdhd.start)
    movie_duration = (
        _py_round((media_duration * movie_timescale) / media_timescale) if media_timescale else media_duration
    )
    stbl_content = b"".join(
        [
            _build_stsd(buf, stsd),
            _build_stts(durations),
            _full_box(b"stsc", 0, 0, _u32be(1), _u32be(1), _u32be(len(sizes)), _u32be(1)),
            _build_stsz(sizes),
            _full_box(b"stco", 0, 0, _u32be(1), _u32be(0)),
        ]
    )
    new_stbl = _box(b"stbl", stbl_content)
    new_minf = _box(b"minf", _rebuild(buf, minf.content_start, minf.end, {b"stbl": new_stbl}))
    new_mdia = _box(
        b"mdia",
        _rebuild(
            buf,
            mdia.content_start,
            mdia.end,
            {
                b"minf": new_minf,
                b"mdhd": _patch_duration(bytes(buf[mdhd.start : mdhd.end]), 24, 32, media_duration),
            },
        ),
    )
    new_trak = _box(
        b"trak",
        _rebuild(
            buf,
            trak.content_start,
            trak.end,
            {
                b"mdia": new_mdia,
                b"tkhd": _patch_duration(bytes(buf[tkhd.start : tkhd.end]), 28, 36, movie_duration),
            },
        ),
    )
    new_moov = bytearray(
        _box(
            b"moov",
            _rebuild(
                buf,
                moov.content_start,
                moov.end,
                {
                    b"mvhd": _patch_duration(bytes(buf[mvhd.start : mvhd.end]), 24, 32, movie_duration),
                    b"trak": new_trak,
                },
                drop=(b"mvex", b"pssh"),
            ),
        )
    )
    mdat_offset = len(MP4_FTYP) + len(new_moov) + 8
    stco_type_off = new_moov.rfind(b"stco")
    if stco_type_off < 0:
        raise RemuxError("stco box missing from rebuilt moov")
    write_u32(new_moov, stco_type_off + 12, mdat_offset)
    chunks = [MP4_FTYP, bytes(new_moov), _u32be(sum(sizes) + 8), b"mdat"]
    for sample in iter_samples(buf, end):
        chunks.append(bytes(buf[sample.pos : sample.pos + sample.size]))
    return b"".join(chunks)


# ---------------------------------------------------------------------------
# AC-4 and raw elementary streams
# ---------------------------------------------------------------------------


def remux_ac4(src: bytes) -> bytes:
    buf = src
    end = len(buf)
    _require_moov(buf, end)
    chunks = []
    written = 0
    for sample in iter_samples(buf, end):
        chunks.append(AC4_SYNCWORD)
        if sample.size < 0xFFFF:
            chunks.append(_u16be(sample.size))
        else:
            chunks.append(b"\xff\xff" + _u24be(sample.size))
        chunks.append(bytes(buf[sample.pos : sample.pos + sample.size]))
        written += 1
    if written == 0:
        raise RemuxError("no audio samples found")
    return b"".join(chunks)


def extract_raw_samples(src: bytes) -> bytes:
    """Concatenate the audio samples of the decrypted fragments (E-AC-3 / AC-3 ES)."""
    buf = src
    end = len(buf)
    chunks = []
    written = 0
    for sample in iter_samples(buf, end):
        chunks.append(bytes(buf[sample.pos : sample.pos + sample.size]))
        written += 1
    if written == 0:
        raise RemuxError("no audio samples found")
    return b"".join(chunks)


def mp4_info(src: bytes) -> dict:
    """Best-effort (codec, sample_rate, bit_depth, duration_ms) from a decrypted MP4."""
    info = {"codec": None, "sample_rate": None, "bit_depth": None, "duration_ms": None}
    try:
        buf = src
        end = len(buf)
        moov = find_box(buf, 0, end, b"moov")
        if moov is None:
            return info
        trak = find_box(buf, moov.content_start, moov.end, b"trak")
        if trak is None:
            return info
        mdia = find_box(buf, trak.content_start, trak.end, b"mdia")
        mdhd = find_box(buf, mdia.content_start, mdia.end, b"mdhd") if mdia is not None else None
        media_timescale = _box_timescale(buf, mdhd.start) if mdhd is not None else 0
        total_duration = 0
        for sample in iter_samples(buf, end):
            total_duration += sample.duration
        if media_timescale and total_duration:
            info["duration_ms"] = int(round(total_duration * 1000.0 / media_timescale))
        stsd = find_path(buf, moov.content_start, moov.end, b"trak", b"mdia", b"minf", b"stbl", b"stsd")
        if stsd is None:
            return info
        for entry in iter_boxes(buf, stsd.content_start + 8, stsd.end):
            fourcc = box_type(buf, entry.start + 4).decode("latin1").strip()
            if fourcc:
                info["codec"] = fourcc
            break
    except Exception:
        pass
    return info


def decrypt_and_remux(encrypted: bytes, key: str, kind: str) -> bytes:
    decrypted = decrypt_mp4(encrypted, key)
    if kind == "flac":
        return remux_flac(decrypted)
    if kind == "opus":
        return remux_opus(decrypted)
    if kind == "mp4":
        return remux_mp4(decrypted)
    if kind == "ac4":
        return remux_ac4(decrypted)
    if kind == "eac3" or kind == "ac3":
        return extract_raw_samples(decrypted)
    raise RemuxError(f"unknown output kind {kind!r}")
