use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::{Cursor, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use sha1::{Digest as _, Sha1};
use sha2::Sha256;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

const ZIP_MAGIC: [u8; 4] = [0x50, 0x4B, 0x03, 0x04];
const ZIP_EOCD_MAGIC: [u8; 4] = [0x50, 0x4B, 0x05, 0x06];
const THEME_PLATFORM: u32 = 17;
const DEFAULT_ADAPTER_VERSION: &str = "4.0";
const DEFAULT_FONT_WEIGHT: &str = "250,300,350,405,440,500,580,640,730,800";
const EMPTY_SHA1: &str = "da39a3ee5e6b4b0d3255bfef95601890afd80709";
const SYSTEM_RESET_SEED: &str = "hypervh:system-only-reset:v1";
const SYSTEM_RESET_ZERO_CODES: &[&str] = &[
    "framework",
    "statusbar",
    "miui.systemui.plugin",
    "contact",
    "mms",
    "com.android.settings",
];
// Packages whose names share prefixes with system components (skipped by ThemeManager's
// thirdapp cleanup) plus com.miui.home (which triggers thirdapp cleanup for all ~158 other apps).
const SYSTEM_RESET_EMPTY_ZIP_CODES: &[&str] = &[
    "com.miui.home",
    "com.android.contactspicker",
    "com.android.settings.intelligence",
    "com.android.systemui.accessibility.accessibilitymenu",
];
const SYSTEM_THEME_CONTENT_PREFIX: &str = "/system/../storage/emulated/0/Android/data/com.android.thememanager/files/MIUI/theme/.data/content/theme/";
const LEGACY_V100_THEME_ID: &str = "c0c05659-cb18-4fe4-943f-43d61bfd6450";
const LEGACY_V101_DRAFT_THEME_ID: &str = "7681960a-f916-482d-bed0-343abc1f8e17";
const LEGACY_V101_THEME_ID: &str = "f3e0d7fb-10c7-4e11-bcbf-81687a8993cb";
const LEGACY_V102_DRAFT_THEME_ID: &str = "5dc2bcf4-78ab-4cf5-a2b5-0e2a16f5fb6f";
const LEGACY_V102_PREV_THEME_ID: &str = "5dbbe1b5-56f7-4c95-87d5-8ffcdd93f68c";
const LEGACY_V102_PREV2_THEME_ID: &str = "76693d15-f45c-4045-b42b-0097b66fb5c7";
const LEGACY_V102_PREV3_THEME_ID: &str = "64851db2-0078-4722-a927-699b1fff29a5";
const LEGACY_V102_PREV4_THEME_ID: &str = "9a57e7b0-57dd-45ef-aa15-e93d4c8f7386";
const LEGACY_V102_THEME_ID: &str = "d36e80f6-2c92-479d-b946-985197c3e68c";
const LEGACY_V103_THEME_ID: &str = "1fdb56cb-594d-4d0d-8beb-e0753676272c";
const LEGACY_V103_MTZ_SHA1: &str = "52164775db6c62e32d7a38087fe6507636ee3c36";
const LEGACY_V1010_THEME_ID: &str = "43196605-1ec7-4639-9be3-371ce72850c9";

const LEGACY_INSTALL_CLEANUP_IDS: &[&str] = &[
    LEGACY_V100_THEME_ID,
    LEGACY_V101_DRAFT_THEME_ID,
    LEGACY_V101_THEME_ID,
    LEGACY_V102_DRAFT_THEME_ID,
    LEGACY_V102_PREV_THEME_ID,
    LEGACY_V102_PREV2_THEME_ID,
    LEGACY_V102_PREV3_THEME_ID,
    LEGACY_V102_PREV4_THEME_ID,
    LEGACY_V102_THEME_ID,
    LEGACY_V103_THEME_ID,
    LEGACY_V1010_THEME_ID,
];

const LEGACY_ACCESSIBILITY_CLEANUP_SH: &str = "\
cur=$(settings get secure enabled_accessibility_services 2>/dev/null || true)\n\
case \":$cur:\" in\n\
  *:'dev.hypervh.mi/dev.hypervh.mi.ThemeGuardService':*)\n\
    OLD_IFS=\"$IFS\"; IFS=':'; cleaned=''\n\
    for item in $cur; do\n\
      if [ -n \"$item\" ] && [ \"$item\" != 'dev.hypervh.mi/dev.hypervh.mi.ThemeGuardService' ]; then\n\
        if [ -z \"$cleaned\" ]; then cleaned=\"$item\"; else cleaned=\"$cleaned:$item\"; fi\n\
      fi\n\
    done\n\
    IFS=\"$OLD_IFS\"\n\
    if [ -z \"$cleaned\" ]; then\n\
      settings delete secure enabled_accessibility_services 2>/dev/null || true\n\
      settings put secure accessibility_enabled 0 2>/dev/null || true\n\
    else\n\
      settings put secure enabled_accessibility_services \"$cleaned\" 2>/dev/null || true\n\
    fi\n\
    ;;\n\
esac\n\
appops set dev.hypervh.mi ACCESS_RESTRICTED_SETTINGS default 2>/dev/null || true\n";

const WALLPAPER_TYPE_HEAL_SH: &str = "\
wp_type=$(settings get secure flag_lock_wallpaper_type 2>/dev/null | tr -d '\\r\\n')\n\
case \"$wp_type\" in\n\
  ''|null|image|video|dark|sensor|default) ;;\n\
  *) settings put secure flag_lock_wallpaper_type image 2>/dev/null || true ;;\n\
esac\n\
tpl=$(settings get secure constant_template_editor_info 2>/dev/null || true)\n\
case \"$tpl\" in\n\
  *'\"resourceType\":\"Ảnh\"'*)\n\
    fixed=$(printf '%s' \"$tpl\" | sed 's/\"resourceType\":\"Ảnh\"/\"resourceType\":\"image\"/g')\n\
    settings put secure constant_template_editor_info \"$fixed\" 2>/dev/null || true\n\
    ;;\n\
esac\n";

pub fn resolve_device_profile(platform_override: u32, adapter_override: &str) -> (u32, String) {
    let platform = if (12..=18).contains(&platform_override) {
        platform_override
    } else {
        THEME_PLATFORM
    };
    let trimmed = adapter_override.trim();
    let adapter = if !trimmed.is_empty() {
        trimmed.to_owned()
    } else {
        DEFAULT_ADAPTER_VERSION.to_owned()
    };
    (platform, adapter)
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MtzSummary {
    pub theme_id: String,
    pub title: String,
    pub version: String,
    pub ui_version: String,
    pub author: String,
    pub description: String,
    pub size_bytes: u64,
    pub sha1: String,
    pub sha256: String,
    pub module_count: usize,
    pub has_font: bool,
    pub preview_count: usize,
}

#[derive(Debug, Clone, Serialize)]
pub struct PreparedTheme {
    pub theme_id: String,
    pub title: String,
    pub module_count: usize,
    pub files_written: usize,
    pub staging_data_dir: String,
    pub mtz_sha256: String,
    pub mtz_sha1: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct ResourceRef {
    local_id: String,
    resource_code: String,
    extra_meta: BTreeMap<String, serde_json::Value>,
    meta_path: Option<String>,
    content_path: Option<String>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct MrmManifest {
    local_id: String,
    online_id: Option<String>,
    assembly_id: String,
    product_id: Option<String>,
    hash: String,
    platform: u32,
    size: u64,
    updated_time: u64,
    version: String,
    authors: BTreeMap<String, String>,
    designers: BTreeMap<String, String>,
    titles: BTreeMap<String, String>,
    descriptions: BTreeMap<String, String>,
    built_in_thumbnails: BTreeMap<String, Vec<String>>,
    built_in_previews: BTreeMap<String, Vec<String>>,
    thumbnails: Vec<String>,
    previews: Vec<String>,
    parent_resources: Vec<ResourceRef>,
    sub_resources: Vec<ResourceRef>,
    extra_meta: BTreeMap<String, serde_json::Value>,
    meta_path: Option<String>,
    content_path: Option<String>,
    rights_path: Option<String>,
    screen_ratio: Option<String>,
    support_home_search_bar: bool,
    package_version: Option<String>,
    package_name: Option<String>,
    official_icons: bool,
    sub_resource_type: Option<String>,
    is_rear_screen_editable: bool,
    is_third_parties: bool,
    support_aon: bool,
    wallpaper_style: u32,
    is_single_resource: bool,
    icons_count: Option<u32>,
    font_weight: Option<String>,
    price: i32,
    is_back_up_version: bool,
    theme_type: u32,
    is_rear_screen_need_login: bool,
    miui_adapter_version: Option<String>,
}

fn hex_lower(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        use std::fmt::Write as _;
        let _ = write!(out, "{b:02x}");
    }
    out
}

fn sha1_hex(data: &[u8]) -> String {
    let mut hasher = Sha1::new();
    hasher.update(data);
    hex_lower(&hasher.finalize())
}

fn sha256_bytes_hex(data: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(data);
    hex_lower(&hasher.finalize())
}

fn file_hashes(path: &Path) -> Result<(u64, String, String), String> {
    let mut file = File::open(path).map_err(|e| format!("Không mở được file: {e}"))?;
    let mut sha1_hasher = Sha1::new();
    let mut sha256_hasher = Sha256::new();
    let mut buf = [0u8; 65536];
    let mut total = 0u64;
    loop {
        let n = file.read(&mut buf).map_err(|e| format!("Lỗi đọc file: {e}"))?;
        if n == 0 {
            break;
        }
        sha1_hasher.update(&buf[..n]);
        sha256_hasher.update(&buf[..n]);
        total += n as u64;
    }
    Ok((
        total,
        hex_lower(&sha1_hasher.finalize()),
        hex_lower(&sha256_hasher.finalize()),
    ))
}

fn deterministic_uuid(seed: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(seed.as_bytes());
    let mut b = hasher.finalize();
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    format!(
        "{}-{}-{}-{}-{}",
        hex_lower(&b[0..4]),
        hex_lower(&b[4..6]),
        hex_lower(&b[6..8]),
        hex_lower(&b[8..10]),
        hex_lower(&b[10..16])
    )
}

fn xml_unescape(raw: &str) -> String {
    raw.replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
}

fn extract_xml_tag(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let start = xml.find(&open)? + open.len();
    let end = xml[start..].find(&close)? + start;
    let val = xml_unescape(xml[start..end].trim());
    if val.is_empty() { None } else { Some(val) }
}

fn safe_basename(entry_name: &str) -> Option<&str> {
    let normalized = entry_name.replace('\\', "/");
    if normalized.contains("..") || normalized.starts_with('/') {
        return None;
    }
    entry_name.rsplit('/').next().filter(|s| !s.is_empty())
}

pub fn system_reset_theme_id() -> String {
    deterministic_uuid(SYSTEM_RESET_SEED)
}

pub fn map_resource_code(entry_name: &str) -> &str {
    match entry_name {
        "framework-res" => "framework",
        "framework-miui-res" => "framework-miui-res",
        "com.android.systemui" => "statusbar",
        "com.android.contacts" => "contact",
        "com.android.mms" => "mms",
        // Keep com.miui.home as a system package code so it applies via thirdapp (Bit 4)
        // without enabling Bit 2 (Home screen / Wallpaper) in ThemeManager's Mix dialog.
        other => other,
    }
}

fn locale_map(val: &str) -> BTreeMap<String, String> {
    let mut m = BTreeMap::new();
    m.insert("fallback".to_owned(), val.to_owned());
    m.insert("vi_VN".to_owned(), val.to_owned());
    m.insert("en_US".to_owned(), val.to_owned());
    m.insert("zh_CN".to_owned(), val.to_owned());
    m
}

fn read_description_meta(archive: &mut ZipArchive<File>) -> (String, String, String, String, String, String) {
    let mut xml = String::new();
    if let Ok(mut entry) = archive.by_name("description.xml") {
        let _ = entry.read_to_string(&mut xml);
    }
    let title = extract_xml_tag(&xml, "title").unwrap_or_else(|| "HyperOS Stock Việt Hoá Full".to_owned());
    let version = extract_xml_tag(&xml, "version").unwrap_or_else(|| "1.0".to_owned());
    let ui_version = extract_xml_tag(&xml, "uiVersion").unwrap_or_else(|| "17".to_owned());
    let author = extract_xml_tag(&xml, "author").unwrap_or_else(|| "@phamtrihien".to_owned());
    let description = extract_xml_tag(&xml, "description").unwrap_or_default();
    let font_weight = extract_xml_tag(&xml, "fontWeight").unwrap_or_else(|| DEFAULT_FONT_WEIGHT.to_owned());
    (title, version, ui_version, author, description, font_weight)
}

fn is_top_level_module_entry(name: &str) -> bool {
    !name.is_empty()
        && !name.contains('/')
        && !name.contains('\\')
        && !name.contains("..")
        && name != "description.xml"
}

fn build_font_mrc(ttf_bytes: &[u8]) -> Result<Vec<u8>, String> {
    let mut cursor = Cursor::new(Vec::new());
    {
        let mut zw = ZipWriter::new(&mut cursor);
        let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
        zw.start_file("fonts/Roboto-Regular.ttf", opts)
            .map_err(|e| format!("Lỗi tạo gói font: {e}"))?;
        zw.write_all(ttf_bytes)
            .map_err(|e| format!("Lỗi ghi dữ liệu font: {e}"))?;
        zw.finish()
            .map_err(|e| format!("Lỗi đóng gói font: {e}"))?;
    }
    Ok(cursor.into_inner())
}

fn is_valid_zip_bytes(data: &[u8]) -> bool {
    if data.len() < 22 || data[..4] != ZIP_MAGIC {
        return false;
    }
    let search_start = data.len().saturating_sub(65_557);
    data[search_start..]
        .windows(4)
        .rev()
        .any(|w| w == ZIP_EOCD_MAGIC)
}

#[derive(Clone)]
struct CachedMtzSummary {
    path: PathBuf,
    size_bytes: u64,
    modified: Option<SystemTime>,
    summary: MtzSummary,
}

#[derive(Serialize, Deserialize)]
struct PersistedMtzMeta {
    size_bytes: u64,
    modified_unix_secs: u64,
    summary: MtzSummary,
}

static MTZ_SUMMARY_CACHE: OnceLock<Mutex<Option<CachedMtzSummary>>> = OnceLock::new();

pub fn clear_summary_cache() {
    if let Some(cache) = MTZ_SUMMARY_CACHE.get() {
        let mut guard = cache
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        *guard = None;
    }
}

fn mtz_sidecar_path(mtz_path: &Path) -> PathBuf {
    PathBuf::from(format!("{}.meta.json", mtz_path.display()))
}

fn is_safe_summary_theme_id(id: &str) -> bool {
    let t = id.trim();
    !t.is_empty()
        && t.len() <= 64
        && t.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-')
        && t.bytes().any(|b| b.is_ascii_hexdigit())
}

pub fn inspect_mtz(mtz_path: &Path) -> Result<MtzSummary, String> {
    let meta = fs::metadata(mtz_path).map_err(|e| format!("Không mở được gói theme: {e}"))?;
    let meta_size = meta.len();
    let meta_mtime = meta.modified().ok();
    let modified_unix_secs = meta_mtime
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_secs());
    let cache = MTZ_SUMMARY_CACHE.get_or_init(|| Mutex::new(None));
    {
        let guard = cache
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(entry) = guard.as_ref()
            && entry.path == mtz_path
            && entry.size_bytes == meta_size
            && entry.modified == meta_mtime
        {
            return Ok(entry.summary.clone());
        }
    }

    let sidecar_path = mtz_sidecar_path(mtz_path);
    if modified_unix_secs > 0
        && let Ok(raw) = fs::read_to_string(&sidecar_path)
        && let Ok(persisted) = serde_json::from_str::<PersistedMtzMeta>(&raw)
        && persisted.size_bytes == meta_size
        && persisted.modified_unix_secs == modified_unix_secs
        && persisted.summary.size_bytes == meta_size
        && is_safe_summary_theme_id(&persisted.summary.theme_id)
    {
        let mut guard = cache
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        *guard = Some(CachedMtzSummary {
            path: mtz_path.to_path_buf(),
            size_bytes: meta_size,
            modified: meta_mtime,
            summary: persisted.summary.clone(),
        });
        return Ok(persisted.summary);
    }

    let (size_bytes, sha1, sha256) = file_hashes(mtz_path)?;
    let file = File::open(mtz_path).map_err(|e| format!("Không mở được gói theme: {e}"))?;
    let mut archive = ZipArchive::new(file).map_err(|e| format!("Gói theme không hợp lệ: {e}"))?;

    let (title, version, ui_version, author, description, _) = read_description_meta(&mut archive);
    let mut module_count = 0usize;
    let mut has_font = false;
    let mut preview_count = 0usize;

    for i in 0..archive.len() {
        let mut entry = archive
            .by_index(i)
            .map_err(|e| format!("Lỗi đọc mục trong gói theme: {e}"))?;
        if entry.is_dir() {
            continue;
        }
        let name = entry.name().replace('\\', "/");
        if name == "fonts/Roboto-Regular.ttf" {
            has_font = true;
        } else if name.starts_with("preview/") && name.to_ascii_lowercase().ends_with(".png") {
            preview_count += 1;
        } else if is_top_level_module_entry(&name) {
            let mut magic = [0u8; 4];
            if entry.read_exact(&mut magic).is_ok() && magic == ZIP_MAGIC {
                module_count += 1;
            }
        }
    }

    let theme_id = deterministic_uuid(&format!("theme:{sha1}"));

    let summary = MtzSummary {
        theme_id,
        title,
        version,
        ui_version,
        author,
        description,
        size_bytes,
        sha1,
        sha256,
        module_count,
        has_font,
        preview_count,
    };

    if modified_unix_secs > 0
        && let Ok(json_bytes) = serde_json::to_vec(&PersistedMtzMeta {
            size_bytes: meta_size,
            modified_unix_secs,
            summary: summary.clone(),
        })
    {
        let _ = fs::write(&sidecar_path, json_bytes);
    }

    let mut guard = cache
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    *guard = Some(CachedMtzSummary {
        path: mtz_path.to_path_buf(),
        size_bytes: meta_size,
        modified: meta_mtime,
        summary: summary.clone(),
    });
    Ok(summary)
}

fn write_bytes(path: &Path, data: &[u8]) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("Không tạo được thư mục: {e}"))?;
    }
    fs::write(path, data).map_err(|e| format!("Không ghi được file {}: {e}", path.display()))
}

