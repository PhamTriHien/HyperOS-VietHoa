#!/usr/bin/env python3
"""Extract stock HyperOS APKs, resolve/translate all UI strings to Vietnamese, and build a stock-look .mtz theme."""

import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor, as_completed
import http.cookiejar
import json
import os
from pathlib import Path
import random
import re
import shutil
import struct
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape as xml_escape
import zipfile

WORK_ROOT = Path(r"C:\HyperOS_Theme_VH")
WATERFALL_EXTRACTED = WORK_ROOT / "extracted"
OUTPUT_THEME_DIR = WORK_ROOT / "stock_full_vh"
OUTPUT_MTZ = WORK_ROOT / "build" / "HyperOS_Stock_Full_VH.mtz"
MTZ_TOOL = WORK_ROOT / "mtz_tool.py"

SCRATCH_WORK = Path(
    r"C:\Users\PhamTriHien\.gemini\antigravity\brain\a13ab0bd-b04c-4646-9a18-a41752c64532\scratch\stock_vh_work"
)
APKS_DIR = SCRATCH_WORK / "apks"
CATALOG_PATH = SCRATCH_WORK / "catalog.json"
CACHE_PATH = SCRATCH_WORK / "trans_cache.json"

DEVICE_SERIAL = "PZ8T6HQWCIFUUKXK"
DEFAULT_AAPT2 = Path(
    os.environ.get("LOCALAPPDATA", ""),
    r"Android\Sdk\build-tools\36.0.0\aapt2.exe",
)

STOCK_PREVIEWS = [
    ("en_US_lockscreen_mask_0.png", "preview_lockscreen_mask_0.png"),
    ("en_US_launcher_mask_0.png", "preview_launcher_mask_0.png"),
    ("en_US_launcher_mask_1.png", "preview_launcher_mask_1.png"),
    ("en_US_statusbar_mask_0.png", "preview_statusbar_mask_0.png"),
    ("en_US_statusbar_mask_1.png", "preview_statusbar_mask_1.png"),
]
CORE_DESC_MODULES = [
    "com.android.contacts",
    "com.android.mms",
    "com.android.settings",
    "com.android.systemui",
    "com.miui.home",
    "com.miui.notification",
    "com.miui.securitycenter",
]
FRAMEWORK_FOLD_TARGETS = frozenset({
    "com.android.intentresolver",
    "com.android.permissioncontroller",
    "com.android.settings",
    "com.android.systemui",
    "com.miui.home",
    "com.miui.packageinstaller",
    "com.miui.securitycenter",
})
FW_FOLD_MAX_ANDROID = 140
FW_FOLD_MAX_MIUI = 100
SKIP_BUILD_MODULES: set[str] = set()

BEZIER_BAD_RE = re.compile(r"cubic-bezier\s*\(|khối[- ]bezier", re.IGNORECASE)
CSS_PATH_FN_RE = re.compile(r"^\s*path\s*\(\s*[mM]", re.IGNORECASE)
SVG_START_RE = re.compile(r"^[mMlLhHvVcCsSqQtTaAzZ]\s*[-+]?\d")
SVG_ALLOWED_CHARS = set("0123456789.,-+ mMlLhHvVcCsSqQtTaAzZ")
UNSAFE_KEY_RE = re.compile(
    r"(?i)(?:^|_)(?:path_data|path_string|motion_easing|interpolator|cubic_bezier|"
    r"font_family|typeface|iconfont_path|provider_authority|file_provider|"
    r"cdn_prefix|app_pkg_name|package_name|account_type|wave_path|"
    r"default_wallpaper_type|wallpaper_type|geometry_id|moon_id|snowmountain_id|"
    r"miui_pad_c_date|show_values_flag|custom_theme|personalize_aod_title_case|"
    r"date_picker_mode|time_picker_mode|media_ttt_default_device_type|"
    r"notification_log_details_key)(?:$|_)|^rearCameraType|^(?:en|dis)ableNetwork$"
)
UNSAFE_SUFFIX_KEY_RE = re.compile(r"(?i)(?:_path|_behavior)$")
SINGLE_LOCALE_CODE_KEY_RE = re.compile(r"(?i)(?:_id|_type|_flag|_mode|_code|_case)$")
SINGLE_LOCALE_CODE_VAL_RE = re.compile(r"^[a-z][a-zA-Z0-9_]*$")
JAVA_CLASS_RE = re.compile(r"^(?:com|android|androidx|miui|org|java|javax|kotlin|dalvik)\.[a-zA-Z0-9_.$]+$")
RAW_URI_RE = re.compile(r"^(?:content|file|http|https|android-app|market|miui|theme)://", re.IGNORECASE)
ASSET_PATH_RE = re.compile(
    r"^[^\s]+\.(?:ttf|otf|png|jpg|jpeg|webp|svg|xml|json|so|apk|mp3|mp4|ogg|wav|glsl|frag|vert)$",
    re.IGNORECASE,
)
HEX_COLOR_RE = re.compile(r"^#[0-9a-fA-F]{6,8}$")
NUM_SPEED_RE = re.compile(r"^[+-]?\d+(?:[.,]\d+)?\s*[xX%]?$")
DATE_PAT_ALLOWED_RE = re.compile(r"^[yMdHhmsEaSkKwWzZ\-/:.,\s']+$")
DATE_PAT_TOKEN_RE = re.compile(r"HH|hh|mm|MM|dd|yyyy")


def _looks_like_svg_path(val: str) -> bool:
    s = val.strip()
    if not s or not SVG_START_RE.match(s):
        return False
    digit_count = sum(1 for ch in s if ch.isdigit())
    if digit_count < 4:
        return False
    allowed_count = sum(1 for ch in s if ch in SVG_ALLOWED_CHARS)
    return (allowed_count / len(s)) >= 0.80


def _has_broken_html(val: str) -> bool:
    if ("<a href=" in val or "<a " in val) and "</a>" not in val and "</a >" not in val:
        return True
    if "<Data>" in val and "</Data>" not in val:
        return True
    if "<xliff:g" in val and "</xliff:g>" not in val:
        return True
    return False


def is_unsafe_technical_entry(key: str, src: str, vi: str, tier: int) -> bool:
    s = (src or "").strip()
    v = (vi or "").strip()
    if BEZIER_BAD_RE.search(s) or BEZIER_BAD_RE.search(v):
        return True
    if _has_broken_html(v):
        return True
    if CSS_PATH_FN_RE.match(s):
        return True
    if _looks_like_svg_path(s) or _looks_like_svg_path(v):
        return True
    if UNSAFE_KEY_RE.search(key):
        return True
    if UNSAFE_SUFFIX_KEY_RE.search(key) and s and (" " not in s or _looks_like_svg_path(s) or JAVA_CLASS_RE.match(s)):
        return True
    if JAVA_CLASS_RE.match(s):
        return True
    if RAW_URI_RE.match(s):
        return True
    if ASSET_PATH_RE.match(s):
        return True
    if HEX_COLOR_RE.match(s) or NUM_SPEED_RE.match(s):
        return True
    if tier in (3, 4) and s and DATE_PAT_ALLOWED_RE.match(s) and DATE_PAT_TOKEN_RE.search(s):
        return True
    return False
WATERFALL_ARRAY_MODULES = {
    "com.android.systemui",
    "com.milink.service",
    "com.miui.personalassistant",
}

PKG_PREFIXES = (
    "com.android.",
    "com.google.android.documentsui",
    "com.hyper.",
    "com.miui.",
    "com.miuix.",
    "com.mfashiongallery.",
    "com.xiaomi.",
    "miui.",
    "com.lbe.",
    "com.milink.",
    "com.newcall",
    "com.os.callservice",
)
EXCLUDE_EXACT = {
    "com.android.compos.payload",
    "com.android.sdksandbox",
    "com.android.rkpdapp",
    "com.android.modulemetadata",
    "com.android.vending",
    "com.android.chrome",
    "com.android.egg",
    "com.android.localtransport",
    "com.android.pacprocessor",
    "com.android.proxyhandler",
    "com.android.wallpaperbackup",
    "com.android.sharedstoragebackup",
    "com.android.calllogbackup",
    "com.android.location.fused",
    "com.android.inputdevices",
    "com.android.carrierconfig",
    "com.android.carrierdefaultapp",
    "com.android.providers.blockednumber",
    "com.android.providers.contactkeys",
    "com.android.providers.partnerbookmarks",
    "com.android.providers.userdictionary",
    "com.android.mms.service",
    "com.android.ons",
    "com.android.se",
    "com.android.bluetoothmidiservice",
    "com.android.cameraextensions",
    "com.android.dreams.basic",
    "com.miui.analytics",
    "com.miui.dmregservice",
    "com.miui.misightservice",
    "com.miui.wmsvc",
    "com.miui.uireporter",
    "com.miui.systemAdSolution",
    "com.xiaomi.ab",
    "com.xiaomi.apn",
    "com.xiaomi.carrierconfig",
    "com.xiaomi.ecc",
    "com.xiaomi.gnss.polaris",
    "com.xiaomi.joyose",
    "com.xiaomi.metoknlp",
    "com.xiaomi.mtb",
    "com.xiaomi.otrpbroker",
    "com.xiaomi.registration",
    "com.xiaomi.trustservice",
    "com.xiaomi.xmsf",
    "com.xiaomi.xmsfkeeper",
    "com.xiaomi.continuity.sdkapp",
    "com.xiaomi.micloud.sdk",
    "com.xiaomi.touchservice",
    "com.xiaomi.ugd",
    "com.xiaomi.macro",
    "com.xiaomi.cameramind",
    "com.xiaomi.cameratools",
    "com.xiaomi.type",
}
EXCLUDE_PREFIXES = (
    "com.android.cts.",
    "com.android.microdroid.",
    "com.android.virtualmachine.",
    "com.android.adservices.",
    "com.android.federatedcompute.",
    "com.android.ondevicepersonalization.",
    "com.android.appsearch.",
    "com.android.internal.display.cutout.",
    "com.android.internal.systemui.navbar.",
    "com.android.theme.font.",
    "com.android.role.",
    "com.android.hotwordenrollment.",
)
EXCLUDE_PATH_PREFIXES = (
    "/vendor/overlay/",
    "/product/overlay/",
    "/mi_ext/product/overlay/",
)

