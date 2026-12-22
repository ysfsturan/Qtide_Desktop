"""Amazon Music media layer: MPD parsing and stream selection, search mapping,
quality negotiation and the stream build pipeline.

Python port of the addon's ``mpd.ts``, ``addon/search.ts``, ``addon/quality.ts``
and ``addon/pipeline.ts`` with the Qtide-specific additions:

* ``prepare`` selects a rendition from the manifest without licensing or
  downloading, so Qtide can report the real codec / container / label on the
  ``/stream`` answer before the cache fill runs.
* ``output_spec(codec, native=True)`` keeps native single files for downloads
  (raw ``.eac3`` / ``.ac3`` elementary streams and ``.ac4`` frames) while
  playback wraps E-AC-3 / AC-4 in an MP4 container the players can seek in.
* Search rows carry ``explicit`` (``parentalControls.hasExplicitLanguage``) so
  Qtide's match ranking sees the explicit flag.
* ``quality_label`` states ``Dolby Atmos · AC-4`` when the selected Atmos
  rendition is AC-4 instead of always claiming E-AC-3 JOC.
"""

from __future__ import annotations

import html
import math
import re
import xml.etree.ElementTree as ET

from qtide_amazon_api import (
    APIError,
    AmazonError,
    HttpError,
    NetworkError,
    error_text,
    http_request,
    js_nullish,
    js_number,
    js_string,
    js_truthy,
    parse_int,
)
from qtide_amazon_remux import decrypt_and_remux
from qtide_amazon_wv import get_content_key

# ---------------------------------------------------------------------------
# MPD (mpd.ts)
# ---------------------------------------------------------------------------

LINEAR_TIER_RANK = {"LD": 0, "SD": 1, "HD": 2, "UHD": 3}
SUB_LEVEL = {"LOW": 0, "MEDIUM": 1, "HIGH": 2}
DEFAULT_QUALITY = "HD"

ATMOS_CODECS = ["ec-3", "ec3", "eac3", "ac-3", "ac3", "ac-4", "ac4"]
RA360_CODECS = ["mha1", "mhm1", "mha", "mhm"]

AUDIO_EXTENSIONS = [".flac", ".opus", ".mp4", ".ac4"]

WIDEVINE_SCHEME = "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"


def _text(value: object) -> str:
    """``String(value ?? "")``."""
    if value is None:
        return ""
    return js_string(value)


def _local(tag: object) -> str:
    if not isinstance(tag, str):
        return ""
    if tag.startswith("{"):
        return tag.split("}", 1)[1]
    return tag


def _children(elem: ET.Element, name: str) -> list[ET.Element]:
    return [child for child in list(elem) if _local(child.tag) == name]


def _child(elem: ET.Element, name: str) -> ET.Element | None:
    for child in list(elem):
        if _local(child.tag) == name:
            return child
    return None


def _descendants(elem: ET.Element, name: str) -> list[ET.Element]:
    return [node for node in elem.iter() if _local(node.tag) == name]


def parse_quality(quality: object) -> dict:
    """``_parse_quality``: ``SPATIAL_ATMOS[_level]``, ``SPATIAL_RA360_L<n>``, or ``<tier>[_level]``."""
    q = _text(quality).upper()
    if q.startswith("SPATIAL_ATMOS"):
        suffix = q[len("SPATIAL_ATMOS"):].lstrip("_")
        return {"kind": "ATMOS", "tier": None, "level": SUB_LEVEL.get(suffix)}
    if q.startswith("SPATIAL_RA360"):
        suffix = q[len("SPATIAL_RA360"):].lstrip("_")
        level = int(suffix[1:]) if re.fullmatch(r"L\d+", suffix) else None
        return {"kind": "RA360", "tier": None, "level": level}
    parts = q.split("_")
    tier = parts[0] if len(parts) > 0 else ""
    sub = parts[1] if len(parts) > 1 else ""
    if tier in LINEAR_TIER_RANK:
        return {"kind": "LINEAR", "tier": tier, "level": SUB_LEVEL.get(sub)}
    return {"kind": None, "tier": None, "level": None}


def is_spatial_quality(quality: object) -> bool:
    kind = parse_quality(quality)["kind"]
    return kind in ("ATMOS", "RA360")


def _is_linear_rep(rep: dict) -> bool:
    return _text(rep.get("track_type")).upper() in LINEAR_TIER_RANK


