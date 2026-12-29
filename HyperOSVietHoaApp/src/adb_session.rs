use std::fs;
use std::path::Path;
use std::sync::{Mutex, OnceLock};

use serde::{Deserialize, Serialize};

use crate::adb_client::{AdbExecResult, exec_shell, probe_adb};
use crate::adb_pairing::pair_wireless;

pub const LOOPBACK: &str = "127.0.0.1";
pub const DEFAULT_TCP_PORT: u16 = 5555;
pub const ADB_STATE_FILE: &str = "adb_state.json";
pub const THEME_MANAGER_PKG: &str = "com.android.thememanager";

pub const STATE_DISCONNECTED: &str = "DISCONNECTED";
pub const STATE_NEEDS_PAIRING: &str = "NEEDS_PAIRING";
pub const STATE_NEEDS_USB_AUTH: &str = "NEEDS_USB_AUTH";
pub const STATE_READY_TLS: &str = "READY_TLS";
pub const STATE_READY_TCP: &str = "READY_TCP";

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct PersistedAdbState {
    #[serde(default)]
    last_tls_port: Option<u16>,
}

#[derive(Debug, Clone)]
struct RuntimeAdbState {
    state: String,
    active_port: i32,
    discovered_tls_port: i32,
}

impl Default for RuntimeAdbState {
    fn default() -> Self {
        Self {
            state: STATE_DISCONNECTED.to_owned(),
            active_port: -1,
            discovered_tls_port: -1,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct AdbSessionSnapshot {
    pub state: String,
    pub active_port: i32,
    pub discovered_tls_port: i32,
}

#[derive(Debug, Clone, Serialize)]
pub struct UsbAuthOutcome {
    pub ok: bool,
    pub state: String,
    pub active_port: i32,
    pub message: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct SmartPowerStatus {
    pub known: bool,
    pub no_restrict: bool,
    pub locked: bool,
    pub auto_start: bool,
    pub state: String,
}

static RUNTIME: OnceLock<Mutex<RuntimeAdbState>> = OnceLock::new();

fn runtime_mutex() -> &'static Mutex<RuntimeAdbState> {
    RUNTIME.get_or_init(|| Mutex::new(RuntimeAdbState::default()))
}

fn lock_runtime() -> std::sync::MutexGuard<'static, RuntimeAdbState> {
    runtime_mutex()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn read_persisted_state(key_dir: &Path) -> Option<PersistedAdbState> {
    let raw = fs::read_to_string(key_dir.join(ADB_STATE_FILE)).ok()?;
    serde_json::from_str(&raw).ok()
}

fn write_persisted_state(key_dir: &Path, state: &PersistedAdbState) -> Result<(), String> {
    fs::create_dir_all(key_dir).map_err(|e| format!("Không tạo được thư mục trạng thái ADB: {e}"))?;
    let path = key_dir.join(ADB_STATE_FILE);
    let tmp = key_dir.join("adb_state.json.tmp");
    let bytes = serde_json::to_vec(state)
        .map_err(|e| format!("Lỗi mã hóa trạng thái ADB: {e}"))?;
    fs::write(&tmp, bytes).map_err(|e| format!("Không ghi được trạng thái ADB: {e}"))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt as _;
        let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600));
    }
    fs::rename(&tmp, &path).map_err(|e| format!("Không lưu được trạng thái ADB: {e}"))
}

fn valid_port(port: i32) -> Option<u16> {
    u16::try_from(port).ok().filter(|&p| p > 0)
}

fn set_runtime_state(new_state: &str, active_port: i32) -> AdbSessionSnapshot {
    let mut rt = lock_runtime();
    rt.state = new_state.to_owned();
    rt.active_port = active_port;
    AdbSessionSnapshot {
        state: rt.state.clone(),
        active_port: rt.active_port,
        discovered_tls_port: rt.discovered_tls_port,
    }
}

pub fn set_discovered_tls_port(port: i32) {
    let mut rt = lock_runtime();
    rt.discovered_tls_port = valid_port(port).map_or(-1, i32::from);
}

pub fn get_snapshot() -> AdbSessionSnapshot {
    let rt = lock_runtime();
    AdbSessionSnapshot {
        state: rt.state.clone(),
        active_port: rt.active_port,
        discovered_tls_port: rt.discovered_tls_port,
    }
}