MODULE_MAP = {
    "android": "framework-res",
    "com.miui.rom": "framework-miui-res",
}

INVALID_XML_CTRL_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f]")
CJK_RE = re.compile(r"[\u4e00-\u9fff]")
VI_ACCENT_RE = re.compile(
    r"[àáảãạăằắẳẵặâầấẩẫậđèéẻẽẹêềếểễệìíỉĩịòóỏõọôồốổỗộơờớởỡợùúủũụưừứửữựỳýỷỹỵ"
    r"ÀÁẢÃẠĂẰẮẲẴẶÂẦẤẨẪẬĐÈÉẺẼẸÊỀẾỂỄỆÌÍỈĨỊÒÓỎÕỌÔỒỐỔỖỘƠỜỚỞỠỢÙÚỦŨỤƯỪỨỬỮỰỲÝỶỸỴ]"
)
LETTER_RE = re.compile(r"[A-Za-z\u00C0-\u024F\u1E00-\u1EFF\u4e00-\u9fff]")
TECH_KEY_RE = re.compile(
    r"(^config_|font_family|miuix_font_|^def_|_key$|^pref_key_|^key_|_url$|_uri$|"
    r"^url_|^uri_|^path_|_class$|_component$|^androidx_|^mtrl_|character_counter_|"
    r"password_toggle_|fab_transformation_|appbar_scrolling_|bottom_sheet_behavior|"
    r"hide_bottom_view_|searchbar_scrolling_|^ro_|^persist_|^sys_|^debug_|^test_)"
)
JAVA_CLASS_RE = re.compile(r"^[a-z][a-z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*){2,}$")
FILE_PATH_RE = re.compile(r"^/[a-zA-Z0-9_./-]+$")
HEX_COLOR_RE = re.compile(r"^#[0-9a-fA-F]{3,8}$")
ICU_KEY_RE = re.compile(r"(fmt|format|pattern)", re.IGNORECASE)
ICU_VAL_RE = re.compile(r"^[yMLdEaHhmsSzZGFwWuUkKQcvxX\s\-/:.,'()\[\]]+$")
IDENT_SNAKE_RE = re.compile(r"^[a-z][a-z0-9]*(_[a-z0-9]+)+$")
IDENT_UPPER_RE = re.compile(r"^[A-Z][A-Z0-9_]{4,}$")
SHORT_ACRONYM_RE = re.compile(r"^[A-Z0-9+/\-]{1,4}$")

FMT_RE = re.compile(r"%(?:(?:\d+\$)?[-#+0,(]*\d*(?:\.\d+)?[sdxfegcboSDXFEGCBO]|%%)")
TOKEN_RE = re.compile(
    r"</?[a-zA-Z][^>\n]*>"
    r"|%(?:(?:\d+\$)?[-#+0,(]*\d*(?:\.\d+)?[sdxfegcboSDXFEGCBO]|%%)"
    r"|\{[^}\n]{1,32}\}"
)
LEAK_RE = re.compile(r"(?:X\s*P\s*H\s*\d+\s*X|X\s*N\s*L\s*X|<\s*<\s*<\s*\d+\s*>\s*>\s*>)", re.IGNORECASE)
MARKER_RE = re.compile(r"<\s*<\s*<\s*(\d+)\s*>\s*>\s*>")
PH_RESTORE_RE = re.compile(r"X\s*P\s*H\s*(\d+)\s*X", re.IGNORECASE)
NL_RESTORE_RE = re.compile(r"X\s*N\s*L\s*X", re.IGNORECASE)

RES_STR_RE = re.compile(r"^\s*resource\s+0x[0-9a-fA-F]+\s+string/(\S+)")
RES_ARR_RE = re.compile(r"^\s*resource\s+0x[0-9a-fA-F]+\s+array/(\S+)")
CFG_LINE_RE = re.compile(r"^\s*\(([^)]*)\)\s*(.*)$")


def resolve_adb() -> str:
    found = shutil.which("adb")
    if found:
        return found
    fallback = Path(os.environ.get("LOCALAPPDATA", ""), r"Android\Sdk\platform-tools\adb.exe")
    if fallback.is_file():
        return str(fallback)
    raise FileNotFoundError("adb executable not found")


def resolve_aapt2() -> str:
    if DEFAULT_AAPT2.is_file():
        return str(DEFAULT_AAPT2)
    bt_root = Path(os.environ.get("LOCALAPPDATA", ""), r"Android\Sdk\build-tools")
    if bt_root.is_dir():
        candidates = sorted(bt_root.glob("*/aapt2.exe"), reverse=True)
        if candidates:
            return str(candidates[0])
    found = shutil.which("aapt2")
    if found:
        return found
    raise FileNotFoundError("aapt2 executable not found")


def clean_xml_text(s: str) -> str:
    return INVALID_XML_CTRL_RE.sub("", s)


def fmt_signature(s: str) -> Counter:
    return Counter(FMT_RE.findall(s))


def fmt_matches(src: str, dst: str) -> bool:
    return fmt_signature(src) == fmt_signature(dst)


def unescape_android_str(raw: str) -> str:
    out: list[str] = []
    i = 0
    n = len(raw)
    while i < n:
        ch = raw[i]
        if ch == "\\" and i + 1 < n:
            nxt = raw[i + 1]
            if nxt == "n":
                out.append("\n")
                i += 2
            elif nxt == "t":
                out.append("\t")
                i += 2
            elif nxt == "r":
                out.append("\r")
                i += 2
            elif nxt in ('"', "'", "\\"):
                out.append(nxt)
                i += 2
            elif nxt == "u" and i + 5 < n:
                hex_part = raw[i + 2 : i + 6]
                try:
                    out.append(chr(int(hex_part, 16)))
                    i += 6
                    continue
                except ValueError:
                    out.append(ch)
                    i += 1
            else:
                out.append(nxt)
                i += 2
        else:
            out.append(ch)
            i += 1
    return clean_xml_text("".join(out))


def extract_quoted(text: str) -> tuple[str | None, int]:
    """Extract first quoted string literal from text; return (unescaped, end_idx)."""
    if not text.startswith('"'):
        return None, -1
    i = 1
    n = len(text)
    while i < n:
        ch = text[i]
        if ch == "\\":
            i += 2
            continue
        if ch == '"':
            return unescape_android_str(text[1:i]), i + 1
        i += 1
    return None, -1


def parse_all_quoted_items(block: str) -> list[str] | None:
    """Parse an aapt2 array block '[...]' returning items if every element is a quoted string."""
    inner = block.strip()
    if inner.startswith("["):
        inner = inner[1:]
    if inner.endswith("]"):
        inner = inner[:-1]
    items: list[str] = []
    i = 0
    n = len(inner)
    while i < n:
        while i < n and inner[i] in " \t\r\n,":
            i += 1
        if i >= n:
            break
        if inner[i] != '"':
            return None
        val, rel_end = extract_quoted(inner[i:])
        if val is None:
            return None
        items.append(val)
        i += rel_end
    return items


def normalize_cfg(cfg: str) -> str | None:
    if cfg in ("", "default"):
        return "default"
    if cfg in ("en", "en-rUS"):
        return "en"
    if cfg == "zh-rCN":
        return "zh-rCN"
    if cfg == "zh":
        return "zh"
    if cfg in ("vi", "vi-rVN"):
        return "vi"
    return None


