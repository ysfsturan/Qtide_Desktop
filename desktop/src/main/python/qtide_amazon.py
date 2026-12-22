"""Qtide Amazon Music bridge.

Thin JSON-over-string adapter between Qtide's Kotlin Amazon backend and the
Python port of the Amazon Music mobile API / Widevine L3 + CENC pipeline
(``qtide_amazon_api.py``, ``qtide_amazon_wv.py``, ``qtide_amazon_remux.py``,
``qtide_amazon_media.py``).

Credentials are owned by Kotlin (encrypted ``SecretStore`` entry
``amazon.credentials``) and passed to every call as a JSON string; this module
only keeps an in-process cache of ready sessions and recently fetched track
manifests so a ``/stream`` probe is not repeated by the cache fill. Errors are
returned as ``{"error": code, "message": ...}`` with codes ``signed_out``,
``bad_request``, ``unavailable``, ``device_limit`` or ``upstream_error``;
messages never include credentials.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import threading
import time
import traceback
from collections import OrderedDict
from pathlib import Path

from qtide_amazon_api import (
    APIError,
    AmazonError,
    HttpError,
    KNOWN_REGIONS,
    NetworkError,
    account_info_of,
    build_oauth_url,
    compact_json,
    create_code_verifier,
    credentials_from_json,
    error_text,
    extract_authorization_code,
    get_region_by_country,
    is_credentials_shaped,
    ready_session,
    register_device,
)
from qtide_amazon_media import (
    StreamEngine,
    StreamFault,
    StreamUnavailable,
    default_engine,
    normalize_atmos,
    normalize_tier,
    prepare as prepare_track,
    produce as produce_track,
    search_tracks,
)

_LOCK = threading.RLock()
_PENDING: dict | None = None
_PENDING_TTL_SECONDS = 3600.0

_SESSIONS: "OrderedDict[str, object]" = OrderedDict()
_MAX_SESSIONS = 4

_REP_CACHE: "OrderedDict[tuple[str, str, str], tuple[float, list[dict]]]" = OrderedDict()
_REP_TTL_SECONDS = 300.0
_MAX_REP_ENTRIES = 16

_ASIN_RE = re.compile(r"^[A-Z0-9]{10}$")
_DEVICE_LIMIT_RE = re.compile(
    r"device[^.\n]{0,40}limit|limit[^.\n]{0,40}device|too many devices|maximum[^.\n]{0,30}devices|device_limit",
    re.I,
)
_AUTH_RE = re.compile(r"not signed in|no saved amazon music login|no refresh token|access token|invalid stored credentials|unauthori[sz]ed", re.I)


def _json(payload: dict) -> str:
    return json.dumps(payload, ensure_ascii=False)


def _message(exc: BaseException) -> str:
    text = " ".join(error_text(exc).split())
    return text[:300]


def _describe_exception(exc: BaseException) -> str:
    """Short, credential-free diagnostic for the app log: type, message and last frame."""
    text = " ".join(str(exc).split())
    origin = ""
    try:
        frames = traceback.extract_tb(exc.__traceback__)
        if frames:
            last = frames[-1]
            name = str(last.filename).replace("\\", "/").rsplit("/", 1)[-1]
            origin = f" [{name}:{last.lineno} {last.name}]"
    except Exception as inner:  # pragma: no cover - diagnostics only
        del inner
    return f"{type(exc).__name__}: {text[:220]}{origin}"


class BridgeError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def _code_for(error: BaseException) -> str:
    if isinstance(error, BridgeError):
        return error.code
    if isinstance(error, StreamUnavailable):
        return "unavailable"
    if isinstance(error, StreamFault):
        return "upstream_error"
    if isinstance(error, HttpError) and error.status in (401, 403):
        return "signed_out"
    text = _message(error)
    if _DEVICE_LIMIT_RE.search(text):
        return "device_limit"
    if isinstance(error, HttpError) and error.status in (400, 404):
        return "bad_request"
    if isinstance(error, (NetworkError, APIError)):
        return "upstream_error"
    if _AUTH_RE.search(text):
        return "signed_out"
    return "upstream_error"


def _fail(error: BaseException, **extra) -> str:
    code = _code_for(error)
    message = error.message if isinstance(error, BridgeError) else _message(error)
    payload = {"error": code, "message": message}
    payload.update(extra)
    return _json(payload)


def _plan_label(tier: object) -> str:
    key = str(tier or "").strip().upper()
    if key == "UNLIMITED":
        return "Amazon Music Unlimited"
    if key == "PRIME":
        return "Amazon Music Prime"
    if key == "FREE":
        return "Amazon Music Free"
    return "Amazon Music"


def _account_payload(credentials: dict) -> dict:
    info = account_info_of(credentials)
    tier = credentials.get("tier")
    return {
        "name": info.get("name") or "Unknown",
        "country": info.get("country"),
        "region": info.get("region"),
        "tier": tier,
        "plan": _plan_label(tier),
        "credentials": compact_json(credentials),
    }


# ---------------------------------------------------------------------------
# Session / representation caches
# ---------------------------------------------------------------------------


def _session_for(credentials_json: object) -> tuple[str, object]:
    raw = str(credentials_json or "").strip()
    if not raw:
        raise BridgeError("signed_out", "Amazon Music is not signed in")
    try:
        parsed = json.loads(raw)
    except Exception as exc:
        raise BridgeError("signed_out", f"invalid stored Amazon Music credentials: {exc}") from exc
    if not isinstance(parsed, dict) or not is_credentials_shaped(parsed):
        raise BridgeError("signed_out", "invalid stored Amazon Music credentials")
    key = hashlib.sha256(raw.encode("utf-8")).hexdigest()[:24]
    with _LOCK:
        cached = _SESSIONS.get(key)
        if cached is not None:
            _SESSIONS.move_to_end(key)
            return key, cached
    credentials = credentials_from_json(parsed)
    session = ready_session(credentials)
    with _LOCK:
        existing = _SESSIONS.get(key)
        if existing is not None:
            _SESSIONS.move_to_end(key)
            return key, existing
        _SESSIONS[key] = session
        while len(_SESSIONS) > _MAX_SESSIONS:
            _SESSIONS.popitem(last=False)
    return key, session


class _TimedEngine:
    """Times the four pipeline operations for the non-secret ``timing`` fill note."""

    PHASES = {"representations": "manifest", "content_key": "license", "download": "download", "decrypt": "decrypt"}

    def __init__(self, inner: StreamEngine):
        self.inner = inner
        self.parts: dict[str, float] = {}
        self.representations = self._wrap("representations")
        self.content_key = self._wrap("content_key")
        self.download = self._wrap("download")
        self.decrypt = self._wrap("decrypt")

    def _wrap(self, attr: str):
        fn = getattr(self.inner, attr)
        phase = self.PHASES[attr]

        def timed(*args, **kwargs):
            started = time.perf_counter()
            try:
                return fn(*args, **kwargs)
            finally:
                self.parts[phase] = self.parts.get(phase, 0.0) + (time.perf_counter() - started)

        return timed

    def timings(self, total: float, write: float) -> str:
        def ms(seconds: float) -> int:
            return int(round(max(0.0, seconds) * 1000.0))

        accounted = sum(self.parts.values()) + write
        other = max(0.0, total - accounted)
        return (
            "total=%dms manifest=%dms license=%dms download=%dms decrypt=%dms write=%dms other=%dms"
            % (
                ms(total),
                ms(self.parts.get("manifest", 0.0)),
                ms(self.parts.get("license", 0.0)),
                ms(self.parts.get("download", 0.0)),
                ms(self.parts.get("decrypt", 0.0)),
                ms(write),
                ms(other),
            )
        )


def _cached_engine(session, session_key: str) -> StreamEngine:
    base = default_engine(session)

    def representations(asin: str, quality: str) -> list[dict]:
        cache_key = (session_key, asin, str(quality))
        now = time.time()
        with _LOCK:
            hit = _REP_CACHE.get(cache_key)
            if hit is not None and now - hit[0] < _REP_TTL_SECONDS:
                _REP_CACHE.move_to_end(cache_key)
                return hit[1]
        reps = base.representations(asin, quality)
        with _LOCK:
            _REP_CACHE[cache_key] = (now, reps)
            while len(_REP_CACHE) > _MAX_REP_ENTRIES:
                _REP_CACHE.popitem(last=False)
        return reps

    return StreamEngine(
        representations=representations,
        content_key=base.content_key,
        download=base.download,
        decrypt=base.decrypt,
    )


def _atmos_mode(atmos: object) -> str:
    if isinstance(atmos, str):
        return normalize_atmos(atmos, "off")
    return "auto" if bool(atmos) else "off"


def _as_tier(tier: object) -> str:
    return normalize_tier(str(tier) if tier is not None else "", "lossless")


# ---------------------------------------------------------------------------
# Public bridge API
# ---------------------------------------------------------------------------


def countries() -> str:
    """Known Amazon Music marketplaces for the country picker (sorted by name)."""
    rows = [
        {"code": code, "name": region.get("pretty_name") or code, "region": region.get("region") or ""}
        for code, region in KNOWN_REGIONS.items()
    ]
    rows.sort(key=lambda row: row["name"].lower())
    return _json({"countries": rows})


def login_start(country: str) -> str:
    """Start browser OAuth: returns the sign-in URL and remembers the PKCE verifier."""
    global _PENDING
    try:
        code = str(country or "").strip().upper()
        if not re.fullmatch(r"[A-Z]{2}", code):
            raise BridgeError("bad_request", "Country must be a 2-letter ISO 3166-1 code (e.g. US, GB, JP).")
        region = get_region_by_country(code)
        verifier = create_code_verifier(32)
        url, serial = build_oauth_url(verifier, region)
        with _LOCK:
            _PENDING = {
                "verifier": verifier,
                "serial": serial,
                "region": region,
                "country": code,
                "started": time.time(),
            }
        return _json({"url": url, "country": code, "region": region.get("pretty_name") or code})
    except Exception as exc:
        return _fail(exc)


def login_cancel() -> str:
    """Drop a pending browser sign-in (no credentials were created yet)."""
    global _PENDING
    with _LOCK:
        _PENDING = None
    return _json({"ok": True})


def login_finish(callback_url: str) -> str:
    """Finish browser OAuth with the callback URL the in-app browser landed on."""
    global _PENDING
    try:
        with _LOCK:
            pending = _PENDING
        if not pending or time.time() - float(pending.get("started", 0.0)) > _PENDING_TTL_SECONDS:
            raise BridgeError("bad_request", "Start Amazon Music sign-in first.")
        authorization_code = extract_authorization_code(str(callback_url or ""))
        session = register_device(
            authorization_code,
            str(pending["verifier"]),
            str(pending["serial"]),
            dict(pending["region"]),
        )
        serial = str(pending["serial"])
        auth_response = session.authorize_device(device_serial=serial)
        try:
            auth_doc = auth_response.json()
        except Exception:
            auth_doc = None
        customer_id = None
        if isinstance(auth_doc, dict):
            device = auth_doc.get("device")
            if isinstance(device, dict):
                customer_id = device.get("customerId")
        if customer_id:
            session.credentials["customer_id"] = customer_id
        session.list_devices()
        credentials = session.credentials
        raw = compact_json(credentials)
        key = hashlib.sha256(raw.encode("utf-8")).hexdigest()[:24]
        with _LOCK:
            _SESSIONS[key] = session
            _SESSIONS.move_to_end(key)
            while len(_SESSIONS) > _MAX_SESSIONS:
                _SESSIONS.popitem(last=False)
            _PENDING = None
        return _json(_account_payload(credentials))
    except Exception as exc:
        return _fail(exc)


def account_info(credentials_json: str) -> str:
    """Validate the stored credentials and return the non-secret account identity."""
    try:
        key, session = _session_for(credentials_json)
        status = session.get_account_status()
        session.credentials["tier"] = session.get_account_subscription_tier(status)
        return _json(_account_payload(session.credentials))
    except Exception as exc:
        return _fail(exc)


def search(credentials_json: str, query: str, tier: str, limit: int = 20) -> str:
    """Catalogue track search at the given tier (``lossless`` / ``high`` / ``low``)."""
    try:
        term = str(query or "").strip()
        if not term:
            return _json({"tracks": []})
        try:
            count = max(1, min(int(limit), 25))
        except Exception:
            count = 20
        key, session = _session_for(credentials_json)
        rows = search_tracks(session, term, _as_tier(tier), count)
        return _json({"tracks": rows})
    except Exception as exc:
        return _fail(exc, tracks=[])


def _check_asin(track_id: object) -> str:
    raw = str(track_id or "").strip()
    asin = raw.upper()
    if not _ASIN_RE.fullmatch(asin):
        raise BridgeError("bad_request", f"not an Amazon track id: {raw or '(empty)'}")
    return asin


def prepare(credentials_json: str, track_id: str, tier: str, atmos: object, native_file: object = False) -> str:
    """Fetch the manifest and select the rendition without licensing or downloading."""
    try:
        asin = _check_asin(track_id)
        key, session = _session_for(credentials_json)
        engine = _cached_engine(session, key)
        built = prepare_track(asin, _as_tier(tier), _atmos_mode(atmos), engine, native=bool(native_file))
        return _json(_public_built(built))
    except Exception as exc:
        return _fail(exc)


def download(
    credentials_json: str,
    track_id: str,
    tier: str,
    atmos: object,
    native_file: object,
    out_path: str,
) -> str:
    """Build the rendition and write it to ``out_path`` (absolute)."""
    target: Path | None = None
    temp: Path | None = None
    try:
        asin = _check_asin(track_id)
        if not out_path or not Path(str(out_path)).is_absolute():
            raise BridgeError("bad_request", "output path must be absolute")
        target = Path(str(out_path))
        temp = Path(str(target) + ".tmp")
        key, session = _session_for(credentials_json)
        engine = _TimedEngine(_cached_engine(session, key))
        started = time.perf_counter()
        built = produce_track(asin, _as_tier(tier), _atmos_mode(atmos), engine, native=bool(native_file))
        media = built.get("media") or b""
        write_started = time.perf_counter()
        with open(temp, "wb") as handle:
            handle.write(media)
            handle.flush()
            try:
                os.fsync(handle.fileno())
            except OSError:
                pass
        os.replace(temp, target)
        write_seconds = time.perf_counter() - write_started
        total_seconds = time.perf_counter() - started
        payload = _public_built(built)
        payload.update(
            {
                "output": str(target),
                "bytes": len(media),
                "timings": engine.timings(total_seconds, write_seconds),
            }
        )
        return _json(payload)
    except Exception as exc:
        for path in (temp, target):
            if path is not None:
                try:
                    path.unlink()
                except Exception:
                    pass
        return _fail(exc)


def sign_out() -> str:
    """Forget in-process sessions, pending sign-in state and cached manifests."""
    global _PENDING
    with _LOCK:
        _PENDING = None
        _SESSIONS.clear()
        _REP_CACHE.clear()
    return _json({"ok": True})


def _public_built(built: dict) -> dict:
    """The JSON-safe part of a built/prepared rendition (no media bytes)."""
    rep = built.get("representation") or {}
    public = {
        "asin": built.get("asin"),
        "codec": built.get("codec"),
        "container": built.get("container"),
        "mime": built.get("mime"),
        "extension": built.get("extension"),
        "kind": built.get("kind"),
        "audio_mode": built.get("audio_mode"),
        "requested_quality": built.get("requested_quality"),
        "label": built.get("label"),
        "has_spatial": bool(built.get("has_spatial")),
        "sample_rate": built.get("sample_rate"),
        "bit_depth": built.get("bit_depth"),
        "bitrate": built.get("bitrate"),
        "track_type": rep.get("track_type"),
        "mpd_id": rep.get("id"),
    }
    return public
