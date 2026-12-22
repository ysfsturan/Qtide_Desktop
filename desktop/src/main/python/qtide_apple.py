"""Qtide Apple Music bridge.

Thin JSON-over-string adapter between Qtide's Kotlin Apple backend and the
vendored Hiro library (https://github.com/SyngUp/Hiro, AGPL-3.0-only).

Only the subset Qtide uses is exposed: account sign-in (email + password +
optional 2FA code), catalog search and stream/download of a single track.
Lyrics, artwork embedding, tag writing, sidecars, faststart and ALAC repair
are never requested. Passwords and 2FA codes are passed to Hiro's login call
and then dropped; they are never written to disk or returned to Kotlin. Hiro
persists its session under ``state_dir`` (app-internal storage).
"""

from __future__ import annotations

import json
import re
import threading
import time
import traceback
from pathlib import Path
from urllib.parse import quote

_LOCK = threading.RLock()
_TOKEN_LOCK = threading.Lock()
_TOKEN: dict[str, object] = {"token": None, "mut": None, "expires": 0.0}

# Files that make up this app's local device identity. Apple counts every distinct
# device that downloads/plays against the account's slot limit, so signing out must
# clear only the session and keep these files for the next sign-in.
_IDENTITY_FILES = frozenset({"device.json", "identity.json", "store-identity.json", "adi.pb"})
_ADI_RE = re.compile(r"^adi-[0-9a-fA-F]{8}\.pb$")

_AMP_HOST = "https://amp-api.music.apple.com"
_AMP_ORIGIN = "https://music.apple.com"
# parse_link() needs /<storefront>/<kind>/<id>; the signed-in account's storefront
# is filled in from the persisted session so the lookup matches the account.
_STORE_SONG = "https://music.apple.com/%s/song/%s"
_QUALITIES = ("hires", "lossless", "high")


def _json(payload: dict) -> str:
    return json.dumps(payload, ensure_ascii=False)


def _message(exc: BaseException) -> str:
    text = " ".join(str(exc).split())
    return text[:240]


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
    except Exception as inner:
        _ignore_exception(inner)
    return f"{type(exc).__name__}: {text[:220]}{origin}"


def _ignore_exception(exc: BaseException) -> None:
    del exc


def _runtime(state_dir: str, *, timeout: float = 60.0, retries: int = 2):
    from hiro.runtime import Runtime

    return Runtime.create(state_dir, store_state=state_dir, timeout=timeout, retries=retries)


class _PhaseTimer:
    """Non-secret phase durations for one Apple download (diagnostic ``timing`` line)."""

    def __init__(self) -> None:
        self.parts: dict[str, float] = {}

    def add(self, name: str, seconds: float) -> None:
        self.parts[name] = self.parts.get(name, 0.0) + max(0.0, float(seconds))

    def value(self, name: str) -> float:
        return self.parts.get(name, 0.0)

    def summary(self, total: float) -> str:
        segments = self.value("segments")
        control = (
            self.value("dispatch")
            + self.value("select")
            + self.value("playlist")
            + self.value("key")
        )
        download = min(self.value("download"), segments)
        finalize = min(self.value("finalize"), max(0.0, segments - download))
        setup = self.value("setup")
        verify = self.value("verify")
        describe = self.value("describe")
        other = max(0.0, total - (setup + control + segments + verify + describe))

        def ms(seconds: float) -> int:
            return int(round(max(0.0, seconds) * 1000.0))

        return (
            "total=%dms setup=%dms control=%dms segments=%dms(download=%dms finalize=%dms) "
            "verify=%dms describe=%dms other=%dms"
            % (ms(total), ms(setup), ms(control), ms(segments), ms(download), ms(finalize), ms(verify), ms(describe), ms(other))
        )