def spatial_family(rep: dict) -> str | None:
    codec = _text(rep.get("codec")).lower()
    if any(codec.startswith(prefix) for prefix in ATMOS_CODECS):
        return "ATMOS"
    if any(codec.startswith(prefix) for prefix in RA360_CODECS):
        return "RA360"
    return None


def _web_pssh(adaptation: ET.Element) -> str | None:
    """First Widevine ContentProtection without a ``value`` and with a ``cenc:pssh`` child."""
    for cp in _children(adaptation, "ContentProtection"):
        if cp.get("schemeIdUri") != WIDEVINE_SCHEME:
            continue
        if js_truthy(cp.get("value")):
            continue
        pssh_elem = _child(cp, "pssh")
        if pssh_elem is not None and js_truthy(pssh_elem.text):
            return pssh_elem.text.strip()
    return None


def parse_mpd(raw_xml: str) -> list[dict]:
    root = ET.fromstring(raw_xml)
    representations: list[dict] = []

    for adaptation in _descendants(root, "AdaptationSet"):
        track_type: str | None = None
        reference_loudness: str | None = None
        for prop in _children(adaptation, "SupplementalProperty"):
            scheme = prop.get("schemeIdUri")
            if scheme == "amz-music:trackType":
                track_type = prop.get("value")
            elif scheme == "urn:mpeg:mpegB:cicp:ProgramLoudness":
                reference_loudness = prop.get("value")

        adaptation_pssh = _web_pssh(adaptation)

        for rep in _children(adaptation, "Representation"):
            base_url = _child(rep, "BaseURL")
            if base_url is None or not base_url.text:
                continue

            seglist = _child(rep, "SegmentList")
            segments = _children(seglist, "SegmentURL") if seglist is not None else []

            bit_depth: str | None = None
            for sp in _children(rep, "SupplementalProperty"):
                if sp.get("schemeIdUri") == "amz-music:bitDepth":
                    bit_depth = sp.get("value")
                    break

            bandwidth_raw = rep.get("bandwidth")
            bandwidth = int(parse_int(bandwidth_raw if bandwidth_raw is not None else "0", 0))

            representations.append(
                {
                    "id": rep.get("id"),
                    "track_type": track_type,
                    "codec": rep.get("codecs"),
                    "bandwidth": bandwidth,
                    "sample_rate": rep.get("audioSamplingRate"),
                    "bit_depth": bit_depth,
                    "base_url": html.unescape(base_url.text.strip()),
                    "first_segment_range": segments[0].get("mediaRange") if segments else None,
                    "pssh": adaptation_pssh,
                    "reference_loudness": reference_loudness,
                }
            )

    return representations


def _compare_rank(a: tuple[int, int], b: tuple[int, int]) -> int:
    if a[0] != b[0]:
        return a[0] - b[0]
    return a[1] - b[1]


def select_linear(representations: list[dict], ceiling_tier: str, ceiling_level: int | None) -> dict | None:
    """``_select_linear``: best representation at or below the requested tier/step."""
    linear = [rep for rep in representations if _is_linear_rep(rep)]
    if not linear:
        return None

    # Rank within a tier is by ascending bandwidth (stable, first wins a tie).
    steps: dict[int, int] = {}
    tiers: list[str] = []
    for rep in linear:
        tier = _text(rep.get("track_type")).upper()
        if tier not in tiers:
            tiers.append(tier)
    for tier in tiers:
        same = sorted(
            (rep for rep in linear if _text(rep.get("track_type")).upper() == tier),
            key=lambda rep: rep.get("bandwidth", 0),
        )
        for index, rep in enumerate(same):
            steps[id(rep)] = index

    def gradio(rep: dict) -> tuple[int, int]:
        return (LINEAR_TIER_RANK[_text(rep.get("track_type")).upper()], steps[id(rep)])

    ceiling_tr = LINEAR_TIER_RANK.get(ceiling_tier)
    if ceiling_tr is None:
        return None
    ceiling_step = 99 if ceiling_level is None else ceiling_level
    eligible = [
        rep
        for rep in linear
        if gradio(rep)[0] < ceiling_tr or (gradio(rep)[0] == ceiling_tr and gradio(rep)[1] <= ceiling_step)
    ]
    pool = eligible if eligible else linear
    best = pool[0]
    for rep in pool[1:]:
        if _compare_rank(gradio(rep), gradio(best)) > 0:
            best = rep
    return best


