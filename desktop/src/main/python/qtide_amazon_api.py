"""Amazon Music mobile API client (Python port of the Amazon Music addon).

A direct port of the addon's ``src/amazon/{azapi,models,auth}.ts``
(https://github.com/itsmeadarsh2008/amazon-music-addon, MIT) onto ``httpx`` and
``cryptography``. Every request carries the ADP signature (PKCS#1 v1.5
RSA/SHA-256 over ``METHOD\\nPATH\\nDATE\\nBODY\\nADP_TOKEN``) and the account's
website cookies; endpoints and payloads are kept byte-for-byte where they
matter. Credentials are plain JSON-shaped dicts, serialized by the Kotlin
side into the encrypted secret store.
"""

from __future__ import annotations

import hashlib
import json
import secrets
import time
import uuid
from datetime import datetime, timedelta, timezone
from urllib.parse import parse_qsl, urlencode, urlsplit

import httpx
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding as asym_padding

APP_VERSION = "22.15.12"
HARLEY_VERSION = "3.12.3.86"
HARLEY_USER_AGENT = f"Harley/{HARLEY_VERSION} A1DL2DVDQVK3Q/{APP_VERSION}"
APP_USER_AGENT = f"MusicAndroid/{APP_VERSION}"
USER_AGENT = (
    "Mozilla/5.0 (Linux; Android 11; Pixel 5 Build/RD2A.211001.002; wv) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/108.0.5359.128 "
    "Mobile Safari/537.36"
)

MUSIC_DEVICE_TYPE = "A1DL2DVDQVK3Q"
MUSIC_ASSOC_HANDLE = "amzn_tiburon_na"
MUSIC_OFFICIAL_NAME = "Amazon Music"
MUSIC_APPLICATION = "MUSIC"

# ---------------------------------------------------------------------------
# Errors
# ---------------------------------------------------------------------------


class AmazonError(Exception):
    def __init__(self, message: str, cause: BaseException | None = None):
        super().__init__(message)
        self.cause = cause


class APIError(AmazonError):
    def __init__(self, type_: str, msg: str, payload: object):
        self.type = type_
        self.msg = msg
        self.payload = payload
        super().__init__(", ".join([type_, msg, js_string(payload)]))


class HttpError(AmazonError):
    def __init__(self, status: int, body_text: str, message: str | None = None):
        self.status = status
        self.body_text = body_text
        super().__init__(message if message is not None else f"HTTP {status}")


class NetworkError(AmazonError):
    pass


def error_text(error: BaseException) -> str:
    cause = getattr(error, "cause", None)
    if cause is not None and cause is not error:
        return f"{error} ({error_text(cause)})"
    return str(error)


# ---------------------------------------------------------------------------
# JS-like value helpers
# ---------------------------------------------------------------------------


def js_truthy(value: object) -> bool:
    if value is None or value is False:
        return False
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return value != 0 and value == value
    if isinstance(value, str):
        return value != ""
    return True


def js_string(value: object) -> str:
    if value is None:
        return "null"
    if value is True:
        return "true"
    if value is False:
        return "false"
    if isinstance(value, str):
        return value
    if isinstance(value, (int, float)):
        if isinstance(value, float) and value.is_integer():
            return str(int(value))
        return str(value)
    if isinstance(value, dict):
        return "[object Object]"
    if isinstance(value, (list, tuple)):
        return ",".join("" if v is None else js_string(v) for v in value)
    return str(value)


def js_number(value: object) -> float:
    if value is None:
        return 0.0
    if value is True:
        return 1.0
    if value is False:
        return 0.0
    if isinstance(value, (int, float)):
        return float(value)
    if isinstance(value, str):
        text = value.strip()
        if text == "":
            return 0.0
        try:
            return float(text)
        except ValueError:
            return float("nan")
    if isinstance(value, list):
        if not value:
            return 0.0
        if len(value) == 1:
            return js_number(js_string(value[0]))
        return float("nan")
    return float("nan")


def js_nullish(*values: object) -> object:
    for value in values:
        if value is not None:
            return value
    return None


def _js_parse_int(value: object, default: float | None = None) -> float:
    """``Number.parseInt(String(value), 10)`` prefix semantics (NaN when invalid)."""
    if isinstance(value, bool):
        text = "true" if value else "false"
    elif isinstance(value, (int, float)):
        if value != value:
            return float("nan")
        text = str(int(value)) if float(value).is_integer() else str(value)
    elif value is None:
        text = "null"
    else:
        text = str(value)
    text = text.lstrip(" \t\n\r\f\v\u00a0\ufeff")
    sign = 1
    if text[:1] in ("+", "-"):
        if text[0] == "-":
            sign = -1
        text = text[1:]
    digits = ""
    for ch in text:
        if ch.isdigit() and ch.isascii():
            digits += ch
        else:
            break
    if not digits:
        return float("nan")
    return float(sign * int(digits))


def parse_int(value: object, default: float = 0.0) -> float:
    parsed = _js_parse_int(value)
    if parsed != parsed:
        return default
    return parsed


def int_strict(value: object) -> int:
    """``int(value)`` of the addon: a strict-ish integer with a specific error."""
    if isinstance(value, bool):
        number: float = 1.0 if value else 0.0
    elif isinstance(value, (int, float)):
        number = float(value)
    else:
        number = _js_parse_int(value)
    if number != number or number in (float("inf"), float("-inf")):
        raise AmazonError(f"expected an integer, got {js_string(value)}")
    return int(number)