struct ThemeMeta<'a> {
    theme_id: &'a str,
    version: &'a str,
    title: &'a str,
    author: &'a str,
    platform: u32,
    adapter_version: &'a str,
}

fn build_sub_mrm(
    sub_id: &str,
    meta: &ThemeMeta<'_>,
    hash: &str,
    size: u64,
    font_weight: Option<String>,
) -> MrmManifest {
    let mut empty_list = BTreeMap::new();
    empty_list.insert("fallback".to_owned(), Vec::new());

    MrmManifest {
        local_id: sub_id.to_owned(),
        online_id: None,
        assembly_id: sub_id.to_owned(),
        product_id: None,
        hash: hash.to_owned(),
        platform: meta.platform,
        size,
        updated_time: 0,
        version: meta.version.to_owned(),
        authors: locale_map(meta.author),
        designers: locale_map(meta.author),
        titles: locale_map(meta.title),
        descriptions: locale_map(""),
        built_in_thumbnails: empty_list.clone(),
        built_in_previews: empty_list,
        thumbnails: Vec::new(),
        previews: Vec::new(),
        parent_resources: vec![ResourceRef {
            local_id: meta.theme_id.to_owned(),
            resource_code: "theme".to_owned(),
            extra_meta: BTreeMap::new(),
            meta_path: None,
            content_path: None,
        }],
        sub_resources: Vec::new(),
        extra_meta: BTreeMap::new(),
        meta_path: None,
        content_path: None,
        rights_path: None,
        screen_ratio: None,
        support_home_search_bar: false,
        package_version: None,
        package_name: None,
        official_icons: false,
        sub_resource_type: None,
        is_rear_screen_editable: false,
        is_third_parties: false,
        support_aon: false,
        wallpaper_style: 0,
        is_single_resource: false,
        icons_count: None,
        font_weight,
        price: -1,
        is_back_up_version: false,
        theme_type: 0,
        is_rear_screen_need_login: false,
        miui_adapter_version: Some(meta.adapter_version.to_owned()),
    }
}