def select_spatial(representations: list[dict], family: str, level: int | None) -> dict | None:
    all_candidates = [rep for rep in representations if spatial_family(rep) == family]
    # Amazon can offer Atmos as either AC-4 or E-AC-3 JOC. Prefer AC-4 when
    # present; bandwidth/level ordering is only meaningful within that codec
    # preference, with the other Atmos codec retained as a fallback.
    ac4_candidates = (
        [rep for rep in all_candidates if re.match(r"^ac-?4", _text(rep.get("codec")), re.I)]
        if family == "ATMOS"
        else []
    )
    candidates = sorted(
        ac4_candidates if ac4_candidates else all_candidates,
        key=lambda rep: rep.get("bandwidth", 0),
    )
    if not candidates:
        return None
    if level is None:
        return candidates[-1]
    return candidates[min(level, len(candidates) - 1)]


def select_representation(track_asin: str, representations: list[dict], quality: object) -> dict | None:
    """``select_representation``."""
    if not representations:
        return None

    parsed = parse_quality(quality)
    kind, tier, level = parsed["kind"], parsed["tier"], parsed["level"]
    if kind is None:
        kind = "LINEAR"
        tier = DEFAULT_QUALITY
        level = None

    if kind == "LINEAR":
        rep = select_linear(representations, tier, level)
    else:
        rep = select_spatial(representations, kind, level)
        if rep is None:
            rep = select_linear(representations, "UHD", None)

    if rep is None:
        return None
    return {"track_asin": track_asin, "mpd_representation": rep, "quality": _text(quality)}


# Native vs playback output specs. Playback keeps E-AC-3 / AC-4 / 360RA inside
# an MP4 container (Media3 needs an indexable container to seek); native
# downloads are the codec's own single file.
_SPEC_FLAC = {"kind": "flac", "extension": ".flac", "container": "flac", "mime": "audio/flac"}
_SPEC_OPUS = {"kind": "opus", "extension": ".opus", "container": "ogg", "mime": "audio/ogg"}
_SPEC_MP4 = {"kind": "mp4", "extension": ".m4a", "container": "mp4", "mime": "audio/mp4"}
_SPEC_AC4 = {"kind": "ac4", "extension": ".ac4", "container": "ac4", "mime": "audio/ac4"}
_SPEC_EAC3 = {"kind": "eac3", "extension": ".eac3", "container": "eac3", "mime": "audio/eac3"}
_SPEC_AC3 = {"kind": "ac3", "extension": ".ac3", "container": "ac3", "mime": "audio/ac3"}


def output_spec(codec: object, native: bool = False) -> dict:
    """Container + decrypted-output kind for a codec spelling.

    ``native=False`` is the playback answer; ``native=True`` is the single-file
    download answer (raw ``.eac3``/``.ac3``/``.ac4`` instead of an MP4 wrapper).
    """
    c = _text(codec).lower()
    if c.startswith("opus"):
        return dict(_SPEC_OPUS)
    if c.startswith("flac"):
        return dict(_SPEC_FLAC)
    if any(c.startswith(prefix) for prefix in ("ac-4", "ac4")):
        return dict(_SPEC_AC4 if native else _SPEC_MP4)
    if any(c.startswith(prefix) for prefix in ("ec-3", "ec3", "eac3")):
        return dict(_SPEC_EAC3 if native else _SPEC_MP4)
    if any(c.startswith(prefix) for prefix in ("ac-3", "ac3")):
        return dict(_SPEC_AC3 if native else _SPEC_MP4)
    if any(c.startswith(prefix) for prefix in ("mha", "mhm")):
        return dict(_SPEC_MP4)
    return dict(_SPEC_FLAC)


def fetch_manifest_xml(session, track_asin: str, force3d: bool = False) -> str:
    """One track's raw manifest (``force_3d`` when spatial is wanted)."""
    region = session.credentials.get("account_region")
    if not region:
        raise AmazonError("account region is not set")
    responses = session.get_tracks_manifest_chunk([track_asin], region, force3d or None)
    if not responses:
        raise AmazonError(f"no manifest returned for {track_asin}")
    first = responses[0] if isinstance(responses[0], dict) else {}
    value = first.get("manifest")
    return "" if value is None else str(value)