def compact_json(data: object) -> str:
    return json.dumps(data, ensure_ascii=False, separators=(",", ":"))


def iso_now(offset_seconds: float = 0.0) -> str:
    moment = datetime.now(timezone.utc) + timedelta(seconds=offset_seconds)
    return moment.isoformat(timespec="milliseconds").replace("+00:00", "Z")


def iso_from_epoch_ms(epoch_ms: float) -> str:
    moment = datetime.fromtimestamp(epoch_ms / 1000.0, tz=timezone.utc)
    return moment.isoformat(timespec="milliseconds").replace("+00:00", "Z")


def uuid_hex_upper() -> str:
    return uuid.uuid4().hex.upper()


def new_uuid() -> str:
    return str(uuid.uuid4())


def _b64url(data: bytes) -> str:
    import base64

    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def _b64(data: bytes) -> str:
    import base64

    return base64.b64encode(data).decode("ascii")


def build_device_serial() -> str:
    return uuid_hex_upper()


def create_code_verifier(length: int = 32) -> str:
    return _b64url(secrets.token_bytes(length))


def create_s256_code_challenge(verifier: str) -> str:
    return _b64url(hashlib.sha256(verifier.encode("utf-8")).digest())


def build_client_id(serial: str, device_type: str = MUSIC_DEVICE_TYPE) -> str:
    return f"{serial}#{device_type}".encode("utf-8").hex()


def build_oauth_url(code_verifier: str, region: dict, serial: str | None = None) -> tuple[str, str]:
    domain = "com"
    serial = serial if serial is not None else f"PIXEL5{build_device_serial()}"
    client_id = build_client_id(serial)
    code_challenge = create_s256_code_challenge(code_verifier)
    base_url = f"https://www.amazon.{domain}/ap/signin"
    return_to = f"https://www.amazon.{domain}/ap/maplanding"
    params: list[tuple[str, str]] = [
        ("openid.pape.max_auth_age", "0"),
        ("openid.identity", "http://specs.openid.net/auth/2.0/identifier_select"),
        ("accountStatusPolicy", "P1"),
        ("language", str(region.get("locale", "en_US"))),
        ("openid.return_to", return_to),
        ("openid.assoc_handle", MUSIC_ASSOC_HANDLE),
        ("openid.oa2.response_type", "code"),
        ("openid.mode", "checkid_setup"),
        ("openid.ns.pape", "http://specs.openid.net/extensions/pape/1.0"),
        ("openid.oa2.code_challenge_method", "S256"),
        ("openid.ns.oa2", f"http://www.amazon.{domain}/ap/ext/oauth/2"),
        ("openid.oa2.code_challenge", code_challenge),
        ("openid.oa2.scope", "device_auth_access"),
        ("openid.claimed_id", "http://specs.openid.net/auth/2.0/identifier_select"),
        ("openid.oa2.client_id", f"device:{client_id}"),
        ("disableLoginPrepopulate", "0"),
        ("openid.ns", "http://specs.openid.net/auth/2.0"),
        ("forceMobileLayout", "true"),
    ]
    if (
        region.get("region") != "NA"
        and region.get("country") != "AU"
        and region.get("country") != "IN"
    ):
        params.append(("marketPlaceId", str(region.get("marketplace_id", ""))))
    # URLSearchParams encodes spaces as `+`, which Python's urlencode does too.
    return f"{base_url}?{urlencode(params)}", serial


def extract_authorization_code(callback_url: str) -> str:
    trimmed = str(callback_url or "").strip()
    if not trimmed:
        raise AmazonError("Amazon Music login cancelled: no callback URL provided.")
    try:
        query = urlsplit(trimmed).query
    except ValueError as exc:
        raise AmazonError(f"Invalid callback URL: {exc}") from exc
    params = dict(parse_qsl(query, keep_blank_values=True))
    code = params.get("openid.oa2.authorization_code")
    if not code:
        raise AmazonError(
            "Amazon Music login failed: pasted URL does not contain an authorization code.\n"
            "Copy the full address bar URL from the page shown right after login (maplanding)."
        )
    return code


# ---------------------------------------------------------------------------
# Regions and credentials (models.ts)
# ---------------------------------------------------------------------------