class _TimingPatches:
    """Wraps a few Hiro functions on the live module/instance for phase timing only.

    Nothing under ``hiro/`` is modified on disk; every patch is restored after the run.
    """

    def __init__(self, timer: _PhaseTimer) -> None:
        self._timer = timer
        self._undo: list[tuple[object, str, object]] = []

    def wrap(self, owner: object, name: str, phase: str) -> None:
        original = getattr(owner, name, None)
        if original is None:
            return
        timer = self._timer

        def timed(*args, **kwargs):
            started = time.perf_counter()
            try:
                return original(*args, **kwargs)
            finally:
                timer.add(phase, time.perf_counter() - started)

        setattr(owner, name, timed)
        self._undo.append((owner, name, original))

    def wrap_segment_wait(self, owner: object) -> None:
        original = getattr(owner, "iter_segments_concurrent", None)
        if original is None:
            return
        timer = self._timer

        def waiting(*args, **kwargs):
            inner = original(*args, **kwargs)
            while True:
                started = time.perf_counter()
                try:
                    item = next(inner)
                except StopIteration:
                    timer.add("download", time.perf_counter() - started)
                    return
                except BaseException:
                    timer.add("download", time.perf_counter() - started)
                    raise
                timer.add("download", time.perf_counter() - started)
                yield item

        owner.iter_segments_concurrent = waiting
        self._undo.append((owner, "iter_segments_concurrent", original))

    def restore(self) -> None:
        for owner, name, original in reversed(self._undo):
            try:
                setattr(owner, name, original)
            except Exception as exc:
                _ignore_exception(exc)
        self._undo.clear()


def _install_timing(rt, timer: _PhaseTimer) -> _TimingPatches:
    from hiro import media_pipeline as pipeline
    from hiro import runtime as runtime_module

    patches = _TimingPatches(timer)
    # Instance methods of this download's runtime (never shared with search/session calls).
    patches.wrap(rt, "_prepare_run_context", "setup")
    patches.wrap(rt, "_call_dispatch", "dispatch")
    # Module functions used by single-track runs inside hiro.runtime.
    patches.wrap(runtime_module, "select_variant", "select")
    patches.wrap(runtime_module, "_fetch_media_with_info", "playlist")
    patches.wrap(runtime_module, "request_ckc", "key")
    patches.wrap(runtime_module, "download_and_decrypt_segments", "segments")
    patches.wrap(runtime_module, "verify_downloaded_artifact", "verify")
    # Inside the segment pipeline: defrag/faststart rewrite and time blocked on segment bytes.
    patches.wrap(pipeline, "finalize_m4a_file", "finalize")
    patches.wrap_segment_wait(pipeline)
    return patches


def _country(storefront: object) -> str:
    from hiro.live import storefront_country_code

    return storefront_country_code(str(storefront or ""), fallback="").lower()


def _has_session(state_dir: str) -> bool:
    base = Path(state_dir)
    return (base / "store.json").is_file() and (base / "session.json").is_file() and (base / "device.json").is_file()


def _is_session_error(exc: BaseException) -> bool:
    try:
        from hiro.session import classify_session_failure

        if classify_session_failure(error=exc) is not None:
            return True
    except Exception as inner:
        _ignore_exception(inner)
    text = str(exc).lower()
    return "missing store state" in text or "session is missing" in text or ("store session" in text and "missing" in text)


def _clear_token_cache() -> None:
    with _TOKEN_LOCK:
        _TOKEN["token"] = None
        _TOKEN["mut"] = None
        _TOKEN["expires"] = 0.0


def _session_storefront(state_dir: str) -> str:
    try:
        from hiro.session import summarize_session_file

        summary = summarize_session_file(Path(state_dir) / "session.json")
        return str(summary.get("storefront") or "")
    except Exception as exc:
        _ignore_exception(exc)
        return ""


# ---- public API -----------------------------------------------------------