def fetch_representations(session, track_asin: str, quality: object = None) -> list[dict]:
    """``fetch_representations``."""
    manifest_xml = fetch_manifest_xml(session, track_asin, is_spatial_quality(quality))
    return parse_mpd(manifest_xml)


def find_representation(session, track_asin: str, quality: object = None) -> dict | None:
    reps = fetch_representations(session, track_asin, quality)
    return select_representation(track_asin, reps, quality)


# ---------------------------------------------------------------------------
# Quality negotiation (addon/quality.ts)
# ---------------------------------------------------------------------------

TIERS = ("lossless", "high", "low")
AMAZON_TIER = {"lossless": "UHD", "high": "SD", "low": "LD"}

_ATMOS_ON = ("1", "true", "on", "yes", "always", "strict")
_ATMOS_OFF = ("0", "false", "off", "no", "none", "never", "stereo")


def is_tier(value: object) -> bool:
    return isinstance(value, str) and value.lower() in TIERS


def normalize_tier(value: object, fallback: str = "lossless") -> str:
    norm = _text(value).strip().lower()
    if norm in TIERS:
        return norm
    # BitChord sends its own tier names when the manifest lists no options; they
    # are the same words in uppercase, so lowercasing alone is not enough.
    if norm in ("best", "max", "hires", "hi-res"):
        return "lossless"
    return fallback


def normalize_atmos(value: object, fallback: str = "off") -> str:
    norm = _text(value).strip().lower()
    if norm == "auto":
        return "auto"
    if norm in _ATMOS_ON:
        return "on"
    if norm in _ATMOS_OFF:
        return "off"
    return fallback


def wants_spatial(mode: str) -> bool:
    return mode != "off"


def strict_spatial(mode: str) -> bool:
    return mode == "on"


def amazon_quality(tier: str, atmos: str = "off") -> str:
    return "SPATIAL_ATMOS" if wants_spatial(atmos) else AMAZON_TIER[tier]


def amazon_linear_quality(tier: str) -> str:
    return AMAZON_TIER[tier]


def search_labels(tier: str) -> dict:
    if tier == "lossless":
        return {"format": "flac", "audioQuality": "LOSSLESS"}
    return {"audioQuality": "HIGH" if tier == "high" else "LOW"}


# ---------------------------------------------------------------------------
# Search mapping (addon/search.ts)
# ---------------------------------------------------------------------------

MS_THRESHOLD = 5000

_FLOAT_PREFIX = re.compile(r"[ \t\n\r\f\v\u00a0\ufeff]*([+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?)")


def _parse_float(value: object) -> float:
    if isinstance(value, str):
        match = _FLOAT_PREFIX.match(value)
        if not match:
            return float("nan")
        try:
            return float(match.group(1))
        except ValueError:
            return float("nan")
    return js_number(value)


def _clean_number(value: float) -> float | int:
    return int(value) if float(value).is_integer() else value


def duration_seconds(value: object) -> float | int | None:
    raw = _parse_float(value) if isinstance(value, str) else js_number(value)
    if not math.isfinite(raw) or raw <= 0:
        return None
    seconds = raw / 1000.0 if raw > MS_THRESHOLD else raw
    # JS Math.round (half up) for positive seconds, two decimals.
    return _clean_number(math.floor(seconds * 100.0 + 0.5) / 100.0)


def _duration_of(doc: dict) -> float | int | None:
    raw = doc.get("duration")
    if raw is None:
        raw = doc.get("trackDuration")
    if raw is not None:
        return duration_seconds(raw)
    meta = doc.get("metadata")
    from_meta = meta.get("durationSeconds") if isinstance(meta, dict) else None
    if isinstance(from_meta, (int, float)) and not isinstance(from_meta, bool) and from_meta > 0:
        return _clean_number(float(from_meta))
    return None


def upgrade_cover(url: object) -> object:
    if not js_truthy(url):
        return url
    return re.sub(r"\._(S[XYL]|U[XY])\d+_", "._SL1200_", js_string(url), count=1)