_INIT_DATA: dict[str, list[tuple[str, str, str, str, str]]] = {
    "NA": [
        ("US", "ATVPDKIKX0DER", "United States of America", "en_US", "com"),
        ("CA", "A2EUQ1WTGCTBG2", "Canada", "en_CA", "ca"),
        ("MX", "A1AM78C64UM0Y8", "Mexico", "es_MX", "com.mx"),
        ("BR", "A2Q3Y263D00KWC", "Brazil", "es_BR", "com.br"),
        ("AR", "ATVPDKIKX0DER", "Argentina", "es_AR", "com"),
        ("BO", "ATVPDKIKX0DER", "Bolivia", "es_BO", "com"),
        ("CL", "ATVPDKIKX0DER", "Chile", "es_CL", "com"),
        ("CO", "ATVPDKIKX0DER", "Colombia", "es_CO", "com"),
        ("CR", "ATVPDKIKX0DER", "Costa Rica", "CR", "com"),
        ("DO", "ATVPDKIKX0DER", "Dominican Republic", "es_DO", "com"),
        ("EC", "ATVPDKIKX0DER", "Ecuador", "es_EC", "com"),
        ("SV", "ATVPDKIKX0DER", "El Salvador", "es_SV", "com"),
        ("GT", "ATVPDKIKX0DER", "Guatemala", "es_GT", "com"),
        ("HN", "ATVPDKIKX0DER", "Honduras", "es_HN", "com"),
        ("NI", "ATVPDKIKX0DER", "Nicaragua", "es_NI", "com"),
        ("PA", "ATVPDKIKX0DER", "Panama", "es_PA", "com"),
        ("PY", "ATVPDKIKX0DER", "Paraguay", "es_PY", "com"),
        ("UY", "ATVPDKIKX0DER", "Uruguay", "es_UY", "com"),
    ],
    "EU": [
        ("NL", "A1805IZSGTT6HS", "Netherlands", "nl_NL", "com"),
        ("IN", "A21TJRUUN4KGV", "India", "hi_IN", "in"),
        ("GB", "A1F83G8C2ARO7P", "United Kingdom", "en_GB", "co.uk"),
        ("ES", "A1RKKUPIHCS9HS", "Spain", "es_ES", "es"),
        ("FR", "A13V1IB3VIYZZH", "France", "fr_FR", "fr"),
        ("IT", "APJ6JRA9NG5V4", "Italy", "it_IT", "it"),
        ("DE", "A1PA6795UKMFR9", "Germany", "de_DE", "de"),
        ("AT", "A1PA6795UKMFR9", "Austria", "de_AT", "de"),
        ("BE", "ATVPDKIKX0DER", "Belgium", "fr_BE", "com"),
        ("BG", "ATVPDKIKX0DER", "Bulgaria", "bg_BG", "com"),
        ("CY", "ATVPDKIKX0DER", "Cyprus", "el_CY", "com"),
        ("CZ", "ATVPDKIKX0DER", "Czech Republic", "cs_CZ", "com"),
        ("EE", "ATVPDKIKX0DER", "Estonia", "et_EE", "com"),
        ("FI", "ATVPDKIKX0DER", "Finland", "fi_FI", "com"),
        ("GR", "ATVPDKIKX0DER", "Greece", "el_GR", "com"),
        ("HU", "ATVPDKIKX0DER", "Hungary", "hu_HU", "com"),
        ("IS", "ATVPDKIKX0DER", "Iceland", "is_IS", "com"),
        ("IE", "ATVPDKIKX0DER", "Ireland", "ga_IE", "com"),
        ("LV", "ATVPDKIKX0DER", "Latvia", "lv_LV", "com"),
        ("LI", "ATVPDKIKX0DER", "Liechtenstein", "de_LI", "com"),
        ("LT", "ATVPDKIKX0DER", "Lithuania", "lt_LT", "com"),
        ("LU", "ATVPDKIKX0DER", "Luxembourg", "fr_LU", "com"),
        ("MT", "ATVPDKIKX0DER", "Malta", "mt_MT", "com"),
        ("PL", "A1C3SOZRARQ6R3", "Poland", "pl_PL", "com"),
        ("PT", "ATVPDKIKX0DER", "Portugal", "pt_PT", "com"),
        ("SK", "ATVPDKIKX0DER", "Slovakia", "sk_SK", "com"),
        ("SE", "A2NODRKZP88ZB9", "Sweden", "sv_SE", "com"),
    ],
    "FE": [
        ("JP", "A1VC38T7YXB528", "Japan", "ja_JP", "co.jp"),
        ("AU", "A39IBJ37TRP1C6", "Australia", "en_AU", "com.au"),
        ("NZ", "A39IBJ37TRP1C6", "New Zealand", "en_NZ", "com.au"),
    ],
}

KNOWN_REGIONS: dict[str, dict] = {}
for _continent, _rows in _INIT_DATA.items():
    for _country, _marketplace_id, _pretty_name, _locale, _tld in _rows:
        KNOWN_REGIONS[_country] = {
            "region": _continent,
            "country": _country,
            "marketplace_id": _marketplace_id,
            "pretty_name": _pretty_name,
            "locale": _locale,
            "domain_tld": _tld,
        }


def get_region_by_country(country: str) -> dict:
    selected = KNOWN_REGIONS.get(str(country or "").upper())
    if selected is None:
        raise AmazonError(f"Requested country is not known! {country}")
    return dict(selected)


def region_from_json(raw: dict | None) -> dict:
    raw = raw or {}
    region = raw.get("region")
    return {
        "region": region if region is not None else "NA",
        "country": js_string(raw.get("country") if raw.get("country") is not None else ""),
        "marketplace_id": js_string(raw.get("marketplace_id") if raw.get("marketplace_id") is not None else ""),
        "pretty_name": js_string(raw.get("pretty_name") if raw.get("pretty_name") is not None else ""),
        "locale": js_string(raw.get("locale") if raw.get("locale") is not None else "en_US"),
        "domain_tld": js_string(raw.get("domain_tld") if raw.get("domain_tld") is not None else "com"),
    }