def session_info(state_dir: str) -> str:
    """Return non-secret sign-in state for the account screen / manifest."""
    with _LOCK:
        try:
            from hiro.session import summarize_session_file

            if not _has_session(state_dir):
                return _json({"signed_in": False, "country": "", "storefront": ""})
            summary = summarize_session_file(Path(state_dir) / "session.json")
            storefront = str(summary.get("storefront") or "")
            country = _country(storefront)
            return _json(
                {
                    "signed_in": bool(summary.get("ready")),
                    "country": country.upper(),
                    "storefront": storefront,
                }
            )
        except Exception as exc:
            return _json({"signed_in": False, "country": "", "storefront": "", "message": _message(exc)})


def login(state_dir: str, email: str, password: str, two_factor: str = "") -> str:
    """Sign in to the store; returns status ok / needs_2fa / bad_2fa / failed."""
    with _LOCK:
        try:
            sd = str(Path(state_dir))
            Path(sd).mkdir(parents=True, exist_ok=True)
            rt = _runtime(sd, timeout=30.0, retries=2)
            account = str(email).strip()
            secret = str(password)
            if not account or not secret:
                return _json({"status": "failed", "message": "account and password are required"})
            if rt.device() is None:
                rt.provision_device(account)
            code = str(two_factor or "").strip()

            def callback() -> str:
                return code

            try:
                result = rt.login(
                    account,
                    secret,
                    callback if code else None,
                    store_state=sd,
                    session_out=Path(sd) / "session.json",
                )
            except Exception as exc:
                low = str(exc).lower()
                if "verification code rejected" in low or "verification code must" in low:
                    return _json({"status": "bad_2fa"})
                if "verification code" in low or "-22947" in low:
                    return _json({"status": "needs_2fa"})
                reason = _login_failure_reason(exc)
                return _json({"status": "failed", "reason": reason, "message": _message(exc)})
            storefront = str((result or {}).get("storefront") or "")
            if not storefront:
                try:
                    storefront = str(rt.store_session().storefront or "")
                except Exception as exc:
                    _ignore_exception(exc)
            _clear_token_cache()
            country = _country(storefront)
            return _json({"status": "ok", "storefront": storefront, "country": country.upper()})
        except Exception as exc:
            return _json({"status": "failed", "reason": _login_failure_reason(exc), "message": _message(exc)})


def _login_failure_reason(exc: BaseException) -> str:
    low = str(exc).lower()
    if _is_device_limit(exc):
        return "device_limit"
    if isinstance(exc, OSError):
        return "storage"
    try:
        from hiro.errors import NetError

        if isinstance(exc, NetError):
            return "network"
    except Exception as inner:
        _ignore_exception(inner)
    if "network" in low or "timed out" in low or "timeout" in low or "http 5" in low:
        return "network"
    return "rejected"


def sign_out(state_dir: str) -> str:
    """Drop cached AMP tokens and clear the persisted session, keeping device identity."""
    import shutil

    with _LOCK:
        _clear_token_cache()
        removed = 0
        try:
            base = Path(state_dir)
            if base.is_dir():
                for entry in list(base.iterdir()):
                    try:
                        if entry.is_file() and _is_identity_file(entry.name):
                            continue
                        if entry.is_dir() and not entry.is_symlink():
                            shutil.rmtree(entry, ignore_errors=True)
                        else:
                            entry.unlink()
                        removed += 1
                    except OSError as exc:
                        _ignore_exception(exc)
        except Exception as exc:
            _ignore_exception(exc)
        return _json({"status": "ok", "removed": removed})


def _is_identity_file(name: str) -> bool:
    if name in _IDENTITY_FILES:
        return True
    if name.startswith("device.json.bak-"):
        return True
    return bool(_ADI_RE.match(name))


def _is_device_limit(exc: BaseException) -> bool:
    low = str(exc).lower()
    return (
        "3058" in low
        or "device slot limit" in low
        or "device limit reached" in low
        or "device limit" in low
    )