pub fn is_ready_state(state: &str) -> bool {
    state == STATE_READY_TLS || state == STATE_READY_TCP
}

pub fn probe_session(key_dir: &Path, legacy_cached_port: i32) -> AdbSessionSnapshot {
    let persisted = read_persisted_state(key_dir);
    let cached_tls = match persisted.as_ref().and_then(|s| s.last_tls_port) {
        Some(p) if p > 0 => Some(p),
        _ if persisted.is_none() => valid_port(legacy_cached_port),
        _ => None,
    };
    let discovered_tls = valid_port(get_snapshot().discovered_tls_port);

    let mut saw_needs_pairing = false;
    let mut pairing_port: i32 = -1;

    if let Some(candidate) = discovered_tls.or(cached_tls) {
        let res = probe_adb(key_dir, LOOPBACK, candidate, false);
        if res.status == STATE_READY_TLS {
            let _ = write_persisted_state(
                key_dir,
                &PersistedAdbState {
                    last_tls_port: Some(candidate),
                },
            );
            return set_runtime_state(STATE_READY_TLS, i32::from(candidate));
        }
        if res.status == "NEED_PAIRING" {
            saw_needs_pairing = true;
            pairing_port = i32::from(candidate);
        }
        if let (Some(disc), Some(cached)) = (discovered_tls, cached_tls)
            && disc != cached
        {
            let res2 = probe_adb(key_dir, LOOPBACK, cached, false);
            if res2.status == STATE_READY_TLS {
                let _ = write_persisted_state(
                    key_dir,
                    &PersistedAdbState {
                        last_tls_port: Some(cached),
                    },
                );
                return set_runtime_state(STATE_READY_TLS, i32::from(cached));
            }
            if res2.status == "NEED_PAIRING" {
                saw_needs_pairing = true;
                if pairing_port <= 0 {
                    pairing_port = i32::from(cached);
                }
            }
        }
    }

    let tcp = probe_adb(key_dir, LOOPBACK, DEFAULT_TCP_PORT, false);
    if tcp.status == STATE_READY_TCP {
        return set_runtime_state(STATE_READY_TCP, i32::from(DEFAULT_TCP_PORT));
    }
    if tcp.status == "NEED_USB_AUTH" {
        return set_runtime_state(STATE_NEEDS_USB_AUTH, i32::from(DEFAULT_TCP_PORT));
    }

    if saw_needs_pairing {
        return set_runtime_state(STATE_NEEDS_PAIRING, pairing_port);
    }

    set_runtime_state(STATE_DISCONNECTED, -1)
}

pub fn request_usb_auth(key_dir: &Path) -> UsbAuthOutcome {
    let res = probe_adb(key_dir, LOOPBACK, DEFAULT_TCP_PORT, true);
    if res.status == STATE_READY_TCP {
        let snap = set_runtime_state(STATE_READY_TCP, i32::from(DEFAULT_TCP_PORT));
        return UsbAuthOutcome {
            ok: true,
            state: snap.state,
            active_port: snap.active_port,
            message: "Đã kết nối Gỡ lỗi USB thành công.".to_owned(),
        };
    }
    if res.status == STATE_READY_TLS {
        let snap = set_runtime_state(STATE_READY_TLS, i32::from(DEFAULT_TCP_PORT));
        return UsbAuthOutcome {
            ok: true,
            state: snap.state,
            active_port: snap.active_port,
            message: "Đã kết nối Gỡ lỗi không dây thành công.".to_owned(),
        };
    }
    let snap = get_snapshot();
    UsbAuthOutcome {
        ok: false,
        state: snap.state,
        active_port: snap.active_port,
        message: if res.error.is_empty() {
            "Chưa nhận được xác nhận từ hệ thống.".to_owned()
        } else {
            res.error
        },
    }
}