CREDENTIAL_KEYS = (
    "adp_token",
    "device_private_key",
    "access_token",
    "refresh_token",
    "expires",
    "website_cookies",
    "store_authentication_cookie",
    "customer_info",
    "device_info",
    "customer_id",
    "tier",
    "account_region",
)


def is_credentials_shaped(value: object) -> bool:
    return isinstance(value, dict) and all(key in value for key in CREDENTIAL_KEYS)


def credentials_from_json(raw: dict) -> dict:
    data = dict(raw)
    data.pop("web_client_config", None)
    data.pop("tld", None)
    device_raw = data.pop("device_info", None)
    region_raw = data.pop("account_region", None)
    creds = data
    if device_raw:
        creds["device_info"] = dict(device_raw)
    if region_raw:
        creds["account_region"] = region_from_json(region_raw)
    else:
        creds["account_region"] = None
    if "customer_id" not in creds:
        creds["customer_id"] = None
    if "tier" not in creds:
        creds["tier"] = None
    return creds


def access_token_expired(creds: dict) -> bool:
    return _parse_iso_ms(creds.get("expires")) < time.time() * 1000.0


def _parse_iso_ms(value: object) -> float:
    text = str(value or "").strip()
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    try:
        moment = datetime.fromisoformat(text)
    except ValueError:
        return float("nan")
    if moment.tzinfo is None:
        moment = moment.replace(tzinfo=timezone.utc)
    return moment.timestamp() * 1000.0


def normalize_device_private_key(raw: str) -> str:
    from cryptography.hazmat.primitives.serialization import load_der_private_key, load_pem_private_key

    text = str(raw or "")
    if "-----BEGIN" in text:
        key = load_pem_private_key(text.encode("utf-8"), password=None)
    else:
        import base64

        der = base64.b64decode(text)
        key = load_der_private_key(der, password=None)
    return key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.TraditionalOpenSSL,
        serialization.NoEncryption(),
    ).decode("ascii")


def account_info_of(creds: dict) -> dict:
    region = creds.get("account_region")
    customer = creds.get("customer_info")
    name = "Unknown"
    if isinstance(customer, dict) and customer.get("name") is not None:
        name = js_string(customer.get("name"))
    country = region.get("country") if isinstance(region, dict) else None
    pretty = region.get("pretty_name") if isinstance(region, dict) else None
    return {"name": name, "country": country, "region": pretty}


# ---------------------------------------------------------------------------
# HTTP transport (util/http.ts)
# ---------------------------------------------------------------------------

HTTP_TIMEOUT_SECONDS = 30.0

_CLIENT: httpx.Client | None = None


def _client() -> httpx.Client:
    global _CLIENT
    if _CLIENT is None:
        _CLIENT = httpx.Client(
            http2=True,
            timeout=httpx.Timeout(HTTP_TIMEOUT_SECONDS),
            follow_redirects=True,
        )
    return _CLIENT


def close_client() -> None:
    global _CLIENT
    if _CLIENT is not None:
        try:
            _CLIENT.close()
        except Exception:
            pass
        _CLIENT = None


class ApiResponse:
    def __init__(self, status: int, status_text: str, headers: httpx.Headers, body: bytes, url: str):
        self.status = status
        self.status_text = status_text
        self.headers = headers
        self.body = body
        self.url = url

    @property
    def ok(self) -> bool:
        return 200 <= self.status < 300

    def text(self) -> str:
        return self.body.decode("utf-8", errors="replace")

    def json(self) -> object:
        return json.loads(self.text())


def http_request(
    url: str,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    body: str | bytes | None = None,
    timeout: float = HTTP_TIMEOUT_SECONDS,
) -> ApiResponse:
    headers = dict(headers or {})
    if isinstance(body, str):
        payload: bytes | None = body.encode("utf-8")
    else:
        payload = body
    try:
        response = _client().request(
            method,
            url,
            headers=headers,
            content=payload,
            timeout=httpx.Timeout(timeout),
        )
        return ApiResponse(
            response.status_code,
            response.reason_phrase,
            response.headers,
            response.content,
            str(response.url) or url,
        )
    except Exception as exc:  # transport failure (httpx.HTTPError, ssl, timeout)
        raise NetworkError(f"request to {url} failed: {exc}", exc) from exc


def sleep(ms: int) -> None:
    time.sleep(ms / 1000.0)


# ---------------------------------------------------------------------------
# Signing
# ---------------------------------------------------------------------------


def add_signing_headers(headers: dict[str, str], spec: dict, private_key, adp_token: str) -> None:
    date = iso_now()
    parts = urlsplit(spec["url"])
    raw_path = parts.path + (f"?{parts.query}" if parts.query else "")
    data = f"{spec['method']}\n{raw_path}\n{date}\n{spec.get('body') or ''}\n{adp_token}"
    signature = private_key.sign(data.encode("utf-8"), asym_padding.PKCS1v15(), hashes.SHA256())
    headers["x-adp-token"] = adp_token
    headers["x-adp-alg"] = "SHA256withRSA:1.0"
    headers["x-adp-signature"] = f"{_b64(signature)}:{date}"


def build_cookie_header(cookies: dict) -> str:
    return "; ".join(f"{name}={value}" for name, value in (cookies or {}).items())