def _slot_error(exc: BaseException) -> dict:
    low = str(exc).lower()
    if (
        "fresh authentication" in low
        or "failuretype=5008" in low
        or "authdialogadaptor" in low
        or "reauth" in low
        or "noauthorization" in low
    ):
        code = "reauth"
    elif isinstance(exc, OSError):
        code = "network"
    elif any(part in low for part in ("timed out", "timeout", "network", "name or service", "connection", "unreachable")):
        code = "network"
    elif "cooldown" in low:
        code = "locked"
    elif _is_session_error(exc) or "session file does not exist" in low or "missing dsid or passwordtoken" in low:
        code = "signed_out"
    else:
        code = "upstream_error"
    return {"error": code, "message": _message(exc)}


def device_slots(state_dir: str) -> str:
    """List the Apple devices associated with the signed-in account (no identifiers)."""
    with _LOCK:
        try:
            sd = str(Path(state_dir))
            if not _has_session(sd):
                return _json({"error": "signed_out"})
            from hiro.device_admin import list_remote_device_slots

            result = list_remote_device_slots(state=sd, store_state=sd)
            slots = []
            for position, row in enumerate(result.get("slots") or [], 1):
                if not isinstance(row, dict):
                    continue
                raw_index = row.get("index")
                index = raw_index if isinstance(raw_index, int) and not isinstance(raw_index, bool) else position
                days = row.get("days_remaining")
                slots.append(
                    {
                        "index": index,
                        "device_name": str(row.get("device_name") or ""),
                        "product_name": str(row.get("product_name") or ""),
                        "register_date": str(row.get("register_date") or ""),
                        "removable": bool(row.get("removable", not row.get("unlink_disabled", False))),
                        "unlink_disabled": bool(row.get("unlink_disabled", False)),
                        "days_remaining": str(days) if days not in (None, "") else None,
                        "is_current_device": bool(row.get("is_current_device", False)),
                    }
                )
            limit = result.get("limit")
            return _json(
                {
                    "slots": slots,
                    "limit": limit if isinstance(limit, int) and limit > 0 else 10,
                    "at_limit": bool(result.get("at_limit", False)) or len(slots) >= 10,
                }
            )
        except Exception as exc:
            payload = _slot_error(exc)
            payload["detail"] = _describe_exception(exc)
            return _json(payload)


def unbind_device_slot(state_dir: str, slot_index: int) -> str:
    """Remove one remote Apple device slot chosen by the user (never this device)."""
    with _LOCK:
        try:
            sd = str(Path(state_dir))
            if not _has_session(sd):
                return _json({"error": "signed_out"})
            try:
                idx = int(slot_index)
            except Exception:
                idx = 0
            if idx < 1 or idx > 10:
                return _json({"error": "bad_request", "message": "invalid slot index"})
            from hiro.device_admin import list_remote_device_slots, remove_remote_device_slot

            # The slot list is re-read here and the unbind is addressed by GUID, so another
            # server-side reorder between listing and removing cannot hit a different device.
            listing = list_remote_device_slots(state=sd, store_state=sd, full_guid=True)
            rows = listing.get("slots") or []
            target = None
            for row in rows:
                if isinstance(row, dict) and row.get("index") == idx:
                    target = row
                    break
            if target is None:
                return _json({"error": "bad_request", "message": "slot not found"})
            guid = str(target.get("guid") or "").strip()
            if not guid:
                return _json({"error": "upstream_error", "message": "slot identifier unavailable"})
            if bool(target.get("is_current_device")):
                return _json({"error": "current_device", "message": "this device cannot be unbound"})
            if not bool(target.get("removable", not target.get("unlink_disabled", False))):
                return _json({"error": "locked", "message": "device is in an unbind cooldown"})
            remove_remote_device_slot(
                guid=guid,
                remote=True,
                yes=True,
                state=sd,
                store_state=sd,
            )
            return _json({"removed": True, "slot_index": idx})
        except Exception as exc:
            payload = _slot_error(exc)
            payload["detail"] = _describe_exception(exc)
            return _json(payload)