fn build_empty_theme_values_zip() -> Result<Vec<u8>, String> {
    let mut cursor = Cursor::new(Vec::new());
    {
        let mut zw = ZipWriter::new(&mut cursor);
        let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
        zw.start_file("theme_values.xml", opts)
            .map_err(|e| format!("Lỗi tạo tệp đặt lại hệ thống: {e}"))?;
        zw.write_all(b"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<MIUI_Theme_Values/>\n")
            .map_err(|e| format!("Lỗi ghi tệp đặt lại hệ thống: {e}"))?;
        zw.finish()
            .map_err(|e| format!("Lỗi đóng gói tệp đặt lại hệ thống: {e}"))?;
    }
    Ok(cursor.into_inner())
}

fn write_zero_sub_resource(
    data_dir: &Path,
    code: &str,
    sub_id: &str,
    meta: &ThemeMeta<'_>,
) -> Result<ResourceRef, String> {
    write_bytes(
        &data_dir.join("content").join(code).join(format!("{sub_id}.mrc")),
        &[],
    )?;
    let mrm = build_sub_mrm(sub_id, meta, EMPTY_SHA1, 0, None);
    let mrm_json = serde_json::to_vec(&mrm)
        .map_err(|e| format!("Lỗi tạo metadata module {code}: {e}"))?;
    write_bytes(
        &data_dir.join("meta").join(code).join(format!("{sub_id}.mrm")),
        &mrm_json,
    )?;
    Ok(ResourceRef {
        local_id: sub_id.to_owned(),
        resource_code: code.to_owned(),
        extra_meta: BTreeMap::new(),
        meta_path: None,
        content_path: None,
    })
}

pub fn prepare_theme_data(
    mtz_path: &Path,
    staging_root: &Path,
    target_platform: u32,
    target_adapter: &str,
) -> Result<PreparedTheme, String> {
    prepare_theme_data_verified(mtz_path, staging_root, target_platform, target_adapter, None)
}

