#!/usr/bin/env python3
"""Offline staging tool for Mizutama TV Android APK updates.

Validates a signed release APK with local `apksigner` and `aapt` against an
isolated sibling temp copy, then creates a new output directory containing only
`latest.json` and `v{versionCode}/MizutamaTV.apk`.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import hmac
import ipaddress
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
from typing import BinaryIO, Optional, Sequence
from urllib.parse import urlsplit

SCHEMA_VERSION = 1
EXPECTED_PACKAGE_NAME = "com.tamako.mizutama.tv"
EXPECTED_MIN_SDK = 31
MIN_TARGET_SDK = 35
MIN_VERSION_CODE = 1
MAX_VERSION_CODE = 2_100_000_000
MAX_APK_SIZE = 32 * 1024 * 1024
MAX_PREVIOUS_SIZE = 4096
MAX_BASE_URL_LENGTH = 256
MAX_GITHUB_REPO_LENGTH = 140
EXPECTED_BASE_PATH = "/mizutama/tv/"
UPDATE_BASE_META_NAME = "com.tamako.mizutama.tv.UPDATE_BASE"
STAGED_APK_FILENAME = "MizutamaTV.apk"
LATEST_FILENAME = "latest.json"
SUBPROCESS_TIMEOUT_SECONDS = 60
COPY_CHUNK_SIZE = 65536
ANDROID_NS_URI = "http://schemas.android.com/apk/res/android"
REQUIRED_PERMISSIONS = frozenset({
    "android.permission.INTERNET",
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION",
    "android.permission.ACCESS_NETWORK_STATE",
})
EXPECTED_MANIFEST_KEYS = (
    "schema", "packageName", "versionCode", "versionName", "minSdk", "size", "sha256",
)
SPLIT_META_NAMES = frozenset({"com.android.vending.splits", "com.android.vending.splits.required"})

SHA256_ANY_RE = re.compile(r"[0-9a-fA-F]{64}\Z")
SHA256_LOWER_RE = re.compile(r"[0-9a-f]{64}\Z")
VERSION_NAME_RE = re.compile(r"[0-9]{1,4}(?:\.[0-9]{1,4}){1,2}\Z")
UINT_RE = re.compile(r"(?:0|[1-9][0-9]*)\Z")
HOST_LABEL_RE = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\Z")
GITHUB_OWNER_RE = re.compile(r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?\Z")
GITHUB_REPO_RE = re.compile(r"[A-Za-z0-9_.-]{1,100}\Z")
DEBUG_CN_RE = re.compile(r"(?:^|,)\s*CN\s*=\s*Android\s+Debug\s*(?:,|$)", re.IGNORECASE)
VERIFIES_RE = re.compile(r"Verifies\Z")
FAIL_VERIFY_RE = re.compile(r"(?:DOES NOT VERIFY\b|ERROR:)", re.IGNORECASE)
SCHEME_RE = re.compile(r"Verified using (v(?:1|2|3|3\.1|4)) scheme \([^)]+\): (true|false)\Z")
SIGNER_COUNT_RE = re.compile(r"Number of signers: ([0-9]+)\Z")
SIGNER_IDX_RE = re.compile(r"Signer #([0-9]+)\b")
SIGNER_DN_RE = re.compile(r"Signer #([0-9]+) certificate DN: (.*)\Z")
SIGNER_SHA_RE = re.compile(r"Signer #([0-9]+) certificate SHA-256 digest: (.*)\Z")
BADGING_ATTR_RE = re.compile(r"([A-Za-z][A-Za-z0-9_-]*)='([^']*)'")
BADGING_SDK_RE = re.compile(r"(sdkVersion|targetSdkVersion):'([^']*)'\Z")
BADGING_PERM_RE = re.compile(r"uses-permission: (.+)\Z")
BADGING_DEBUG_RE = re.compile(r"application-debuggable(?:\s|\Z)")
XML_NS_RE = re.compile(r"N: ([^=\s]+)=(.+)\Z")
XML_ELEM_RE = re.compile(r"E: ([^\s]+)(?: \(line=[0-9]+\))?\Z")
XML_ATTR_RE = re.compile(r"A: ([^\s(=]+)(?:\(0x[0-9a-fA-F]+\))?=(.*)\Z")
XML_BOOL_RE = re.compile(r"\(type 0x12\)0x([0-9a-fA-F]+)\Z")
XML_INT_RE = re.compile(r"\(type 0x1[01]\)0x([0-9a-fA-F]+)\Z")
XML_STR_RE = re.compile(r'"((?:[^"\\]|\\.)*)"(?: \(Raw: "((?:[^"\\]|\\.)*)"\))?\Z')

_ESCAPES = {"\\": "\\", '"': '"', "/": "/", "n": "\n", "r": "\r", "t": "\t"}
_O_NOFOLLOW = getattr(os, "O_NOFOLLOW", 0)
_O_NONBLOCK = getattr(os, "O_NONBLOCK", 0)
_O_BINARY = getattr(os, "O_BINARY", 0)
_OPEN_RO = os.O_RDONLY | _O_NOFOLLOW | _O_NONBLOCK | _O_BINARY
_OPEN_NEW = os.O_WRONLY | os.O_CREAT | os.O_EXCL | _O_NOFOLLOW | _O_BINARY


class StageError(RuntimeError):
    """Raised when validation or staging fails safely."""


@dataclass(frozen=True)
class ManifestRecord:
    schema: int
    package_name: str
    version_code: int
    version_name: str
    min_sdk: int
    size: int
    sha256: str

    def to_compact_json_bytes(self) -> bytes:
        values = (self.schema, self.package_name, self.version_code,
                  self.version_name, self.min_sdk, self.size, self.sha256)
        obj = dict(zip(EXPECTED_MANIFEST_KEYS, values))
        return (json.dumps(obj, ensure_ascii=True, separators=(",", ":")) + "\n").encode("utf-8")


@dataclass(frozen=True)
class BadgingInfo:
    version_code: int
    version_name: str
    target_sdk: int


@dataclass
class _XmlNode:
    tag: str
    attrs: dict[str, str]
    children: list[_XmlNode]


def _normalize_path(raw: str, label: str, *, strip_sep: bool = True) -> str:
    if not isinstance(raw, str) or not raw or "\x00" in raw:
        raise StageError(f"Invalid {label} path")
    target = raw.rstrip(os.sep) if strip_sep else raw
    if strip_sep and os.altsep:
        target = target.rstrip(os.altsep)
    if not target or (label == "--out" and os.path.basename(target) in ("", ".", "..")):
        raise StageError(f"Invalid {label} path")
    try:
        path = os.path.abspath(target)
    except (OSError, ValueError) as exc:
        raise StageError(f"Invalid {label} path") from exc
    if label == "--out" and os.path.basename(path) in ("", ".", ".."):
        raise StageError("Invalid --out path")
    return path


def _validate_out_path(raw: str) -> tuple[str, str]:
    out_path = _normalize_path(raw, "--out")
    if os.path.lexists(out_path):
        raise StageError("Output path already exists; refusing to overwrite")
    parent = os.path.dirname(out_path)
    if not parent or not os.path.isdir(parent):
        raise StageError("Output parent directory does not exist")
    return out_path, parent


def _validate_build_tools(raw: str) -> tuple[str, str]:
    root = _normalize_path(raw, "--build-tools")
    if not os.path.isdir(root):
        raise StageError("--build-tools directory does not exist")
    paths = [os.path.join(root, name) for name in ("apksigner", "aapt")]
    for path in paths:
        if not os.path.isfile(path) or not os.access(path, os.X_OK):
            raise StageError(f"Required executable not found in --build-tools: {os.path.basename(path)}")
    return paths[0], paths[1]


def validate_signer_sha256(value: str) -> str:
    if not isinstance(value, str) or not SHA256_ANY_RE.fullmatch(value):
        raise StageError("--signer-sha256 must be exactly 64 hexadecimal characters")
    return value.lower()


def validate_base_url(value: str) -> str:
    if not isinstance(value, str) or not value or len(value) > MAX_BASE_URL_LENGTH:
        raise StageError("--base-url is missing or exceeds maximum length")
    if not value.isascii() or any(ord(ch) < 0x21 or ord(ch) == 0x7F for ch in value):
        raise StageError("--base-url must contain printable non-space ASCII only")
    if "\\" in value or "?" in value or "#" in value or not value.startswith("https://"):
        raise StageError("--base-url must be a plain https:// URL without query or fragment")
    try:
        parts = urlsplit(value)
        has_port = parts.port is not None
    except ValueError as exc:
        raise StageError("--base-url is not a valid URL") from exc
    netloc = parts.netloc
    if parts.scheme != "https" or parts.query or parts.fragment:
        raise StageError("--base-url must use https without query or fragment")
    if parts.username is not None or parts.password is not None or "@" in netloc:
        raise StageError("--base-url must not include userinfo")
    if has_port or any(ch in netloc for ch in ":[]"):
        raise StageError("--base-url must not include a port or bracketed host")
    labels = netloc.split(".")
    if not netloc or len(netloc) > 253 or len(labels) < 2:
        raise StageError("--base-url must have a lowercase ASCII FQDN hostname")
    if any(not HOST_LABEL_RE.fullmatch(label) for label in labels):
        raise StageError("--base-url hostname must contain valid lowercase ASCII labels")
    tld = labels[-1]
    if len(tld) < 2 or not (tld.isalpha() or tld.startswith("xn--")):
        raise StageError("--base-url hostname must have a valid TLD")
    try:
        ipaddress.ip_address(netloc)
    except ValueError:
        pass
    else:
        raise StageError("--base-url hostname must not be an IP address")
    if parts.path != EXPECTED_BASE_PATH:
        raise StageError(f"--base-url path must be exactly {EXPECTED_BASE_PATH}")
    return value


def validate_github_repo(value: str) -> str:
    if not isinstance(value, str) or not value or len(value) > MAX_GITHUB_REPO_LENGTH:
        raise StageError("--github-repo must be OWNER/REPO")
    if not value.isascii() or any(ord(ch) < 0x21 or ord(ch) > 0x7E for ch in value):
        raise StageError("--github-repo must contain printable non-space ASCII only")
    parts = value.split("/")
    if len(parts) != 2:
        raise StageError("--github-repo must be exactly OWNER/REPO")
    owner, repo = parts
    if not GITHUB_OWNER_RE.fullmatch(owner):
        raise StageError("--github-repo owner is invalid")
    if not GITHUB_REPO_RE.fullmatch(repo) or repo in (".", "..") or repo.lower().endswith(".git"):
        raise StageError("--github-repo repository name is invalid")
    return value


def _open_regular(path: str, label: str) -> tuple[BinaryIO, os.stat_result]:
    try:
        lst = os.lstat(path)
    except OSError as exc:
        raise StageError(f"Cannot access {label} file") from exc
    if stat.S_ISLNK(lst.st_mode):
        raise StageError(f"Symlink input is not allowed for {label}")
    if not stat.S_ISREG(lst.st_mode):
        raise StageError(f"{label} must be a regular file")
    try:
        fd = os.open(path, _OPEN_RO)
    except OSError as exc:
        raise StageError(f"Cannot open {label} file") from exc
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            raise StageError(f"{label} must be a regular file")
        return os.fdopen(fd, "rb"), st
    except BaseException as exc:
        os.close(fd)
        if isinstance(exc, OSError):
            raise StageError(f"Cannot inspect {label} file") from exc
        raise


def _open_new_file(path: str, label: str) -> BinaryIO:
    try:
        fd = os.open(path, _OPEN_NEW, 0o644)
    except OSError as exc:
        raise StageError(f"Failed to create {label}") from exc
    try:
        if hasattr(os, "fchmod"):
            os.fchmod(fd, 0o644)
        return os.fdopen(fd, "wb")
    except OSError as exc:
        os.close(fd)
        raise StageError(f"Failed to prepare {label}") from exc


def _stream_hash(src: BinaryIO, limit: int, label: str, dst: Optional[BinaryIO] = None) -> tuple[int, str]:
    hasher, total = hashlib.sha256(), 0
    while True:
        try:
            chunk = src.read(COPY_CHUNK_SIZE)
        except OSError as exc:
            raise StageError(f"Failed to read {label}") from exc
        if not chunk:
            return total, hasher.hexdigest()
        total += len(chunk)
        if total > limit:
            raise StageError(f"{label} exceeds maximum size of {limit} bytes")
        hasher.update(chunk)
        if dst is not None:
            try:
                dst.write(chunk)
            except OSError as exc:
                raise StageError(f"Failed to copy {label}") from exc


def copy_and_hash_apk(src_path: str, dst_path: str) -> tuple[int, str]:
    limit = MAX_APK_SIZE
    src, st = _open_regular(src_path, "--apk")
    with src:
        if not (1 <= st.st_size <= limit):
            raise StageError(f"APK size must be between 1 and {limit} bytes")
        with _open_new_file(dst_path, "staging temporary APK") as dst:
            total, digest = _stream_hash(src, limit, "APK", dst)
        if total < 1:
            raise StageError("APK must be at least 1 byte")
        return total, digest


def _hash_regular_file(path: str) -> tuple[int, str]:
    src, _ = _open_regular(path, "staged APK")
    with src:
        return _stream_hash(src, MAX_APK_SIZE, "staged APK")


def _require_uint(raw: str, label: str) -> int:
    if not UINT_RE.fullmatch(raw):
        raise StageError(f"Invalid integer value for {label}")
    return int(raw)


def _require_permissions(found: set[str], source: str) -> None:
    missing = sorted(REQUIRED_PERMISSIONS - found)
    if missing:
        raise StageError(f"{source} is missing required permission(s): {', '.join(missing)}")


def parse_previous_manifest(raw_bytes: bytes) -> ManifestRecord:
    if not (1 <= len(raw_bytes) <= MAX_PREVIOUS_SIZE):
        raise StageError("Previous manifest must be 1 to 4096 bytes")
    try:
        text = raw_bytes.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise StageError("Previous manifest is not valid UTF-8") from exc
    if text.startswith("\ufeff"):
        raise StageError("Previous manifest must not contain a UTF-8 BOM")

    def _no_dups(pairs: list[tuple[str, object]]) -> dict[str, object]:
        out: dict[str, object] = {}
        for key, val in pairs:
            if key in out:
                raise StageError("Previous manifest contains duplicate keys")
            out[key] = val
        return out

    def _no_const(token: str) -> None:
        raise StageError(f"Previous manifest contains disallowed JSON constant: {token}")

    try:
        data = json.loads(text, object_pairs_hook=_no_dups, parse_constant=_no_const)
    except StageError:
        raise
    except (json.JSONDecodeError, ValueError, RecursionError) as exc:
        raise StageError("Previous manifest is not valid JSON") from exc
    if type(data) is not dict or tuple(data.keys()) != EXPECTED_MANIFEST_KEYS:
        raise StageError("Previous manifest must be a JSON object with exact schema keys and order")

    checks = (
        ("schema", int, lambda v: v == SCHEMA_VERSION),
        ("packageName", str, lambda v: v == EXPECTED_PACKAGE_NAME),
        ("versionCode", int, lambda v: MIN_VERSION_CODE <= v <= MAX_VERSION_CODE),
        ("versionName", str, lambda v: bool(VERSION_NAME_RE.fullmatch(v))),
        ("minSdk", int, lambda v: v == EXPECTED_MIN_SDK),
        ("size", int, lambda v: 1 <= v <= MAX_APK_SIZE),
        ("sha256", str, lambda v: bool(SHA256_LOWER_RE.fullmatch(v))),
    )
    for key, expected_type, ok in checks:
        if type(data[key]) is not expected_type or not ok(data[key]):
            raise StageError(f"Previous manifest field '{key}' is invalid")
    return ManifestRecord(*(data[k] for k in EXPECTED_MANIFEST_KEYS))


def load_previous_manifest(path_raw: str) -> ManifestRecord:
    src, st = _open_regular(_normalize_path(path_raw, "--previous", strip_sep=False), "--previous")
    with src:
        if not (1 <= st.st_size <= MAX_PREVIOUS_SIZE):
            raise StageError("Previous manifest must be 1 to 4096 bytes")
        try:
            data = src.read(MAX_PREVIOUS_SIZE + 1)
        except OSError as exc:
            raise StageError("Cannot read --previous file") from exc
    return parse_previous_manifest(data)


def _run_tool(argv: Sequence[str], label: str) -> str:
    env = {"PATH": os.environ.get("PATH", ""), "LC_ALL": "C", "LANG": "C"}
    for key in ("JAVA_HOME", "TMPDIR"):
        if os.environ.get(key):
            env[key] = os.environ[key]
    try:
        proc = subprocess.run(
            list(argv), shell=False, capture_output=True, text=True,
            encoding="utf-8", errors="replace", timeout=SUBPROCESS_TIMEOUT_SECONDS, check=False, env=env,
        )
    except subprocess.TimeoutExpired as exc:
        raise StageError(f"{label} timed out after {SUBPROCESS_TIMEOUT_SECONDS}s") from exc
    except OSError as exc:
        raise StageError(f"Failed to execute {label}") from exc
    if proc.returncode != 0:
        raise StageError(f"{label} failed (exit code {proc.returncode})")
    return proc.stdout


def parse_apksigner_output(output: str, expected_sha256: str) -> None:
    expected = validate_signer_sha256(expected_sha256)
    verified, signer_count = False, None
    schemes: dict[str, bool] = {}
    dns: list[tuple[int, str]] = []
    digests: list[tuple[int, str]] = []
    for line in (raw.rstrip("\r") for raw in output.splitlines()):
        if FAIL_VERIFY_RE.match(line.lstrip()):
            raise StageError("APK signature verification failed")
        if VERIFIES_RE.fullmatch(line):
            verified = True
        elif m := SCHEME_RE.fullmatch(line):
            if m.group(1) in schemes:
                raise StageError("apksigner output contains duplicate signature scheme lines")
            schemes[m.group(1)] = m.group(2) == "true"
        elif m := SIGNER_COUNT_RE.fullmatch(line):
            if signer_count is not None:
                raise StageError("apksigner output contains duplicate signer count lines")
            signer_count = int(m.group(1))
        elif (m := SIGNER_IDX_RE.match(line)) and int(m.group(1)) != 1:
            raise StageError("APK must have exactly one signer")
        elif m := SIGNER_DN_RE.fullmatch(line):
            dns.append((int(m.group(1)), m.group(2)))
        elif m := SIGNER_SHA_RE.fullmatch(line):
            digests.append((int(m.group(1)), m.group(2)))
    if not verified or signer_count != 1:
        raise StageError("APK must verify with exactly 1 signer")
    if not any(schemes.get(s, False) for s in ("v2", "v3", "v3.1")):
        raise StageError("APK must be verified with signature scheme v2 or newer")
    if len(dns) != 1 or dns[0][0] != 1:
        raise StageError("apksigner output is missing a unique signer certificate DN")
    if DEBUG_CN_RE.search(dns[0][1]):
        raise StageError("Android Debug signing certificate is not allowed")
    if len(digests) != 1 or digests[0][0] != 1 or not SHA256_ANY_RE.fullmatch(digests[0][1]):
        raise StageError("apksigner output is missing a valid signer SHA-256 digest")
    if not hmac.compare_digest(digests[0][1].lower(), expected):
        raise StageError("APK signing certificate SHA-256 does not match expected value")


def _parse_badging_attrs(raw: str, label: str) -> dict[str, str]:
    attrs: dict[str, str] = {}
    pos = 0
    while pos < len(raw):
        while pos < len(raw) and raw[pos] == " ":
            pos += 1
        if pos >= len(raw):
            break
        m = BADGING_ATTR_RE.match(raw, pos)
        if not m or m.group(1) in attrs or (m.end() < len(raw) and raw[m.end()] != " "):
            raise StageError(f"Malformed or duplicate attribute in aapt badging {label}")
        attrs[m.group(1)] = m.group(2)
        pos = m.end()
    return attrs


def parse_badging_output(output: str) -> BadgingInfo:
    pkg_attrs: Optional[dict[str, str]] = None
    sdks: dict[str, int] = {}
    permissions: set[str] = set()
    for line in (raw.rstrip("\r") for raw in output.splitlines()):
        if BADGING_DEBUG_RE.match(line):
            raise StageError("Debuggable APK is not allowed")
        if line.startswith(("feature-split", "is-feature-split")):
            raise StageError("Split APK is not allowed")
        if line.startswith("package: "):
            if pkg_attrs is not None:
                raise StageError("aapt badging output contains duplicate package lines")
            pkg_attrs = _parse_badging_attrs(line[9:], "package")
        elif m := BADGING_SDK_RE.fullmatch(line):
            if m.group(1) in sdks:
                raise StageError(f"aapt badging output contains duplicate {m.group(1)} lines")
            sdks[m.group(1)] = _require_uint(m.group(2), m.group(1))
        elif m := BADGING_PERM_RE.fullmatch(line):
            attrs = _parse_badging_attrs(m.group(1), "uses-permission")
            name = attrs.get("name")
            if name is None:
                raise StageError("aapt badging uses-permission is missing name")
            if "maxSdkVersion" in attrs and name in REQUIRED_PERMISSIONS:
                raise StageError(f"Required permission must not set maxSdkVersion: {name}")
            permissions.add(name)
    if pkg_attrs is None or "split" in pkg_attrs:
        raise StageError("aapt badging package metadata is missing or represents a split APK")
    if pkg_attrs.get("name") != EXPECTED_PACKAGE_NAME:
        raise StageError("APK packageName does not match expected package")
    if "versionCodeMajor" in pkg_attrs and _require_uint(pkg_attrs["versionCodeMajor"], "versionCodeMajor") != 0:
        raise StageError("APK versionCodeMajor must be 0 or absent")
    if "versionCode" not in pkg_attrs:
        raise StageError("APK versionCode is missing")
    vc = _require_uint(pkg_attrs["versionCode"], "versionCode")
    if not (MIN_VERSION_CODE <= vc <= MAX_VERSION_CODE):
        raise StageError("APK versionCode is out of valid range")
    vn = pkg_attrs.get("versionName")
    if vn is None or not VERSION_NAME_RE.fullmatch(vn):
        raise StageError("APK versionName has invalid format")
    if sdks.get("sdkVersion") != EXPECTED_MIN_SDK:
        raise StageError(f"APK minSdkVersion must be {EXPECTED_MIN_SDK}")
    target = sdks.get("targetSdkVersion")
    if target is None or target < MIN_TARGET_SDK:
        raise StageError(f"APK targetSdkVersion must be at least {MIN_TARGET_SDK}")
    _require_permissions(permissions, "APK")
    return BadgingInfo(vc, vn, target)


def _unescape(raw: str) -> str:
    out: list[str] = []
    i = 0
    while i < len(raw):
        if raw[i] == "\\":
            if i + 1 >= len(raw) or raw[i + 1] not in _ESCAPES:
                raise StageError("Invalid escape sequence in AndroidManifest.xml string")
            out.append(_ESCAPES[raw[i + 1]])
            i += 2
        else:
            out.append(raw[i])
            i += 1
    return "".join(out)


def _xml_str(raw: str, label: str) -> str:
    m = XML_STR_RE.fullmatch(raw)
    if not m:
        raise StageError(f"{label} must be a string literal")
    decoded = _unescape(m.group(1))
    if m.group(2) is not None and _unescape(m.group(2)) != decoded:
        raise StageError(f"{label} string literal mismatch")
    return decoded


def _xml_num(raw: str, pattern: re.Pattern[str], label: str) -> int:
    m = pattern.fullmatch(raw)
    if not m:
        raise StageError(f"{label} must be a typed literal")
    return int(m.group(1), 16)


def _parse_xmltree(output: str) -> tuple[list[_XmlNode], list[str]]:
    lines = [raw.rstrip("\r") for raw in output.splitlines() if raw.strip()]
    if not lines:
        raise StageError("aapt xmltree output is empty")
    roots: list[_XmlNode] = []
    prefixes: list[str] = []
    stack: list[tuple[int, Optional[_XmlNode]]] = []
    for line in lines:
        stripped = line.lstrip(" ")
        indent = len(line) - len(stripped)
        if indent % 2 != 0:
            raise StageError("Malformed indentation in aapt xmltree output")
        depth = indent // 2
        if stripped.startswith(("N: ", "E: ")):
            while stack and stack[-1][0] >= depth:
                stack.pop()
            if stack and depth != stack[-1][0] + 1:
                raise StageError("Unexpected nesting depth in aapt xmltree output")
            if stripped.startswith("N: "):
                m = XML_NS_RE.fullmatch(stripped)
                if not m:
                    raise StageError("Malformed namespace line in aapt xmltree output")
                if m.group(2) == ANDROID_NS_URI and m.group(1) not in prefixes:
                    prefixes.append(m.group(1))
                stack.append((depth, None))
            else:
                m = XML_ELEM_RE.fullmatch(stripped)
                if not m:
                    raise StageError("Malformed element line in aapt xmltree output")
                node = _XmlNode(m.group(1), {}, [])
                parent = next((item for _, item in reversed(stack) if item is not None), None)
                (roots if parent is None else parent.children).append(node)
                stack.append((depth, node))
        elif stripped.startswith("A: "):
            m = XML_ATTR_RE.fullmatch(stripped)
            if not m or not stack or stack[-1][1] is None or depth != stack[-1][0] + 1:
                raise StageError("Malformed or misplaced attribute in aapt xmltree output")
            if m.group(1) in stack[-1][1].attrs:
                raise StageError("Duplicate attribute in aapt xmltree element")
            stack[-1][1].attrs[m.group(1)] = m.group(2)
        elif not stripped.startswith("C: "):
            raise StageError("Unrecognized line format in aapt xmltree output")
    if not prefixes:
        raise StageError("AndroidManifest.xml is missing android XML namespace declaration")
    return roots, prefixes


def _android_attr(node: _XmlNode, local_name: str, prefixes: Sequence[str]) -> Optional[str]:
    found: Optional[str] = None
    for prefix in prefixes:
        full = f"{prefix}:{local_name}"
        if full in node.attrs:
            if found is not None:
                raise StageError(f"Duplicate android:{local_name} attribute in AndroidManifest.xml")
            found = node.attrs[full]
    return found


def _walk_meta_data(node: _XmlNode, prefixes: Sequence[str], app: _XmlNode, values: list[str]) -> None:
    is_app = node is app
    for child in node.children:
        if child.tag == "meta-data":
            raw_name = _android_attr(child, "name", prefixes)
            if raw_name is not None and not XML_STR_RE.fullmatch(raw_name):
                if is_app:
                    raise StageError("application meta-data android:name must be a string literal")
            elif raw_name is not None:
                name = _xml_str(raw_name, "meta-data.android:name")
                if name in SPLIT_META_NAMES:
                    raw_split = _android_attr(child, "value", prefixes)
                    if name == "com.android.vending.splits" or raw_split is None or _xml_num(
                        raw_split, XML_BOOL_RE, "meta-data.splits.required"
                    ):
                        raise StageError("Split APK metadata is not allowed")
                elif name == UPDATE_BASE_META_NAME:
                    if not is_app:
                        raise StageError(f"{UPDATE_BASE_META_NAME} meta-data must be a direct child of application")
                    if child.children or _android_attr(child, "resource", prefixes) is not None:
                        raise StageError("UPDATE_BASE meta-data must be a leaf element with a literal android:value")
                    raw_val = _android_attr(child, "value", prefixes)
                    if raw_val is None:
                        raise StageError("UPDATE_BASE meta-data is missing android:value")
                    values.append(_xml_str(raw_val, "UPDATE_BASE android:value"))
        _walk_meta_data(child, prefixes, app, values)


def validate_manifest_xmltree(output: str, expected_base_url: str, badging: BadgingInfo) -> None:
    roots, prefixes = _parse_xmltree(output)
    if len(roots) != 1 or roots[0].tag != "manifest":
        raise StageError("AndroidManifest.xml must have exactly one root manifest element")
    manifest = roots[0]
    if any(attr in manifest.attrs for attr in ("split", "configForSplit", "requiredSplitTypes", "splitTypes")):
        raise StageError("Split APK is not allowed")
    for attr in ("isFeatureSplit", "isSplitRequired", "isolatedSplits"):
        raw = _android_attr(manifest, attr, prefixes)
        if raw is not None and _xml_num(raw, XML_BOOL_RE, f"manifest.android:{attr}"):
            raise StageError("Split APK is not allowed")
    if "package" in manifest.attrs and _xml_str(manifest.attrs["package"], "manifest.package") != EXPECTED_PACKAGE_NAME:
        raise StageError("AndroidManifest.xml package does not match expected package")
    if (raw := _android_attr(manifest, "versionCode", prefixes)) is not None:
        if _xml_num(raw, XML_INT_RE, "manifest.android:versionCode") != badging.version_code:
            raise StageError("AndroidManifest.xml versionCode does not match badging")
    if (raw := _android_attr(manifest, "versionCodeMajor", prefixes)) is not None:
        if _xml_num(raw, XML_INT_RE, "manifest.android:versionCodeMajor") != 0:
            raise StageError("AndroidManifest.xml versionCodeMajor must be 0 or absent")
    if (raw := _android_attr(manifest, "versionName", prefixes)) is not None:
        if _xml_str(raw, "manifest.android:versionName") != badging.version_name:
            raise StageError("AndroidManifest.xml versionName does not match badging")

    sdk_nodes, app_nodes, perms = [], [], set()
    for child in manifest.children:
        if child.tag == "uses-sdk":
            sdk_nodes.append(child)
        elif child.tag == "application":
            app_nodes.append(child)
        elif child.tag == "uses-permission":
            raw_name = _android_attr(child, "name", prefixes)
            if raw_name is None:
                raise StageError("uses-permission element is missing android:name")
            perm = _xml_str(raw_name, "uses-permission.android:name")
            if _android_attr(child, "maxSdkVersion", prefixes) is not None and perm in REQUIRED_PERMISSIONS:
                raise StageError(f"Required permission must not set maxSdkVersion: {perm}")
            perms.add(perm)
    if len(sdk_nodes) != 1 or len(app_nodes) != 1:
        raise StageError("AndroidManifest.xml must contain exactly one uses-sdk and one application element")
    raw_min = _android_attr(sdk_nodes[0], "minSdkVersion", prefixes)
    raw_target = _android_attr(sdk_nodes[0], "targetSdkVersion", prefixes)
    if raw_min is None or _xml_num(raw_min, XML_INT_RE, "uses-sdk.minSdkVersion") != EXPECTED_MIN_SDK:
        raise StageError(f"AndroidManifest.xml minSdkVersion must be {EXPECTED_MIN_SDK}")
    if raw_target is None or _xml_num(raw_target, XML_INT_RE, "uses-sdk.targetSdkVersion") != badging.target_sdk:
        raise StageError("AndroidManifest.xml targetSdkVersion is missing or inconsistent")
    _require_permissions(perms, "AndroidManifest.xml")

    app = app_nodes[0]
    for flag, label in (("debuggable", "Debuggable"), ("testOnly", "testOnly")):
        raw = _android_attr(app, flag, prefixes)
        if raw is not None and _xml_num(raw, XML_BOOL_RE, f"application.android:{flag}"):
            raise StageError(f"{label} APK is not allowed")
    values: list[str] = []
    _walk_meta_data(manifest, prefixes, app, values)
    if len(values) != 1 or values[0] != expected_base_url:
        raise StageError(f"AndroidManifest.xml must declare exactly one matching {UPDATE_BASE_META_NAME} meta-data")


def stage_release(
    apk_path: str,
    out_path: str,
    build_tools_path: str,
    signer_sha256: str,
    base_url: Optional[str],
    previous_path: Optional[str],
    first_release: bool,
    *,
    github_repo: Optional[str] = None,
) -> ManifestRecord:
    if (base_url is not None) == (github_repo is not None):
        raise StageError("Specify exactly one of --base-url or --github-repo")
    if bool(previous_path) == bool(first_release):
        raise StageError("Specify exactly one of --previous or --first")
    norm_apk = _normalize_path(apk_path, "--apk", strip_sep=False)
    norm_out, out_parent = _validate_out_path(out_path)
    apksigner, aapt = _validate_build_tools(build_tools_path)
    expected_signer = validate_signer_sha256(signer_sha256)
    if github_repo is not None:
        validated_repo = validate_github_repo(github_repo)
        expected_url = f"https://github.com/{validated_repo}/releases/"
    elif base_url is not None:
        expected_url = validate_base_url(base_url)
    else:
        raise StageError("Specify exactly one of --base-url or --github-repo")
    previous = load_previous_manifest(previous_path) if previous_path is not None else None
    try:
        tmp_dir = tempfile.mkdtemp(prefix=".mizutama-stage-", dir=out_parent)
    except OSError as exc:
        raise StageError("Cannot create staging temporary directory") from exc

    out_created = False
    try:
        tmp_apk = os.path.join(tmp_dir, STAGED_APK_FILENAME)
        apk_size, apk_sha256 = copy_and_hash_apk(norm_apk, tmp_apk)
        parse_apksigner_output(
            _run_tool([apksigner, "verify", "--verbose", "--print-certs", "--min-sdk-version", str(EXPECTED_MIN_SDK), tmp_apk], "apksigner verify"),
            expected_signer,
        )
        badging = parse_badging_output(_run_tool([aapt, "dump", "badging", tmp_apk], "aapt dump badging"))
        validate_manifest_xmltree(
            _run_tool([aapt, "dump", "xmltree", tmp_apk, "AndroidManifest.xml"], "aapt dump xmltree"),
            expected_url,
            badging,
        )
        if previous is not None and badging.version_code <= previous.version_code:
            raise StageError(f"APK versionCode ({badging.version_code}) must be greater than previous ({previous.version_code})")
        recheck_size, recheck_sha256 = _hash_regular_file(tmp_apk)
        if recheck_size != apk_size or not hmac.compare_digest(recheck_sha256, apk_sha256):
            raise StageError("Staged APK changed during verification")

        record = ManifestRecord(SCHEMA_VERSION, EXPECTED_PACKAGE_NAME, badging.version_code, badging.version_name, EXPECTED_MIN_SDK, apk_size, apk_sha256)
        try:
            os.mkdir(norm_out, 0o755)
        except FileExistsError as exc:
            raise StageError("Output path already exists; refusing to overwrite") from exc
        except OSError as exc:
            raise StageError("Failed to create output directory") from exc
        out_created = True
        version_dir = os.path.join(norm_out, f"v{record.version_code}")
        try:
            os.mkdir(version_dir, 0o755)
            os.link(tmp_apk, os.path.join(version_dir, STAGED_APK_FILENAME))
            os.unlink(tmp_apk)
        except OSError as exc:
            raise StageError("Failed to finalize staged APK") from exc
        with _open_new_file(os.path.join(norm_out, LATEST_FILENAME), "output file") as out_file:
            try:
                out_file.write(record.to_compact_json_bytes())
            except OSError as exc:
                raise StageError("Failed to write output file") from exc
        return record
    except BaseException:
        if out_created:
            shutil.rmtree(norm_out, ignore_errors=True)
        raise
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Offline staging tool for Mizutama TV Android APK updates.")
    parser.add_argument("--apk", required=True, help="Path to signed release APK")
    parser.add_argument("--out", required=True, help="Path to new staging directory (must not exist)")
    parser.add_argument("--build-tools", required=True, help="Path to Android SDK build-tools directory")
    parser.add_argument("--signer-sha256", required=True, help="Expected signing certificate SHA-256 (64 hex)")
    source_group = parser.add_mutually_exclusive_group(required=True)
    source_group.add_argument("--base-url", help="Expected HTTPS update base URL ending in /mizutama/tv/")
    source_group.add_argument("--github-repo", help="GitHub OWNER/REPO for Releases distribution")
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--previous", help="Path to previous latest.json")
    group.add_argument("--first", action="store_true", help="Stage initial release without previous latest.json")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = _build_parser().parse_args(argv)
    try:
        record = stage_release(
            args.apk, args.out, args.build_tools, args.signer_sha256,
            args.base_url, args.previous, bool(args.first),
            github_repo=args.github_repo,
        )
    except StageError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    print(f"Staged v{record.version_code} ({record.version_name}), size={record.size}, sha256={record.sha256}")
    if args.github_repo is not None:
        tag = f"v{record.version_code}"
        print(
            f"Publish order (GitHub Releases): create draft release for tag {tag}, "
            f"attach {tag}/{STAGED_APK_FILENAME} and {LATEST_FILENAME} to that draft, "
            "then publish it as Latest."
        )
    else:
        print(f"Publish order: upload v{record.version_code}/{STAGED_APK_FILENAME} first, then {LATEST_FILENAME}.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