def _amp_token(rt, state_dir: str, *, force: bool = False) -> tuple[str, str | None]:
    now = time.time()
    with _TOKEN_LOCK:
        if not force and _TOKEN["token"] and float(_TOKEN["expires"]) - 120.0 > now:
            cached_mut = _TOKEN.get("mut")
            return str(_TOKEN["token"]), (str(cached_mut) if cached_mut else None)
    token: str | None = None
    media_user_token: str | None = None
    expires = 0.0
    try:
        ctx = rt._prepare_run_context(store_state=state_dir, skip_precheck=True)
        api, mut, _err = rt._ensure_amp_lyrics_tokens(ctx, force_refresh=force)
        if api:
            token, media_user_token = str(api), (str(mut) if mut else None)
            try:
                from hiro.live import parse_jwt_exp

                expires = float(parse_jwt_exp(token) or 0.0)
            except Exception as exc:
                _ignore_exception(exc)
                expires = 0.0
    except Exception as exc:
        _ignore_exception(exc)
    if not token:
        try:
            from hiro.tokens import scrape_developer_token

            token = str(scrape_developer_token(rt.http))
            expires = 0.0
        except Exception as exc:
            _ignore_exception(exc)
            token = None
    if not token:
        raise RuntimeError("amp token unavailable")
    if expires <= 0.0:
        expires = time.time() + 600.0
    with _TOKEN_LOCK:
        _TOKEN["token"] = token
        _TOKEN["mut"] = media_user_token
        _TOKEN["expires"] = expires
    return token, media_user_token


def _artwork_url(art: object) -> str:
    if not isinstance(art, dict):
        return ""
    url = str(art.get("url") or "")
    if not url:
        return ""
    return url.replace("{w}", "300").replace("{h}", "300")


def _parse_song(item: object) -> dict | None:
    if not isinstance(item, dict):
        return None
    song_id = str(item.get("id") or "").strip()
    if not song_id.isdigit() or len(song_id) > 20:
        return None
    attrs = item.get("attributes")
    if not isinstance(attrs, dict):
        attrs = {}
    traits = [str(t).lower() for t in (attrs.get("audioTraits") or []) if isinstance(t, str)]
    atmos = "atmos" in traits
    hi_res = "hi-res-lossless" in traits
    lossless = hi_res or "lossless" in traits
    if atmos:
        audio_quality = "DOLBY_ATMOS"
    elif hi_res:
        audio_quality = "HI_RES_LOSSLESS"
    elif lossless:
        audio_quality = "LOSSLESS"
    else:
        audio_quality = None
    duration = attrs.get("durationInMillis")
    if not isinstance(duration, int) or isinstance(duration, bool) or duration <= 0:
        duration = None
    rating = str(attrs.get("contentRating") or "").strip().lower()
    explicit = True if rating == "explicit" else (False if rating else None)
    return {
        "id": song_id,
        "title": str(attrs.get("name") or ""),
        "artist": str(attrs.get("artistName") or ""),
        "album": str(attrs.get("albumName") or ""),
        "duration_ms": duration,
        "isrc": str(attrs.get("isrc") or "") or None,
        "artwork_url": _artwork_url(attrs.get("artwork")) or None,
        "explicit": explicit,
        "atmos": atmos,
        "audio_quality": audio_quality,
    }