pub fn prepare_theme_data_verified(
    mtz_path: &Path,
    staging_root: &Path,
    target_platform: u32,
    target_adapter: &str,
    expected_sha256: Option<&str>,
) -> Result<PreparedTheme, String> {
    let (platform, adapter_version) = resolve_device_profile(target_platform, target_adapter);
    let (mtz_size, mtz_sha1, mtz_sha256) = file_hashes(mtz_path)?;
    if let Some(expected) = expected_sha256.map(str::trim).filter(|s| !s.is_empty())
        && !mtz_sha256.eq_ignore_ascii_case(expected)
    {
        return Err("Gói giao diện bị lỗi toàn vẹn.".to_owned());
    }
    let theme_id = deterministic_uuid(&format!("theme:{mtz_sha1}"));

    let data_dir = staging_root.join("data");
    if data_dir.exists() {
        fs::remove_dir_all(&data_dir).map_err(|e| format!("Không dọn được thư mục tạm: {e}"))?;
    }
    fs::create_dir_all(data_dir.join("meta").join("theme"))
        .map_err(|e| format!("Không tạo được meta/theme: {e}"))?;
    fs::create_dir_all(data_dir.join("content").join("theme"))
        .map_err(|e| format!("Không tạo được content/theme: {e}"))?;
    fs::create_dir_all(data_dir.join("preview").join("theme").join(&theme_id))
        .map_err(|e| format!("Không tạo được preview/theme: {e}"))?;
    fs::create_dir_all(data_dir.join("rights").join("theme"))
        .map_err(|e| format!("Không tạo được rights/theme: {e}"))?;

    let file = File::open(mtz_path).map_err(|e| format!("Không mở được gói theme: {e}"))?;
    let mut archive = ZipArchive::new(file).map_err(|e| format!("Gói theme không hợp lệ: {e}"))?;
    let (title, version, _ui_version, author, description, font_weight) =
        read_description_meta(&mut archive);
    let theme_meta = ThemeMeta {
        theme_id: &theme_id,
        version: &version,
        title: &title,
        author: &author,
        platform,
        adapter_version: &adapter_version,
    };

    let mut sub_resources: Vec<ResourceRef> = Vec::new();
    let mut preview_names: Vec<String> = Vec::new();
    let mut files_written = 0usize;
    let mut module_count = 0usize;

    for i in 0..archive.len() {
        let mut entry = archive
            .by_index(i)
            .map_err(|e| format!("Lỗi đọc mục trong gói theme: {e}"))?;
        if entry.is_dir() {
            continue;
        }
        let name = entry.name().replace('\\', "/");
        if name.contains("..") || name.starts_with('/') {
            continue;
        }

        if name.starts_with("preview/") && name.to_ascii_lowercase().ends_with(".png") {
            let Some(base) = safe_basename(&name) else {
                continue;
            };
            let mut bytes = Vec::new();
            entry
                .read_to_end(&mut bytes)
                .map_err(|e| format!("Lỗi đọc ảnh xem trước: {e}"))?;
            write_bytes(
                &data_dir.join("preview").join("theme").join(&theme_id).join(base),
                &bytes,
            )?;
            preview_names.push(base.to_owned());
            files_written += 1;
            continue;
        }

        if name.starts_with("rights/") && name.to_ascii_lowercase().ends_with(".mra") {
            let Some(base) = safe_basename(&name) else {
                continue;
            };
            let mut bytes = Vec::new();
            entry
                .read_to_end(&mut bytes)
                .map_err(|e| format!("Lỗi đọc tệp bản quyền: {e}"))?;
            write_bytes(
                &data_dir.join("rights").join("theme").join(format!("{mtz_sha1}.mra")),
                &bytes,
            )?;
            files_written += 1;
            if base != format!("{mtz_sha1}.mra") {
                write_bytes(&data_dir.join("rights").join("theme").join(base), &bytes)?;
                files_written += 1;
            }
            continue;
        }

        if name == "fonts/Roboto-Regular.ttf" {
            let mut ttf = Vec::new();
            entry
                .read_to_end(&mut ttf)
                .map_err(|e| format!("Lỗi đọc phông chữ: {e}"))?;
            let font_zip = build_font_mrc(&ttf)?;
            let font_hash = sha1_hex(&font_zip);
            let font_id = deterministic_uuid(&format!("sub:fonts:{mtz_sha1}"));

            write_bytes(
                &data_dir.join("content").join("fonts").join(format!("{font_id}.mrc")),
                &font_zip,
            )?;
            let mrm = build_sub_mrm(
                &font_id,
                &theme_meta,
                &font_hash,
                font_zip.len() as u64,
                Some(font_weight.clone()),
            );
            let mrm_json = serde_json::to_vec(&mrm)
                .map_err(|e| format!("Lỗi tạo metadata font: {e}"))?;
            write_bytes(
                &data_dir.join("meta").join("fonts").join(format!("{font_id}.mrm")),
                &mrm_json,
            )?;
            sub_resources.push(ResourceRef {
                local_id: font_id,
                resource_code: "fonts".to_owned(),
                extra_meta: BTreeMap::new(),
                meta_path: None,
                content_path: None,
            });
            files_written += 2;
            continue;
        }

        if is_top_level_module_entry(&name) {
            let mut bytes = Vec::new();
            entry
                .read_to_end(&mut bytes)
                .map_err(|e| format!("Lỗi đọc module {name}: {e}"))?;
            if !is_valid_zip_bytes(&bytes) {
                continue;
            }
            let code = map_resource_code(&name);
            let sub_id = deterministic_uuid(&format!("sub:{code}:{mtz_sha1}"));
            let sub_hash = sha1_hex(&bytes);

            write_bytes(
                &data_dir.join("content").join(code).join(format!("{sub_id}.mrc")),
                &bytes,
            )?;
            let mrm = build_sub_mrm(
                &sub_id,
                &theme_meta,
                &sub_hash,
                bytes.len() as u64,
                None,
            );
            let mrm_json = serde_json::to_vec(&mrm)
                .map_err(|e| format!("Lỗi tạo metadata module {code}: {e}"))?;
            write_bytes(
                &data_dir.join("meta").join(code).join(format!("{sub_id}.mrm")),
                &mrm_json,
            )?;
            sub_resources.push(ResourceRef {
                local_id: sub_id,
                resource_code: code.to_owned(),
                extra_meta: BTreeMap::new(),
                meta_path: None,
                content_path: None,
            });
            files_written += 2;
            module_count += 1;
        }
    }

    // ThemeManager's ApplyThemeTask reads themeVersion from the framework sub-resource
    // so MIUIXCompatUtil permits System overlays, while skipping 0-byte EMPTY_SHA1 copies.
    if !sub_resources.iter().any(|r| r.resource_code == "framework") {
        let fw_id = deterministic_uuid(&format!("sub:framework:empty:{mtz_sha1}"));
        let fw_ref = write_zero_sub_resource(&data_dir, "framework", &fw_id, &theme_meta)?;
        sub_resources.insert(0, fw_ref);
        files_written += 2;
    }

    // Write a 0-byte marker at content/theme/<theme_id>.mrc matching ThemeManager's
    // local theme format; contentPath uses the /system/../ traversal so DrmService.q()
    // resolves locally as DRM_SUCCESS instead of hitting Xiaomi's online DRM server.
    let theme_mrc_path = data_dir.join("content").join("theme").join(format!("{theme_id}.mrc"));
    write_bytes(&theme_mrc_path, &[])?;
    files_written += 1;

    preview_names.sort();
    let thumb_names = if preview_names.iter().any(|n| n == "preview_lockscreen_mask_0.png") {
        vec!["preview_lockscreen_mask_0.png".to_owned()]
    } else if let Some(first) = preview_names.first() {
        vec![first.clone()]
    } else {
        Vec::new()
    };
    let mut thumb_map = BTreeMap::new();
    thumb_map.insert("fallback".to_owned(), thumb_names);
    let mut prev_map = BTreeMap::new();
    prev_map.insert("fallback".to_owned(), preview_names);

    let assembly_id = sub_resources
        .iter()
        .find(|r| r.resource_code == "fonts")
        .map(|r| r.local_id.clone())
        .unwrap_or_else(|| theme_id.clone());

    let theme_mrm = MrmManifest {
        local_id: theme_id.clone(),
        online_id: None,
        assembly_id,
        product_id: None,
        hash: mtz_sha1.clone(),
        platform,
        size: mtz_size,
        updated_time: 0,
        version,
        authors: locale_map(&author),
        designers: locale_map(&author),
        titles: locale_map(&title),
        descriptions: locale_map(&description),
        built_in_thumbnails: thumb_map,
        built_in_previews: prev_map,
        thumbnails: Vec::new(),
        previews: Vec::new(),
        parent_resources: Vec::new(),
        sub_resources,
        extra_meta: BTreeMap::new(),
        meta_path: None,
        content_path: Some(format!("{SYSTEM_THEME_CONTENT_PREFIX}{theme_id}.mrc")),
        rights_path: None,
        screen_ratio: None,
        support_home_search_bar: false,
        package_version: None,
        package_name: None,
        official_icons: false,
        sub_resource_type: None,
        is_rear_screen_editable: false,
        is_third_parties: false,
        support_aon: false,
        wallpaper_style: 0,
        is_single_resource: false,
        icons_count: None,
        font_weight: Some(font_weight),
        price: -1,
        is_back_up_version: false,
        theme_type: 0,
        is_rear_screen_need_login: false,
        miui_adapter_version: Some(adapter_version),
    };

    let theme_mrm_json =
        serde_json::to_vec(&theme_mrm).map_err(|e| format!("Lỗi tạo metadata theme: {e}"))?;
    write_bytes(
        &data_dir.join("meta").join("theme").join(format!("{theme_id}.mrm")),
        &theme_mrm_json,
    )?;
    files_written += 1;

    Ok(PreparedTheme {
        theme_id,
        title,
        module_count,
        files_written,
        staging_data_dir: data_dir.to_string_lossy().into_owned(),
        mtz_sha256,
        mtz_sha1,
    })
}