pub fn exec_session(key_dir: &Path, command: &str) -> Result<(AdbExecResult, AdbSessionSnapshot), String> {
    let mut snap = get_snapshot();
    let mut port = if is_ready_state(&snap.state) {
        valid_port(snap.active_port)
    } else {
        None
    };

    if port.is_none() {
        snap = probe_session(key_dir, -1);
        if !is_ready_state(&snap.state) {
            return Err("Chưa kết nối được Gỡ lỗi nội bộ.".to_owned());
        }
        port = valid_port(snap.active_port);
    }

    let first_port = port.ok_or_else(|| "Chưa kết nối được Gỡ lỗi nội bộ.".to_owned())?;
    match exec_shell(key_dir, LOOPBACK, first_port, command) {
        Ok(res) => Ok((res, snap)),
        Err(first_err) => {
            let refreshed = probe_session(key_dir, -1);
            if is_ready_state(&refreshed.state)
                && let Some(retry_port) = valid_port(refreshed.active_port)
            {
                let res = exec_shell(key_dir, LOOPBACK, retry_port, command)?;
                return Ok((res, refreshed));
            }
            Err(first_err)
        }
    }
}

pub fn pair_session(key_dir: &Path, port: u16, pairing_code: &str) -> Result<(), String> {
    pair_wireless(key_dir, LOOPBACK, port, pairing_code)
}

pub fn is_safe_theme_id(theme_id: &str) -> bool {
    let trimmed = theme_id.trim();
    if trimmed.is_empty() || trimmed.len() > 64 {
        return false;
    }
    let mut has_non_dash = false;
    for b in trimmed.bytes() {
        if b.is_ascii_hexdigit() {
            has_non_dash = true;
        } else if b != b'-' {
            return false;
        }
    }
    has_non_dash
}

pub fn is_safe_component_name(name: &str) -> bool {
    if name.is_empty() || name.len() > 192 {
        return false;
    }
    name.bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'$'))
}

pub fn is_safe_package_name(pkg: &str) -> bool {
    let trimmed = pkg.trim();
    if trimmed.is_empty() || trimmed.len() > 128 || !trimmed.contains('.') {
        return false;
    }
    trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_'))
}

fn is_valid_bcp47(tag: &str) -> bool {
    let mut parts = tag.split('-');
    let Some(lang) = parts.next() else {
        return false;
    };
    if !(2..=3).contains(&lang.len()) || !lang.bytes().all(|b| b.is_ascii_alphabetic()) {
        return false;
    }
    for sub in parts {
        if !(2..=8).contains(&sub.len()) || !sub.bytes().all(|b| b.is_ascii_alphanumeric()) {
            return false;
        }
    }
    true
}

pub fn normalize_primary_locale(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("null") {
        return String::new();
    }
    let first = trimmed
        .split(',')
        .next()
        .unwrap_or("")
        .trim()
        .replace('_', "-");
    if !is_valid_bcp47(&first) {
        return String::new();
    }
    first
}

pub fn format_locale_label(tag: &str) -> String {
    let norm = normalize_primary_locale(tag);
    if norm.is_empty() {
        return tag.trim().to_owned();
    }
    let lower = norm.to_ascii_lowercase();
    match lower.as_str() {
        "en-us" | "en-gb" | "en" => format!("Tiếng Anh ({norm})"),
        "zh-cn" | "zh-hans" | "zh" => format!("Tiếng Trung giản thể ({norm})"),
        "zh-tw" | "zh-hk" | "zh-hant" => format!("Tiếng Trung phồn thể ({norm})"),
        "vi-vn" | "vi" => format!("Tiếng Việt ({norm})"),
        _ => norm,
    }
}

pub fn parse_device_theme_profile(raw_prop_line: &str, sdk_int: i32) -> (u32, String) {
    let line = raw_prop_line.trim();
    if let Some((os_raw, ui_raw)) = line.split_once('|') {
        let os_code: u32 = os_raw.trim().parse().unwrap_or(0);
        let ui_code: u32 = ui_raw.trim().parse().unwrap_or(0);
        if os_code > 0 {
            return (14u32.saturating_add(os_code).min(17), format!("{os_code}.0"));
        }
        if (12..=17).contains(&ui_code) {
            return (ui_code, "1.0".to_owned());
        }
    }
    if sdk_int >= 36 {
        (17, "3.0".to_owned())
    } else if sdk_int == 35 {
        (16, "2.0".to_owned())
    } else if sdk_int == 34 {
        (15, "1.0".to_owned())
    } else {
        (14, "1.0".to_owned())
    }
}

static DEVICE_PROFILE_CACHE: OnceLock<Mutex<Option<(u32, String)>>> = OnceLock::new();