def _artwork_of(doc: dict) -> str | None:
    art = doc.get("artOriginal")
    original = art.get("artUrl") if isinstance(art, dict) else None
    meta = doc.get("metadata")
    album_art = meta.get("albumArt") if isinstance(meta, dict) else None
    album_art_url = album_art.get("url") if isinstance(album_art, dict) else None
    album = doc.get("album")
    album_image = album.get("image") if isinstance(album, dict) else None
    url = js_nullish(original, album_art_url, album_image, doc.get("image"), doc.get("artwork"), doc.get("coverArt"))
    if not js_truthy(url):
        return None
    upgraded = upgrade_cover(url)
    return str(upgraded) if upgraded else None


def to_addon_track(doc: dict, tier: str) -> dict | None:
    """Maps one Amazon search document into the row Qtide reads."""
    asin = js_nullish(doc.get("asin"), doc.get("requestedAsin"), doc.get("albumAsin"), doc.get("trackAsin"))
    title = doc.get("title")
    if not js_truthy(asin) or not js_truthy(title):
        return None

    labels = search_labels(tier)
    row: dict = {"id": str(asin).upper(), "title": str(title), "audioQuality": labels["audioQuality"]}

    artist_raw = doc.get("artist")
    artist_object = artist_raw.get("name") if isinstance(artist_raw, dict) else None
    artist = js_nullish(
        artist_object,
        doc.get("artistName"),
        doc.get("primaryArtistName"),
        doc.get("albumArtistName"),
        artist_raw if isinstance(artist_raw, str) else None,
    )
    if js_truthy(artist):
        row["artist"] = str(artist)

    album_raw = doc.get("album")
    album_object = album_raw.get("title") if isinstance(album_raw, dict) else None
    album = js_nullish(
        album_object,
        doc.get("albumName"),
        album_raw if isinstance(album_raw, str) else None,
    )
    if js_truthy(album):
        row["album"] = str(album)

    duration = _duration_of(doc)
    if duration is not None:
        row["duration"] = duration

    artwork = _artwork_of(doc)
    if artwork:
        row["artworkURL"] = artwork

    # Qtide addition: map Amazon's explicit flag so match ranking can prefer the
    # explicit or clean edition the listener asked for.
    parental = doc.get("parentalControls")
    if isinstance(parental, dict) and isinstance(parental.get("hasExplicitLanguage"), bool):
        row["explicit"] = parental["hasExplicitLanguage"]

    if labels.get("format"):
        row["format"] = labels["format"]
    return row


def search_tracks(session, query: str, tier: str, limit: int) -> list[dict]:
    region = session.credentials.get("account_region")
    if not region:
        raise AmazonError("account region is not set")
    documents = session.search(
        query=query,
        search_types=["catalog_track"],
        limit=limit,
        region_to_use=region,
    )

    if isinstance(documents, list):
        rows_input = documents
    elif isinstance(documents, dict):
        rows_input = list(documents.values())
    else:
        rows_input = []

    rows: list[dict] = []
    seen: set[str] = set()
    for document in rows_input:
        if not isinstance(document, dict):
            continue
        row = to_addon_track(document, tier)
        if not row or row["id"] in seen:
            continue
        seen.add(row["id"])
        rows.append(row)
        if len(rows) >= limit:
            break
    return rows


# ---------------------------------------------------------------------------
# Stream pipeline (addon/pipeline.ts)
# ---------------------------------------------------------------------------

DOWNLOAD_TIMEOUT_MS = 60_000


class StreamUnavailable(AmazonError):
    """The pipeline answered, and the answer is "this track has nothing playable"."""


class StreamFault(AmazonError):
    """The pipeline failed while trying — a fault, not a miss."""


class StreamEngine:
    """The four side-effecting operations a build needs (injectable for tests)."""

    def __init__(self, representations, content_key, download, decrypt):
        self.representations = representations
        self.content_key = content_key
        self.download = download
        self.decrypt = decrypt


def default_engine(session) -> StreamEngine:
    def fetch_license(asin: str):
        def call(challenge: str) -> str:
            return session.get_license_response(asin, challenge)

        return call

    def download(url: str, timeout_ms: int) -> bytes:
        response = http_request(url, "GET", None, None, timeout=float(timeout_ms) / 1000.0)
        if response.status != 200:
            raise StreamFault(f"media download failed: HTTP {response.status}")
        return response.body

    return StreamEngine(
        representations=lambda asin, quality: fetch_representations(session, asin, quality),
        content_key=lambda asin, pssh: get_content_key(pssh, fetch_license(asin)),
        download=download,
        decrypt=lambda encrypted, key, kind: decrypt_and_remux(encrypted, key, kind),
    )