pub fn prepare_system_reset_stub(
    staging_root: &Path,
    target_platform: u32,
    target_adapter: &str,
) -> Result<PreparedTheme, String> {
    let (platform, adapter_version) = resolve_device_profile(target_platform, target_adapter);
    let reset_id = system_reset_theme_id();
    let data_dir = staging_root.join("reset_data");
    if data_dir.exists() {
        fs::remove_dir_all(&data_dir).map_err(|e| format!("Không dọn được thư mục tạm: {e}"))?;
    }
    fs::create_dir_all(data_dir.join("meta").join("theme"))
        .map_err(|e| format!("Không tạo được meta/theme: {e}"))?;
    fs::create_dir_all(data_dir.join("content").join("theme"))
        .map_err(|e| format!("Không tạo được content/theme: {e}"))?;
    fs::create_dir_all(data_dir.join("preview").join("theme").join(&reset_id))
        .map_err(|e| format!("Không tạo được preview/theme: {e}"))?;
    fs::create_dir_all(data_dir.join("rights").join("theme"))
        .map_err(|e| format!("Không tạo được rights/theme: {e}"))?;

    let title = "System Text Reset";
    let version = "1.0";
    let author = "HyperOS";
    let theme_meta = ThemeMeta {
        theme_id: &reset_id,
        version,
        title,
        author,
        platform,
        adapter_version: &adapter_version,
    };

    let mut sub_resources: Vec<ResourceRef> =
        Vec::with_capacity(SYSTEM_RESET_ZERO_CODES.len() + SYSTEM_RESET_EMPTY_ZIP_CODES.len());
    let mut files_written = 0usize;

    for code in SYSTEM_RESET_ZERO_CODES {
        let sub_id = deterministic_uuid(&format!("reset-sub:{code}:{reset_id}"));
        let sub_ref = write_zero_sub_resource(&data_dir, code, &sub_id, &theme_meta)?;
        sub_resources.push(sub_ref);
        files_written += 2;
    }

    // Empty <MIUI_Theme_Values/> zips clear prefix-matched packages and trigger ThemeManager's
    // thirdapp cleanup loop (removing all other system overlays) without touching wallpaper/icons.
    let empty_zip = build_empty_theme_values_zip()?;
    let empty_hash = sha1_hex(&empty_zip);
    for code in SYSTEM_RESET_EMPTY_ZIP_CODES {
        let sub_id = deterministic_uuid(&format!("reset-sub:{code}:{reset_id}"));
        write_bytes(
            &data_dir.join("content").join(code).join(format!("{sub_id}.mrc")),
            &empty_zip,
        )?;
        let sub_mrm = build_sub_mrm(&sub_id, &theme_meta, &empty_hash, empty_zip.len() as u64, None);
        let sub_mrm_json = serde_json::to_vec(&sub_mrm)
            .map_err(|e| format!("Lỗi tạo metadata đặt lại {code}: {e}"))?;
        write_bytes(
            &data_dir.join("meta").join(code).join(format!("{sub_id}.mrm")),
            &sub_mrm_json,
        )?;
        sub_resources.push(ResourceRef {
            local_id: sub_id,
            resource_code: (*code).to_owned(),
            extra_meta: BTreeMap::new(),
            meta_path: None,
            content_path: None,
        });
        files_written += 2;
    }

    write_bytes(
        &data_dir
            .join("content")
            .join("theme")
            .join(format!("{reset_id}.mrc")),
        &[],
    )?;
    files_written += 1;

    let mut empty_list = BTreeMap::new();
    empty_list.insert("fallback".to_owned(), Vec::new());

    let theme_mrm = MrmManifest {
        local_id: reset_id.clone(),
        online_id: None,
        assembly_id: reset_id.clone(),
        product_id: None,
        hash: empty_hash.clone(),
        platform,
        size: empty_zip.len() as u64,
        updated_time: 0,
        version: version.to_owned(),
        authors: locale_map(author),
        designers: locale_map(author),
        titles: locale_map(title),
        descriptions: locale_map(""),
        built_in_thumbnails: empty_list.clone(),
        built_in_previews: empty_list,
        thumbnails: Vec::new(),
        previews: Vec::new(),
        parent_resources: Vec::new(),
        sub_resources,
        extra_meta: BTreeMap::new(),
        meta_path: None,
        content_path: Some(format!("{SYSTEM_THEME_CONTENT_PREFIX}{reset_id}.mrc")),
        rights_path: None,
        screen_ratio: None,
        support_home_search_bar: false,
        package_version: None,
        package_name: None,
        official_icons: false,
        sub_resource_type: None,
        is_rear_screen_editable: false,
        is_third_parties: false,
        support_aon: false,
        wallpaper_style: 0,
        is_single_resource: false,
        icons_count: None,
        font_weight: Some(DEFAULT_FONT_WEIGHT.to_owned()),
        price: -1,
        is_back_up_version: false,
        theme_type: 0,
        is_rear_screen_need_login: false,
        miui_adapter_version: Some(adapter_version),
    };
    let theme_mrm_json = serde_json::to_vec(&theme_mrm)
        .map_err(|e| format!("Lỗi tạo metadata đặt lại: {e}"))?;
    write_bytes(
        &data_dir
            .join("meta")
            .join("theme")
            .join(format!("{reset_id}.mrm")),
        &theme_mrm_json,
    )?;
    files_written += 1;

    Ok(PreparedTheme {
        theme_id: reset_id,
        title: title.to_owned(),
        module_count: SYSTEM_RESET_ZERO_CODES.len() + SYSTEM_RESET_EMPTY_ZIP_CODES.len(),
        files_written,
        staging_data_dir: data_dir.to_string_lossy().into_owned(),
        mtz_sha256: sha256_bytes_hex(&empty_zip),
        mtz_sha1: empty_hash,
    })
}

pub fn build_stage_only_script(staging_data_dir: &str) -> String {
    let src_data = sh_quote(staging_data_dir);
    format!(
        "set -e\n\
         DEST='/sdcard/Android/data/com.android.thememanager/files/MIUI/theme/.data'\n\
         SRC_DATA={src_data}\n\
         mkdir -p \"$DEST/meta\" \"$DEST/content\" \"$DEST/preview\" \"$DEST/rights\"\n\
         chmod -R a+rX \"$SRC_DATA\" 2>/dev/null || true\n\
         cp -rf \"$SRC_DATA\"/. \"$DEST\"/\n\
         am force-stop com.android.thememanager 2>/dev/null || true\n\
         echo 'STAGE_OK'\n"
    )
}

pub fn verify_sha256(path: &Path, expected_hex: &str) -> Result<bool, String> {
    let (_size, _sha1, sha256) = file_hashes(path)?;
    Ok(sha256.eq_ignore_ascii_case(expected_hex.trim()))
}

fn sh_quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "'\\''"))
}

fn is_safe_theme_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 64
        && id.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-')
        && id.bytes().any(|b| b.is_ascii_hexdigit())
}

fn is_safe_sha1(hash: &str) -> bool {
    hash.len() == 40 && hash.bytes().all(|b| b.is_ascii_hexdigit())
}

fn push_unique_lower(list: &mut Vec<String>, candidate: &str) {
    let lower = candidate.to_ascii_lowercase();
    if !list.iter().any(|existing| existing == &lower) {
        list.push(lower);
    }
}