def search(state_dir: str, query: str, limit: int = 20) -> str:
    """Catalog song search through the public AMP API (amp-api.music.apple.com)."""
    with _LOCK:
        try:
            term = str(query or "").strip()
            if not term:
                return _json({"results": []})
            try:
                count = max(1, min(int(limit), 25))
            except Exception as exc:
                _ignore_exception(exc)
                count = 20
            sd = str(Path(state_dir))
            if not _has_session(sd):
                return _json({"error": "signed_out"})
            rt = _runtime(sd, timeout=30.0, retries=2)
            country = _country(_session_storefront(sd)) or "us"
            url = "%s/v1/catalog/%s/search?term=%s&types=songs&limit=%d" % (
                _AMP_HOST,
                country,
                quote(term, safe=""),
                count,
            )
            call = rt._http_callable()
            response = None
            for attempt in range(2):
                token, mut = _amp_token(rt, sd, force=attempt > 0)
                headers = {
                    "Authorization": "Bearer " + token,
                    "Origin": _AMP_ORIGIN,
                    "Accept": "application/json",
                }
                if mut:
                    headers["Media-User-Token"] = mut
                response = call(url, b"", headers, "GET")
                if response.status not in (401, 403):
                    break
            if response is None:
                return _json({"error": "upstream_error", "message": "no response"})
            if response.status in (401, 403):
                return _json({"error": "signed_out", "message": "search HTTP %s" % response.status})
            if response.status != 200:
                return _json({"error": "upstream_error", "message": "search HTTP %s" % response.status})
            try:
                doc = json.loads(response.text())
            except Exception as exc:
                return _json({"error": "upstream_error", "message": _message(exc)})
            songs = ((doc.get("results") or {}).get("songs") or {}).get("data") or []
            results = []
            for item in songs:
                parsed = _parse_song(item)
                if parsed is not None:
                    results.append(parsed)
            return _json({"results": results})
        except Exception as exc:
            if _is_session_error(exc):
                return _json({"error": "signed_out", "message": _message(exc)})
            return _json({"error": "upstream_error", "message": _message(exc)})


def _alac_config(path: str) -> tuple[int | None, int | None]:
    """Read (bit_depth, sample_rate) from the ALACSpecificConfig box (or (None, None))."""
    try:
        with open(path, "rb") as handle:
            data = handle.read(4 * 1024 * 1024)
        start = 0
        while True:
            index = data.find(b"alac", start)
            if index < 4:
                return None, None
            size = int.from_bytes(data[index - 4 : index], "big")
            if size == 36 and index + 32 <= len(data):
                depth = data[index + 4 + 9]
                rate = int.from_bytes(data[index + 28 : index + 32], "big")
                valid_depth = int(depth) if depth in (16, 20, 24, 32) else None
                valid_rate = rate if 8000 <= rate <= 384000 else None
                if valid_depth is not None or valid_rate is not None:
                    return valid_depth, valid_rate
            start = index + 4
    except OSError:
        return None, None


def _alac_bit_depth(path: str) -> int | None:
    """Read the ALACSpecificConfig bit depth from the downloaded MP4 (or None)."""
    return _alac_config(path)[0]


def _describe_output(path: str, actual: str, variant: str) -> dict:
    from hiro.live import inspect_mp4_artifact

    info = inspect_mp4_artifact(path)
    box_codec = str(info.get("codec") or "").lower()
    sample_rate = info.get("sample_rate")
    duration_ms = info.get("duration_ms")
    codec = box_codec
    if codec == "mp4a":
        codec = "aac"
    elif codec == "ec-3":
        codec = "eac3"
    elif codec == "ac-3":
        codec = "ac3"
    if not codec:
        if actual == "aac":
            codec = "aac"
        elif actual in ("alac", "hi-res"):
            codec = "alac"
        elif actual in ("atmos", "ac3"):
            codec = "eac3"
    bit_depth = None
    if codec == "alac":
        match = re.search(r"audio-alac[^/?#\"'\s]*", variant or "")
        if match:
            try:
                from hiro.m3u8 import parse_alac_audio_group

                parsed = parse_alac_audio_group(match.group(0))
                if parsed:
                    sample_rate = sample_rate or parsed[0]
                    bit_depth = parsed[1]
            except Exception as exc:
                _ignore_exception(exc)
        cookie_depth, cookie_rate = _alac_config(path)
        if bit_depth is None:
            bit_depth = cookie_depth
        if sample_rate is None:
            sample_rate = cookie_rate
    return {
        "codec": codec or None,
        "sample_rate": int(sample_rate) if isinstance(sample_rate, int) and sample_rate > 0 else None,
        "bit_depth": int(bit_depth) if isinstance(bit_depth, int) and bit_depth > 0 else None,
        "duration_ms": int(duration_ms) if isinstance(duration_ms, int) and duration_ms > 0 else None,
        "bytes": int(info.get("bytes") or 0),
    }