SAMPLE_RATE_DEFAULT = {"mp4": 48_000, "ac4": 48_000, "eac3": 48_000, "ac3": 48_000}


def media_id(asin: str, tier: str, atmos: str) -> str:
    mix = "atmos" if wants_spatial(atmos) else "stereo"
    return f"{asin.lower()}-{tier}-{mix}"


def classify(error: BaseException, asin: str) -> StreamUnavailable | StreamFault:
    """Turns the pipeline's exceptions into the two failure classes."""
    if isinstance(error, (StreamUnavailable, StreamFault)):
        return error
    if isinstance(error, HttpError):
        # A 404/400/403 from Amazon means the ASIN is not in this account's
        # catalogue or not entitled; anything else (5xx, 429) is an upstream fault.
        if error.status in (404, 400, 403):
            return StreamUnavailable(f"Amazon does not serve {asin}: HTTP {error.status}")
        return StreamFault(f"Amazon returned HTTP {error.status} for {asin}")
    if isinstance(error, NetworkError):
        return StreamFault(f"Amazon unreachable for {asin}: {error}")
    if isinstance(error, APIError):
        return StreamUnavailable(f"Amazon rejected the request for {asin}: {error.msg}")
    message = error_text(error)
    if re.search(r"no manifest returned|Failed to get track manifest|no available representations", message, re.I):
        return StreamUnavailable(f"no playable audio for {asin}: {message}")
    return StreamFault(f"stream build failed for {asin}: {message}")


def parse_sample_rate(value: object) -> int | None:
    parsed = parse_int(_text(value), float("nan"))
    if parsed != parsed or parsed <= 0 or not math.isfinite(parsed):
        return None
    return int(parsed)


def parse_bit_depth(value: object) -> int | None:
    parsed = parse_int(_text(value), float("nan"))
    if parsed != parsed or parsed < 8 or parsed > 32 or not math.isfinite(parsed):
        return None
    return int(parsed)


def wire_codec(codec: object, audio_mode: str) -> str:
    """The codec spelling Qtide normalises best (``eac3-joc`` for Atmos)."""
    raw = _text(codec).lower()
    if audio_mode == "DOLBY_ATMOS":
        return "ac-4" if re.search(r"ac-?4", raw) else "eac3-joc"
    if raw.startswith("opus"):
        return "opus"
    if raw.startswith("flac"):
        return "flac"
    if re.match(r"^ac-?4", raw):
        return "ac-4"
    if re.match(r"^(ec-3|ec3|eac3)", raw):
        return "ec-3"
    if re.match(r"^(ac-3|ac3)", raw):
        return "ac-3"
    return raw or "unknown"


def audio_mode_for(family: str | None) -> str:
    if family == "ATMOS":
        return "DOLBY_ATMOS"
    if family == "RA360":
        return "SONY_360RA"
    return "STEREO"


def quality_label(built: dict) -> str:
    """A human label for the stream answer / cache fill log."""
    mode = built.get("audio_mode")
    codec = _text(built.get("codec"))
    if mode == "DOLBY_ATMOS":
        return "Dolby Atmos · AC-4" if codec.lower() == "ac-4" else "Dolby Atmos · E-AC-3 JOC"
    if mode == "SONY_360RA":
        return f"360 Reality Audio · {codec.upper()}"
    rep = built.get("representation") or {}
    tier = _text(rep.get("track_type") if rep.get("track_type") is not None else built.get("tier")).upper()
    lossless = built.get("kind") == "flac"
    return f"Amazon Music · {tier} {'FLAC' if lossless else codec.upper()}"