pub fn build_install_script(staging_data_dir: &str, staging_mtz_path: &str) -> String {
    build_install_script_with_extras(staging_data_dir, staging_mtz_path, "")
}

pub fn build_install_script_with_extras(
    staging_data_dir: &str,
    staging_mtz_path: &str,
    extra_setup_sh: &str,
) -> String {
    let src_data = sh_quote(staging_data_dir);
    let src_mtz = sh_quote(staging_mtz_path);
    let mut rm_targets = String::new();
    for id in LEGACY_INSTALL_CLEANUP_IDS {
        use std::fmt::Write as _;
        let _ = write!(
            rm_targets,
            " \"$DEST/meta/theme/{id}.mrm\" \"$DEST/content/theme/{id}.mrc\" \"$DEST/preview/theme/{id}\""
        );
    }
    let extra_block = if extra_setup_sh.trim().is_empty() {
        String::new()
    } else {
        format!("{}\n", extra_setup_sh.trim_end())
    };
    format!(
        "set -e\n\
         BASE='/sdcard/Android/data/com.android.thememanager/files'\n\
         DEST=\"$BASE/MIUI/theme/.data\"\n\
         SNAP_DIR=\"$BASE/snapshot\"\n\
         SNAP=\"$SNAP_DIR/snapshot.mtz\"\n\
         SRC_DATA={src_data}\n\
         SRC_MTZ={src_mtz}\n\
         mkdir -p \"$DEST/meta\" \"$DEST/content\" \"$DEST/preview\" \"$DEST/rights\" \"$SNAP_DIR\"\n\
         rm -rf{rm_targets} 2>/dev/null || true\n\
         chmod -R a+rX \"$SRC_DATA\" 2>/dev/null || true\n\
         cp -rf \"$SRC_DATA\"/. \"$DEST\"/\n\
         cp -f \"$SRC_MTZ\" \"$SNAP\"\n\
         chmod 0664 \"$SNAP\" 2>/dev/null || true\n\
         am force-stop com.android.thememanager 2>/dev/null || true\n\
         {LEGACY_ACCESSIBILITY_CLEANUP_SH}\
         {WALLPAPER_TYPE_HEAL_SH}\
         {extra_block}\
         if [ -d \"$DEST/meta/theme\" ] && [ -s \"$SNAP\" ]; then\n\
           echo 'INSTALL_OK'\n\
         else\n\
           echo 'INSTALL_VERIFY_FAILED'\n\
           exit 1\n\
         fi\n"
    )
}

pub fn build_reset_script(current_theme_id: &str, last_theme_id: &str, mtz_sha1: &str) -> String {
    let mut theme_ids: Vec<String> = Vec::new();
    for id in LEGACY_INSTALL_CLEANUP_IDS {
        if is_safe_theme_id(id) {
            push_unique_lower(&mut theme_ids, id);
        }
    }
    if is_safe_theme_id(LEGACY_V103_THEME_ID) {
        push_unique_lower(&mut theme_ids, LEGACY_V103_THEME_ID);
    }
    let reset_stub_id = system_reset_theme_id();
    for candidate in [current_theme_id.trim(), last_theme_id.trim(), reset_stub_id.as_str()] {
        if is_safe_theme_id(candidate) {
            push_unique_lower(&mut theme_ids, candidate);
        }
    }

    let mut sha1_list: Vec<String> = Vec::new();
    if is_safe_sha1(LEGACY_V103_MTZ_SHA1) {
        push_unique_lower(&mut sha1_list, LEGACY_V103_MTZ_SHA1);
    }
    let trimmed_sha1 = mtz_sha1.trim();
    if is_safe_sha1(trimmed_sha1) {
        push_unique_lower(&mut sha1_list, trimmed_sha1);
    }

    let mut rm_themes = String::new();
    for id in &theme_ids {
        use std::fmt::Write as _;
        let _ = write!(
            rm_themes,
            " \"$DEST/meta/theme/{id}.mrm\" \"$DEST/content/theme/{id}.mrc\" \"$DEST/preview/theme/{id}\""
        );
    }

    let mut rm_rights = String::new();
    for hash in &sha1_list {
        use std::fmt::Write as _;
        let _ = write!(rm_rights, " \"$DEST/rights/theme/{hash}.mra\"");
    }

    let grep_pattern = theme_ids.join("|");
    let sub_cleanup_block = if grep_pattern.is_empty() {
        String::new()
    } else {
        format!(
            "if [ -d \"$DEST/meta\" ]; then\n\
             (find \"$DEST/meta\" -mindepth 2 -maxdepth 2 -type f -name '*.mrm' -exec grep -El '{grep_pattern}' {{}} + 2>/dev/null || true) | while IFS= read -r sub_mrm; do\n\
               case \"$sub_mrm\" in\n\
                 ''|*/meta/theme/*) continue ;;\n\
               esac\n\
               rel=\"${{sub_mrm#*/meta/}}\"\n\
               sub_mrc=\"$DEST/content/${{rel%.mrm}}.mrc\"\n\
               rm -f \"$sub_mrm\" \"$sub_mrc\" 2>/dev/null || true\n\
             done\n\
             fi\n"
        )
    };

    let rights_cleanup_line = if rm_rights.is_empty() {
        String::new()
    } else {
        format!("rm -f{rm_rights} 2>/dev/null || true\n")
    };

    format!(
        "set -e\n\
         BASE='/sdcard/Android/data/com.android.thememanager/files'\n\
         DEST=\"$BASE/MIUI/theme/.data\"\n\
         SNAP=\"$BASE/snapshot/snapshot.mtz\"\n\
         rm -rf{rm_themes} 2>/dev/null || true\n\
         {sub_cleanup_block}\
         {rights_cleanup_line}\
         rm -f \"$SNAP\" 2>/dev/null || true\n\
         am force-stop com.android.thememanager 2>/dev/null || true\n\
         {LEGACY_ACCESSIBILITY_CLEANUP_SH}\
         {WALLPAPER_TYPE_HEAL_SH}\
         echo 'RESET_OK'\n"
    )
}

#[allow(dead_code)]
pub fn verify_sha256_bytes(bytes: &[u8], expected_hex: &str) -> bool {
    sha256_bytes_hex(bytes).eq_ignore_ascii_case(expected_hex.trim())
}

fn parse_semver(raw: &str) -> Option<((u64, u64, u64), Option<String>)> {
    let trimmed = raw.trim();
    let stripped = trimmed
        .strip_prefix('v')
        .or_else(|| trimmed.strip_prefix('V'))
        .unwrap_or(trimmed);
    let no_build = stripped.split('+').next().unwrap_or(stripped);
    let (core, pre) = match no_build.split_once('-') {
        Some((c, p)) => (c, Some(p.to_owned())),
        None => (no_build, None),
    };
    let mut parts = core.split('.');
    let major = parts.next()?.parse::<u64>().ok()?;
    let minor = parts.next().unwrap_or("0").parse::<u64>().ok()?;
    let patch = parts.next().unwrap_or("0").parse::<u64>().ok()?;
    if parts.next().is_some() {
        return None;
    }
    Some(((major, minor, patch), pre))
}

pub fn is_newer_version(current: &str, latest_tag: &str) -> bool {
    let (Some((cur_nums, cur_pre)), Some((lat_nums, lat_pre))) =
        (parse_semver(current), parse_semver(latest_tag))
    else {
        return false;
    };
    if lat_nums != cur_nums {
        return lat_nums > cur_nums;
    }
    match (cur_pre, lat_pre) {
        (Some(_), None) => true,
        (None, Some(_)) => false,
        (Some(c), Some(l)) => l > c,
        (None, None) => false,
    }
}