pub fn detect_device_theme_profile(key_dir: &Path, sdk_int: i32) -> (u32, String) {
    let cache = DEVICE_PROFILE_CACHE.get_or_init(|| Mutex::new(None));
    {
        let guard = cache
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(profile) = guard.as_ref() {
            return profile.clone();
        }
    }
    if let Ok((res, _)) = exec_session(
        key_dir,
        "echo \"$(getprop ro.mi.os.version.code)|$(getprop ro.miui.ui.version.code)\"",
    ) && res.exit_code == 0
    {
        let parsed = parse_device_theme_profile(&res.stdout, sdk_int);
        let mut guard = cache
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        *guard = Some(parsed.clone());
        return parsed;
    }
    parse_device_theme_profile("", sdk_int)
}

pub fn detect_current_locale(key_dir: &Path) -> String {
    let cmd = "echo \"$(settings get system system_locales)|$(getprop persist.sys.locale)|$(getprop ro.product.locale)\"";
    if let Ok((res, _)) = exec_session(key_dir, cmd)
        && res.exit_code == 0
    {
        for part in res.stdout.trim().split('|') {
            let norm = normalize_primary_locale(part);
            if !norm.is_empty() {
                return norm;
            }
        }
    }
    String::new()
}

pub fn detect_factory_locale(key_dir: &Path) -> String {
    if let Ok((res, _)) = exec_session(key_dir, "getprop ro.product.locale")
        && res.exit_code == 0
    {
        return normalize_primary_locale(&res.stdout);
    }
    String::new()
}

pub fn set_device_locale(key_dir: &Path, locale_tag: &str) -> Result<AdbExecResult, String> {
    let safe = normalize_primary_locale(locale_tag);
    if safe.is_empty() {
        return Err("Mã ngôn ngữ không hợp lệ.".to_owned());
    }
    let cmd = format!(
        "settings put system system_locales '{safe}'; \
         cmd locale set-device-locale '{safe}' 2>/dev/null || true; \
         setprop persist.sys.locale '{safe}' 2>/dev/null || true; \
         getprop persist.sys.locale"
    );
    let (res, _) = exec_session(key_dir, &cmd)?;
    Ok(res)
}

pub fn ensure_device_locale(key_dir: &Path, locale_tag: &str) -> Result<AdbExecResult, String> {
    let safe = normalize_primary_locale(locale_tag);
    if safe.is_empty() {
        return Err("Mã ngôn ngữ không hợp lệ.".to_owned());
    }
    let cmd = format!(
        "s=$(settings get system system_locales 2>/dev/null | tr -d '\\r\\n'); \
         p=$(getprop persist.sys.locale 2>/dev/null | tr -d '\\r\\n'); \
         if [ \"$s\" = '{safe}' ] && [ \"$p\" = '{safe}' ]; then \
         echo 'LOCALE_ALREADY_SET'; \
         else \
         settings put system system_locales '{safe}'; \
         cmd locale set-device-locale '{safe}' 2>/dev/null || true; \
         setprop persist.sys.locale '{safe}' 2>/dev/null || true; \
         getprop persist.sys.locale; \
         fi"
    );
    let (res, _) = exec_session(key_dir, &cmd)?;
    Ok(res)
}

pub fn build_guard_exemptions_shell(pkg: &str) -> Option<String> {
    if !is_safe_package_name(pkg) {
        return None;
    }
    let safe = pkg.trim();
    Some(format!(
        "dumpsys deviceidle whitelist +{safe} 2>/dev/null || true; \
         cmd appops set {safe} RUN_IN_BACKGROUND allow 2>/dev/null || true; \
         cmd appops set {safe} RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true; \
         cmd appops set {safe} WAKE_LOCK allow 2>/dev/null || true; \
         cmd appops set {safe} 10008 allow 2>/dev/null || true; \
         cmd appops set {safe} 10021 allow 2>/dev/null || true"
    ))
}

pub fn grant_background_guard_exemptions(key_dir: &Path, pkg: &str) -> bool {
    let Some(base) = build_guard_exemptions_shell(pkg) else {
        return false;
    };
    let cmd = format!("{base}; echo GUARD_EXEMPT_OK");
    matches!(
        exec_session(key_dir, &cmd),
        Ok((res, _)) if res.exit_code == 0 && res.stdout.contains("GUARD_EXEMPT_OK")
    )
}