def next_token_for_category(category: dict) -> str | None:
    for key in ("nextPageToken", "pageToken", "nextToken"):
        token = category.get(key)
        if js_truthy(token):
            return js_string(token)
    stack: list[object] = [category]
    while stack:
        current = stack.pop()
        if isinstance(current, dict):
            for key, value in current.items():
                lower = str(key).lower()
                if "token" in lower and "next" in lower and js_truthy(value):
                    return js_string(value)
                if js_truthy(value) and isinstance(value, (dict, list)):
                    stack.append(value)
        elif isinstance(current, list):
            for item in current:
                if isinstance(item, (dict, list)):
                    stack.append(item)
    return None


# ---------------------------------------------------------------------------
# Session
# ---------------------------------------------------------------------------


class AmazonSession:
    def __init__(self, credentials: dict):
        self.credentials = credentials
        self.private_key = _load_private_key(credentials["device_private_key"])
        self._status_cache: tuple[float, dict] | None = None

    # ---- request plumbing -------------------------------------------------

    def _send(self, spec: dict) -> ApiResponse:
        headers = dict(spec["headers"])
        if self.credentials.get("account_region"):
            headers["Cookie"] = build_cookie_header(self.credentials.get("website_cookies") or {})
        if spec.get("sign"):
            add_signing_headers(headers, spec, self.private_key, str(self.credentials.get("adp_token") or ""))
        return http_request(spec["url"], spec["method"], headers, spec.get("body"))

    def _wait_for_response(self, spec: dict) -> ApiResponse:
        attempt = 0
        resp: ApiResponse | None = None
        last_error: BaseException | None = None
        while attempt <= 5:
            attempt += 1
            resp = None
            try:
                resp = self._send(spec)
                if resp.status >= 400:
                    raise HttpError(resp.status, resp.text(), f"HTTP {resp.status} for {spec['url']}")
                return resp
            except Exception as exc:
                if resp is not None and resp.status == 400:
                    return resp
                last_error = exc
                sleep(2000)
                continue
        if last_error is not None:
            raise last_error
        raise AmazonError("request failed")

    def post(
        self,
        url: str,
        data: object,
        headers: dict[str, str] | None = None,
        *,
        add_default_stratus_headers: bool = True,
        sign: bool = True,
    ) -> ApiResponse:
        headers = dict(headers or {})
        if add_default_stratus_headers:
            final_headers: dict[str, str] = {
                "User-Agent": APP_USER_AGENT,
                "android-app-version": APP_VERSION,
                "content-encoding": "amz-1.0",
                "accept": "application/json",
                "accept-encoding": "gzip",
                "accept-charset": "utf-8",
                "content-type": "application/json; charset=UTF-8",
            }
            final_headers.update(headers)
        else:
            final_headers = headers
        body = compact_json(data)
        spec_headers = dict(final_headers)
        if "content-type" not in spec_headers:
            spec_headers["content-type"] = "application/json; charset=UTF-8"
        spec = {
            "method": "POST",
            "url": url,
            "headers": spec_headers,
            "body": body,
            "sign": sign,
        }
        return self._wait_for_response(spec)

    def get(self, url: str, headers: dict[str, str] | None = None) -> ApiResponse:
        merged: dict[str, str] = {
            "User-Agent": APP_USER_AGENT,
            "X-Amz-RequestId": new_uuid(),
        }
        merged.update(headers or {})
        spec = {
            "method": "GET",
            "url": url,
            "headers": merged,
            "body": None,
            "sign": False,
        }
        return self._wait_for_response(spec)

    # ---- account ----------------------------------------------------------

    def initialize(self) -> None:
        status = self.get_account_status()
        if not self.credentials.get("account_region"):
            customer_account = status.get("customerAccount") if isinstance(status, dict) else None
            account_info = customer_account.get("accountInfo") if isinstance(customer_account, dict) else None
            territory = account_info.get("musicTerritory") if isinstance(account_info, dict) else None
            self.credentials["account_region"] = get_region_by_country(js_string(territory if territory is not None else ""))
        self.credentials["tier"] = self.get_account_subscription_tier(status)

    def get_account_status(self) -> dict:
        now_ms = time.time() * 1000.0
        if self._status_cache is not None and now_ms - self._status_cache[0] < 60_000:
            return self._status_cache[1]
        region = self.credentials.get("account_region")
        customer_info = self.credentials.get("customer_info")
        home_region_raw = None
        if isinstance(customer_info, dict):
            home_region_raw = customer_info.get("home_region")
        if home_region_raw is None:
            home_region_raw = region.get("region") if isinstance(region, dict) else None
        if home_region_raw is None:
            home_region_raw = "NA"
        home_region = js_string(home_region_raw)
        device_info = self.credentials.get("device_info") or {}
        resp = self.post(
            f"https://music.amazon.com/{home_region}/api/stratus/",
            {
                "customerId": self.credentials.get("customer_id"),
                "deviceId": device_info.get("device_serial_number"),
                "deviceType": MUSIC_DEVICE_TYPE,
                "ipAddress": None,
                "verbose": True,
            },
            {
                "x-amz-target": "com.amazon.stratus.StratusServiceExternal.isAccountValid",
                "x-amzn-requestid": new_uuid(),
            },
        )
        value = resp.json()
        self._status_cache = (time.time() * 1000.0, value)
        return value

    def get_account_subscription_tier(self, status: dict | None = None) -> str:
        status = status if status is not None else self.get_account_status()
        customer_account = status.get("customerAccount") if isinstance(status, dict) else None
        benefits = customer_account.get("customerBenefits") if isinstance(customer_account, dict) else None
        if not isinstance(benefits, dict):
            benefits = {}
        if benefits.get("HAWKFIRE_KATANA_ACCESS") == "true" and benefits.get("HAWKFIRE_PLAYBACK_ACCESS") == "true":
            return "UNLIMITED"
        if benefits.get("PRIME_MUSIC_BROWSE") == "true" and benefits.get("PRIME_MUSIC_CONTENT_ACCESS") == "true":
            return "PRIME"
        return "FREE"

    def refresh_access_token(self, force: bool = False) -> None:
        if force or access_token_expired(self.credentials):
            if not self.credentials.get("refresh_token"):
                raise AmazonError("No refresh token found. Can't refresh access token.")
            region = self.credentials.get("account_region") or {}
            body = {
                "app_name": "Amazon Music",
                "app_version": APP_VERSION,
                "source_token": self.credentials.get("refresh_token"),
                "requested_token_type": "access_token",
                "source_token_type": "refresh_token",
            }
            resp = self.post(
                f"https://api.amazon.{region.get('domain_tld')}/auth/token",
                body,
                {},
                sign=False,
            )
            if resp.status >= 400:
                raise HttpError(resp.status, resp.text())
            resp_dict = resp.json()
            self.credentials["access_token"] = resp_dict.get("access_token")
            self.credentials["expires"] = iso_from_epoch_ms(time.time() * 1000.0 + int_strict(resp_dict.get("expires_in")) * 1000.0)

    def list_devices(self) -> ApiResponse:
        region = self.credentials.get("account_region") or {}
        device_info = self.credentials.get("device_info") or {}
        return self.post(
            f"https://music.amazon.{region.get('domain_tld')}/{region.get('region')}/api/stratus/",
            {
                "customerId": None,
                "deviceId": device_info.get("device_serial_number"),
                "deviceType": device_info.get("device_type"),
            },
            {
                "x-amz-target": "com.amazon.stratus.StratusServiceExternal.listDevicesByCustomerId",
                "x-amzn-requestid": new_uuid(),
            },
        )

    def authorize_device(self, device_serial: str | None = None, home_region: str | None = None, domain: str | None = None) -> ApiResponse:
        region = self.credentials.get("account_region") or {}
        device_info = self.credentials.get("device_info") or {}
        type_ = MUSIC_DEVICE_TYPE
        serial = device_serial if device_serial is not None else device_info.get("device_serial_number")
        home = home_region if home_region is not None else region.get("region")
        tld = domain if domain is not None else region.get("domain_tld")
        return self.post(
            f"https://music.amazon.{tld}/{home}/api/stratus/",
            {
                "capabilities": ["RETRIEVE_OWNED_CONTENT", "RETRIEVE_ROBIN_CONTENT"],
                "customerInfo": {"customerId": "", "deviceId": serial, "deviceType": type_},
                "deviceId": serial,
                "deviceType": type_,
                "targetDeviceId": serial,
                "targetDeviceType": type_,
            },
            {
                "x-amz-target": "com.amazon.stratus.StratusServiceExternal.authorizeDevice",
                "x-amzn-RequestId": new_uuid(),
            },
        )

    # ---- catalogue --------------------------------------------------------

    def search(
        self,
        query: str,
        asins: list[str] | None = None,
        search_types: list[str] | None = None,
        limit: int | None = None,
        region_to_use: dict | None = None,
    ) -> object:
        region = region_to_use if region_to_use is not None else self.credentials.get("account_region")
        if not region:
            raise APIError("search", "account region is not set", None)
        search_types = search_types if search_types is not None else ["catalog_album"]
        requested_limit = limit if isinstance(limit, int) and limit > 0 else 50
        page_size = max(1, min(requested_limit, 100))
        max_pages = 100
        page_tokens: dict[str, str | None] = {t: None for t in search_types}
        seen_asins: set[str] = set()
        collected: list[dict] = []
        url = f"https://music.amazon.{region.get('domain_tld')}/{region.get('region')}/api/textsearch/search/v1_1/"
        device_info = self.credentials.get("device_info") or {}

        for _page in range(max_pages):
            result_specs = []
            for label_type in search_types:
                result_specs.append(
                    {
                        "contentRestrictions": {
                            "allowedParentalControls": {"hasExplicitLanguage": True},
                            "assetQuality": {"quality": []},
                            "contentTier": "UNLIMITED" if region.get("country") != "IN" else "PRIME",
                            "eligibility": None,
                        },
                        "documentSpecs": [
                            {
                                "fields": [
                                    "__default",
                                    "parentalControls.hasExplicitLanguage",
                                    "contentTier",
                                    "artOriginal",
                                    "contentEncoding",
                                ],
                                "filters": None,
                                "type": label_type,
                            }
                        ],
                        "label": label_type,
                        "maxResults": page_size,
                        "pageToken": page_tokens.get(label_type),
                        "topHitSpec": None,
                    }
                )
            response = self.post(
                url,
                {
                    "customerIdentity": {
                        "customerId": self.credentials.get("customer_id"),
                        "deviceId": device_info.get("device_serial_number"),
                        "deviceType": MUSIC_DEVICE_TYPE,
                        "musicRequestIdentityContextToken": None,
                        "sessionId": "123-1234567-5555555",
                    },
                    "explain": None,
                    "features": {
                        "spellCorrection": {"accepted": None, "allowCorrection": True, "rejected": None},
                        "spiritual": None,
                        "upsell": {"allowUpsellForCatalogContent": False},
                    },
                    "locale": region.get("locale"),
                    "musicTerritory": region.get("country"),
                    "query": query,
                    "queryMetadata": None,
                    "resultSpecs": result_specs,
                },
                {
                    "x-amz-target": "com.amazon.tenzing.textsearch.v1_1.TenzingTextSearchServiceExternalV1_1.search",
                    "User-Agent": APP_USER_AGENT,
                    "X-Amz-Requestid": new_uuid().lower(),
                },
            )
            resp_json = response.json()
            results = resp_json.get("results") if isinstance(resp_json, dict) else None
            if not results or (isinstance(results, (dict, list)) and len(results) == 0):
                break
            categories = results.values() if isinstance(results, dict) else results
            next_page_tokens: dict[str, str | None] = {}
            docs_added = 0
            for category in categories:
                if not isinstance(category, dict):
                    continue
                label_raw = category.get("label")
                label = js_string(label_raw if label_raw is not None else "")
                if label:
                    next_page_tokens[label] = next_token_for_category(category)
                total = category.get("totalHitCount")
                if js_number(total if total is not None else 0) == 0:
                    continue
                hits = category.get("hits") or []
                if not isinstance(hits, list):
                    continue
                for hit in hits:
                    raw_doc = hit.get("document") if isinstance(hit, dict) else None
                    document = dict(raw_doc) if isinstance(raw_doc, dict) else {}
                    if not document:
                        continue
                    key_raw = js_nullish(
                        document.get("asin"),
                        document.get("seriesAsin"),
                        document.get("artistAsin"),
                        document.get("albumAsin"),
                        "",
                    )
                    dedupe_key = js_string(key_raw)
                    if dedupe_key and dedupe_key in seen_asins:
                        continue
                    if dedupe_key:
                        seen_asins.add(dedupe_key)
                    collected.append(document)
                    docs_added += 1
            if asins is not None:
                for asin in asins:
                    for doc in collected:
                        values = {
                            js_string(doc.get(item))
                            for item in ("albumAsin", "artistAsin", "asin", "seriesAsin")
                            if doc.get(item) is not None
                        }
                        if js_string(asin) in values:
                            return doc
            elif len(collected) >= requested_limit:
                return collected[:requested_limit]
            page_tokens = {t: next_page_tokens.get(t) for t in search_types}
            has_more = any(js_truthy(token) for token in page_tokens.values())
            if not has_more or docs_added == 0:
                break
        if asins is not None:
            return {}
        return collected[:requested_limit] if collected else {}

    def get_tracks_manifest_chunk(self, asins: list[str], region_to_use: dict, force3d: bool | None = None) -> list[dict]:
        device_info = self.credentials.get("device_info") or {}
        content_id_list = [{"identifier": asin, "identifierType": "ASIN"} for asin in asins]
        music_agent = f"Harley/{HARLEY_VERSION} Harley/{APP_VERSION} ( {new_uuid()} {asins[0] if asins else ''} )"
        response = self.post(
            f"https://music.amazon.{region_to_use.get('domain_tld')}/{region_to_use.get('region')}/api/dmls/getDashManifestsV2",
            {
                "appInfo": {"musicAgent": music_agent},
                "contentIdList": content_id_list,
                "contentProtectionList": ["GROUP_PSSH", "TRACK_PSSH"],
                "customerInfo": {
                    "entitlementList": ["NIGHTWING", "SONIC_RUSH", "HAWKFIRE", "ROBIN", "KATANA", "MERCURY"],
                    "marketplaceId": region_to_use.get("marketplace_id"),
                    "territoryId": region_to_use.get("country"),
                },
                "customerId": self.credentials.get("customer_id"),
                "deviceToken": {
                    "deviceId": device_info.get("device_serial_number"),
                    "deviceTypeId": MUSIC_DEVICE_TYPE,
                },
                "musicDashVersionList": ["SIREN_KATANA"],
                "try3dAsinSubstitution": bool(force3d),
                "tryAsinSubstitution": True,
            },
            {
                "User-Agent": HARLEY_USER_AGENT,
                "X-Amz-Requestid": new_uuid(),
                "X-Amz-Target": "com.amazon.digitalmusiclocator.DigitalMusicLocatorServiceExternal.getDashManifestsV2",
                "Accept": "application/json, text/javascript, */*",
            },
        )
        resp_dict = response.json()
        responses = resp_dict.get("contentResponseList") if isinstance(resp_dict, dict) else None
        first_status = None
        if isinstance(responses, list) and responses and isinstance(responses[0], dict):
            first_status = responses[0].get("contentResponseStatusCode")
        if response.status != 200 or first_status != "SUCCESS":
            raise AmazonError(f"Failed to get track manifest: {response.status} {response.text()}")
        return responses if isinstance(responses, list) else []

    def get_license_response(self, asin: str, challenge: str, drm_type: str = "WIDEVINE") -> str:
        region = self.credentials.get("account_region") or {}
        device_info = self.credentials.get("device_info") or {}
        response = self.post(
            f"https://music.amazon.{region.get('domain_tld')}/{region.get('region')}/api/dmls/getLicenseForPlaybackV2",
            {
                "DrmType": str(drm_type),
                "appInfo": {
                    "musicAgent": f"Harley/{HARLEY_VERSION} Harley/{APP_VERSION} ( {new_uuid()} {asin} )"
                },
                "deviceToken": {
                    "deviceId": device_info.get("device_serial_number"),
                    "deviceTypeId": MUSIC_DEVICE_TYPE,
                },
                "licenseChallenge": challenge,
                "persistent": False,
            },
            {
                "User-Agent": USER_AGENT,
                "X-Amz-requestid": new_uuid(),
                "X-Amz-Target": "com.amazon.digitalmusiclocator.DigitalMusicLocatorServiceExternal.getLicenseForPlaybackV2",
                "Origin": f"https://music.amazon.{region.get('domain_tld')}",
                "Referer": f"https://music.amazon.{region.get('domain_tld')}/",
            },
        )
        if response.status != 200:
            raise AmazonError(f"Failed to get license: {response.status} {response.text()}")
        payload = response.json()
        return payload.get("license") if isinstance(payload, dict) else None


