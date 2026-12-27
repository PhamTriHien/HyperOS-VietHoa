#!/usr/bin/env python3
"""Unpack, audit, and repack HyperOS/MIUI .mtz theme archives."""

import argparse
import io
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
import zipfile

MANIFEST_NAME = ".mtz_manifest.json"
ASSET_DIRS = {"fonts", "preview", "rights", "wallpaper"}
ZIP_MAGIC = b"PK\x03\x04"

CJK_RE = re.compile(r"[\u4e00-\u9fff]")
VI_ACCENT_RE = re.compile(
    r"[àáảãạăằắẳẵặâầấẩẫậđèéẻẽẹêềếểễệìíỉĩịòóỏõọôồốổỗộơờớởỡợùúủũụưừứửữựỳýỷỹỵ"
    r"ÀÁẢÃẠĂẰẮẲẴẶÂẦẤẨẪẬĐÈÉẺẼẸÊỀẾỂỄỆÌÍỈĨỊÒÓỎÕỌÔỒỐỔỖỘƠỜỚỞỠỢÙÚỦŨỤƯỪỨỬỮỰỲÝỶỸỴ]"
)


def _safe_join(base: Path, rel_posix: str) -> Path:
    parts = [p for p in rel_posix.replace("\\", "/").split("/") if p]
    if any(p == ".." for p in parts):
        raise ValueError(f"Unsafe archive path: {rel_posix}")
    base_resolved = base.resolve()
    target = (base_resolved.joinpath(*parts)).resolve()
    try:
        target.relative_to(base_resolved)
    except ValueError as exc:
        raise ValueError(f"Archive path escapes target directory: {rel_posix}") from exc
    return target


def _write_dir_entry(zf: zipfile.ZipFile, dir_posix: str) -> None:
    normalized = dir_posix.replace("\\", "/").strip("/") + "/"
    info = zipfile.ZipInfo(normalized)
    info.compress_type = zipfile.ZIP_STORED
    info.external_attr = 0x41ED0010  # drwxr-xr-x + DOS directory bit
    zf.writestr(info, b"")


def _default_compress_type(rel_posix: str) -> int:
    return zipfile.ZIP_STORED if rel_posix.lower().endswith(".webp") else zipfile.ZIP_DEFLATED


def _is_inner_zip(data: bytes) -> bool:
    if not data.startswith(ZIP_MAGIC):
        return False
    try:
        with zipfile.ZipFile(io.BytesIO(data), "r"):
            return True
    except zipfile.BadZipFile:
        return False


def _validate_xml_tree(src_dir: Path) -> list[str]:
    errors: list[str] = []
    for xml_path in sorted(src_dir.rglob("*.xml")):
        try:
            ET.parse(xml_path)
        except ET.ParseError as exc:
            line, col = exc.position
            rel = xml_path.relative_to(src_dir).as_posix()
            errors.append(f"{rel}:{line}:{col}: {exc}")
    return errors


def _load_manifest(src_dir: Path) -> dict:
    manifest_path = src_dir / MANIFEST_NAME
    if not manifest_path.is_file():
        return {"outer_dirs": [], "outer_files": {}, "inner_modules": {}}
    return json.loads(manifest_path.read_text(encoding="utf-8"))


def _is_module_dir(entry: Path, known_modules: set[str]) -> bool:
    if not entry.is_dir():
        return False
    if entry.name in known_modules:
        return True
    if entry.name in ASSET_DIRS:
        return False
    return (entry / "theme_values.xml").is_file() or (entry / "nightmode").is_dir()


def cmd_unpack(mtz_path: Path, out_dir: Path) -> int:
    if not mtz_path.is_file():
        print(f"Error: file not found: {mtz_path}", file=sys.stderr)
        return 1

    out_dir.mkdir(parents=True, exist_ok=True)
    manifest: dict = {
        "source_mtz": mtz_path.name,
        "outer_dirs": [],
        "outer_files": {},
        "inner_modules": {},
    }

    with zipfile.ZipFile(mtz_path, "r") as outer_zf:
        for info in outer_zf.infolist():
            name = info.filename.replace("\\", "/")
            if info.is_dir():
                _safe_join(out_dir, name).mkdir(parents=True, exist_ok=True)
                manifest["outer_dirs"].append(name.strip("/") + "/")
                continue

            data = outer_zf.read(info.filename)
            if _is_inner_zip(data):
                mod_dir = _safe_join(out_dir, name)
                mod_dir.mkdir(parents=True, exist_ok=True)
                mod_meta: dict = {
                    "compress_type": info.compress_type,
                    "dirs": [],
                    "compress_types": {},
                }
                with zipfile.ZipFile(io.BytesIO(data), "r") as inner_zf:
                    for inner_info in inner_zf.infolist():
                        inner_name = inner_info.filename.replace("\\", "/")
                        target = _safe_join(mod_dir, inner_name)
                        if inner_info.is_dir():
                            target.mkdir(parents=True, exist_ok=True)
                            mod_meta["dirs"].append(inner_name.strip("/") + "/")
                        else:
                            target.parent.mkdir(parents=True, exist_ok=True)
                            target.write_bytes(inner_zf.read(inner_info.filename))
                            mod_meta["compress_types"][inner_name] = inner_info.compress_type
                manifest["inner_modules"][name] = mod_meta
            else:
                target = _safe_join(out_dir, name)
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
                manifest["outer_files"][name] = info.compress_type

    manifest_path = out_dir / MANIFEST_NAME
    manifest_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(
        f"Unpacked {mtz_path} -> {out_dir} "
        f"({len(manifest['inner_modules'])} inner modules, "
        f"{len(manifest['outer_files'])} outer files, "
        f"{len(manifest['outer_dirs'])} outer dirs)"
    )
    return 0