pub fn find_expected_sha256(sums_text: &str, asset_name: &str) -> Option<String> {
    let target = asset_name.trim();
    if target.is_empty() {
        return None;
    }
    for line in sums_text.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let mut iter = trimmed.splitn(2, char::is_whitespace);
        let Some(hash_part) = iter.next() else {
            continue;
        };
        let Some(rest) = iter.next() else {
            continue;
        };
        let name_part = rest.trim_start().strip_prefix('*').unwrap_or(rest.trim_start());
        let file_part = name_part.rsplit('/').next().unwrap_or(name_part).trim();
        if file_part == target
            && hash_part.len() == 64
            && hash_part.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return Some(hash_part.to_ascii_lowercase());
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn create_synthetic_mtz(path: &Path) {
        let f = File::create(path).expect("create synthetic mtz");
        let mut outer = ZipWriter::new(f);
        let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);

        let desc = b"<?xml version=\"1.0\" encoding=\"utf-8\"?><MIUI-Theme><version>1.0</version><uiVersion>17</uiVersion><author>Stock VH</author><title>HyperOS Test VH</title><description>Test</description></MIUI-Theme>";
        outer.start_file("description.xml", opts).expect("desc");
        outer.write_all(desc).expect("write desc");

        let mut inner_buf = Cursor::new(Vec::new());
        {
            let mut inner = ZipWriter::new(&mut inner_buf);
            inner.start_file("theme_values.xml", opts).expect("inner xml");
            inner
                .write_all(b"<MIUI_Theme_Values><string name=\"ok\">Dong y</string></MIUI_Theme_Values>")
                .expect("write inner");
            inner.finish().expect("finish inner");
        }
        outer.start_file("com.android.systemui", opts).expect("systemui");
        outer.write_all(&inner_buf.into_inner()).expect("write systemui");

        outer.start_file("framework-res", opts).expect("fw");
        let mut fw_buf = Cursor::new(Vec::new());
        {
            let mut inner = ZipWriter::new(&mut fw_buf);
            inner.start_file("theme_values.xml", opts).expect("fw xml");
            inner
                .write_all(b"<MIUI_Theme_Values><string name=\"cancel\">Huy</string></MIUI_Theme_Values>")
                .expect("write fw");
            inner.finish().expect("finish fw");
        }
        outer.write_all(&fw_buf.into_inner()).expect("write fw module");

        outer.start_file("fonts/Roboto-Regular.ttf", opts).expect("font");
        outer.write_all(b"FAKE_FONT_BYTES_FOR_UNIT_TEST").expect("write font");

        outer.start_file("preview/preview_launcher_mask_0.png", opts).expect("prev");
        outer.write_all(b"PNGDATA").expect("write prev");

        outer.start_file("rights/MILanProVF.mra", opts).expect("mra");
        outer.write_all(b"<o-ex:rights/>").expect("write mra");

        outer.finish().expect("finish outer");
    }

    #[test]
    fn test_resource_code_mapping() {
        assert_eq!(map_resource_code("framework-res"), "framework");
        assert_eq!(map_resource_code("com.android.systemui"), "statusbar");
        assert_eq!(map_resource_code("com.android.contacts"), "contact");
        assert_eq!(map_resource_code("com.android.mms"), "mms");
        assert_eq!(map_resource_code("com.miui.home"), "com.miui.home");
        assert_eq!(map_resource_code("com.android.settings"), "com.android.settings");
    }

    #[test]
    fn test_framework_marker_injection_and_system_reset_stub() {
        let base = std::env::temp_dir().join(format!("hyper_vh_mix_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        fs::create_dir_all(&base).expect("mkdir base");

        let mtz_path = base.join("no_fw.mtz");
        let f = File::create(&mtz_path).expect("create mtz");
        let mut outer = ZipWriter::new(f);
        let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
        outer.start_file("description.xml", opts).expect("desc");
        outer
            .write_all(b"<MIUI-Theme><title>NoFW</title><version>1.0</version><uiVersion>17</uiVersion></MIUI-Theme>")
            .expect("write desc");
        let mut inner_buf = Cursor::new(Vec::new());
        {
            let mut inner = ZipWriter::new(&mut inner_buf);
            inner.start_file("theme_values.xml", opts).expect("xml");
            inner
                .write_all(b"<MIUI_Theme_Values><string name=\"ok\">OK</string></MIUI_Theme_Values>")
                .expect("write xml");
            inner.finish().expect("finish inner");
        }
        outer.start_file("com.miui.home", opts).expect("home");
        outer.write_all(&inner_buf.into_inner()).expect("write home");
        outer.finish().expect("finish outer");

        let prepared = prepare_theme_data(&mtz_path, &base.join("staging"), 17, "4.0").expect("prep");
        let theme_mrm: serde_json::Value = serde_json::from_slice(
            &fs::read(
                Path::new(&prepared.staging_data_dir)
                    .join("meta")
                    .join("theme")
                    .join(format!("{}.mrm", prepared.theme_id)),
            )
            .expect("read mrm"),
        )
        .expect("json");
        let subs = theme_mrm["subResources"].as_array().expect("subResources");
        assert_eq!(subs[0]["resourceCode"], "framework");
        assert_eq!(subs[1]["resourceCode"], "com.miui.home");
        let fw_id = subs[0]["localId"].as_str().expect("fw id");
        let fw_mrm: serde_json::Value = serde_json::from_slice(
            &fs::read(
                Path::new(&prepared.staging_data_dir)
                    .join("meta")
                    .join("framework")
                    .join(format!("{fw_id}.mrm")),
            )
            .expect("read fw mrm"),
        )
        .expect("fw json");
        assert_eq!(fw_mrm["hash"], EMPTY_SHA1);
        assert_eq!(fw_mrm["size"], 0);

        let stub = prepare_system_reset_stub(&base.join("staging_reset"), 17, "4.0").expect("stub");
        assert_eq!(stub.theme_id, system_reset_theme_id());
        let stub_mrm: serde_json::Value = serde_json::from_slice(
            &fs::read(
                Path::new(&stub.staging_data_dir)
                    .join("meta")
                    .join("theme")
                    .join(format!("{}.mrm", stub.theme_id)),
            )
            .expect("read stub mrm"),
        )
        .expect("stub json");
        let stub_codes: Vec<&str> = stub_mrm["subResources"]
            .as_array()
            .expect("stub subs")
            .iter()
            .filter_map(|v| v["resourceCode"].as_str())
            .collect();
        assert_eq!(stub_codes[0], "framework");
        assert!(stub_codes.contains(&"com.android.settings"));
        assert!(stub_codes.contains(&"com.android.contactspicker"));
        assert!(stub_codes.contains(&"com.miui.home"));
        assert!(!stub_codes.contains(&"launcher"));

        let reset_sh = build_reset_script("", "", "");
        assert!(reset_sh.contains(&stub.theme_id));

        let stage_sh = build_stage_only_script(&stub.staging_data_dir);
        assert!(stage_sh.contains("STAGE_OK"));

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn test_inspect_prepare_and_verify_mtz() {
        let base = std::env::temp_dir().join(format!("hyper_vh_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        fs::create_dir_all(&base).expect("mkdir base");
        let mtz_path = base.join("sample.mtz");
        create_synthetic_mtz(&mtz_path);

        let summary = inspect_mtz(&mtz_path).expect("inspect");
        assert_eq!(summary.title, "HyperOS Test VH");
        assert_eq!(summary.ui_version, "17");
        assert_eq!(summary.module_count, 2);
        assert!(summary.has_font);
        assert_eq!(summary.preview_count, 1);

        assert!(verify_sha256(&mtz_path, &summary.sha256).expect("verify ok"));
        assert!(!verify_sha256(&mtz_path, "0000").expect("verify bad"));

        let cached_summary = inspect_mtz(&mtz_path).expect("inspect cached");
        assert_eq!(cached_summary.sha256, summary.sha256);

        let bad_prep = prepare_theme_data_verified(
            &mtz_path,
            &base.join("staging_bad"),
            0,
            "",
            Some("0000"),
        );
        assert!(bad_prep.is_err());

        let staging = base.join("staging");
        let prepared = prepare_theme_data_verified(
            &mtz_path,
            &staging,
            0,
            "",
            Some(&summary.sha256),
        )
        .expect("prepare verified");
        assert_eq!(summary.theme_id, prepared.theme_id);
        assert_eq!(prepared.module_count, 2);
        assert!(prepared.files_written >= 8);

        let data_dir = Path::new(&prepared.staging_data_dir);
        let theme_mrm_path = data_dir
            .join("meta")
            .join("theme")
            .join(format!("{}.mrm", prepared.theme_id));
        let theme_mrm: serde_json::Value =
            serde_json::from_slice(&fs::read(&theme_mrm_path).expect("read mrm")).expect("json");
        assert_eq!(theme_mrm["titles"]["vi_VN"], "HyperOS Test VH");
        assert_eq!(theme_mrm["platform"], 17);
        assert_eq!(theme_mrm["miuiAdapterVersion"], "4.0");
        assert_eq!(theme_mrm["price"], -1);

        let prepared_h1 = prepare_theme_data(&mtz_path, &base.join("staging_h1"), 15, "1.0").expect("prepare h1");
        let mrm_h1_path = Path::new(&prepared_h1.staging_data_dir)
            .join("meta")
            .join("theme")
            .join(format!("{}.mrm", prepared_h1.theme_id));
        let mrm_h1: serde_json::Value =
            serde_json::from_slice(&fs::read(&mrm_h1_path).expect("read mrm h1")).expect("json");
        assert_eq!(mrm_h1["platform"], 15);
        assert_eq!(mrm_h1["miuiAdapterVersion"], "1.0");

        let prepared_h2 = prepare_theme_data(&mtz_path, &base.join("staging_h2"), 16, "2.0").expect("prepare h2");
        let mrm_h2_path = Path::new(&prepared_h2.staging_data_dir)
            .join("meta")
            .join("theme")
            .join(format!("{}.mrm", prepared_h2.theme_id));
        let mrm_h2: serde_json::Value =
            serde_json::from_slice(&fs::read(&mrm_h2_path).expect("read mrm h2")).expect("json");
        assert_eq!(mrm_h2["platform"], 16);
        assert_eq!(mrm_h2["miuiAdapterVersion"], "2.0");
        assert_eq!(
            theme_mrm["contentPath"],
            format!("{SYSTEM_THEME_CONTENT_PREFIX}{}.mrc", prepared.theme_id)
        );
        let subs = theme_mrm["subResources"].as_array().expect("subResources");
        let codes: Vec<&str> = subs
            .iter()
            .filter_map(|v| v["resourceCode"].as_str())
            .collect();
        assert!(codes.contains(&"statusbar"));
        assert!(codes.contains(&"framework"));
        assert!(codes.contains(&"fonts"));

        assert!(data_dir.join("content").join("theme").join(format!("{}.mrc", prepared.theme_id)).is_file());
        assert!(data_dir.join("rights").join("theme").join(format!("{}.mra", prepared.mtz_sha1)).is_file());

        let script = build_install_script("/tmp/a'b", "/tmp/c.mtz");
        assert!(script.contains("'/tmp/a'\\''b'"));
        assert!(script.contains("am force-stop com.android.thememanager"));
        assert!(script.contains("ACCESS_RESTRICTED_SETTINGS default"));
        assert!(!script.contains("accessibility_enabled 1"));
        assert!(script.contains("INSTALL_OK"));

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn test_build_reset_script() {
        let custom_id = "ABCDEF01-2345-4678-9ABC-DEF012345678";
        let custom_sha1 = "0123456789ABCDEF0123456789ABCDEF01234567";
        let script = build_reset_script(
            custom_id,
            &custom_id.to_ascii_lowercase(),
            custom_sha1,
        );
        let lower_id = custom_id.to_ascii_lowercase();
        let lower_sha1 = custom_sha1.to_ascii_lowercase();
        assert_eq!(script.matches(&format!("/meta/theme/{lower_id}.mrm")).count(), 1);
        assert!(script.contains(&format!("/meta/theme/{LEGACY_V103_THEME_ID}.mrm")));
        assert!(script.contains(&format!("/meta/theme/{LEGACY_V100_THEME_ID}.mrm")));
        assert!(script.contains(&format!("/rights/theme/{LEGACY_V103_MTZ_SHA1}.mra")));
        assert!(script.contains(&format!("/rights/theme/{lower_sha1}.mra")));
        assert!(!script.contains("MILanProVF.mra"));
        assert!(script.contains("find \"$DEST/meta\" -mindepth 2 -maxdepth 2 -type f -name '*.mrm' -exec grep -El"));
        assert!(script.contains("rm -f \"$SNAP\""));
        assert!(script.contains("am force-stop com.android.thememanager"));
        assert!(script.contains("ACCESS_RESTRICTED_SETTINGS default"));
        assert!(script.contains("RESET_OK"));

        let bad_script = build_reset_script("$(rm -rf /)", "bad;id", "not-a-sha1");
        assert!(!bad_script.contains("$(rm -rf /)"));
        assert!(!bad_script.contains("bad;id"));
        assert!(!bad_script.contains("not-a-sha1"));
        assert!(bad_script.contains(&format!("/meta/theme/{LEGACY_V103_THEME_ID}.mrm")));
        assert!(bad_script.contains("RESET_OK"));
    }

    #[test]
    fn test_is_newer_version() {
        assert!(is_newer_version("1.0.0", "v1.0.1"));
        assert!(is_newer_version("1.0.0", "V1.2.0"));
        assert!(is_newer_version("1.0.0", "2.0.0"));
        assert!(is_newer_version("1.0.1-rc1", "v1.0.1"));
        assert!(!is_newer_version("1.0.0", "v1.0.0"));
        assert!(!is_newer_version("1.0.1", "v1.0.0"));
        assert!(!is_newer_version("1.0.1", "v1.0.1-rc1"));
        assert!(!is_newer_version("1.0.0", "invalid"));
    }

    #[test]
    fn test_find_expected_sha256() {
        let sums = "\
0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef  HyperOS_VietHoa_Mi-v1.0.0-arm64.apk\n\
ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789 *HyperOS_Stock_Full_VH-v1.0.0.mtz\n";
        assert_eq!(
            find_expected_sha256(sums, "HyperOS_VietHoa_Mi-v1.0.0-arm64.apk").as_deref(),
            Some("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
        );
        assert_eq!(
            find_expected_sha256(sums, "HyperOS_Stock_Full_VH-v1.0.0.mtz").as_deref(),
            Some("abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789")
        );
        assert!(find_expected_sha256(sums, "other.apk").is_none());
    }

    #[test]
    fn test_mtz_sidecar_cache_and_invalidation() {
        let base = std::env::temp_dir().join(format!("hyper_vh_sidecar_{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);
        fs::create_dir_all(&base).expect("mkdir");
        let mtz_path = base.join("sample.mtz");
        create_synthetic_mtz(&mtz_path);

        let first = inspect_mtz(&mtz_path).expect("inspect first");
        let sidecar = mtz_sidecar_path(&mtz_path);
        assert!(sidecar.is_file());

        clear_summary_cache();
        let second = inspect_mtz(&mtz_path).expect("inspect from sidecar");
        assert_eq!(second.theme_id, first.theme_id);
        assert_eq!(second.sha256, first.sha256);

        let extra_zip = build_empty_theme_values_zip().expect("empty zip");
        let mut cursor = Cursor::new(Vec::new());
        {
            let mut zw = ZipWriter::new(&mut cursor);
            let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
            zw.start_file("description.xml", opts).expect("desc");
            zw.write_all(b"<theme><title>Sidecar Changed</title><version>1.1</version></theme>")
                .expect("write desc");
            zw.start_file("com.android.settings", opts).expect("mod");
            zw.write_all(&extra_zip).expect("write mod");
            zw.finish().expect("finish");
        }
        fs::write(&mtz_path, cursor.into_inner()).expect("write mtz 2");
        clear_summary_cache();

        let third = inspect_mtz(&mtz_path).expect("inspect invalidated");
        assert_ne!(third.sha256, first.sha256);
        assert_eq!(third.title, "Sidecar Changed");

        clear_summary_cache();
        let _ = fs::remove_dir_all(&base);
    }
}