def _load_private_key(pem: str):
    from cryptography.hazmat.primitives.serialization import load_pem_private_key

    return load_pem_private_key(str(pem).encode("utf-8"), password=None)


# ---------------------------------------------------------------------------
# Registration (login)
# ---------------------------------------------------------------------------


def register_device(
    authorization_code: str,
    code_verifier: str,
    serial: str,
    region: dict,
) -> AmazonSession:
    device_name = f"ripperino {secrets.token_hex(16)} Android Device (MP3)"
    body = {
        "requested_token_type": ["bearer", "mac_dms", "website_cookies", "store_authentication_cookie"],
        "cookies": {"website_cookies": [], "domain": f".amazon.{region.get('domain_tld')}"},
        "registration_data": {
            "domain": "Device",
            "app_version": APP_VERSION,
            "device_serial": serial,
            "device_type": MUSIC_DEVICE_TYPE,
            "device_name": device_name,
            "os_version": "11",
            "software_version": "523160014",
            "device_model": "Pixel 5",
            "app_name": MUSIC_OFFICIAL_NAME,
        },
        "auth_data": {
            "client_id": build_client_id(serial),
            "authorization_code": authorization_code,
            "code_verifier": code_verifier,
            "code_algorithm": "SHA-256",
            "client_domain": "DeviceLegacy",
        },
        "requested_extensions": ["device_info", "customer_info"],
    }
    resp = http_request(
        f"https://api.amazon.{region.get('domain_tld')}/auth/register",
        "POST",
        {"content-type": "application/json"},
        compact_json(body),
    )
    resp_json = resp.json()
    if resp.status != 200:
        raise AmazonError(compact_json(resp_json))
    success = None
    if isinstance(resp_json, dict):
        response_obj = resp_json.get("response")
        if isinstance(response_obj, dict):
            success = response_obj.get("success")
    if not success:
        raise AmazonError(f"register: unexpected response {resp.text()}")
    tokens = success.get("tokens") or {}
    mac_dms = tokens.get("mac_dms") or {}
    adp_token = mac_dms.get("adp_token")
    device_private_key = normalize_device_private_key(str(mac_dms.get("device_private_key") or ""))
    bearer = tokens.get("bearer") or {}
    expires = iso_from_epoch_ms(time.time() * 1000.0 + int_strict(bearer.get("expires_in")) * 1000.0)
    extensions = success.get("extensions") or {}
    device_info = extensions.get("device_info") or {}
    customer_info = extensions.get("customer_info") or {}
    website_cookies: dict[str, str] = {}
    for cookie in tokens.get("website_cookies") or []:
        if isinstance(cookie, dict):
            website_cookies[js_string(cookie.get("Name"))] = js_string(cookie.get("Value")).replace('"', "")
    credentials = {
        "adp_token": adp_token,
        "device_private_key": device_private_key,
        "access_token": bearer.get("access_token"),
        "refresh_token": bearer.get("refresh_token"),
        "expires": expires,
        "website_cookies": website_cookies,
        "store_authentication_cookie": tokens.get("store_authentication_cookie"),
        "device_info": {
            "device_name": js_string(device_info.get("device_name")),
            "device_serial_number": js_string(device_info.get("device_serial_number")),
            "device_type": js_string(device_info.get("device_type")),
        },
        "customer_info": customer_info,
        "customer_id": None,
        "tier": None,
        "account_region": None,
    }
    session = AmazonSession(credentials)
    session.initialize()
    return session


# ---------------------------------------------------------------------------
# Session lifecycle helpers (auth.ts)
# ---------------------------------------------------------------------------


def ready_session(credentials: dict) -> AmazonSession:
    session = AmazonSession(credentials)
    if not credentials.get("account_region") or not credentials.get("tier"):
        session.initialize()
    if access_token_expired(credentials):
        session.refresh_access_token(force=True)
    return session