def _build_inner_zip(mod_dir: Path, mod_meta: dict) -> bytes:
    buf = io.BytesIO()
    compress_types: dict[str, int] = mod_meta.get("compress_types", {})
    dirs_set = {d.replace("\\", "/").strip("/") + "/" for d in mod_meta.get("dirs", [])}
    files: list[tuple[str, Path]] = []

    for item in sorted(mod_dir.rglob("*"), key=lambda p: p.relative_to(mod_dir).as_posix()):
        rel = item.relative_to(mod_dir).as_posix()
        if item.is_dir():
            if not any(item.iterdir()):
                dirs_set.add(rel.strip("/") + "/")
        else:
            files.append((rel, item))

    with zipfile.ZipFile(buf, "w") as inner_zf:
        for dir_posix in sorted(dirs_set):
            _write_dir_entry(inner_zf, dir_posix)
        for rel, file_path in files:
            ctype = compress_types.get(rel, _default_compress_type(rel))
            inner_zf.writestr(rel, file_path.read_bytes(), compress_type=ctype)
    return buf.getvalue()


def cmd_pack(src_dir: Path, out_mtz: Path) -> int:
    if not src_dir.is_dir():
        print(f"Error: directory not found: {src_dir}", file=sys.stderr)
        return 1

    xml_errors = _validate_xml_tree(src_dir)
    if xml_errors:
        print("XML validation failed:", file=sys.stderr)
        for err in xml_errors:
            print(f"  {err}", file=sys.stderr)
        return 1

    manifest = _load_manifest(src_dir)
    inner_meta_map: dict[str, dict] = manifest.get("inner_modules", {})
    outer_files_meta: dict[str, int] = manifest.get("outer_files", {})
    outer_dirs_set = {d.replace("\\", "/").strip("/") + "/" for d in manifest.get("outer_dirs", [])}

    known_modules = set(inner_meta_map.keys())
    module_dirs: list[Path] = []
    outer_entries: list[Path] = []

    for child in sorted(src_dir.iterdir(), key=lambda p: p.name):
        if child.name == MANIFEST_NAME:
            continue
        if _is_module_dir(child, known_modules):
            module_dirs.append(child)
        else:
            outer_entries.append(child)

    out_mtz.parent.mkdir(parents=True, exist_ok=True)
    outer_files: list[tuple[str, Path]] = []

    for entry in outer_entries:
        if entry.is_dir():
            outer_dirs_set.add(entry.name + "/")
            for sub in sorted(entry.rglob("*"), key=lambda p: p.relative_to(src_dir).as_posix()):
                rel = sub.relative_to(src_dir).as_posix()
                if sub.is_dir():
                    outer_dirs_set.add(rel.strip("/") + "/")
                else:
                    outer_files.append((rel, sub))
        else:
            outer_files.append((entry.name, entry))

    with zipfile.ZipFile(out_mtz, "w") as outer_zf:
        for dir_posix in sorted(outer_dirs_set):
            _write_dir_entry(outer_zf, dir_posix)
        for rel, file_path in sorted(outer_files, key=lambda x: x[0]):
            ctype = outer_files_meta.get(rel, _default_compress_type(rel))
            outer_zf.writestr(rel, file_path.read_bytes(), compress_type=ctype)
        for mod_dir in module_dirs:
            mod_meta = inner_meta_map.get(mod_dir.name, {})
            outer_ctype = mod_meta.get("compress_type", zipfile.ZIP_DEFLATED)
            outer_zf.writestr(mod_dir.name, _build_inner_zip(mod_dir, mod_meta), compress_type=outer_ctype)

    print(
        f"Packed {src_dir} -> {out_mtz} "
        f"({len(module_dirs)} inner modules, "
        f"{len(outer_files)} outer files, "
        f"{len(outer_dirs_set)} outer dirs)"
    )
    return 0


def _parse_strings_xml(xml_path: Path) -> tuple[dict[tuple[str, str], str], str | None]:
    try:
        tree = ET.parse(xml_path)
    except ET.ParseError as exc:
        line, col = exc.position
        return {}, f"{line}:{col}: {exc}"
    root = tree.getroot()
    strings: dict[tuple[str, str], str] = {}
    for elem in root.findall("string"):
        pkg = elem.get("package", "")
        name = elem.get("name", "")
        strings[(pkg, name)] = elem.text or ""
    return strings, None