pub fn parse_smartpower_appstate(stdout: &str, pkg: &str) -> SmartPowerStatus {
    let trimmed_pkg = pkg.trim();
    if trimmed_pkg.is_empty() {
        return SmartPowerStatus::default();
    }
    let header_prefix = format!("#{trimmed_pkg}(");
    let mut status = SmartPowerStatus::default();
    let mut in_block = false;

    for raw_line in stdout.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if !in_block {
            if line.starts_with(&header_prefix) {
                in_block = true;
                status.known = true;
                for token in line.split_whitespace() {
                    if let Some(st) = token.strip_prefix("state=") {
                        status.state = st.to_owned();
                    }
                }
            }
            continue;
        }
        if line.starts_with('#') {
            break;
        }
        for token in line.split_whitespace() {
            if let Some(val) = token.strip_prefix("noRestrict=") {
                status.no_restrict = val == "true";
            } else if let Some(val) = token.strip_prefix("locked=") {
                status.locked = val == "true";
            } else if let Some(val) = token.strip_prefix("autoStart=") {
                status.auto_start = val == "true";
            }
        }
    }
    status
}

pub fn inspect_smartpower_via_adb(key_dir: &Path, pkg: &str) -> SmartPowerStatus {
    if !is_safe_package_name(pkg) || !is_ready_state(&get_snapshot().state) {
        return SmartPowerStatus::default();
    }
    let safe = pkg.trim();
    let cmd = format!("cmd smartpower appstate 2>/dev/null | grep -A 5 '#{safe}('");
    let Ok((res, _)) = exec_session(key_dir, &cmd) else {
        return SmartPowerStatus::default();
    };
    if res.exit_code != 0 {
        return SmartPowerStatus::default();
    }
    parse_smartpower_appstate(&res.stdout, safe)
}

pub fn is_theme_installed_via_adb(key_dir: &Path, theme_id: &str) -> Option<bool> {
    if !is_safe_theme_id(theme_id) {
        return None;
    }
    let safe = theme_id.trim();
    let cmd = format!(
        "if [ -s '/sdcard/Android/data/com.android.thememanager/files/MIUI/theme/.data/meta/theme/{safe}.mrm' ]; \
         then echo FOUND; else echo MISSING; fi"
    );
    let (res, _) = exec_session(key_dir, &cmd).ok()?;
    if res.exit_code != 0 {
        return None;
    }
    if res.stdout.contains("FOUND") {
        Some(true)
    } else if res.stdout.contains("MISSING") {
        Some(false)
    } else {
        None
    }
}

pub fn is_theme_overlay_active_via_adb(key_dir: &Path) -> Option<bool> {
    let cmd = "if [ -s /data/system/theme/com.android.settings ] \
        || [ -s /data/system/theme/com.android.systemui ] \
        || [ -s /data/system/theme/miui.systemui.plugin ] \
        || [ -s /data/system/theme/com.miui.securitycenter ] \
        || [ -s /data/system/theme/framework-miui-res ] \
        || [ -s /data/system/theme/framework-res ]; then echo ACTIVE; else echo LOST; fi";
    let (res, _) = exec_session(key_dir, cmd).ok()?;
    if res.exit_code != 0 {
        return None;
    }
    if res.stdout.contains("ACTIVE") {
        Some(true)
    } else if res.stdout.contains("LOST") {
        Some(false)
    } else {
        None
    }
}

pub fn build_auto_apply_adb_command(
    theme_id: &str,
    resolved_activity: &str,
) -> Result<String, String> {
    if !is_safe_theme_id(theme_id) {
        return Err("Mã chủ đề không hợp lệ.".to_owned());
    }
    let safe_id = theme_id.trim();
    let act = resolved_activity.trim();
    let target_flag = if is_safe_component_name(act) {
        format!("-n '{THEME_MANAGER_PKG}/{act}'")
    } else {
        format!("-p '{THEME_MANAGER_PKG}'")
    };
    Ok(format!(
        "am start -a android.intent.action.VIEW -c android.intent.category.DEFAULT \
         -d 'ViewLocalResource://view.local.resource#{safe_id}' {target_flag} \
         -f 0x14000000 \
         --es REQUEST_RESOURCE_CODE theme \
         --ei REQUEST_SOURCE_TYPE 1 \
         --ez REQUEST_APPLY_EVENT true"
    ))
}