def download(state_dir: str, track_id: str, quality: str, atmos: bool, out_path: str) -> str:
    """Download one track as a playable audio file written to ``out_path``."""
    target: Path | None = None
    try:
        tid = str(track_id or "").strip()
        if not tid.isdigit() or len(tid) > 20:
            return _json({"error": "bad_request", "message": "invalid track id"})
        tier = str(quality or "hires").strip().lower()
        if tier == "hi-res":
            tier = "hires"
        if tier not in _QUALITIES:
            tier = "hires"
        if tier == "hires" and bool(atmos):
            primary, priority = "atmos", ("alac", "aac")
        elif tier in ("hires", "lossless"):
            primary, priority = "alac", ("aac",)
        else:
            primary, priority = "aac", ("alac",)
        target = Path(str(out_path))
        if not target.is_absolute():
            return _json({"error": "bad_request", "message": "output path must be absolute"})
        started = time.perf_counter()
        timer = _PhaseTimer()
        sd = str(Path(state_dir))
        if not _has_session(sd):
            return _json({"error": "signed_out"})
        setup_started = time.perf_counter()
        rt = _runtime(sd, timeout=60.0, retries=2)
        timer.add("setup", time.perf_counter() - setup_started)
        target.parent.mkdir(parents=True, exist_ok=True)
        from hiro.runtime import MediaOutputs

        outputs = MediaOutputs(
            embed_lyrics=False,
            lyrics_sidecar=False,
            embed_artwork=False,
            artwork_sidecar=False,
        )
        ready_path = Path(str(target) + ".ready")
        for stale in (ready_path, Path(str(ready_path) + ".tmp")):
            try:
                stale.unlink()
            except OSError:
                pass
        patches = _install_timing(rt, timer)
        try:
            result = rt.run(
                _STORE_SONG % (_country(_session_storefront(sd)) or "us", tid),
                quality=primary,
                out=str(target),
                store_state=sd,
                overwrite=True,
                embed_metadata=False,
                embed_artwork=False,
                fetch_lyrics=False,
                save_sidecars=False,
                media_outputs=outputs,
                alac_repair=False,
                ffmpeg_verify=False,
                # Produce the defragmented, faststart M4A (ftyp -> moov -> free -> mdat) that the
                # player verified as playable. The growing raw-fMP4 stream (direct_write +
                # stream_ready_path) could not be played by Media3/Mochy, so playback waits for
                # the committed cache file and serves it with normal Range responses.
                faststart=True,
                progressive=True,
                concurrency=8,
                skip_precheck=True,
                quality_priority=priority,
                source="subplayback",
            )
        finally:
            patches.restore()
        if not isinstance(result, dict):
            raise RuntimeError("unexpected result")
        produced = Path(str(result.get("output") or target))
        if not produced.is_file() or produced.stat().st_size <= 0:
            raise RuntimeError("no output file")
        actual = str(result.get("quality") or primary).lower()
        variant = str(result.get("variant") or "")
        describe_started = time.perf_counter()
        described = _describe_output(str(produced), actual, variant)
        timer.add("describe", time.perf_counter() - describe_started)
        timings = timer.summary(time.perf_counter() - started)
        return _json({"output": str(produced), **described, "timings": timings})
    except Exception as exc:
        if target is not None:
            for cleanup in (target, Path(str(target) + ".ready"), Path(str(target) + ".ready.tmp")):
                try:
                    cleanup.unlink()
                except Exception as cleanup_exc:
                    _ignore_exception(cleanup_exc)
        if _is_session_error(exc):
            return _json({"error": "signed_out", "message": _describe_exception(exc)})
        if _is_device_limit(exc):
            return _json({"error": "device_limit", "message": _describe_exception(exc)})
        return _json({"error": "upstream_error", "message": _describe_exception(exc)})