def cmd_audit(src_dir: Path) -> int:
    if not src_dir.is_dir():
        print(f"Error: directory not found: {src_dir}", file=sys.stderr)
        return 1

    manifest = _load_manifest(src_dir)
    known_modules = set(manifest.get("inner_modules", {}).keys())
    module_dirs = [
        p for p in sorted(src_dir.iterdir(), key=lambda x: x.name)
        if _is_module_dir(p, known_modules)
    ]

    xml_errors: list[str] = []
    cjk_hits: list[tuple[str, str, str]] = []
    parity_issues: list[tuple[str, int, int, int]] = []
    rows: list[tuple[str, int, int, int, int, str]] = []

    total_str = total_vi = total_cjk = total_asc = 0

    for mod_dir in module_dirs:
        light_xml = mod_dir / "theme_values.xml"
        dark_xml = mod_dir / "nightmode" / "theme_values.xml"

        light_map: dict[tuple[str, str], str] = {}
        dark_map: dict[tuple[str, str], str] = {}

        if light_xml.is_file():
            light_map, err = _parse_strings_xml(light_xml)
            if err:
                xml_errors.append(f"{mod_dir.name}/theme_values.xml:{err}")
        if dark_xml.is_file():
            dark_map, err = _parse_strings_xml(dark_xml)
            if err:
                xml_errors.append(f"{mod_dir.name}/nightmode/theme_values.xml:{err}")

        vi_cnt = cjk_cnt = asc_cnt = 0
        for (pkg, key), val in light_map.items():
            label = f"{pkg}:{key}" if pkg else key
            if CJK_RE.search(val):
                cjk_cnt += 1
                cjk_hits.append((mod_dir.name, label, val))
            elif VI_ACCENT_RE.search(val):
                vi_cnt += 1
            else:
                asc_cnt += 1

        if light_xml.is_file() and dark_xml.is_file():
            missing_dark = set(light_map) - set(dark_map)
            missing_light = set(dark_map) - set(light_map)
            diff_val = {
                k for k in (set(light_map) & set(dark_map))
                if light_map[k] != dark_map[k]
            }
            if missing_dark or missing_light or diff_val:
                parity_issues.append((mod_dir.name, len(missing_dark), len(missing_light), len(diff_val)))
                parity = f"-D:{len(missing_dark)} -L:{len(missing_light)} diff:{len(diff_val)}"
            else:
                parity = "OK"
        elif light_xml.is_file():
            parity = "light-only"
        elif dark_xml.is_file():
            parity = "dark-only"
        else:
            parity = "empty"

        total_str += len(light_map)
        total_vi += vi_cnt
        total_cjk += cjk_cnt
        total_asc += asc_cnt
        rows.append((mod_dir.name, len(light_map), vi_cnt, cjk_cnt, asc_cnt, parity))

    rows.sort(key=lambda r: (-r[1], r[0]))
    print(f"Modules: {len(module_dirs)} | Total strings: {total_str} | VI-accent: {total_vi} | CJK: {total_cjk} | ASCII/Other: {total_asc} | XML errors: {len(xml_errors)}")
    print(f"{'Module':36s} {'Total':>6s} {'VI':>6s} {'CJK':>4s} {'ASCII':>6s}  Parity")
    print("-" * 78)
    for name, tot, vi, cjk, asc, parity in rows:
        print(f"{name:36s} {tot:6d} {vi:6d} {cjk:4d} {asc:6d}  {parity}")

    if xml_errors:
        print("\nXML Errors:")
        for err in xml_errors:
            print(f"  {err}")

    if cjk_hits:
        print(f"\nCJK Strings ({len(cjk_hits)}):")
        for mod, key, val in cjk_hits:
            safe_val = val.replace("\r", "\\r").replace("\n", "\\n")
            print(f"  {mod}: {key} = {safe_val}")

    if parity_issues:
        print(f"\nLight/Dark Parity Differences ({len(parity_issues)} modules):")
        for mod, md, ml, dv in parity_issues:
            print(f"  {mod}: missing_in_dark={md}, missing_in_light={ml}, value_mismatch={dv}")

    return 1 if xml_errors else 0


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    if hasattr(sys.stderr, "reconfigure"):
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")

    parser = argparse.ArgumentParser(description="Unpack, audit, and repack HyperOS/MIUI .mtz themes.")
    sub = parser.add_subparsers(dest="command", required=True)

    p_unpack = sub.add_parser("unpack", help="Unpack .mtz archive and nested module ZIPs")
    p_unpack.add_argument("mtz_path", type=Path)
    p_unpack.add_argument("out_dir", type=Path)

    p_pack = sub.add_parser("pack", help="Validate XML and repack directory into .mtz")
    p_pack.add_argument("src_dir", type=Path)
    p_pack.add_argument("out_mtz", type=Path)

    p_audit = sub.add_parser("audit", help="Audit strings, CJK leftovers, XML errors, and light/dark parity")
    p_audit.add_argument("src_dir", type=Path)

    args = parser.parse_args()
    if args.command == "unpack":
        return cmd_unpack(args.mtz_path, args.out_dir)
    if args.command == "pack":
        return cmd_pack(args.src_dir, args.out_mtz)
    if args.command == "audit":
        return cmd_audit(args.src_dir)
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
