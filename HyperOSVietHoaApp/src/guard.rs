use std::fs;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use crate::adb_session::{
    SmartPowerStatus, auto_apply_theme_via_adb, build_guard_exemptions_shell,
    detect_current_locale, detect_device_theme_profile, ensure_device_locale, format_locale_label,
    get_snapshot, grant_background_guard_exemptions, inspect_smartpower_via_adb, is_ready_state,
    is_safe_theme_id, is_theme_installed_via_adb, is_theme_overlay_active_via_adb,
    normalize_primary_locale, probe_session, set_device_locale, silent_apply_theme_via_adb,
};
use crate::mtz_importer::{
    build_install_script, build_install_script_with_extras, build_reset_script,
    build_stage_only_script, inspect_mtz, prepare_system_reset_stub, prepare_theme_data,
    prepare_theme_data_verified,
};

pub const GUARD_STATE_FILE: &str = "guard_state.json";
pub const APPLY_GRACE_WINDOW_MS: u64 = 60_000;
pub const ADB_POLL_TIMEOUT_MS: u64 = 15_000;
pub const DIRECT_POLL_TIMEOUT_MS: u64 = 12_000;
pub const POLL_STEP_MS: u64 = 1_500;
pub const ALARM_AWAKE_WATCHDOG_INTERVAL_MS: u64 = 5 * 60_000;
pub const ALARM_MAX_BACKOFF_MS: u64 = 15 * 60_000;
pub const ALARM_FAST_RETRY_MS: u64 = 3 * 60_000;

pub fn trim_native_memory() {
    crate::adb_crypto::clear_cached_crypto();
    crate::mtz_importer::clear_summary_cache();
    #[cfg(target_os = "android")]
    {
        unsafe extern "C" {
            fn mallopt(option: std::ffi::c_int, value: std::ffi::c_int) -> std::ffi::c_int;
        }
        const M_DECAY_TIME: std::ffi::c_int = -100;
        const M_PURGE: std::ffi::c_int = -101;
        const M_PURGE_ALL: std::ffi::c_int = -104;
        unsafe {
            let _ = mallopt(M_DECAY_TIME, 0);
            if mallopt(M_PURGE_ALL, 0) == 0 {
                let _ = mallopt(M_PURGE, 0);
            }
        }
    }
}

pub const THEME_RUNTIME_DIR: &str = "/data/system/theme";
const CORE_THEME_PROBES: &[&str] = &[
    "com.android.settings",
    "com.android.systemui",
    "com.miui.securitycenter",
    "miui.systemui.plugin",
    "framework-res",
    "framework-miui-res",
];
const CRITICAL_THEME_PROBES: &[&str] = &[
    "com.android.settings",
    "com.android.systemui",
    "com.miui.securitycenter",
];
const THEME_DIR_MARKERS: &[&str] = &["rights", "fonts", "compatibility-v12", "ai_icon"];
const VIETNAMESE_CHARS: &str =
    "ăâđêôơưĂÂĐÊÔƠƯáàảãạắằẳẵặấầẩẫậéèẻẽẹếềểễệíìỉĩịóòỏõọốồổỗộớờởỡợúùủũụứừửữựýỳỷỹỵ";

pub const OVERLAY_ACTIVE: &str = "ACTIVE";
pub const OVERLAY_LOST: &str = "LOST";
pub const OVERLAY_UNKNOWN: &str = "UNKNOWN";

pub const OUTCOME_SKIPPED_DISABLED: &str = "SKIPPED_DISABLED";
pub const OUTCOME_SKIPPED_NO_THEME: &str = "SKIPPED_NO_THEME";
pub const OUTCOME_SKIPPED_BUSY: &str = "SKIPPED_BUSY";
pub const OUTCOME_SKIPPED_COOLDOWN: &str = "SKIPPED_COOLDOWN";
pub const OUTCOME_ALREADY_ACTIVE: &str = "ALREADY_ACTIVE";
pub const OUTCOME_RESTORED: &str = "RESTORED";
pub const OUTCOME_PARTIAL_LOCALE_PENDING: &str = "PARTIAL_LOCALE_PENDING";
pub const OUTCOME_DEFERRED_LOCKED: &str = "DEFERRED_LOCKED";
pub const OUTCOME_NEEDS_USER_TAP: &str = "NEEDS_USER_TAP";
pub const OUTCOME_NEED_DIRECT_APPLY: &str = "NEED_DIRECT_APPLY";

static STATE_LOCK: OnceLock<Mutex<()>> = OnceLock::new();
static RESTORING: AtomicBool = AtomicBool::new(false);

fn state_mutex() -> &'static Mutex<()> {
    STATE_LOCK.get_or_init(|| Mutex::new(()))
}

fn lock_state() -> std::sync::MutexGuard<'static, ()> {
    state_mutex()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

struct RestoreLockGuard {
    release_on_drop: bool,
}

impl RestoreLockGuard {
    fn try_acquire() -> Option<Self> {
        RESTORING
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .ok()
            .map(|_| Self {
                release_on_drop: true,
            })
    }

    fn adopt() -> Self {
        Self {
            release_on_drop: true,
        }
    }

    fn disarm(&mut self) {
        self.release_on_drop = false;
    }
}