pub fn auto_apply_theme_via_adb(
    key_dir: &Path,
    theme_id: &str,
    resolved_activity: &str,
) -> bool {
    let Ok(cmd) = build_auto_apply_adb_command(theme_id, resolved_activity) else {
        return false;
    };
    match exec_session(key_dir, &cmd) {
        Ok((res, _)) => {
            res.exit_code == 0
                && !res.stdout.contains("Error:")
                && !res.stderr.contains("Error:")
                && !res.stdout.contains("Exception")
                && !res.stderr.contains("Exception")
        }
        Err(_) => false,
    }
}

pub fn build_silent_apply_adb_command(
    pkg: &str,
    mode: &str,
    theme_id: &str,
    resolved_activity: &str,
) -> Result<String, String> {
    if !is_safe_package_name(pkg) {
        return Err("Tên gói ứng dụng không hợp lệ.".to_owned());
    }
    if mode != "apply" && mode != "reset" {
        return Err("Chế độ áp dụng ngầm không hợp lệ.".to_owned());
    }
    if !is_safe_theme_id(theme_id) {
        return Err("Mã chủ đề không hợp lệ.".to_owned());
    }
    let safe_pkg = pkg.trim();
    let safe_id = theme_id.trim();
    let act = resolved_activity.trim();
    let act_arg = if is_safe_component_name(act) {
        format!(" '{act}'")
    } else {
        String::new()
    };
    Ok(format!(
        "apk=$(pm path '{safe_pkg}' 2>/dev/null | head -n 1 | cut -d: -f2 | tr -d '\\r\\n'); \
         if [ -z \"$apk\" ]; then echo 'SILENT_APPLY_FAIL:no_apk'; exit 1; fi; \
         CLASSPATH=\"$apk\" app_process / dev.hypervh.mi.SilentThemeRunner '{mode}' '{safe_id}'{act_arg}"
    ))
}