def _select(asin: str, tier: str, atmos: str, engine) -> tuple[str, dict, str | None]:
    spatial = wants_spatial(atmos)
    strict = strict_spatial(atmos)
    requested_quality = amazon_quality(tier, atmos)

    try:
        representations = engine.representations(asin, requested_quality)
    except Exception as error:  # noqa: BLE001 - classified below
        if not spatial:
            raise classify(error, asin)
        if strict:
            # `atmos=1` asked for the mix itself, so the stereo retry below is
            # exactly what it said not to do; a genuine fault still reads as one.
            failure = classify(error, asin)
            if isinstance(failure, StreamFault):
                raise failure
            raise StreamUnavailable(f"no Dolby Atmos mix for {asin}: {error_text(error)}")
        # The 3D substitution can fail outright (the track has no immersive
        # rendition at all); `auto` means an ordinary track must still play, so
        # ask again without the substitution before giving up.
        requested_quality = amazon_linear_quality(tier)
        try:
            representations = engine.representations(asin, requested_quality)
        except Exception as retry_error:  # noqa: BLE001
            raise classify(retry_error, asin)

    selected = select_representation(asin, representations, requested_quality)
    if selected is None:
        raise StreamUnavailable(f"no playable audio for {asin} at {requested_quality}")
    representation = selected["mpd_representation"]
    # Strict mode refuses the downgrade `auto` would accept: the spatial
    # manifest answered, but only with a linear rendition.
    family = spatial_family(representation)
    if strict and family is None:
        offered = representation.get("track_type") or "a linear rendition"
        raise StreamUnavailable(f"no Dolby Atmos mix for {asin}: only {offered} was offered")
    return requested_quality, representation, family


def _describe(asin: str, tier: str, atmos: str, requested_quality: str, representation: dict, family: str | None, native: bool) -> dict:
    audio_mode = audio_mode_for(family)
    codec = wire_codec(representation.get("codec"), audio_mode)
    spec = output_spec(representation.get("codec"), native=native)
    sample_rate = parse_sample_rate(representation.get("sample_rate"))
    if sample_rate is None:
        sample_rate = SAMPLE_RATE_DEFAULT.get(spec["kind"])
    bit_depth = parse_bit_depth(representation.get("bit_depth"))
    bandwidth = representation.get("bandwidth") or 0

    described: dict = {
        "asin": asin,
        "tier": tier,
        "atmos": atmos,
        "requested_quality": requested_quality,
        "representation": representation,
        "kind": spec["kind"],
        "extension": spec["extension"],
        "container": spec["container"],
        "mime": spec["mime"],
        "codec": codec,
        "audio_mode": audio_mode,
        "has_spatial": family is not None,
        "spatial": wants_spatial(atmos),
        "strict": strict_spatial(atmos),
    }
    if sample_rate is not None:
        described["sample_rate"] = int(sample_rate)
    if bit_depth is not None:
        described["bit_depth"] = int(bit_depth)
    if bandwidth > 0:
        described["bitrate"] = int(bandwidth)
    described["label"] = quality_label(described)
    return described


def prepare(asin: str, tier: str, atmos: str, engine, native: bool = False) -> dict:
    """Manifest fetch + selection only: the honest format the stream will have."""
    requested_quality, representation, family = _select(asin, tier, atmos, engine)
    return _describe(asin, tier, atmos, requested_quality, representation, family, native)


def produce(asin: str, tier: str, atmos: str, engine, native: bool = False) -> dict:
    """Build the playable rendition: select, license, download, decrypt/remux."""
    requested_quality, representation, family = _select(asin, tier, atmos, engine)

    pssh = representation.get("pssh")
    if not pssh:
        # Without the adaptation's TRACK_PSSH there is no key to ask for; the
        # GROUP_PSSH the manifest also carries is not the one this endpoint
        # licenses against.
        raise StreamUnavailable(f"track {asin} carries no Widevine PSSH")

    try:
        key = engine.content_key(asin, pssh)
    except Exception as error:  # noqa: BLE001
        raise classify(error, asin)

    try:
        encrypted = engine.download(representation["base_url"], DOWNLOAD_TIMEOUT_MS)
    except (StreamFault, StreamUnavailable):
        raise
    except Exception as error:  # noqa: BLE001
        raise StreamFault(f"media download failed for {asin}: {error_text(error)}")

    built = _describe(asin, tier, atmos, requested_quality, representation, family, native)
    try:
        media = engine.decrypt(encrypted, key, built["kind"])
    except Exception as error:  # noqa: BLE001
        raise StreamFault(f"decrypt/remux failed for {asin}: {error_text(error)}")
    if not media:
        raise StreamFault(f"decrypt/remux produced no data for {asin}")
    built["media"] = media
    return built


def built_public(built: dict) -> dict:
    """Strip the media bytes / internal fields before crossing the JSON bridge."""
    public = dict(built)
    public.pop("media", None)
    return public