impl Drop for RestoreLockGuard {
    fn drop(&mut self) {
        if self.release_on_drop {
            RESTORING.store(false, Ordering::Release);
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct GuardState {
    #[serde(default)]
    pub last_installed_theme_id: String,
    #[serde(default)]
    pub original_device_locale: String,
    #[serde(default)]
    pub auto_keep_enabled: bool,
    #[serde(default)]
    pub last_apply_trigger_ms: u64,
    #[serde(default)]
    pub last_auto_restore_ms: u64,
    #[serde(default)]
    pub consecutive_failures: u32,
    #[serde(default)]
    pub pending_on_unlock: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct GuardStateView {
    pub last_installed_theme_id: String,
    pub original_device_locale: String,
    pub auto_keep_enabled: bool,
    pub effective_auto_keep: bool,
    pub last_apply_trigger_ms: u64,
    pub last_auto_restore_ms: u64,
    pub consecutive_failures: u32,
    pub pending_on_unlock: bool,
    pub within_grace_window: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct LiveStatus {
    pub overlay_state: String,
    pub locale_vietnamese: bool,
    pub current_locale_tag: String,
    pub current_locale_label: String,
    pub target_theme_id: String,
    pub auto_keep_enabled: bool,
    pub last_auto_restore_ms: u64,
    pub pending_on_unlock: bool,
    pub within_grace_window: bool,
    pub battery_unrestricted: bool,
    pub smartpower_known: bool,
    pub smartpower_no_restrict: bool,
    pub smartpower_locked: bool,
    pub smartpower_hibernated: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct AlarmPlan {
    pub should_schedule: bool,
    pub delay_ms: u64,
    pub prefer_exact: bool,
    pub wakeup: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct RuntimeSyncPlan {
    pub keep_active: bool,
    pub schedule_job: bool,
    pub schedule_content_job: bool,
    pub schedule_alarm: bool,
    pub alarm_delay_ms: u64,
    pub alarm_prefer_exact: bool,
    pub alarm_wakeup: bool,
    pub start_fgs: bool,
    pub stop_fgs: bool,
}

impl LiveStatus {
    fn needs_theme_restore(&self) -> bool {
        self.overlay_state == OVERLAY_LOST
    }

    fn needs_locale_restore(&self) -> bool {
        !self.locale_vietnamese
    }

    fn needs_any_restore(&self) -> bool {
        self.needs_theme_restore() || self.needs_locale_restore()
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct EventPlan {
    pub should_run: bool,
    pub acquire_wakelock: bool,
    pub delay_ms: u64,
    pub ignore_backoff: bool,
    pub reason: String,
    pub followup_delay_ms: u64,
    pub followup_reason: String,
}

impl EventPlan {
    fn noop() -> Self {
        Self {
            should_run: false,
            acquire_wakelock: false,
            delay_ms: 0,
            ignore_backoff: false,
            reason: String::new(),
            followup_delay_ms: 0,
            followup_reason: String::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct RestoreStepResult {
    pub outcome: String,
    pub theme_id: String,
    pub dismiss_alert: bool,
    pub show_alert: bool,
    pub locale_also_lost: bool,
    pub adb_ready: bool,
    pub update_guard_notif: bool,
    pub notify_state_changed: bool,
}

impl RestoreStepResult {
    fn simple(outcome: &str) -> Self {
        Self {
            outcome: outcome.to_owned(),
            theme_id: String::new(),
            dismiss_alert: false,
            show_alert: false,
            locale_also_lost: false,
            adb_ready: false,
            update_guard_notif: false,
            notify_state_changed: false,
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct LegacyMigrationRequest {
    #[serde(default)]
    pub last_installed_theme_id: String,
    #[serde(default)]
    pub original_device_locale: String,
    #[serde(default)]
    pub auto_keep_enabled: bool,
    #[serde(default)]
    pub last_apply_trigger_ms: u64,
    #[serde(default)]
    pub last_auto_restore_ms: u64,
    #[serde(default)]
    pub consecutive_failures: u32,
    #[serde(default)]
    pub pending_on_unlock: bool,
}

#[derive(Debug, Clone, Deserialize)]
pub struct InspectLiveRequest {
    pub state_dir: String,
    pub key_dir: String,
    #[serde(default)]
    pub package_name: String,
    #[serde(default)]
    pub allow_adb_fallback: bool,
    #[serde(default = "default_true")]
    pub aosp_battery_unrestricted: bool,
    #[serde(default)]
    pub system_locale_hint: String,
    #[serde(default)]
    pub settings_label_hint: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct BeginRestoreRequest {
    pub state_dir: String,
    pub key_dir: String,
    pub package_name: String,
    pub bundled_mtz_path: String,
    pub staging_dir: String,
    #[serde(default)]
    pub sdk_int: i32,
    #[serde(default = "default_legacy_port")]
    pub legacy_adb_port: i32,
    #[serde(default)]
    pub resolved_activity: String,
    #[serde(default)]
    pub system_locale_hint: String,
    #[serde(default)]
    pub settings_label_hint: String,
    #[serde(default)]
    pub device_locked: bool,
    #[serde(default)]
    pub ignore_failure_backoff: bool,
}

#[derive(Debug, Clone, Deserialize)]
pub struct FinishDirectRestoreRequest {
    pub state_dir: String,
    pub key_dir: String,
    pub theme_id: String,
    #[serde(default)]
    pub launched: bool,
    #[serde(default)]
    pub device_locked: bool,
    #[serde(default)]
    pub system_locale_hint: String,
    #[serde(default)]
    pub settings_label_hint: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct ImmediateRestoreRequest {
    pub state_dir: String,
    pub key_dir: String,
    pub package_name: String,
    pub bundled_mtz_path: String,
    pub staging_dir: String,
    pub theme_id: String,
    #[serde(default)]
    pub sdk_int: i32,
    #[serde(default)]
    pub resolved_activity: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct ImmediateRestoreResult {
    pub theme_id: String,
    pub applied_silently: bool,
}

#[derive(Debug, Clone, Deserialize)]
pub struct InstallThemeRequest {
    pub state_dir: String,
    pub key_dir: String,
    pub package_name: String,
    pub bundled_mtz_path: String,
    pub staging_dir: String,
    #[serde(default)]
    pub expected_sha256: String,
    #[serde(default)]
    pub sdk_int: i32,
    #[serde(default)]
    pub resolved_activity: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct InstallThemeResult {
    pub theme_id: String,
    pub title: String,
    pub module_count: usize,
    pub locale_status: String,
    pub applied_silently: bool,
}

#[derive(Debug, Clone, Deserialize)]
pub struct ResetStockRequest {
    pub state_dir: String,
    pub key_dir: String,
    pub staging_dir: String,
    #[serde(default)]
    pub package_name: String,
    #[serde(default)]
    pub sdk_int: i32,
    #[serde(default)]
    pub current_theme_id: String,
    #[serde(default)]
    pub last_theme_id: String,
    #[serde(default)]
    pub mtz_sha1: String,
    #[serde(default)]
    pub target_locale: String,
    #[serde(default)]
    pub resolved_activity: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct ResetStockResult {
    pub locale_changed_ok: bool,
    pub locale_label: String,
    pub applied_silently: bool,
}

fn default_legacy_port() -> i32 {
    -1
}

fn default_true() -> bool {
    true
}

pub fn now_epoch_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| u64::try_from(d.as_millis()).unwrap_or(u64::MAX))
}

fn read_state_unlocked(state_dir: &Path) -> GuardState {
    let path = state_dir.join(GUARD_STATE_FILE);
    let Ok(raw) = fs::read_to_string(path) else {
        return GuardState::default();
    };
    serde_json::from_str(&raw).unwrap_or_default()
}

fn write_state_unlocked(state_dir: &Path, state: &GuardState) -> Result<(), String> {
    fs::create_dir_all(state_dir)
        .map_err(|e| format!("Không tạo được thư mục trạng thái bảo vệ: {e}"))?;
    let path = state_dir.join(GUARD_STATE_FILE);
    let tmp = state_dir.join("guard_state.json.tmp");
    let bytes = serde_json::to_vec(state)
        .map_err(|e| format!("Lỗi mã hóa trạng thái bảo vệ: {e}"))?;
    fs::write(&tmp, bytes).map_err(|e| format!("Không ghi được trạng thái bảo vệ: {e}"))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt as _;
        let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600));
    }
    fs::rename(&tmp, &path).map_err(|e| format!("Không lưu được trạng thái bảo vệ: {e}"))
}

fn update_state<F, R>(state_dir: &Path, f: F) -> R
where
    F: FnOnce(&mut GuardState) -> R,
{
    let _guard = lock_state();
    let mut state = read_state_unlocked(state_dir);
    let out = f(&mut state);
    let _ = write_state_unlocked(state_dir, &state);
    out
}

fn is_within_grace_at(state: &GuardState, now_ms: u64) -> bool {
    state.last_apply_trigger_ms > 0
        && now_ms.saturating_sub(state.last_apply_trigger_ms) < APPLY_GRACE_WINDOW_MS
}

fn is_effective_auto_keep(state: &GuardState) -> bool {
    state.auto_keep_enabled && is_safe_theme_id(&state.last_installed_theme_id)
}

fn to_state_view(state: GuardState, now_ms: u64) -> GuardStateView {
    let effective_auto_keep = is_effective_auto_keep(&state);
    let within_grace_window = is_within_grace_at(&state, now_ms);
    GuardStateView {
        last_installed_theme_id: state.last_installed_theme_id,
        original_device_locale: state.original_device_locale,
        auto_keep_enabled: state.auto_keep_enabled,
        effective_auto_keep,
        last_apply_trigger_ms: state.last_apply_trigger_ms,
        last_auto_restore_ms: state.last_auto_restore_ms,
        consecutive_failures: state.consecutive_failures,
        pending_on_unlock: state.pending_on_unlock,
        within_grace_window,
    }
}

pub fn migrate_legacy_state(state_dir: &Path, req: &LegacyMigrationRequest) {
    let _guard = lock_state();
    let path = state_dir.join(GUARD_STATE_FILE);
    if path.is_file() {
        return;
    }
    let theme_id = req.last_installed_theme_id.trim();
    let orig_loc = normalize_primary_locale(&req.original_device_locale);
    let has_data = is_safe_theme_id(theme_id)
        || !orig_loc.is_empty()
        || req.last_apply_trigger_ms > 0
        || req.last_auto_restore_ms > 0
        || req.consecutive_failures > 0
        || req.pending_on_unlock;
    if !has_data {
        return;
    }
    let state = GuardState {
        last_installed_theme_id: if is_safe_theme_id(theme_id) {
            theme_id.to_owned()
        } else {
            String::new()
        },
        original_device_locale: orig_loc,
        auto_keep_enabled: req.auto_keep_enabled && is_safe_theme_id(theme_id),
        last_apply_trigger_ms: req.last_apply_trigger_ms,
        last_auto_restore_ms: req.last_auto_restore_ms,
        consecutive_failures: req.consecutive_failures,
        pending_on_unlock: req.pending_on_unlock,
    };
    let _ = write_state_unlocked(state_dir, &state);
}

pub fn get_state_view(state_dir: &Path) -> GuardStateView {
    let _guard = lock_state();
    let state = read_state_unlocked(state_dir);
    to_state_view(state, now_epoch_ms())
}

pub fn resolve_target_theme_id(state_dir: &Path, bundled_mtz_path: &Path) -> String {
    let stored = get_state_view(state_dir).last_installed_theme_id;
    if is_safe_theme_id(&stored) {
        return stored;
    }
    if bundled_mtz_path.is_file()
        && let Ok(summary) = inspect_mtz(bundled_mtz_path)
    {
        let trimmed = summary.theme_id.trim();
        if is_safe_theme_id(trimmed) {
            return trimmed.to_owned();
        }
    }
    String::new()
}

pub fn set_auto_keep_enabled(state_dir: &Path, enabled: bool) -> bool {
    update_state(state_dir, |state| {
        if enabled && !is_safe_theme_id(&state.last_installed_theme_id) {
            return false;
        }
        state.auto_keep_enabled = enabled;
        if !enabled {
            state.pending_on_unlock = false;
            state.consecutive_failures = 0;
        }
        true
    })
}

pub fn on_theme_installed(state_dir: &Path, theme_id: &str) -> bool {
    let trimmed = theme_id.trim();
    if !is_safe_theme_id(trimmed) {
        return false;
    }
    let now = now_epoch_ms();
    update_state(state_dir, |state| {
        state.last_installed_theme_id = trimmed.to_owned();
        state.auto_keep_enabled = true;
        state.last_apply_trigger_ms = now;
        state.consecutive_failures = 0;
        state.pending_on_unlock = false;
    });
    true
}

pub fn on_stock_reset(state_dir: &Path, clear_original_locale: bool) {
    update_state(state_dir, |state| {
        state.last_installed_theme_id.clear();
        state.auto_keep_enabled = false;
        state.consecutive_failures = 0;
        state.pending_on_unlock = false;
        state.last_auto_restore_ms = 0;
        if clear_original_locale {
            state.original_device_locale.clear();
        }
    });
}

pub fn record_apply_triggered(state_dir: &Path) {
    let now = now_epoch_ms();
    update_state(state_dir, |state| {
        state.last_apply_trigger_ms = now;
    });
}

pub fn compute_backoff_ms(failures: u32) -> u64 {
    match failures {
        0 => APPLY_GRACE_WINDOW_MS,
        1 => 2 * 60_000,
        2 => 5 * 60_000,
        _ => 15 * 60_000,
    }
}

pub fn contains_vietnamese_diacritic(text: &str) -> bool {
    text.chars().any(|ch| VIETNAMESE_CHARS.contains(ch))
}

pub fn detect_overlay_in_dir(theme_dir: &Path) -> &'static str {
    let mut present_count = 0usize;
    let mut has_critical = false;
    for probe in CORE_THEME_PROBES {
        let f = theme_dir.join(probe);
        if let Ok(meta) = fs::metadata(&f)
            && meta.is_file()
            && meta.len() > 0
        {
            present_count += 1;
            if CRITICAL_THEME_PROBES.contains(probe) {
                has_critical = true;
            }
        }
    }
    if present_count >= 2 || (present_count == 1 && has_critical) {
        return OVERLAY_ACTIVE;
    }

    let accessible = present_count > 0 || is_theme_dir_accessible(theme_dir);
    if accessible {
        return OVERLAY_LOST;
    }
    OVERLAY_UNKNOWN
}

fn is_theme_dir_accessible(theme_dir: &Path) -> bool {
    if !theme_dir.is_dir() {
        return false;
    }
    if THEME_DIR_MARKERS
        .iter()
        .any(|marker| theme_dir.join(marker).exists())
    {
        return true;
    }
    fs::read_dir(theme_dir).is_ok()
}

fn detect_overlay_state(
    key_dir: &Path,
    allow_adb_fallback: bool,
    settings_label_hint: &str,
) -> &'static str {
    let direct = detect_overlay_in_dir(Path::new(THEME_RUNTIME_DIR));
    if direct != OVERLAY_UNKNOWN {
        return direct;
    }
    if allow_adb_fallback
        && let Some(active) = is_theme_overlay_active_via_adb(key_dir)
    {
        return if active {
            OVERLAY_ACTIVE
        } else {
            OVERLAY_LOST
        };
    }
    let trimmed = settings_label_hint.trim();
    if !trimmed.is_empty() {
        return if contains_vietnamese_diacritic(trimmed) {
            OVERLAY_ACTIVE
        } else {
            OVERLAY_LOST
        };
    }
    OVERLAY_UNKNOWN
}

fn detect_effective_locale(
    key_dir: &Path,
    allow_adb_fallback: bool,
    system_locale_hint: &str,
) -> String {
    if allow_adb_fallback && is_ready_state(&get_snapshot().state) {
        let adb_locale = detect_current_locale(key_dir);
        if !adb_locale.is_empty() {
            return adb_locale;
        }
    }
    let norm = normalize_primary_locale(system_locale_hint);
    if !norm.is_empty() {
        return norm;
    }
    system_locale_hint.trim().to_owned()
}

fn build_live_status(
    state_dir: &Path,
    key_dir: &Path,
    allow_adb_fallback: bool,
    system_locale_hint: &str,
    settings_label_hint: &str,
    aosp_battery_unrestricted: bool,
    sp: &SmartPowerStatus,
) -> LiveStatus {
    let view = get_state_view(state_dir);
    let overlay = detect_overlay_state(key_dir, allow_adb_fallback, settings_label_hint);
    let locale_tag = detect_effective_locale(key_dir, allow_adb_fallback, system_locale_hint);
    let locale_vi = locale_tag.to_ascii_lowercase().starts_with("vi");
    let locale_label = format_locale_label(&locale_tag);
    let battery_unrestricted = aosp_battery_unrestricted && (!sp.known || sp.no_restrict);
    let smartpower_hibernated = sp.known && sp.state.eq_ignore_ascii_case("hibernation");

    LiveStatus {
        overlay_state: overlay.to_owned(),
        locale_vietnamese: locale_vi,
        current_locale_tag: locale_tag,
        current_locale_label: locale_label,
        target_theme_id: view.last_installed_theme_id,
        auto_keep_enabled: view.effective_auto_keep,
        last_auto_restore_ms: view.last_auto_restore_ms,
        pending_on_unlock: view.pending_on_unlock,
        within_grace_window: view.within_grace_window,
        battery_unrestricted,
        smartpower_known: sp.known,
        smartpower_no_restrict: sp.no_restrict,
        smartpower_locked: sp.locked,
        smartpower_hibernated,
    }
}

pub fn inspect_live_state(
    state_dir: &Path,
    key_dir: &Path,
    allow_adb_fallback: bool,
    system_locale_hint: &str,
    settings_label_hint: &str,
) -> LiveStatus {
    build_live_status(
        state_dir,
        key_dir,
        allow_adb_fallback,
        system_locale_hint,
        settings_label_hint,
        true,
        &SmartPowerStatus::default(),
    )
}

pub fn inspect_live_request(req: &InspectLiveRequest) -> LiveStatus {
    let key_dir = Path::new(&req.key_dir);
    let pkg = req.package_name.trim();
    let sp = if req.allow_adb_fallback && !pkg.is_empty() {
        inspect_smartpower_via_adb(key_dir, pkg)
    } else {
        SmartPowerStatus::default()
    };
    build_live_status(
        Path::new(&req.state_dir),
        key_dir,
        req.allow_adb_fallback,
        &req.system_locale_hint,
        &req.settings_label_hint,
        req.aosp_battery_unrestricted,
        &sp,
    )
}

pub fn plan_alarm_schedule(state_dir: &Path) -> AlarmPlan {
    let state = {
        let _guard = lock_state();
        read_state_unlocked(state_dir)
    };
    if !is_effective_auto_keep(&state) {
        return AlarmPlan {
            should_schedule: false,
            delay_ms: 0,
            prefer_exact: false,
            wakeup: false,
        };
    }
    if state.pending_on_unlock {
        return AlarmPlan {
            should_schedule: true,
            delay_ms: ALARM_FAST_RETRY_MS,
            prefer_exact: true,
            wakeup: true,
        };
    }
    if state.consecutive_failures > 0 {
        return AlarmPlan {
            should_schedule: true,
            delay_ms: compute_backoff_ms(state.consecutive_failures).min(ALARM_MAX_BACKOFF_MS),
            prefer_exact: true,
            wakeup: true,
        };
    }
    AlarmPlan {
        should_schedule: true,
        delay_ms: ALARM_AWAKE_WATCHDOG_INTERVAL_MS,
        prefer_exact: false,
        wakeup: false,
    }
}

pub fn plan_runtime_sync(
    state_dir: &Path,
    _from_background: bool,
    service_running: bool,
) -> RuntimeSyncPlan {
    let alarm = plan_alarm_schedule(state_dir);
    if !alarm.should_schedule {
        return RuntimeSyncPlan {
            keep_active: false,
            schedule_job: false,
            schedule_content_job: false,
            schedule_alarm: false,
            alarm_delay_ms: 0,
            alarm_prefer_exact: false,
            alarm_wakeup: false,
            start_fgs: false,
            stop_fgs: service_running,
        };
    }
    RuntimeSyncPlan {
        keep_active: true,
        schedule_job: true,
        schedule_content_job: true,
        schedule_alarm: true,
        alarm_delay_ms: alarm.delay_ms,
        alarm_prefer_exact: alarm.prefer_exact,
        alarm_wakeup: alarm.wakeup,
        start_fgs: false,
        stop_fgs: service_running,
    }
}

pub fn mark_healthy_fast(state_dir: &Path) -> bool {
    let _guard = lock_state();
    let mut state = read_state_unlocked(state_dir);
    if state.consecutive_failures == 0 && !state.pending_on_unlock {
        return false;
    }
    state.consecutive_failures = 0;
    state.pending_on_unlock = false;
    let _ = write_state_unlocked(state_dir, &state);
    true
}

pub fn plan_trigger_event(state_dir: &Path, action: &str) -> EventPlan {
    let view = get_state_view(state_dir);
    if !view.effective_auto_keep || view.within_grace_window {
        return EventPlan::noop();
    }
    match action {
        "miui.intent.action.CHECK_TIME_UP" => EventPlan {
            should_run: true,
            acquire_wakelock: true,
            delay_ms: 8_000,
            ignore_backoff: true,
            reason: "check_time_up_early".to_owned(),
            followup_delay_ms: 22_000,
            followup_reason: "check_time_up_late".to_owned(),
        },
        "miui.intent.action.ACTION_THEME_CHANGED" => EventPlan {
            should_run: true,
            acquire_wakelock: false,
            delay_ms: 4_000,
            ignore_backoff: false,
            reason: "theme_changed".to_owned(),
            followup_delay_ms: 0,
            followup_reason: String::new(),
        },
        "android.intent.action.LOCALE_CHANGED" => EventPlan {
            should_run: true,
            acquire_wakelock: false,
            delay_ms: 4_000,
            ignore_backoff: false,
            reason: "locale_changed".to_owned(),
            followup_delay_ms: 0,
            followup_reason: String::new(),
        },
        "android.intent.action.CONFIGURATION_CHANGED" => EventPlan {
            should_run: true,
            acquire_wakelock: false,
            delay_ms: 5_000,
            ignore_backoff: false,
            reason: "config_changed".to_owned(),
            followup_delay_ms: 0,
            followup_reason: String::new(),
        },
        "android.intent.action.USER_PRESENT" => EventPlan {
            should_run: true,
            acquire_wakelock: false,
            delay_ms: if view.pending_on_unlock { 1_000 } else { 2_000 },
            ignore_backoff: view.pending_on_unlock,
            reason: "user_present".to_owned(),
            followup_delay_ms: 0,
            followup_reason: String::new(),
        },
        "android.intent.action.SCREEN_ON" if view.pending_on_unlock => EventPlan {
            should_run: true,
            acquire_wakelock: false,
            delay_ms: 2_000,
            ignore_backoff: false,
            reason: "screen_on_pending".to_owned(),
            followup_delay_ms: 0,
            followup_reason: String::new(),
        },
        "adb_connected" => EventPlan {
            should_run: true,
            acquire_wakelock: false,
            delay_ms: 3_000,
            ignore_backoff: true,
            reason: "adb_connected".to_owned(),
            followup_delay_ms: 0,
            followup_reason: String::new(),
        },
        "force_restore" => EventPlan {
            should_run: true,
            acquire_wakelock: false,
            delay_ms: 0,
            ignore_backoff: true,
            reason: "force_restore".to_owned(),
            followup_delay_ms: 0,
            followup_reason: String::new(),
        },
        "check_now" => EventPlan {
            should_run: true,
            acquire_wakelock: false,
            delay_ms: 1_000,
            ignore_backoff: false,
            reason: "check_now".to_owned(),
            followup_delay_ms: 0,
            followup_reason: String::new(),
        },
        "service_start" => EventPlan {
            should_run: true,
            acquire_wakelock: false,
            delay_ms: 3_000,
            ignore_backoff: false,
            reason: "service_start".to_owned(),
            followup_delay_ms: 0,
            followup_reason: String::new(),
        },
        _ => EventPlan::noop(),
    }
}

fn mark_healthy_state(state_dir: &Path) -> RestoreStepResult {
    update_state(state_dir, |state| {
        if state.consecutive_failures != 0 || state.pending_on_unlock {
            state.consecutive_failures = 0;
            state.pending_on_unlock = false;
        }
    });
    RestoreStepResult {
        outcome: OUTCOME_ALREADY_ACTIVE.to_owned(),
        theme_id: String::new(),
        dismiss_alert: true,
        show_alert: false,
        locale_also_lost: false,
        adb_ready: false,
        update_guard_notif: false,
        notify_state_changed: true,
    }
}

fn wait_until_overlay_active(theme_dir: &Path, timeout_ms: u64) -> bool {
    let deadline = Instant::now() + Duration::from_millis(timeout_ms);
    while Instant::now() < deadline {
        thread::sleep(Duration::from_millis(POLL_STEP_MS));
        if detect_overlay_in_dir(theme_dir) == OVERLAY_ACTIVE {
            return true;
        }
    }
    detect_overlay_in_dir(theme_dir) == OVERLAY_ACTIVE
}

pub fn ensure_theme_data_present_via_adb(
    state_dir: &Path,
    key_dir: &Path,
    bundled_mtz_path: &Path,
    staging_dir: &Path,
    sdk_int: i32,
    theme_id: &str,
) -> String {
    let desired_id = if bundled_mtz_path.is_file()
        && let Ok(summary) = inspect_mtz(bundled_mtz_path)
        && is_safe_theme_id(summary.theme_id.trim())
    {
        summary.theme_id.trim().to_owned()
    } else {
        theme_id.to_owned()
    };

    if matches!(is_theme_installed_via_adb(key_dir, &desired_id), Some(true)) {
        if desired_id != theme_id && is_safe_theme_id(&desired_id) {
            update_state(state_dir, |state| {
                state.last_installed_theme_id = desired_id.clone();
            });
        }
        return desired_id;
    }
    if !bundled_mtz_path.is_file() {
        return theme_id.to_owned();
    }
    let (platform, adapter) = detect_device_theme_profile(key_dir, sdk_int);
    let Ok(prep) = prepare_theme_data(bundled_mtz_path, staging_dir, platform, &adapter) else {
        return theme_id.to_owned();
    };
    let mtz_str = bundled_mtz_path.to_string_lossy();
    let script = build_install_script(&prep.staging_data_dir, &mtz_str);
    let exec_res = crate::adb_session::exec_session(key_dir, &script);
    let _ = fs::remove_dir_all(staging_dir);
    if let Ok((res, _)) = exec_res
        && res.exit_code == 0
        && res.stdout.contains("INSTALL_OK")
        && is_safe_theme_id(&prep.theme_id)
    {
        update_state(state_dir, |state| {
            state.last_installed_theme_id = prep.theme_id.clone();
        });
        return prep.theme_id;
    }
    theme_id.to_owned()
}

fn finalize_restore_state(
    state_dir: &Path,
    key_dir: &Path,
    adb_ready: bool,
    device_locked: bool,
    theme_id: &str,
    system_locale_hint: &str,
    settings_label_hint: &str,
) -> RestoreStepResult {
    let after = inspect_live_state(
        state_dir,
        key_dir,
        adb_ready,
        system_locale_hint,
        settings_label_hint,
    );
    if !after.needs_theme_restore() {
        let done_at = now_epoch_ms();
        update_state(state_dir, |state| {
            state.last_auto_restore_ms = done_at;
            state.consecutive_failures = 0;
            state.pending_on_unlock = false;
        });
        if !after.needs_locale_restore() {
            return RestoreStepResult {
                outcome: OUTCOME_RESTORED.to_owned(),
                theme_id: theme_id.to_owned(),
                dismiss_alert: true,
                show_alert: false,
                locale_also_lost: false,
                adb_ready,
                update_guard_notif: true,
                notify_state_changed: true,
            };
        }
        return RestoreStepResult {
            outcome: OUTCOME_PARTIAL_LOCALE_PENDING.to_owned(),
            theme_id: theme_id.to_owned(),
            dismiss_alert: false,
            show_alert: true,
            locale_also_lost: true,
            adb_ready,
            update_guard_notif: true,
            notify_state_changed: true,
        };
    }

    if device_locked {
        update_state(state_dir, |state| {
            state.pending_on_unlock = true;
        });
        return RestoreStepResult {
            outcome: OUTCOME_DEFERRED_LOCKED.to_owned(),
            theme_id: theme_id.to_owned(),
            dismiss_alert: false,
            show_alert: true,
            locale_also_lost: after.needs_locale_restore(),
            adb_ready,
            update_guard_notif: false,
            notify_state_changed: true,
        };
    }

    update_state(state_dir, |state| {
        state.consecutive_failures = state.consecutive_failures.saturating_add(1);
        state.pending_on_unlock = true;
    });
    RestoreStepResult {
        outcome: OUTCOME_NEEDS_USER_TAP.to_owned(),
        theme_id: theme_id.to_owned(),
        dismiss_alert: false,
        show_alert: true,
        locale_also_lost: after.needs_locale_restore(),
        adb_ready,
        update_guard_notif: false,
        notify_state_changed: true,
    }
}

pub fn begin_restore(req: &BeginRestoreRequest) -> RestoreStepResult {
    let res = begin_restore_inner(req);
    trim_native_memory();
    res
}

fn begin_restore_inner(req: &BeginRestoreRequest) -> RestoreStepResult {
    let state_dir = Path::new(&req.state_dir);
    let key_dir = Path::new(&req.key_dir);
    let mtz_path = Path::new(&req.bundled_mtz_path);
    let staging_dir = Path::new(&req.staging_dir);

    let view = get_state_view(state_dir);
    if !view.effective_auto_keep {
        return RestoreStepResult::simple(OUTCOME_SKIPPED_DISABLED);
    }
    let theme_id = resolve_target_theme_id(state_dir, mtz_path);
    if !is_safe_theme_id(&theme_id) {
        return RestoreStepResult::simple(OUTCOME_SKIPPED_NO_THEME);
    }
    if view.within_grace_window {
        return RestoreStepResult::simple(OUTCOME_SKIPPED_COOLDOWN);
    }
    let Some(mut lock_guard) = RestoreLockGuard::try_acquire() else {
        return RestoreStepResult::simple(OUTCOME_SKIPPED_BUSY);
    };

    let fresh_view = get_state_view(state_dir);
    if fresh_view.within_grace_window {
        return RestoreStepResult::simple(OUTCOME_SKIPPED_COOLDOWN);
    }

    let before = inspect_live_state(
        state_dir,
        key_dir,
        false,
        &req.system_locale_hint,
        &req.settings_label_hint,
    );
    if !before.needs_any_restore() {
        return mark_healthy_state(state_dir);
    }

    if !req.ignore_failure_backoff {
        let now = now_epoch_ms();
        let cooldown = compute_backoff_ms(fresh_view.consecutive_failures);
        if now.saturating_sub(fresh_view.last_apply_trigger_ms) < cooldown {
            return RestoreStepResult::simple(OUTCOME_SKIPPED_COOLDOWN);
        }
    }

    let mut snap = get_snapshot();
    if !is_ready_state(&snap.state) {
        snap = probe_session(key_dir, req.legacy_adb_port);
    }
    let adb_ready = is_ready_state(&snap.state);

    if adb_ready {
        let confirmed = inspect_live_state(
            state_dir,
            key_dir,
            true,
            &req.system_locale_hint,
            &req.settings_label_hint,
        );
        if !confirmed.needs_any_restore() {
            return mark_healthy_state(state_dir);
        }
        let _ = grant_background_guard_exemptions(key_dir, &req.package_name);

        let mut active_id = theme_id.clone();
        let mut applied_silently = false;
        if confirmed.needs_theme_restore() {
            active_id = ensure_theme_data_present_via_adb(
                state_dir,
                key_dir,
                mtz_path,
                staging_dir,
                req.sdk_int,
                &theme_id,
            );
            record_apply_triggered(state_dir);
            applied_silently = silent_apply_theme_via_adb(
                key_dir,
                &req.package_name,
                "apply",
                &active_id,
                &req.resolved_activity,
            );
            if applied_silently {
                record_apply_triggered(state_dir);
            } else if auto_apply_theme_via_adb(key_dir, &active_id, &req.resolved_activity) {
                wait_until_overlay_active(Path::new(THEME_RUNTIME_DIR), ADB_POLL_TIMEOUT_MS);
            }
        }

        if confirmed.needs_locale_restore() {
            if applied_silently {
                thread::sleep(Duration::from_millis(500));
            }
            let _ = ensure_device_locale(key_dir, "vi-VN");
        }

        return finalize_restore_state(
            state_dir,
            key_dir,
            true,
            req.device_locked,
            &active_id,
            &req.system_locale_hint,
            &req.settings_label_hint,
        );
    }

    if before.needs_theme_restore() {
        if req.device_locked {
            update_state(state_dir, |state| {
                state.pending_on_unlock = true;
            });
            return RestoreStepResult {
                outcome: OUTCOME_DEFERRED_LOCKED.to_owned(),
                theme_id,
                dismiss_alert: false,
                show_alert: true,
                locale_also_lost: before.needs_locale_restore(),
                adb_ready: false,
                update_guard_notif: false,
                notify_state_changed: true,
            };
        }
        record_apply_triggered(state_dir);
        lock_guard.disarm();
        return RestoreStepResult {
            outcome: OUTCOME_NEED_DIRECT_APPLY.to_owned(),
            theme_id,
            dismiss_alert: false,
            show_alert: false,
            locale_also_lost: before.needs_locale_restore(),
            adb_ready: false,
            update_guard_notif: false,
            notify_state_changed: false,
        };
    }

    finalize_restore_state(
        state_dir,
        key_dir,
        false,
        req.device_locked,
        &theme_id,
        &req.system_locale_hint,
        &req.settings_label_hint,
    )
}

pub fn finish_direct_restore(req: &FinishDirectRestoreRequest) -> RestoreStepResult {
    let _lock_guard = RestoreLockGuard::adopt();
    if req.launched {
        wait_until_overlay_active(Path::new(THEME_RUNTIME_DIR), DIRECT_POLL_TIMEOUT_MS);
    }
    let res = finalize_restore_state(
        Path::new(&req.state_dir),
        Path::new(&req.key_dir),
        false,
        req.device_locked,
        &req.theme_id,
        &req.system_locale_hint,
        &req.settings_label_hint,
    );
    trim_native_memory();
    res
}

pub fn prepare_immediate_restore(req: &ImmediateRestoreRequest) -> ImmediateRestoreResult {
    let state_dir = Path::new(&req.state_dir);
    let key_dir = Path::new(&req.key_dir);
    let active_theme_id = ensure_theme_data_present_via_adb(
        state_dir,
        key_dir,
        Path::new(&req.bundled_mtz_path),
        Path::new(&req.staging_dir),
        req.sdk_int,
        &req.theme_id,
    );
    let _ = grant_background_guard_exemptions(key_dir, &req.package_name);
    record_apply_triggered(state_dir);
    let applied_silently = silent_apply_theme_via_adb(
        key_dir,
        &req.package_name,
        "apply",
        &active_theme_id,
        &req.resolved_activity,
    );
    if applied_silently {
        record_apply_triggered(state_dir);
        thread::sleep(Duration::from_millis(500));
    }
    let _ = ensure_device_locale(key_dir, "vi-VN");
    trim_native_memory();
    ImmediateRestoreResult {
        theme_id: active_theme_id,
        applied_silently,
    }
}

fn parse_locale_from_install_output(stdout: &str) -> String {
    for line in stdout.lines() {
        if let Some(rest) = line.trim().strip_prefix("ORIG_LOCALE=") {
            for part in rest.split('|') {
                let norm = normalize_primary_locale(part);
                if !norm.is_empty() {
                    return norm;
                }
            }
        }
    }
    String::new()
}

fn store_original_locale_if_needed(state_dir: &Path, detected_locale: &str) {
    if detected_locale.is_empty() || detected_locale.to_ascii_lowercase().starts_with("vi") {
        return;
    }
    let existing = get_state_view(state_dir).original_device_locale;
    if !existing.is_empty() {
        return;
    }
    update_state(state_dir, |state| {
        if state.original_device_locale.is_empty() {
            state.original_device_locale = detected_locale.to_owned();
        }
    });
}

pub fn install_bundled_theme(req: &InstallThemeRequest) -> Result<InstallThemeResult, String> {
    let state_dir = Path::new(&req.state_dir);
    let key_dir = Path::new(&req.key_dir);
    let mtz_path = Path::new(&req.bundled_mtz_path);
    let staging_dir = Path::new(&req.staging_dir);

    let (platform, adapter) = detect_device_theme_profile(key_dir, req.sdk_int);
    let expected = req.expected_sha256.trim();
    let prepared = prepare_theme_data_verified(
        mtz_path,
        staging_dir,
        platform,
        &adapter,
        if expected.is_empty() { None } else { Some(expected) },
    )?;

    let mut extra_setup = String::from(
        "echo \"ORIG_LOCALE=$(settings get system system_locales 2>/dev/null)|$(getprop persist.sys.locale 2>/dev/null)|$(getprop ro.product.locale 2>/dev/null)\"\n",
    );
    if let Some(exempt_sh) = build_guard_exemptions_shell(&req.package_name) {
        extra_setup.push_str(&exempt_sh);
        extra_setup.push('\n');
    }

    let script = build_install_script_with_extras(
        &prepared.staging_data_dir,
        &req.bundled_mtz_path,
        &extra_setup,
    );
    let exec_res = crate::adb_session::exec_session(key_dir, &script);
    let _ = fs::remove_dir_all(staging_dir);
    let (res, _) = exec_res.inspect_err(|_| trim_native_memory())?;
    if res.exit_code != 0 || !res.stdout.contains("INSTALL_OK") {
        trim_native_memory();
        let detail = format!("{}\n{}", res.stderr, res.stdout).trim().to_owned();
        return Err(if detail.is_empty() {
            "Không ghi được vào thư mục Chủ đề.".to_owned()
        } else {
            detail
        });
    }

    let current_locale = parse_locale_from_install_output(&res.stdout);
    if current_locale.is_empty() {
        let fallback = detect_current_locale(key_dir);
        store_original_locale_if_needed(state_dir, &fallback);
    } else {
        store_original_locale_if_needed(state_dir, &current_locale);
    }

    let _ = on_theme_installed(state_dir, &prepared.theme_id);
    let applied_silently = silent_apply_theme_via_adb(
        key_dir,
        &req.package_name,
        "apply",
        &prepared.theme_id,
        &req.resolved_activity,
    );
    let already_vi = current_locale.to_ascii_lowercase().starts_with("vi");
    if applied_silently {
        record_apply_triggered(state_dir);
        if !already_vi {
            thread::sleep(Duration::from_millis(500));
        }
    }

    let locale_status = if already_vi {
        "already_set".to_owned()
    } else {
        match ensure_device_locale(key_dir, "vi-VN") {
            Ok(loc_res)
                if loc_res.exit_code == 0 && loc_res.stdout.contains("LOCALE_ALREADY_SET") =>
            {
                "already_set".to_owned()
            }
            Ok(loc_res) if loc_res.exit_code == 0 => "updated".to_owned(),
            _ => "failed".to_owned(),
        }
    };

    trim_native_memory();
    Ok(InstallThemeResult {
        theme_id: prepared.theme_id,
        title: prepared.title,
        module_count: prepared.module_count,
        locale_status,
        applied_silently,
    })
}

pub fn reset_to_stock(req: &ResetStockRequest) -> Result<ResetStockResult, String> {
    let state_dir = Path::new(&req.state_dir);
    let key_dir = Path::new(&req.key_dir);
    let staging_dir = Path::new(&req.staging_dir);
    let pkg = req.package_name.trim();

    // Try system-only Mix reset first so wallpaper, icons, lockscreen, and launcher stay untouched.
    let mut applied_silently = false;
    if !pkg.is_empty() {
        let (platform, adapter) = detect_device_theme_profile(key_dir, req.sdk_int);
        if let Ok(stub) = prepare_system_reset_stub(staging_dir, platform, &adapter) {
            let stage_sh = build_stage_only_script(&stub.staging_data_dir);
            if let Ok((stage_res, _)) = crate::adb_session::exec_session(key_dir, &stage_sh)
                && stage_res.exit_code == 0
                && stage_res.stdout.contains("STAGE_OK")
            {
                applied_silently = silent_apply_theme_via_adb(
                    key_dir,
                    pkg,
                    "reset",
                    &stub.theme_id,
                    &req.resolved_activity,
                );
            }
        }
    }

    let script = build_reset_script(&req.current_theme_id, &req.last_theme_id, &req.mtz_sha1);
    let (res, _) = crate::adb_session::exec_session(key_dir, &script)?;
    if res.exit_code != 0 || !res.stdout.contains("RESET_OK") {
        let detail = format!("{}\n{}", res.stderr, res.stdout).trim().to_owned();
        return Err(if detail.is_empty() {
            "Không gỡ được tệp giao diện Việt hoá.".to_owned()
        } else {
            detail
        });
    }

    if !applied_silently && !pkg.is_empty() {
        applied_silently = silent_apply_theme_via_adb(
            key_dir,
            pkg,
            "reset",
            "0",
            &req.resolved_activity,
        );
    }
    if applied_silently {
        thread::sleep(Duration::from_millis(350));
    }

    let trimmed_locale = req.target_locale.trim();
    let mut locale_changed_ok = false;
    let locale_label = if trimmed_locale.is_empty() {
        String::new()
    } else {
        let label = format_locale_label(trimmed_locale);
        if let Ok(loc_res) = set_device_locale(key_dir, trimmed_locale)
            && loc_res.exit_code == 0
        {
            locale_changed_ok = true;
        }
        label
    };

    let _ = fs::remove_dir_all(staging_dir);
    on_stock_reset(state_dir, locale_changed_ok);
    trim_native_memory();

    Ok(ResetStockResult {
        locale_changed_ok,
        locale_label,
        applied_silently,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "hyper_vh_guard_{tag}_{}_{}",
            std::process::id(),
            now_epoch_ms()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).expect("mkdir");
        dir
    }

    #[test]
    fn test_state_lifecycle_and_migration() {
        let dir = temp_dir("lifecycle");
        migrate_legacy_state(
            &dir,
            &LegacyMigrationRequest {
                last_installed_theme_id: "1234-abcd".to_owned(),
                original_device_locale: "zh_CN".to_owned(),
                auto_keep_enabled: true,
                last_apply_trigger_ms: 0,
                last_auto_restore_ms: 1000,
                consecutive_failures: 1,
                pending_on_unlock: true,
            },
        );
        let view = get_state_view(&dir);
        assert_eq!(view.last_installed_theme_id, "1234-abcd");
        assert_eq!(view.original_device_locale, "zh-CN");
        assert!(view.effective_auto_keep);
        assert!(view.pending_on_unlock);
        assert_eq!(view.consecutive_failures, 1);

        assert!(set_auto_keep_enabled(&dir, false));
        let disabled = get_state_view(&dir);
        assert!(!disabled.effective_auto_keep);
        assert!(!disabled.pending_on_unlock);
        assert_eq!(disabled.consecutive_failures, 0);

        on_stock_reset(&dir, true);
        let reset = get_state_view(&dir);
        assert!(reset.last_installed_theme_id.is_empty());
        assert!(reset.original_device_locale.is_empty());
        assert!(!reset.effective_auto_keep);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_grace_window_and_backoff() {
        let dir = temp_dir("grace");
        assert!(on_theme_installed(&dir, "abcd-1234"));
        let view = get_state_view(&dir);
        assert!(view.within_grace_window);
        assert!(!plan_trigger_event(&dir, "miui.intent.action.CHECK_TIME_UP").should_run);
        assert!(!plan_trigger_event(&dir, "force_restore").should_run);

        assert_eq!(compute_backoff_ms(0), 60_000);
        assert_eq!(compute_backoff_ms(1), 120_000);
        assert_eq!(compute_backoff_ms(2), 300_000);
        assert_eq!(compute_backoff_ms(3), 900_000);
        assert_eq!(compute_backoff_ms(9), 900_000);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_plan_trigger_event_after_grace() {
        let dir = temp_dir("events");
        assert!(on_theme_installed(&dir, "abcd-1234"));
        update_state(&dir, |s| {
            s.last_apply_trigger_ms = now_epoch_ms().saturating_sub(APPLY_GRACE_WINDOW_MS + 5_000);
            s.pending_on_unlock = true;
        });

        let time_up = plan_trigger_event(&dir, "miui.intent.action.CHECK_TIME_UP");
        assert!(time_up.should_run);
        assert!(time_up.acquire_wakelock);
        assert_eq!(time_up.delay_ms, 8_000);
        assert_eq!(time_up.followup_delay_ms, 22_000);
        assert!(time_up.ignore_backoff);

        let locale = plan_trigger_event(&dir, "android.intent.action.LOCALE_CHANGED");
        assert!(locale.should_run);
        assert!(!locale.ignore_backoff);
        assert_eq!(locale.delay_ms, 4_000);

        let unlock = plan_trigger_event(&dir, "android.intent.action.USER_PRESENT");
        assert!(unlock.should_run);
        assert_eq!(unlock.delay_ms, 1_000);
        assert!(unlock.ignore_backoff);

        let screen_on = plan_trigger_event(&dir, "android.intent.action.SCREEN_ON");
        assert!(screen_on.should_run);
        assert_eq!(screen_on.delay_ms, 2_000);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_detect_overlay_in_dir_and_diacritics() {
        let dir = temp_dir("overlay");
        assert_eq!(detect_overlay_in_dir(&dir), OVERLAY_LOST);

        fs::write(dir.join("com.android.settings"), b"x").expect("write");
        assert_eq!(detect_overlay_in_dir(&dir), OVERLAY_ACTIVE);

        fs::remove_file(dir.join("com.android.settings")).expect("rm");
        fs::write(dir.join("com.miui.home"), b"empty-reset-placeholder").expect("write");
        assert_eq!(detect_overlay_in_dir(&dir), OVERLAY_LOST);

        fs::write(dir.join("miui.systemui.plugin"), b"x").expect("write");
        assert_eq!(detect_overlay_in_dir(&dir), OVERLAY_LOST);

        fs::write(dir.join("com.miui.securitycenter"), b"y").expect("write");
        assert_eq!(detect_overlay_in_dir(&dir), OVERLAY_ACTIVE);

        let missing = dir.join("does_not_exist");
        assert_eq!(detect_overlay_in_dir(&missing), OVERLAY_UNKNOWN);

        assert!(contains_vietnamese_diacritic("Âm thanh & rung"));
        assert!(!contains_vietnamese_diacritic("Sound & vibration"));
        assert_eq!(
            parse_locale_from_install_output("ORIG_LOCALE=null|vi-VN|zh-CN\nINSTALL_OK\n"),
            "vi-VN"
        );
        assert_eq!(
            parse_locale_from_install_output("ORIG_LOCALE=zh-CN|zh-CN|zh-CN\nINSTALL_OK\n"),
            "zh-CN"
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_alarm_and_runtime_sync_planners() {
        let dir = temp_dir("alarm_plan");
        let disabled = plan_alarm_schedule(&dir);
        assert!(!disabled.should_schedule);
        assert!(!disabled.wakeup);
        let sync_off = plan_runtime_sync(&dir, false, false);
        assert!(!sync_off.keep_active);
        assert!(!sync_off.start_fgs);
        assert!(!sync_off.stop_fgs);
        let sync_off_running = plan_runtime_sync(&dir, true, true);
        assert!(!sync_off_running.keep_active);
        assert!(sync_off_running.stop_fgs);

        assert!(on_theme_installed(&dir, "abcd-1234"));
        let healthy = plan_alarm_schedule(&dir);
        assert!(healthy.should_schedule);
        assert_eq!(healthy.delay_ms, ALARM_AWAKE_WATCHDOG_INTERVAL_MS);
        assert!(!healthy.prefer_exact);
        assert!(!healthy.wakeup);

        let fg_sync = plan_runtime_sync(&dir, false, false);
        assert!(fg_sync.keep_active);
        assert!(fg_sync.schedule_job);
        assert!(fg_sync.schedule_content_job);
        assert!(fg_sync.schedule_alarm);
        assert!(!fg_sync.alarm_wakeup);
        assert!(!fg_sync.start_fgs);
        assert!(!fg_sync.stop_fgs);

        let fg_already = plan_runtime_sync(&dir, false, true);
        assert!(!fg_already.start_fgs);
        assert!(fg_already.stop_fgs);

        let bg_sync = plan_runtime_sync(&dir, true, false);
        assert!(bg_sync.keep_active);
        assert!(bg_sync.schedule_job);
        assert!(bg_sync.schedule_content_job);
        assert!(bg_sync.schedule_alarm);
        assert!(!bg_sync.start_fgs);

        assert!(!mark_healthy_fast(&dir));
        update_state(&dir, |s| {
            s.pending_on_unlock = true;
        });
        let pending_alarm = plan_alarm_schedule(&dir);
        assert_eq!(pending_alarm.delay_ms, ALARM_FAST_RETRY_MS);
        assert!(pending_alarm.prefer_exact);
        assert!(pending_alarm.wakeup);
        assert!(mark_healthy_fast(&dir));
        assert!(!mark_healthy_fast(&dir));

        update_state(&dir, |s| {
            s.pending_on_unlock = false;
            s.consecutive_failures = 1;
        });
        let retry_alarm = plan_alarm_schedule(&dir);
        assert_eq!(retry_alarm.delay_ms, 120_000);
        assert!(retry_alarm.wakeup);

        update_state(&dir, |s| {
            s.consecutive_failures = 4;
        });
        assert_eq!(plan_alarm_schedule(&dir).delay_ms, ALARM_MAX_BACKOFF_MS);

        let sp_restricted = SmartPowerStatus {
            known: true,
            no_restrict: false,
            locked: false,
            auto_start: true,
            state: "hibernation".to_owned(),
        };
        let status = build_live_status(&dir, &dir, false, "vi-VN", "", true, &sp_restricted);
        assert!(!status.battery_unrestricted);
        assert!(status.smartpower_known);
        assert!(!status.smartpower_no_restrict);
        assert!(status.smartpower_hibernated);

        trim_native_memory();
        let _ = fs::remove_dir_all(&dir);
    }
}