def parse_apk_resources(aapt2: str, apk_path: Path) -> tuple[dict[str, dict[str, str]], dict[str, dict[str, list[str]]]]:
    proc = subprocess.run(
        [aapt2, "dump", "resources", str(apk_path)],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        return {}, {}

    strings: dict[str, dict[str, str]] = {}
    arrays: dict[str, dict[str, list[str]]] = {}

    lines = proc.stdout.splitlines()
    i = 0
    n = len(lines)
    cur_type: str | None = None
    cur_name: str | None = None
    in_wanted_pkg_section = False

    while i < n:
        line = lines[i]
        stripped = line.strip()

        if stripped.startswith("type "):
            parts = stripped.split()
            tname = parts[1] if len(parts) > 1 else ""
            in_wanted_pkg_section = tname in ("string", "array")
            cur_type = None
            cur_name = None
            i += 1
            continue

        if stripped.startswith("Package "):
            in_wanted_pkg_section = False
            cur_type = None
            cur_name = None
            i += 1
            continue

        if not in_wanted_pkg_section:
            i += 1
            continue

        ms = RES_STR_RE.match(line)
        if ms:
            cur_type = "string"
            cur_name = ms.group(1)
            strings.setdefault(cur_name, {})
            i += 1
            continue

        ma = RES_ARR_RE.match(line)
        if ma:
            cur_type = "array"
            cur_name = ma.group(1)
            arrays.setdefault(cur_name, {})
            i += 1
            continue

        if stripped.startswith("resource 0x"):
            cur_type = None
            cur_name = None
            i += 1
            continue

        if cur_type == "string" and cur_name is not None:
            mc = CFG_LINE_RE.match(line)
            if mc:
                norm = normalize_cfg(mc.group(1))
                rest = mc.group(2)
                if norm is not None:
                    if rest.startswith("(styled string) "):
                        rest = rest[len("(styled string) ") :]
                    if rest.startswith('"'):
                        val, end_idx = extract_quoted(rest)
                        while val is None and i + 1 < n:
                            i += 1
                            rest = rest + "\n" + lines[i]
                            val, end_idx = extract_quoted(rest)
                            if len(rest) > 20000:
                                break
                        if val is not None and val != "" and not val.startswith("@"):
                            # Keep most specific priority per bucket
                            prev = strings[cur_name].get(norm)
                            if prev is None:
                                strings[cur_name][norm] = val
            i += 1
            continue

        if cur_type == "array" and cur_name is not None:
            mc = CFG_LINE_RE.match(line)
            if mc:
                norm = normalize_cfg(mc.group(1))
                rest = mc.group(2)
                if norm is not None and rest.startswith("(array) size="):
                    size_str = rest.split("size=", 1)[1].strip()
                    size = int(size_str) if size_str.isdigit() else 0
                    i += 1
                    if size == 0:
                        continue
                    buf_lines: list[str] = []
                    while i < n:
                        nxt = lines[i]
                        buf_lines.append(nxt)
                        if nxt.strip().endswith("]"):
                            i += 1
                            break
                        if nxt.strip().startswith(("(", "resource 0x", "type ")):
                            break
                        i += 1
                    items = parse_all_quoted_items("\n".join(buf_lines))
                    if items and len(items) == size:
                        arrays[cur_name][norm] = items
                    continue
        i += 1

    return strings, arrays


def is_excluded_pkg(pkg: str, path: str) -> bool:
    if pkg == "android":
        return False
    if not pkg.startswith(PKG_PREFIXES):
        return True
    if ".overlay" in pkg or "auto_generated" in pkg:
        return True
    if path.startswith(EXCLUDE_PATH_PREFIXES):
        return True
    if pkg in EXCLUDE_EXACT:
        return True
    if pkg.startswith(EXCLUDE_PREFIXES):
        return True
    return False


def is_technical_value(val: str) -> bool:
    s = val.strip()
    if not s:
        return True
    if s.lower() in ("true", "false", "null", "none"):
        return True
    if re.match(r"^https?://", s, re.IGNORECASE):
        return True
    if JAVA_CLASS_RE.match(s):
        return True
    if FILE_PATH_RE.match(s):
        return True
    if HEX_COLOR_RE.match(s):
        return True
    if re.match(r"^(sans-serif|misans|roboto|miui|monospace|serif)", s, re.IGNORECASE) and len(s.split()) <= 2:
        return True
    if (s.startswith("{") and s.endswith("}")) or (s.startswith("[") and s.endswith("]")):
        return True
    if not LETTER_RE.search(s):
        return True
    # Strip printf specifiers; skip if no letters remain
    stripped_fmt = FMT_RE.sub("", s)
    if not LETTER_RE.search(stripped_fmt):
        return True
    return False


def is_human_ui_text(val: str) -> bool:
    s = val.strip()
    if is_technical_value(s):
        return False
    if IDENT_SNAKE_RE.match(s) or IDENT_UPPER_RE.match(s):
        return False
    return True


def is_icu_pattern(key: str, val: str) -> bool:
    if not ICU_KEY_RE.search(key):
        return False
    s = val.strip()
    return bool(s) and bool(ICU_VAL_RE.match(s))


def load_waterfall_tm() -> tuple[dict[tuple[str, str], str], dict[str, dict[str, list[str]]]]:
    exact_map: dict[tuple[str, str], str] = {}
    wf_arrays: dict[str, dict[str, list[str]]] = {}

    if not WATERFALL_EXTRACTED.is_dir():
        return exact_map, wf_arrays

    for mod_dir in sorted(WATERFALL_EXTRACTED.iterdir()):
        xml_path = mod_dir / "theme_values.xml"
        if not mod_dir.is_dir() or not xml_path.is_file():
            continue
        try:
            root = ET.parse(xml_path).getroot()
        except ET.ParseError:
            continue
        mod = mod_dir.name
        for elem in root.findall("string"):
            if len(elem) > 0:
                continue
            name = elem.get("name", "")
            val = clean_xml_text(elem.text or "")
            if name and val and not CJK_RE.search(val):
                exact_map[(mod, name)] = val
        if mod in WATERFALL_ARRAY_MODULES:
            for arr in root.findall("string-array"):
                name = arr.get("name", "")
                items = [clean_xml_text(it.text or "") for it in arr.findall("item")]
                if name and items and all(not CJK_RE.search(it) for it in items):
                    wf_arrays.setdefault(mod, {})[name] = items
    return exact_map, wf_arrays


def get_source_fields(entry: dict[str, str]) -> tuple[str | None, str | None, str | None]:
    en = entry.get("default") or entry.get("en")
    zh = entry.get("zh-rCN") or entry.get("zh")
    vi = entry.get("vi")
    return en, zh, vi


def discover_and_pull_apks(adb: str) -> list[tuple[str, str, list[Path]]]:
    out = subprocess.check_output(
        [adb, "-s", DEVICE_SERIAL, "shell", "pm list packages -f"],
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    selected: list[tuple[str, str, str]] = []
    seen_pkgs: set[str] = set()
    for line in out.splitlines():
        line = line.strip()
        if not line.startswith("package:"):
            continue
        body = line[8:]
        idx = body.rfind("=")
        if idx < 0:
            continue
        rpath, pkg = body[:idx], body[idx + 1 :]
        if pkg in seen_pkgs or is_excluded_pkg(pkg, rpath):
            continue
        seen_pkgs.add(pkg)
        mod = MODULE_MAP.get(pkg, pkg)
        selected.append((pkg, mod, rpath))

    selected.sort(key=lambda x: x[1])
    print(f"Selected {len(selected)} system/HyperOS packages", flush=True)

    # Query split APKs in one batched shell call
    pkg_list_str = " ".join(p for p, _, _ in selected)
    path_out = subprocess.check_output(
        [
            adb,
            "-s",
            DEVICE_SERIAL,
            "shell",
            f"for p in {pkg_list_str}; do echo \"PKG:$p\"; pm path \"$p\"; done",
        ],
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    pkg_paths: dict[str, list[str]] = defaultdict(list)
    cur_pkg = None
    for line in path_out.splitlines():
        line = line.strip()
        if line.startswith("PKG:"):
            cur_pkg = line[4:]
        elif line.startswith("package:") and cur_pkg:
            pkg_paths[cur_pkg].append(line[8:])

    APKS_DIR.mkdir(parents=True, exist_ok=True)
    pulled: list[tuple[str, str, list[Path]]] = []
    total_bytes = 0
    for idx, (pkg, mod, fallback_path) in enumerate(selected, 1):
        remote_list = pkg_paths.get(pkg) or [fallback_path]
        local_list: list[Path] = []
        for si, rpath in enumerate(remote_list):
            fname = f"{mod}.apk" if len(remote_list) == 1 else f"{mod}__split_{si}.apk"
            dst = APKS_DIR / fname
            if not (dst.is_file() and dst.stat().st_size > 0):
                res = subprocess.run(
                    [adb, "-s", DEVICE_SERIAL, "pull", rpath, str(dst)],
                    capture_output=True,
                    text=True,
                )
                if res.returncode != 0:
                    print(f"  WARN: pull failed {pkg} ({rpath}): {res.stderr.strip()}", flush=True)
                    continue
            total_bytes += dst.stat().st_size
            local_list.append(dst)
        if local_list:
            pulled.append((pkg, mod, local_list))
        if idx % 25 == 0 or idx == len(selected):
            print(f"  Pulled {idx}/{len(selected)} packages ({total_bytes / 1048576:.1f} MB)", flush=True)
    return pulled


def extract_xml_referenced_strings(aapt2: str, apk_paths: list[Path]) -> set[str]:
    id_to_str: dict[int, str] = {}
    for apk in apk_paths:
        proc = subprocess.run(
            [aapt2, "dump", "resources", str(apk)],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if proc.returncode != 0:
            continue
        for line in proc.stdout.splitlines():
            m = re.match(r"^\s*resource\s+(0x[0-9a-fA-F]+)\s+string/(\S+)", line)
            if m:
                id_to_str[int(m.group(1), 16)] = m.group(2)
    if not id_to_str:
        return set()
    refs: set[str] = set()
    for apk in apk_paths:
        try:
            with zipfile.ZipFile(apk) as zf:
                for name in zf.namelist():
                    if not (name.startswith("res/") and name.endswith(".xml")):
                        continue
                    data = zf.read(name)
                    for off in range(0, len(data) - 3, 4):
                        val = struct.unpack_from("<I", data, off)[0]
                        s_name = id_to_str.get(val)
                        if s_name is not None:
                            refs.add(s_name)
        except zipfile.BadZipFile:
            continue
    return refs


def merge_module_resources(
    aapt2: str,
    mod: str,
    apk_paths: list[Path],
) -> tuple[
    dict[str, dict[str, str]],
    dict[str, dict[str, list[str]]],
    set[str],
]:
    merged_str: dict[str, dict[str, str]] = {}
    merged_arr: dict[str, dict[str, list[str]]] = {}
    for apk in apk_paths:
        strs, arrs = parse_apk_resources(aapt2, apk)
        for k, d in strs.items():
            target = merged_str.setdefault(k, {})
            for cfg, v in d.items():
                target.setdefault(cfg, v)
        for k, d in arrs.items():
            target = merged_arr.setdefault(k, {})
            for cfg, v in d.items():
                target.setdefault(cfg, v)
    xml_refs = extract_xml_referenced_strings(aapt2, apk_paths) if mod in MODULE_MAX_STRINGS else set()
    return merged_str, merged_arr, xml_refs


def cmd_extract() -> int:
    adb = resolve_adb()
    aapt2 = resolve_aapt2()
    print(f"ADB={adb}\nAAPT2={aapt2}", flush=True)

    wf_exact, wf_arrays = load_waterfall_tm()
    print(f"Loaded Waterfall TM: {len(wf_exact)} strings, {sum(len(v) for v in wf_arrays.values())} arrays", flush=True)

    pulled = discover_and_pull_apks(adb)
    print(f"Extracting resources with aapt2 ({len(pulled)} modules)...", flush=True)

    raw_modules: dict[str, dict] = {}
    with ThreadPoolExecutor(max_workers=6) as pool:
        fut_map = {
            pool.submit(merge_module_resources, aapt2, mod, apk_paths): (pkg, mod)
            for pkg, mod, apk_paths in pulled
        }
        done = 0
        for fut in as_completed(fut_map):
            pkg, mod = fut_map[fut]
            strs, arrs, xml_refs = fut.result()
            raw_modules[mod] = {
                "pkg": pkg,
                "strings": strs,
                "arrays": arrs,
                "xml_refs": xml_refs,
            }
            done += 1
            if done % 25 == 0 or done == len(pulled):
                print(f"  Parsed {done}/{len(pulled)} modules", flush=True)

    # First pass: collect Tier 1 & Tier 2 and build cross-package TM
    tm_en_counts: dict[str, Counter] = defaultdict(Counter)
    tm_zh_counts: dict[str, Counter] = defaultdict(Counter)

    resolved_strings: dict[str, dict[str, dict]] = {}
    resolved_arrays: dict[str, dict[str, dict]] = {}
    stats = Counter()

    def _pass1_strings(scope_name: str, strs: dict[str, dict[str, str]]) -> dict[str, dict]:
        mod_res: dict[str, dict] = {}
        for key, d in strs.items():
            en, zh, vi = get_source_fields(d)
            wf_val = wf_exact.get((scope_name, key))
            src_ref = en if en is not None else zh

            # Tier 1: Native APK vi
            if vi and not CJK_RE.search(vi) and src_ref and fmt_matches(src_ref, vi):
                mod_res[key] = {"tier": 1, "vi": vi, "src": src_ref}
                stats["tier1"] += 1
                if en and not CJK_RE.search(en):
                    tm_en_counts[en][vi] += 1
                if zh:
                    tm_zh_counts[zh][vi] += 1
                continue

            # Skip technical keys/values unless exact Waterfall override exists
            is_tech_key = bool(TECH_KEY_RE.search(key))
            if wf_val and src_ref and fmt_matches(src_ref, wf_val):
                mod_res[key] = {"tier": 2, "vi": wf_val, "src": src_ref}
                stats["tier2"] += 1
                if en and not CJK_RE.search(en):
                    tm_en_counts[en][wf_val] += 1
                if zh:
                    tm_zh_counts[zh][wf_val] += 1
                continue

            if is_tech_key:
                stats["skipped_tech_key"] += 1
                continue

            if not src_ref:
                stats["skipped_empty"] += 1
                continue

            if is_icu_pattern(key, src_ref):
                stats["skipped_icu"] += 1
                continue

            if is_technical_value(src_ref):
                if zh and zh != src_ref and not is_technical_value(zh):
                    pass
                else:
                    stats["skipped_tech_val"] += 1
                    continue

            # Already Vietnamese in default/en without CJK
            if en and VI_ACCENT_RE.search(en) and not CJK_RE.search(en):
                mod_res[key] = {"tier": 1, "vi": en, "src": en}
                stats["tier1_def_vi"] += 1
                continue

            mod_res[key] = {"tier": 0, "en": en, "zh": zh}
        return mod_res

    # Pass 1: Tier 1 & Tier 2
    for mod in sorted(raw_modules):
        resolved_strings[mod] = _pass1_strings(mod, raw_modules[mod]["strings"])

    tm_en = {k: cnt.most_common(1)[0][0] for k, cnt in tm_en_counts.items()}
    tm_zh = {k: cnt.most_common(1)[0][0] for k, cnt in tm_zh_counts.items()}
    print(f"Built cross-package TM: {len(tm_en)} EN->VI, {len(tm_zh)} ZH->VI", flush=True)

    # Pass 2: Tier 3 (TM) & Tier 4 (Translate queue)
    unique_queue: dict[tuple[str, str], dict] = {}

    def _pass2_strings(mod_res: dict[str, dict]) -> None:
        for key, info in list(mod_res.items()):
            if info["tier"] != 0:
                continue
            en = info["en"]
            zh = info["zh"]

            # Tier 3 lookup
            hit = None
            src_ref = en if en is not None else zh
            if en and not CJK_RE.search(en) and en in tm_en:
                cand = tm_en[en]
                if src_ref and fmt_matches(src_ref, cand):
                    hit = cand
            if hit is None and zh and zh in tm_zh:
                cand = tm_zh[zh]
                if src_ref and fmt_matches(src_ref, cand):
                    hit = cand
            if hit is not None:
                mod_res[key] = {"tier": 3, "vi": hit, "src": src_ref}
                stats["tier3"] += 1
                continue

            # Decide if genuine Tier 4 translatable string
            should_translate = False
            if zh and en and zh != en:
                should_translate = True
            elif zh and not en:
                should_translate = True
            elif en and CJK_RE.search(en):
                should_translate = True
            elif en and is_human_ui_text(en):
                en_s = en.strip()
                if not SINGLE_LOCALE_CODE_KEY_RE.search(key) and not SINGLE_LOCALE_CODE_VAL_RE.match(en_s):
                    should_translate = True

            if not should_translate:
                del mod_res[key]
                stats["skipped_non_ui"] += 1
                continue

            # Keep short acronyms verbatim without calling API
            if en and not CJK_RE.search(en) and SHORT_ACRONYM_RE.match(en.strip()) and not zh:
                del mod_res[key]
                stats["skipped_acronym"] += 1
                continue

            if en and not CJK_RE.search(en) and not is_technical_value(en):
                sl, src_text = "en", en
                alt_zh = zh if (zh and zh != en) else None
            elif zh:
                sl, src_text = "zh-CN", zh
                alt_zh = None
            elif en:
                sl, src_text = "zh-CN", en
                alt_zh = None
            else:
                del mod_res[key]
                stats["skipped_non_ui"] += 1
                continue

            mod_res[key] = {"tier": 4, "sl": sl, "src": src_text, "alt_zh": alt_zh}
            stats["tier4_refs"] += 1
            qkey = (sl, src_text)
            if qkey not in unique_queue:
                unique_queue[qkey] = {"sl": sl, "src": src_text}

    for mod_res in resolved_strings.values():
        _pass2_strings(mod_res)

    def _resolve_arrays(arrs: dict[str, dict[str, list[str]]], wf_mod_arr: dict[str, list[str]]) -> dict[str, dict]:
        mod_arr_res: dict[str, dict] = {}
        # Preserve Waterfall's verified arrays for lunar calendar etc.
        for name, items in wf_mod_arr.items():
            mod_arr_res[name] = {"tier": 2, "vi": items}
            stats["arr_tier2_wf"] += 1

        for name, d in arrs.items():
            if name in mod_arr_res:
                continue
            if TECH_KEY_RE.search(name):
                continue
            vi_items = d.get("vi")
            en_items = d.get("default") or d.get("en")
            zh_items = d.get("zh-rCN") or d.get("zh")
            ref_items = en_items or zh_items
            if not ref_items:
                continue
            if vi_items and len(vi_items) == len(ref_items):
                if all(not CJK_RE.search(x) for x in vi_items) and all(
                    fmt_matches(r, v) for r, v in zip(ref_items, vi_items)
                ):
                    mod_arr_res[name] = {"tier": 1, "vi": vi_items}
                    stats["arr_tier1"] += 1
                    continue
            # Keep only human-readable arrays where zh-rCN differs from default or contains CJK
            if zh_items and en_items and len(zh_items) == len(en_items) and zh_items != en_items:
                if not any(is_technical_value(x) for x in en_items if x.strip()):
                    item_specs = []
                    ok = True
                    for e_it, z_it in zip(en_items, zh_items):
                        if not e_it.strip() and not z_it.strip():
                            item_specs.append({"tier": 1, "vi": e_it, "src": e_it})
                        elif e_it in tm_en and fmt_matches(e_it, tm_en[e_it]):
                            item_specs.append({"tier": 3, "vi": tm_en[e_it], "src": e_it})
                        elif z_it in tm_zh and fmt_matches(e_it, tm_zh[z_it]):
                            item_specs.append({"tier": 3, "vi": tm_zh[z_it], "src": e_it})
                        elif not CJK_RE.search(e_it) and LETTER_RE.search(e_it):
                            item_specs.append({"tier": 4, "sl": "en", "src": e_it, "alt_zh": z_it})
                            unique_queue.setdefault(("en", e_it), {"sl": "en", "src": e_it})
                        elif CJK_RE.search(z_it):
                            item_specs.append({"tier": 4, "sl": "zh-CN", "src": z_it, "alt_zh": None})
                            unique_queue.setdefault(("zh-CN", z_it), {"sl": "zh-CN", "src": z_it})
                        elif not CJK_RE.search(e_it):
                            item_specs.append({"tier": 1, "vi": e_it, "src": e_it})
                        else:
                            ok = False
                            break
                    if ok:
                        mod_arr_res[name] = {"tier": 4, "items": item_specs}
                        stats["arr_tier4"] += 1
        return mod_arr_res

    # Resolve string-arrays
    for mod in sorted(raw_modules):
        mod_arr_res = _resolve_arrays(raw_modules[mod]["arrays"], wf_arrays.get(mod, {}))
        if mod_arr_res:
            resolved_arrays[mod] = mod_arr_res

    en_q = sum(1 for v in unique_queue.values() if v["sl"] == "en")
    zh_q = sum(1 for v in unique_queue.values() if v["sl"] == "zh-CN")

    modules_out: dict[str, dict] = {}
    for mod in sorted(raw_modules):
        has_any = bool(resolved_strings[mod] or resolved_arrays.get(mod))
        if not has_any:
            continue
        mod_entry: dict = {
            "pkg": raw_modules[mod]["pkg"],
            "strings": resolved_strings[mod],
            "arrays": resolved_arrays.get(mod, {}),
        }
        if mod in MODULE_MAX_STRINGS and raw_modules[mod]["xml_refs"]:
            mod_entry["xml_refs"] = sorted(raw_modules[mod]["xml_refs"])
        modules_out[mod] = mod_entry

    catalog = {
        "modules": modules_out,
        "stats": dict(stats),
        "queue_counts": {"en": en_q, "zh-CN": zh_q, "total": len(unique_queue)},
    }
    SCRATCH_WORK.mkdir(parents=True, exist_ok=True)
    CATALOG_PATH.write_text(json.dumps(catalog, ensure_ascii=False), encoding="utf-8")

    print("\n=== EXTRACT SUMMARY ===")
    print(f"Modules with resources: {len(catalog['modules'])} / {len(pulled)}")
    print(f"Tier 1 (native APK vi): {stats['tier1']} (+{stats['tier1_def_vi']} default-vi)")
    print(f"Tier 2 (Waterfall exact): {stats['tier2']}")
    print(f"Tier 3 (cross-pkg TM): {stats['tier3']}")
    print(f"Tier 4 (translate refs): {stats['tier4_refs']}")
    print(f"Arrays: WF={stats['arr_tier2_wf']}, native={stats['arr_tier1']}, translate={stats['arr_tier4']}")
    print(f"Skipped: tech_key={stats['skipped_tech_key']}, tech_val={stats['skipped_tech_val']}, icu={stats['skipped_icu']}, non_ui={stats['skipped_non_ui']}, acronym={stats['skipped_acronym']}, empty={stats['skipped_empty']}")
    print(f"Unique Tier 4 strings to translate: {len(unique_queue)} (en={en_q}, zh-CN={zh_q})")
    print(f"Catalog saved: {CATALOG_PATH}", flush=True)
    return 0


def _protect(text: str) -> tuple[str, list[str], bool]:
    if "XPH" in text.upper() or "XNLX" in text.upper() or "<<<" in text:
        return text, [], False
    tokens: list[str] = []

    def repl(m: re.Match) -> str:
        idx = len(tokens)
        tokens.append(m.group(0))
        return f"XPH{idx}X"

    protected = TOKEN_RE.sub(repl, text)
    protected = protected.replace("\r\n", "XNLX").replace("\n", "XNLX").replace("\r", "XNLX")
    return protected, tokens, True


def _restore(text: str, tokens: list[str]) -> str:
    res = NL_RESTORE_RE.sub("\n", text)

    def repl(m: re.Match) -> str:
        idx = int(m.group(1))
        if 0 <= idx < len(tokens):
            return tokens[idx]
        return m.group(0)

    res = PH_RESTORE_RE.sub(repl, res)
    return clean_xml_text(res)


class BingTranslator:
    """Thread-local Bing Translator web session with automatic token refresh."""

    _UA = (
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    )

    def __init__(self) -> None:
        self._local = threading.local()

    def _get_session(self, force_refresh: bool = False) -> tuple[urllib.request.OpenerDirector, str, str, str, str, str, int]:
        state = getattr(self._local, "state", None)
        if state is None or force_refresh or state[6] >= 250:
            cj = http.cookiejar.CookieJar()
            opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))
            req = urllib.request.Request(
                "https://www.bing.com/translator",
                headers={"User-Agent": self._UA},
            )
            with opener.open(req, timeout=15) as resp:
                final_url = resp.geturl()
                html = resp.read().decode("utf-8", "replace")
            base = final_url.split("/translator")[0]
            m_ig = re.search(r'IG:"([A-Za-z0-9]+)"', html)
            m_tok = re.search(r'params_AbusePreventionHelper\s*=\s*\[(\d+),"([^"]+)"', html)
            if not m_ig or not m_tok:
                raise RuntimeError("Failed to parse Bing Translator session parameters")
            state = [opener, final_url, base, m_ig.group(1), m_tok.group(1), m_tok.group(2), 0]
            self._local.state = state
        return state[0], state[1], state[2], state[3], state[4], state[5], state[6]

    def _post_chunk(self, sl: str, text: str, retries: int = 4) -> str:
        from_lang = "zh-Hans" if sl == "zh-CN" else "en"
        delay = 0.8
        force = False
        for attempt in range(retries):
            try:
                opener, final_url, base, ig, key, tok, seq = self._get_session(force_refresh=force)
                force = False
                self._local.state[6] = seq + 1
                url = f"{base}/ttranslatev3?isVertical=1&IG={ig}&IID=translator.5028.{seq + 1}"
                body = urllib.parse.urlencode(
                    {
                        "fromLang": from_lang,
                        "to": "vi",
                        "text": text,
                        "token": tok,
                        "key": key,
                        "tryFetchingGenderDebiasedTranslations": "true",
                    }
                ).encode("utf-8")
                req = urllib.request.Request(
                    url,
                    data=body,
                    headers={
                        "User-Agent": self._UA,
                        "Content-Type": "application/x-www-form-urlencoded",
                        "Referer": final_url,
                        "Origin": base,
                    },
                )
                with opener.open(req, timeout=20) as resp:
                    raw = json.loads(resp.read().decode("utf-8"))
                if isinstance(raw, dict):
                    force = True
                    raise RuntimeError(f"Bing API error: {raw.get('statusCode')} {raw.get('errorMessage', '')}")
                return raw[0]["translations"][0]["text"]
            except urllib.error.HTTPError as exc:
                if exc.code in (401, 403, 429):
                    force = True
                if attempt < retries - 1:
                    time.sleep(delay + random.uniform(0.2, 0.8))
                    delay *= 2.0
                    continue
                raise
            except Exception:
                force = True
                if attempt < retries - 1:
                    time.sleep(delay + random.uniform(0.15, 0.6))
                    delay *= 2.0
                    continue
                raise
        raise RuntimeError("Bing translate retries exhausted")

    def translate(self, sl: str, payload: str) -> str:
        if len(payload) <= 950:
            return self._post_chunk(sl, payload)
        # Split oversized single strings cleanly by newline or sentence boundary
        parts = re.split(r"(XNLX)", payload)
        chunks: list[str] = []
        cur = ""
        for p in parts:
            if p == "XNLX":
                chunks.append(cur) if cur else None
                cur = ""
                chunks.append("XNLX")
            elif len(cur) + len(p) <= 900:
                cur += p
            else:
                if cur:
                    chunks.append(cur)
                    cur = ""
                if len(p) <= 900:
                    cur = p
                else:
                    for sub in re.split(r"(?<=[.!?。！？])\s*", p):
                        if not sub:
                            continue
                        if len(cur) + len(sub) + 1 <= 900:
                            cur = f"{cur} {sub}".strip() if cur else sub
                        else:
                            if cur:
                                chunks.append(cur)
                            cur = sub
        if cur:
            chunks.append(cur)
        out_parts: list[str] = []
        for ch in chunks:
            if ch == "XNLX":
                out_parts.append("XNLX")
            elif len(ch) <= 950:
                out_parts.append(self._post_chunk(sl, ch))
            else:
                # Hard character chunk fallback only if single sentence exceeds 950 chars
                sub_out = [self._post_chunk(sl, ch[i : i + 900]) for i in range(0, len(ch), 900)]
                out_parts.append(" ".join(sub_out))
        return "".join(out_parts)


_BING = BingTranslator()


def _gt_post(sl: str, payload: str, retries: int = 4) -> str:
    del retries
    return _BING.translate(sl, payload)


def _valid_translation(src: str, dst: str) -> bool:
    if not dst or not dst.strip():
        return False
    if LEAK_RE.search(dst):
        return False
    if CJK_RE.search(dst):
        return False
    if not fmt_matches(src, dst):
        return False
    return True


def _translate_single(sl: str, src: str, alt_zh: str | None = None) -> str | None:
    attempts = [(sl, src)]
    if alt_zh:
        attempts.append(("zh-CN", alt_zh))
    for cur_sl, cur_src in attempts:
        prot, tokens, can_protect = _protect(cur_src)
        for _ in range(2):
            try:
                raw = _gt_post(cur_sl, prot)
                restored = _restore(raw, tokens) if can_protect else clean_xml_text(raw)
                restored = restored.strip() if not cur_src.startswith(" ") else restored
                if _valid_translation(src, restored):
                    return restored
            except Exception:
                time.sleep(0.6)
    return None


def _translate_batch(sl: str, items: list[str]) -> list[tuple[str, str | None]]:
    time.sleep(random.uniform(0.08, 0.18))
    protected_list = []
    safe_indices = []
    results: dict[int, str | None] = {}

    for i, s in enumerate(items):
        prot, tokens, ok = _protect(s)
        if not ok:
            results[i] = _translate_single(sl, s)
        else:
            protected_list.append((i, s, prot, tokens))
            safe_indices.append(i)

    if protected_list:
        payload = "\n".join(f"<<<{idx}>>> {prot}" for idx, _, prot, _ in protected_list)
        try:
            raw_out = _gt_post(sl, payload)
            parsed: dict[int, str] = {}
            matches = list(MARKER_RE.finditer(raw_out))
            for mi, m in enumerate(matches):
                idx = int(m.group(1))
                start = m.end()
                end = matches[mi + 1].start() if mi + 1 < len(matches) else len(raw_out)
                parsed[idx] = raw_out[start:end].strip()

            for idx, src, _, tokens in protected_list:
                seg = parsed.get(idx)
                if seg is not None:
                    restored = _restore(seg, tokens)
                    if src.endswith(" ") and not restored.endswith(" "):
                        restored += " "
                    if src.startswith(" ") and not restored.startswith(" "):
                        restored = " " + restored
                    if _valid_translation(src, restored):
                        results[idx] = restored
                        continue
                # Will be retried individually
                results[idx] = None
        except Exception:
            for idx in safe_indices:
                results[idx] = None

    return [(items[i], results.get(i)) for i in range(len(items))]


def _cache_key(sl: str, src: str) -> str:
    return f"{sl}\x1f{src}"


def _make_batches(items: list[str], max_items: int = 18, max_chars: int = 900) -> list[list[str]]:
    batches: list[list[str]] = []
    cur: list[str] = []
    cur_len = 0
    for s in items:
        est = len(s) + 12
        if cur and (len(cur) >= max_items or cur_len + est > max_chars):
            batches.append(cur)
            cur = []
            cur_len = 0
        cur.append(s)
        cur_len += est
    if cur:
        batches.append(cur)
    return batches


def cmd_translate() -> int:
    if not CATALOG_PATH.is_file():
        print(f"Error: catalog not found: {CATALOG_PATH}. Run extract first.", file=sys.stderr)
        return 1

    catalog = json.loads(CATALOG_PATH.read_text(encoding="utf-8"))
    cache: dict[str, str | None] = {}
    if CACHE_PATH.is_file():
        cache = json.loads(CACHE_PATH.read_text(encoding="utf-8"))

    # Collect unique (sl, src) plus optional alt_zh for fallback
    needed_en: list[str] = []
    needed_zh: list[str] = []
    alt_zh_map: dict[str, str] = {}
    seen_en: set[str] = set()
    seen_zh: set[str] = set()

    def _collect_scope(scope_data: dict) -> None:
        for info in scope_data.get("strings", {}).values():
            if info.get("tier") == 4:
                sl, src = info["sl"], info["src"]
                if info.get("alt_zh") and src not in alt_zh_map:
                    alt_zh_map[src] = info["alt_zh"]
                ck = _cache_key(sl, src)
                if ck in cache and cache[ck] is not None:
                    continue
                if sl == "en" and src not in seen_en:
                    seen_en.add(src)
                    needed_en.append(src)
                elif sl == "zh-CN" and src not in seen_zh:
                    seen_zh.add(src)
                    needed_zh.append(src)
        for arr_info in scope_data.get("arrays", {}).values():
            if arr_info.get("tier") == 4:
                for it in arr_info["items"]:
                    if it.get("tier") == 4:
                        sl, src = it["sl"], it["src"]
                        if it.get("alt_zh") and src not in alt_zh_map:
                            alt_zh_map[src] = it["alt_zh"]
                        ck = _cache_key(sl, src)
                        if ck in cache and cache[ck] is not None:
                            continue
                        if sl == "en" and src not in seen_en:
                            seen_en.add(src)
                            needed_en.append(src)
                        elif sl == "zh-CN" and src not in seen_zh:
                            seen_zh.add(src)
                            needed_zh.append(src)

    for mod_data in catalog["modules"].values():
        _collect_scope(mod_data)

    batches: list[tuple[str, list[str]]] = []
    for b in _make_batches(needed_en):
        batches.append(("en", b))
    for b in _make_batches(needed_zh):
        batches.append(("zh-CN", b))

    print(
        f"Translate queue: {len(needed_en)} EN + {len(needed_zh)} ZH-CN "
        f"= {len(needed_en) + len(needed_zh)} unique strings in {len(batches)} batches "
        f"(cached={len(cache)})",
        flush=True,
    )

    lock = threading.Lock()
    failed_items: list[tuple[str, str]] = []
    completed_batches = 0
    translated_ok = 0

    def save_cache() -> None:
        tmp = CACHE_PATH.with_suffix(".tmp")
        tmp.write_text(json.dumps(cache, ensure_ascii=False), encoding="utf-8")
        tmp.replace(CACHE_PATH)

    if batches:
        with ThreadPoolExecutor(max_workers=5) as pool:
            fut_map = {pool.submit(_translate_batch, sl, b): sl for sl, b in batches}
            for fut in as_completed(fut_map):
                sl = fut_map[fut]
                pairs = fut.result()
                with lock:
                    completed_batches += 1
                    for src, dst in pairs:
                        if dst is not None:
                            cache[_cache_key(sl, src)] = dst
                            translated_ok += 1
                        else:
                            failed_items.append((sl, src))
                    if completed_batches % 25 == 0:
                        save_cache()
                    if completed_batches % 50 == 0 or completed_batches == len(batches):
                        print(
                            f"  Batch {completed_batches}/{len(batches)} | "
                            f"ok={translated_ok} | pending_single_retry={len(failed_items)}",
                            flush=True,
                        )
        save_cache()

    # Individual retries for any items that failed batch verification
    recovered = 0
    still_failed: list[tuple[str, str]] = []
    if failed_items:
        print(f"Retrying {len(failed_items)} items individually...", flush=True)
        with ThreadPoolExecutor(max_workers=4) as pool:
            fut_map = {
                pool.submit(
                    _translate_single,
                    sl,
                    src,
                    alt_zh_map.get(src) if sl == "en" else None,
                ): (sl, src)
                for sl, src in failed_items
            }
            for i, fut in enumerate(as_completed(fut_map), 1):
                sl, src = fut_map[fut]
                dst = fut.result()
                if dst is not None:
                    cache[_cache_key(sl, src)] = dst
                    recovered += 1
                else:
                    cache[_cache_key(sl, src)] = None
                    still_failed.append((sl, src))
                if i % 100 == 0 or i == len(failed_items):
                    print(f"  Retry {i}/{len(failed_items)} | recovered={recovered} | failed={len(still_failed)}", flush=True)
        save_cache()

    print(
        f"\n=== TRANSLATE DONE ===\n"
        f"Batch OK: {translated_ok} | Individual recovered: {recovered} | Failed/omitted: {len(still_failed)}",
        flush=True,
    )
    if still_failed:
        print("Sample failed (first 15):")
        for sl, src in still_failed[:15]:
            print(f"  [{sl}] {src[:100]!r}")
    return 0


def _write_theme_values_xml(
    path: Path,
    template: str,
    strings: dict[str, str],
    arrays: dict[str, list[str]],
    pkg_attr: str | None = None,
    extra_blocks: list[tuple[dict[str, str], dict[str, list[str]], str | None]] | None = None,
) -> None:
    def _emit_block(lines: list[str], s_map: dict[str, str], a_map: dict[str, list[str]], pkg: str | None) -> None:
        pkg_frag = f' package="{xml_escape(pkg)}"' if pkg else ""
        for name in sorted(s_map):
            val = xml_escape(clean_xml_text(s_map[name]))
            lines.append(f'    <string name="{xml_escape(name)}"{pkg_frag}>{val}</string>')
        for name in sorted(a_map):
            lines.append(f'    <string-array name="{xml_escape(name)}"{pkg_frag}>')
            for item in a_map[name]:
                lines.append(f"        <item>{xml_escape(clean_xml_text(item))}</item>")
            lines.append("    </string-array>")

    lines = [
        "<?xml version='1.0' encoding='UTF-8'?>",
        f'<MIUI_Theme_Values template="{template}">',
    ]
    _emit_block(lines, strings, arrays, pkg_attr)
    for extra_s, extra_a, extra_pkg in (extra_blocks or []):
        _emit_block(lines, extra_s, extra_a, extra_pkg)
    lines.append("</MIUI_Theme_Values>")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


FW_MIUI_PRIORITY_PREFIXES = (
    "global_actions_",
    "reboot_",
    "shutdown_",
    "btn_",
    "button_text_",
    "cancel",
    "copy",
    "paste",
    "share",
    "content_description_share",
    "auto_start_",
    "screenshot_",
    "always",
    "package_delete_",
    "android_ringtone_",
    "activity_package_delete_",
    "apply_password_",
    "freeform_",
    "popup_",
    "hovermode_",
    "autofill_",
    "resolver_",
    "back_tap",
    "back_double_tap",
    "back_triple_tap",
    "battery_authentic_",
)
FW_MIUI_SKIP_SUBSTRS = (
    "alipay",
    "weixin",
    "wechat",
    "au_pay",
    "livetalk",
    "_preview",
    "permdesc_",
    "acousticguitar",
    "country_name_",
    "asus",
    "ringtone_",
)
FW_MIUI_MAX_STRINGS = FW_FOLD_MAX_MIUI

FW_RES_MAX_STRINGS = FW_FOLD_MAX_ANDROID
WF_FALLBACK_EXCLUDE = {"framework-res", "framework-miui-res", "com.miui.core", "com.miui.hybrid"}
WF_FALLBACK_MAX_CAPPED = 300
SKIP_TIER1_MODULES = {"com.android.camera"}
MODULE_MAX_STRINGS = {
    "com.android.settings": 6800,
    "com.miui.securitycenter": 6800,
    "com.android.browser": 3200,
    "com.miui.voiceassist": 3000,
    "com.miui.mediaeditor": 3400,
    "com.xiaomi.market": 3100,
    "com.android.systemui": 2800,
}
MEGA_NOISE_PREFIXES = (
    "abc_menu_",
    "accessibility_",
    "apn_name_",
    "keywords_",
    "a11y_",
    "tts_",
    "talkback_",
    "permdesc_",
    "policydesc_",
    "legal_",
    "privacy_policy",
    "user_agreement_",
    "sar_",
    "appfunc_",
    "supervision_",
    "surpport_",
    "ldp_",
    "chinese_",
    "miheadset_",
    "eap_",
    "ca_cert",
    "wapi_",
    "dpp_",
    "passpoint_",
    "wifi_calling_",
    "persosubstate",
    "bt_map",
    "bt_sap",
    "bt_pan",
    "hearing_aid",
    "stylus_",
    "keyboard_layout",
    "aiclaw_",
    "a2a_",
    "mcp_",
    "uiagent_",
    "reading_",
    "bookshelf_",
    "feed_",
    "peep_",
    "ew_",
    "warningcenter_",
    "mivideo_",
    "mibi_",
    "xm_",
    "m3c_",
    "exo_",
    "the_",
    "search_keyword_",
    "solar_term_",
    "earthly_branch_",
    "heavenly_stem_",
    "eras_",
    "chinese_symbol_animals_",
    "abc_",
    "financed_",
    "enterprise_",
    "page_agnostic_",
    "cooler_",
)
STRUCT_UI_TOKENS = ("title", "summary", "description", "header", "category", "label")
SHORT_UI_STATES = {
    "tắt", "bật", "đang tắt", "đang bật", "đã bật", "đã tắt",
    "đã kết nối", "đã ngắt kết nối", "chưa kết nối",
    "không có", "mặc định", "tự động", "hủy", "xong", "đóng", "tiếp", "quay lại",
}
MEGA_UI_TOKENS = (
    "title",
    "header",
    "label",
    "category",
    "menu",
    "tab",
    "btn",
    "button",
    "switch",
    "toggle",
    "dialog",
    "action",
    "settings",
    "mode",
    "status",
    "wifi",
    "bluetooth",
    "display",
    "sound",
    "battery",
    "security",
    "privacy",
    "lock",
    "fingerprint",
    "face",
    "notification",
    "home",
    "wallpaper",
    "theme",
    "about",
    "storage",
    "memory",
    "sim",
    "network",
    "hotspot",
    "vpn",
    "nfc",
    "location",
    "language",
    "locale",
    "date",
    "time",
    "keyboard",
    "backup",
    "reset",
    "update",
    "system",
    "developer",
    "usb",
    "adb",
    "app",
    "permission",
    "account",
    "cloud",
    "dark",
    "night",
    "font",
    "refresh",
    "brightness",
    "volume",
    "ringtone",
    "gesture",
    "navigation",
    "power",
    "screen",
    "aod",
    "quick",
    "qs",
    "control",
    "clean",
    "boost",
    "scan",
    "virus",
    "search",
    "download",
    "history",
    "bookmark",
    "photo",
    "edit",
    "crop",
    "filter",
    "video",
    "save",
    "share",
    "delete",
    "cancel",
    "ok",
    "gb_",
    "game_",
    "gtb_",
)
FW_RES_PRIORITY_KEYS = {
    "ok",
    "cancel",
    "yes",
    "no",
    "copy",
    "cut",
    "paste",
    "paste_as_plain_text",
    "selectAll",
    "selectTextMode",
    "share",
    "autofill",
    "alwaysUse",
    "noApplications",
    "whichApplication",
    "whichViewApplication",
    "whichHomeApplication",
    "use_a_different_app",
    "power_off",
    "delete",
    "save",
    "allow",
    "deny",
    "more_item_label",
    "loading",
    "untitled",
    "unknownName",
    "default",
    "am",
    "pm",
    "Midnight",
    "Noon",
    "app_info",
    "force_close",
    "wait",
    "report",
    "close",
    "done",
    "next",
    "back",
    "search",
    "edit",
    "add",
    "remove",
    "clear",
    "reset",
    "retry",
    "continue",
    "copyUrl",
    "search_go",
    "settings",
    "help",
}
FW_RES_PRIORITY_PREFIXES = (
    "resolver_",
    "chooser_",
    "global_action_",
    "reboot_",
    "shutdown_",
    "usb_",
    "battery_",
    "volume_",
    "notification_",
    "dialog_",
    "date_",
    "time_",
    "grant_credentials_",
    "status_bar_",
    "lockscreen_",
    "keyguard_",
    "fingerprint_",
    "face_",
    "biometric_",
    "confirm_",
)
FW_RES_SKIP_SUBSTRS = (
    "permdesc_",
    "permlab_",
    "policydesc_",
    "policylab_",
    "httperror",
    "ssl_",
    "capability_",
    "a11y_",
    "accessibility_",
    "persosubstate_",
    "mmrejectcause",
    "bammi",
    "cfmmi",
    "clirmmi",
    "clipmmi",
    "cndmmi",
    "cnipmmi",
    "cnirmmi",
    "colpmmi",
    "colrmmi",
    "cwmmi",
    "dndmmi",
    "wfc_",
    "ims_",
    "roaming_",
    "emergency",
    "common_last_name",
    "date_and_time",
    "mediasize_",
    "satellite_",
    "oper_",
)


def cmd_build() -> int:
    if not CATALOG_PATH.is_file():
        print(f"Error: catalog not found: {CATALOG_PATH}", file=sys.stderr)
        return 1

    adb = resolve_adb()
    catalog = json.loads(CATALOG_PATH.read_text(encoding="utf-8"))
    cache: dict[str, str | None] = (
        json.loads(CACHE_PATH.read_text(encoding="utf-8")) if CACHE_PATH.is_file() else {}
    )
    wf_exact, wf_arrays = load_waterfall_tm()
    wf_by_mod: dict[str, dict[str, str]] = defaultdict(dict)
    for (wf_mod, wf_key), wf_val in wf_exact.items():
        wf_by_mod[wf_mod][wf_key] = wf_val

    if OUTPUT_THEME_DIR.exists():
        shutil.rmtree(OUTPUT_THEME_DIR)
    (OUTPUT_THEME_DIR / "preview").mkdir(parents=True, exist_ok=True)
    (OUTPUT_THEME_DIR / "rights").mkdir(parents=True, exist_ok=True)

    fallback_mtz_candidates = sorted(
        (WORK_ROOT / "build").glob("HyperOS_Stock_Full_VH-v*.mtz"),
        reverse=True,
    )
    outer_files: dict[str, int] = {"description.xml": 8}
    for src_name, dst_name in STOCK_PREVIEWS:
        remote = f"/product/media/theme/.data/preview/default/{src_name}"
        dst = OUTPUT_THEME_DIR / "preview" / dst_name
        res = subprocess.run([adb, "-s", DEVICE_SERIAL, "pull", remote, str(dst)], capture_output=True, text=True)
        if res.returncode != 0:
            extracted_fallback = False
            arc_name = f"preview/{dst_name}"
            for cand in fallback_mtz_candidates:
                with zipfile.ZipFile(cand, "r") as zf:
                    if arc_name in zf.namelist():
                        dst.write_bytes(zf.read(arc_name))
                        extracted_fallback = True
                        break
            if not extracted_fallback:
                raise RuntimeError(f"Failed to pull stock preview {remote}: {res.stderr}")
        outer_files[f"preview/{dst_name}"] = 8

    shutil.copy2(WATERFALL_EXTRACTED / "rights" / "MILanProVF.mra", OUTPUT_THEME_DIR / "rights" / "MILanProVF.mra")
    outer_files["rights/MILanProVF.mra"] = 8

    manifest_inner: dict[str, dict] = {}
    used_stats = Counter()
    total_strings = 0
    total_arrays = 0
    dropped_bad = 0
    dropped_unsafe = 0

    # Fold framework-res (package="android") and framework-miui-res (package="android.miui") into
    # interactive ThemeResourcesPackage modules instead of /data/system/theme/framework-miui-res,
    # avoiding HyperOS's Zygote sMiui mUpdatedTime != zUpd infinite re-parse loop across all processes.
    folded_fw_strings: dict[str, str] = {}
    folded_fw_arrays: dict[str, list[str]] = {}
    pending_fw_miui: tuple[dict[str, str], dict[str, list[str]]] | None = None
    pending_pkg_modules: dict[str, tuple[dict[str, str], dict[str, list[str]]]] = {}

    all_mods = sorted(set(catalog["modules"].keys()) | set(wf_by_mod.keys()) | set(wf_arrays.keys()))
    for mod in all_mods:
        if mod in SKIP_BUILD_MODULES:
            continue
        mod_data = catalog["modules"].get(mod, {"strings": {}, "arrays": {}})
        out_strings: dict[str, str] = {}
        out_arrays: dict[str, list[str]] = {}

        if mod == "framework-miui-res":
            fw_items = sorted(
                mod_data["strings"].items(),
                key=lambda kv: (
                    0 if kv[0].startswith(FW_MIUI_PRIORITY_PREFIXES) else 1,
                    0 if kv[1]["tier"] == 2 else 1,
                    len(kv[1].get("src", "")),
                    kv[0],
                ),
            )
            for key, info in fw_items:
                if len(out_strings) >= FW_MIUI_MAX_STRINGS:
                    break
                if any(sub in key.lower() for sub in FW_MIUI_SKIP_SUBSTRS):
                    continue
                tier = info["tier"]
                if tier == 1:
                    continue
                vi: str | None = None
                src_ref = info.get("src", "")
                if tier in (2, 3):
                    vi = info["vi"]
                elif tier == 4:
                    vi = cache.get(_cache_key(info["sl"], info["src"]))
                if vi is None:
                    dropped_bad += 1
                    continue
                vi = clean_xml_text(vi)
                if not vi.strip() or CJK_RE.search(vi) or LEAK_RE.search(vi):
                    dropped_bad += 1
                    continue
                if src_ref and vi.strip() == src_ref.strip():
                    continue
                if src_ref and not fmt_matches(src_ref, vi):
                    dropped_bad += 1
                    continue
                if is_unsafe_technical_entry(key, src_ref, vi, tier):
                    dropped_unsafe += 1
                    continue
                out_strings[key] = vi
                used_stats[f"tier{tier}"] += 1
        elif mod == "framework-res":
            fw_items = sorted(
                mod_data["strings"].items(),
                key=lambda kv: (
                    0 if kv[0] in FW_RES_PRIORITY_KEYS else (1 if kv[0].startswith(FW_RES_PRIORITY_PREFIXES) else 2),
                    0 if kv[1]["tier"] == 3 else 1,
                    len(kv[1].get("src", "")),
                    kv[0],
                ),
            )
            for key, info in fw_items:
                if len(out_strings) >= FW_RES_MAX_STRINGS:
                    break
                if any(sub in key.lower() for sub in FW_RES_SKIP_SUBSTRS):
                    continue
                tier = info["tier"]
                if tier == 1:
                    continue
                vi = None
                src_ref = info.get("src", "")
                if tier in (2, 3):
                    vi = info["vi"]
                elif tier == 4:
                    vi = cache.get(_cache_key(info["sl"], info["src"]))
                if vi is None:
                    dropped_bad += 1
                    continue
                vi = clean_xml_text(vi)
                if not vi.strip() or CJK_RE.search(vi) or LEAK_RE.search(vi):
                    dropped_bad += 1
                    continue
                if src_ref and vi.strip() == src_ref.strip():
                    continue
                if src_ref and not fmt_matches(src_ref, vi):
                    dropped_bad += 1
                    continue
                if is_unsafe_technical_entry(key, src_ref, vi, tier):
                    dropped_unsafe += 1
                    continue
                out_strings[key] = vi
                used_stats[f"tier{tier}"] += 1
        else:
            cand_tiers: dict[str, int] = {}
            for key, info in mod_data["strings"].items():
                tier = info["tier"]
                if tier == 1 and mod in SKIP_TIER1_MODULES:
                    continue
                vi = None
                src_ref = info.get("src", "")
                if tier in (1, 2, 3):
                    vi = info["vi"]
                elif tier == 4:
                    vi = cache.get(_cache_key(info["sl"], info["src"]))

                if vi is None:
                    dropped_bad += 1
                    continue
                vi = clean_xml_text(vi)
                if not vi.strip() or CJK_RE.search(vi) or LEAK_RE.search(vi):
                    dropped_bad += 1
                    continue
                if src_ref and vi.strip() == src_ref.strip():
                    continue
                if src_ref and not fmt_matches(src_ref, vi):
                    dropped_bad += 1
                    continue
                if is_unsafe_technical_entry(key, src_ref, vi, tier):
                    dropped_unsafe += 1
                    continue
                out_strings[key] = vi
                cand_tiers[key] = tier
                used_stats[f"tier{tier}"] += 1

            # Supplement HyperOS 1-3 & shared MIUIX/core keys missing from HyperOS 4 APKs
            cap = MODULE_MAX_STRINGS.get(mod)
            wf_fb_count = 0
            if mod not in WF_FALLBACK_EXCLUDE:
                for wf_key, wf_val in sorted(wf_by_mod.get(mod, {}).items()):
                    if wf_key in out_strings or TECH_KEY_RE.search(wf_key):
                        continue
                    wf_vi = clean_xml_text(wf_val)
                    if not wf_vi.strip() or CJK_RE.search(wf_vi) or LEAK_RE.search(wf_vi):
                        continue
                    if is_unsafe_technical_entry(wf_key, wf_vi, wf_vi, 2):
                        continue
                    if cap is not None and wf_fb_count >= WF_FALLBACK_MAX_CAPPED:
                        continue
                    out_strings[wf_key] = wf_vi
                    cand_tiers[wf_key] = 99
                    wf_fb_count += 1
                    used_stats["tier2_wf_fb"] += 1

            if cap is not None and len(out_strings) > cap:
                xml_refs = set(mod_data.get("xml_refs", []))

                def _rank_key(kv: tuple[str, str]) -> tuple[int, int, int, int, int, int, str]:
                    k, v = kv
                    kl = k.lower()
                    t = cand_tiers.get(k, 4)
                    is_search_synonym = kl.startswith("search_") and (";" in v) and (k not in xml_refs)
                    is_noise = kl.startswith(MEGA_NOISE_PREFIXES) or is_search_synonym
                    is_game_priority = mod == "com.miui.securitycenter" and (
                        "gb_" in kl or "game" in kl or "gtb_" in kl
                    )
                    is_struct_ui = any(tok in kl for tok in STRUCT_UI_TOKENS)
                    if (k in xml_refs and not is_noise) or is_game_priority:
                        bucket = 0
                    elif not is_noise and (
                        (t == 2 and is_struct_ui and len(v) <= 95)
                        or (t in (2, 3) and v.strip().lower() in SHORT_UI_STATES)
                    ):
                        bucket = 1
                    elif t == 2 and not is_noise:
                        bucket = 2
                    elif t != 99:
                        bucket = 3
                    else:
                        bucket = 4
                    tier_rank = 0 if t in (1, 2, 3) else (1 if t == 4 else 2)
                    len_bucket = 0 if len(v) <= 45 else (1 if len(v) <= 95 else 2)
                    tok_rank = 0 if any(tok in kl for tok in MEGA_UI_TOKENS) else 1
                    return (bucket, 2 if is_noise else 0, tier_rank, len_bucket, tok_rank, len(v), k)

                ranked = sorted(out_strings.items(), key=_rank_key)
                out_strings = dict(ranked[:cap])

        for name, arr_info in mod_data.get("arrays", {}).items():
            tier = arr_info["tier"]
            if tier in (1, 2):
                items = [clean_xml_text(x) for x in arr_info["vi"]]
                if tier == 2:
                    items_ok = (
                        bool(items)
                        and all(
                            not CJK_RE.search(x)
                            and not LEAK_RE.search(x)
                            and not BEZIER_BAD_RE.search(x)
                            and not _looks_like_svg_path(x)
                            for x in items
                        )
                    )
                else:
                    items_ok = (
                        bool(items)
                        and all(not CJK_RE.search(x) and not LEAK_RE.search(x) for x in items)
                        and all(not is_unsafe_technical_entry(name, x, x, tier) for x in items)
                    )
                if items_ok:
                    out_arrays[name] = items
                    used_stats[f"arr_tier{tier}"] += 1
            elif tier == 4:
                resolved_items: list[str] = []
                ok = True
                for it in arr_info["items"]:
                    it_tier = it["tier"]
                    val = it["vi"] if it_tier in (1, 3) else cache.get(_cache_key(it["sl"], it["src"]))
                    if val is None:
                        ok = False
                        break
                    val = clean_xml_text(val)
                    if (
                        CJK_RE.search(val)
                        or LEAK_RE.search(val)
                        or not fmt_matches(it["src"], val)
                        or is_unsafe_technical_entry(name, it["src"], val, it_tier)
                    ):
                        ok = False
                        break
                    resolved_items.append(val)
                if ok and resolved_items:
                    out_arrays[name] = resolved_items
                    used_stats["arr_tier4"] += 1

        if mod not in WF_FALLBACK_EXCLUDE:
            for name, wf_items in wf_arrays.get(mod, {}).items():
                if name in out_arrays or TECH_KEY_RE.search(name):
                    continue
                cleaned = [clean_xml_text(x) for x in wf_items]
                if (
                    cleaned
                    and all(
                        not CJK_RE.search(x)
                        and not LEAK_RE.search(x)
                        and not BEZIER_BAD_RE.search(x)
                        and not _looks_like_svg_path(x)
                        for x in cleaned
                    )
                ):
                    out_arrays[name] = cleaned
                    used_stats["arr_tier2_wf_fb"] += 1

        if not out_strings and not out_arrays:
            continue

        if mod == "framework-res":
            folded_fw_strings = out_strings
            folded_fw_arrays = out_arrays
            continue
        if mod == "framework-miui-res":
            pending_fw_miui = (out_strings, out_arrays)
            continue

        pending_pkg_modules[mod] = (out_strings, out_arrays)

    extra_fw_blocks: list[tuple[dict[str, str], dict[str, list[str]], str | None]] = []
    if pending_fw_miui is not None:
        miui_s, miui_a = pending_fw_miui
        if miui_s or miui_a:
            extra_fw_blocks.append((miui_s, miui_a, "android.miui"))
    if folded_fw_strings or folded_fw_arrays:
        extra_fw_blocks.append((folded_fw_strings, folded_fw_arrays, "android"))

    for mod, (out_strings, out_arrays) in pending_pkg_modules.items():
        mod_extra = extra_fw_blocks if mod in FRAMEWORK_FOLD_TARGETS else None
        mod_dir = OUTPUT_THEME_DIR / mod
        _write_theme_values_xml(
            mod_dir / "theme_values.xml",
            "LightTemplate",
            out_strings,
            out_arrays,
            None,
            mod_extra,
        )
        _write_theme_values_xml(
            mod_dir / "nightmode" / "theme_values.xml",
            "DarkTemplate",
            out_strings,
            out_arrays,
            None,
            mod_extra,
        )
        manifest_inner[mod] = {
            "compress_type": 8,
            "dirs": ["nightmode/"],
            "compress_types": {
                "theme_values.xml": 8,
                "nightmode/theme_values.xml": 8,
            },
        }
        total_strings += len(out_strings)
        total_arrays += len(out_arrays)

    # description.xml
    mod_ver_str = "".join(f"{m}:0.0.1;" for m in CORE_DESC_MODULES if m in manifest_inner)
    desc_xml = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<MIUI-Theme>\n"
        "\t<version>1.0</version>\n"
        "\t<uiVersion>17</uiVersion>\n"
        "\t<author>@phamtrihien</author>\n"
        "\t<designer>@phamtrihien</designer>\n"
        "\t<title>HyperOS Mặc Định Việt Hoá</title>\n"
        "\t<description>Giữ nguyên giao diện mặc định Xiaomi, Việt hoá toàn bộ chuỗi hệ thống.</description>\n"
        "\t<resourceType>theme</resourceType>\n"
        f"\t<moduleVersion>{mod_ver_str}</moduleVersion>\n"
        "\t<miuiAdapterVersion>4.0</miuiAdapterVersion>\n"
        "\t<fontWeight>250,300,350,405,440,500,580,640,730,800</fontWeight>\n"
        "</MIUI-Theme>\n"
    )
    (OUTPUT_THEME_DIR / "description.xml").write_text(desc_xml, encoding="utf-8")

    manifest = {
        "source_mtz": OUTPUT_MTZ.name,
        "outer_dirs": ["preview/", "rights/"],
        "outer_files": outer_files,
        "inner_modules": manifest_inner,
    }
    (OUTPUT_THEME_DIR / ".mtz_manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    OUTPUT_MTZ.parent.mkdir(parents=True, exist_ok=True)
    res = subprocess.run(
        [sys.executable, str(MTZ_TOOL), "pack", str(OUTPUT_THEME_DIR), str(OUTPUT_MTZ)],
        text=True,
    )
    if res.returncode != 0:
        return res.returncode

    print("\n=== BUILD SUMMARY ===")
    print(f"Modules written: {len(manifest_inner)}")
    print(f"Total <string>: {total_strings}")
    print(f"Total <string-array>: {total_arrays}")
    print(f"Dropped/omitted (failed safety checks): {dropped_bad} | unsafe technical dropped: {dropped_unsafe}")
    print(
        f"String sources: Tier1(native)={used_stats['tier1']}, "
        f"Tier2(Waterfall)={used_stats['tier2']}, "
        f"Tier2(WF-fallback)={used_stats['tier2_wf_fb']}, "
        f"Tier3(TM)={used_stats['tier3']}, "
        f"Tier4(translated)={used_stats['tier4']}"
    )
    print(
        f"Array sources: Tier1(native)={used_stats['arr_tier1']}, "
        f"Tier2(Waterfall)={used_stats['arr_tier2']}, "
        f"Tier2(WF-fallback)={used_stats['arr_tier2_wf_fb']}, "
        f"Tier4(translated)={used_stats['arr_tier4']}"
    )
    print(f"Output MTZ: {OUTPUT_MTZ} ({OUTPUT_MTZ.stat().st_size:,} bytes)", flush=True)
    return 0


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    if hasattr(sys.stderr, "reconfigure"):
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")

    parser = argparse.ArgumentParser(description="Build stock-look full Vietnamese HyperOS .mtz theme.")
    parser.add_argument("stage", choices=["extract", "translate", "build", "all"])
    args = parser.parse_args()

    if args.stage in ("extract", "all"):
        rc = cmd_extract()
        if rc != 0:
            return rc
    if args.stage in ("translate", "all"):
        rc = cmd_translate()
        if rc != 0:
            return rc
    if args.stage in ("build", "all"):
        rc = cmd_build()
        if rc != 0:
            return rc
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