pub fn silent_apply_theme_via_adb(
    key_dir: &Path,
    pkg: &str,
    mode: &str,
    theme_id: &str,
    resolved_activity: &str,
) -> bool {
    let Ok(cmd) = build_silent_apply_adb_command(pkg, mode, theme_id, resolved_activity) else {
        return false;
    };
    matches!(
        exec_session(key_dir, &cmd),
        Ok((res, _)) if res.exit_code == 0 && res.stdout.contains("SILENT_APPLY_OK")
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_safe_identifiers() {
        assert!(is_safe_theme_id("0"));
        assert!(is_safe_theme_id("a1b2c3d4-e5f6-7890-abcd-ef0123456789"));
        assert!(!is_safe_theme_id(""));
        assert!(!is_safe_theme_id("---"));
        assert!(!is_safe_theme_id("abc;rm -rf /"));
        assert!(is_safe_component_name("com.android.thememanager.ThemeDetailActivity"));
        assert!(!is_safe_component_name("bad component;id"));
        assert!(is_safe_package_name("dev.hypervh.mi"));
        assert!(!is_safe_package_name("nodot"));
        assert!(!is_safe_package_name("dev.hypervh.mi;id"));
    }

    #[test]
    fn test_locale_normalization_and_labels() {
        assert_eq!(normalize_primary_locale("vi_VN,en-US"), "vi-VN");
        assert_eq!(normalize_primary_locale("null"), "");
        assert_eq!(normalize_primary_locale("vi;id"), "");
        assert_eq!(format_locale_label("vi_VN"), "Tiếng Việt (vi-VN)");
        assert_eq!(format_locale_label("zh-CN"), "Tiếng Trung giản thể (zh-CN)");
        assert_eq!(format_locale_label("zh-TW"), "Tiếng Trung phồn thể (zh-TW)");
        assert_eq!(format_locale_label("en-US"), "Tiếng Anh (en-US)");
        assert_eq!(format_locale_label("ja-JP"), "ja-JP");
    }

    #[test]
    fn test_parse_device_theme_profile() {
        assert_eq!(parse_device_theme_profile("4|15", 37), (17, "4.0".to_owned()));
        assert_eq!(parse_device_theme_profile("2|15", 35), (16, "2.0".to_owned()));
        assert_eq!(parse_device_theme_profile("0|14", 33), (14, "1.0".to_owned()));
        assert_eq!(parse_device_theme_profile("", 36), (17, "3.0".to_owned()));
        assert_eq!(parse_device_theme_profile("", 35), (16, "2.0".to_owned()));
        assert_eq!(parse_device_theme_profile("", 34), (15, "1.0".to_owned()));
        assert_eq!(parse_device_theme_profile("", 33), (14, "1.0".to_owned()));
    }

    #[test]
    fn test_build_auto_apply_command() {
        let cmd = build_auto_apply_adb_command("1234-abcd", "com.android.thememanager.ThemeDetailActivity")
            .expect("valid command");
        assert!(cmd.contains("-n 'com.android.thememanager/com.android.thememanager.ThemeDetailActivity'"));
        assert!(cmd.contains("ViewLocalResource://view.local.resource#1234-abcd"));
        let fallback = build_auto_apply_adb_command("1234-abcd", "bad;act").expect("fallback");
        assert!(fallback.contains("-p 'com.android.thememanager'"));
        assert!(build_auto_apply_adb_command("../evil", "").is_err());
    }

    #[test]
    fn test_build_silent_apply_command() {
        let cmd = build_silent_apply_adb_command(
            "dev.hypervh.mi",
            "apply",
            "1234-abcd",
            "com.android.thememanager.module.detail.view.ThemeDetailActivity",
        )
        .expect("valid silent apply");
        assert!(cmd.contains("dev.hypervh.mi.SilentThemeRunner 'apply' '1234-abcd' 'com.android.thememanager.module.detail.view.ThemeDetailActivity'"));
        let reset = build_silent_apply_adb_command("dev.hypervh.mi", "reset", "0", "bad;act")
            .expect("valid silent reset");
        assert!(reset.ends_with("SilentThemeRunner 'reset' '0'"));
        assert!(build_silent_apply_adb_command("badpkg", "apply", "0", "").is_err());
        assert!(build_silent_apply_adb_command("dev.hypervh.mi", "wipe", "0", "").is_err());
        assert!(build_silent_apply_adb_command("dev.hypervh.mi", "apply", "../x", "").is_err());
    }

    #[test]
    fn test_persisted_adb_state_roundtrip() {
        let dir = std::env::temp_dir().join(format!("hyper_vh_adb_state_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let state = PersistedAdbState {
            last_tls_port: Some(41234),
        };
        write_persisted_state(&dir, &state).expect("write");
        let loaded = read_persisted_state(&dir).expect("read");
        assert_eq!(loaded.last_tls_port, Some(41234));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_parse_smartpower_appstate() {
        let hibernated = "\
#dev.hypervh.mi(10259) state=hibernation    workingState is 0
    minAdj=730 minPriority=431 hdur=600000
    proc size=1
    noRestrict=false locked=false autoStart=true sysSign=false sysApp=false is64Bit=true appCategory=-1
        name=dev.hypervh.mi(16887)  state=hibernation
#com.zing.zalo(10299) state=inactive    workingState is 0
    noRestrict=true locked=true autoStart=true
";
        assert_eq!(
            parse_smartpower_appstate(hibernated, "dev.hypervh.mi"),
            SmartPowerStatus {
                known: true,
                no_restrict: false,
                locked: false,
                auto_start: true,
                state: "hibernation".to_owned(),
            }
        );

        let unrestricted = "\
#dev.platformnext.vpn(10281) state=inactive    workingState is 0
    minAdj=701 minPriority=31 hdur=0
    proc size=2
    noRestrict=true locked=true autoStart=false sysSign=false sysApp=false is64Bit=true appCategory=-1
";
        assert_eq!(
            parse_smartpower_appstate(unrestricted, "dev.platformnext.vpn"),
            SmartPowerStatus {
                known: true,
                no_restrict: true,
                locked: true,
                auto_start: false,
                state: "inactive".to_owned(),
            }
        );

        assert_eq!(
            parse_smartpower_appstate(unrestricted, "dev.hypervh.mi"),
            SmartPowerStatus::default()
        );
        assert_eq!(
            parse_smartpower_appstate("", "dev.hypervh.mi"),
            SmartPowerStatus::default()
        );
    }
}
