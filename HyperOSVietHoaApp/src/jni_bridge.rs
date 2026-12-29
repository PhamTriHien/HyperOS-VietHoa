use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::sync::Once;

use jni::JNIEnv;
use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jstring};
use serde::Deserialize;
use serde_json::json;

use crate::adb_session::{
    detect_factory_locale, format_locale_label, get_snapshot, grant_background_guard_exemptions,
    is_safe_theme_id, normalize_primary_locale, pair_session, probe_session, request_usb_auth,
    set_device_locale, set_discovered_tls_port, exec_session,
};
use crate::guard::{
    BeginRestoreRequest, FinishDirectRestoreRequest, ImmediateRestoreRequest, InspectLiveRequest,
    InstallThemeRequest, LegacyMigrationRequest, ResetStockRequest, begin_restore,
    finish_direct_restore, get_state_view, inspect_live_request, install_bundled_theme,
    mark_healthy_fast, migrate_legacy_state, on_stock_reset, on_theme_installed,
    plan_alarm_schedule, plan_runtime_sync, plan_trigger_event, prepare_immediate_restore,
    record_apply_triggered, reset_to_stock, resolve_target_theme_id, set_auto_keep_enabled,
    trim_native_memory,
};
use crate::mtz_importer::{inspect_mtz, verify_sha256};
use crate::updater::{check_for_update, clean_update_cache, download_and_verify_in_cache};

static LOGGER_INIT: Once = Once::new();

#[derive(Deserialize)]
struct DownloadUpdateRequest {
    updates_dir: String,
    current_version: String,
    latest_tag: String,
    apk_name: String,
    apk_url: String,
    #[serde(default)]
    apk_size: u64,
    sums_url: String,
}

fn init_logger_once() {
    LOGGER_INIT.call_once(|| {
        android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Info)
                .with_tag("HyperVhNative"),
        );
    });
}

fn to_jstring(env: &mut JNIEnv<'_>, value: &str) -> jstring {
    match env.new_string(value) {
        Ok(s) => s.into_raw(),
        Err(err) => {
            log::error!("Failed to allocate JNI string: {err:?}");
            std::ptr::null_mut()
        }
    }
}

fn read_jstring(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Result<String, String> {
    if value.is_null() {
        return Ok(String::new());
    }
    env.get_string(value)
        .map(Into::into)
        .map_err(|e| format!("Lỗi đọc chuỗi JNI: {e}"))
}

fn error_json(msg: &str) -> String {
    json!({ "ok": false, "error": msg }).to_string()
}

fn ok_value_json<T: serde::Serialize>(val: T) -> Result<String, String> {
    let mut obj = serde_json::to_value(val).map_err(|e| format!("Lỗi mã hóa JSON: {e}"))?;
    if let Some(map) = obj.as_object_mut() {
        map.insert("ok".to_owned(), serde_json::Value::Bool(true));
    }
    Ok(obj.to_string())
}

fn bool_jni(v: bool) -> jboolean {
    if v { JNI_TRUE } else { JNI_FALSE }
}

fn run_json<F>(fallback_msg: &str, f: F) -> String
where
    F: FnOnce() -> Result<String, String>,
{
    catch_unwind(AssertUnwindSafe(f))
        .unwrap_or_else(|_| Err(fallback_msg.to_owned()))
        .unwrap_or_else(|e| error_json(&e))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeInspectMtz(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    mtz_path: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi nội bộ khi đọc gói theme", || {
        let path_str = read_jstring(&mut env, &mtz_path)?;
        ok_value_json(inspect_mtz(Path::new(&path_str))?)
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeVerifySha256(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    path: JString<'_>,
    expected_hex: JString<'_>,
) -> jboolean {
    init_logger_once();
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let p = read_jstring(&mut env, &path).ok()?;
        let exp = read_jstring(&mut env, &expected_hex).ok()?;
        verify_sha256(Path::new(&p), &exp).ok()
    }))
    .ok()
    .flatten()
    .unwrap_or(false);
    bool_jni(ok)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeAdbSetDiscoveredPort(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    port: jint,
) {
    init_logger_once();
    let _ = catch_unwind(AssertUnwindSafe(|| {
        set_discovered_tls_port(port);
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeAdbGetState(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi đọc trạng thái ADB", || {
        serde_json::to_string(&get_snapshot()).map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeAdbProbeSession(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_dir: JString<'_>,
    legacy_cached_port: jint,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi kiểm tra phiên ADB", || {
        let dir = read_jstring(&mut env, &key_dir)?;
        let snap = probe_session(Path::new(&dir), legacy_cached_port);
        serde_json::to_string(&snap).map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeAdbRequestUsbAuth(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_dir: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi xác thực Gỡ lỗi USB", || {
        let dir = read_jstring(&mut env, &key_dir)?;
        serde_json::to_string(&request_usb_auth(Path::new(&dir)))
            .map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeAdbExecSession(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_dir: JString<'_>,
    command: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi nội bộ khi thực thi lệnh ADB", || {
        let dir = read_jstring(&mut env, &key_dir)?;
        let cmd = read_jstring(&mut env, &command)?;
        let (res, snap) = exec_session(Path::new(&dir), &cmd)?;
        Ok(json!({
            "ok": true,
            "exit_code": res.exit_code,
            "stdout": res.stdout,
            "stderr": res.stderr,
            "state": snap.state,
            "active_port": snap.active_port
        })
        .to_string())
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeAdbPairSession(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_dir: JString<'_>,
    port: jint,
    pairing_code: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi nội bộ khi ghép nối ADB", || {
        let dir = read_jstring(&mut env, &key_dir)?;
        let code = read_jstring(&mut env, &pairing_code)?;
        let port_u16 = u16::try_from(port).map_err(|_| "Cổng ghép nối không hợp lệ".to_owned())?;
        pair_session(Path::new(&dir), port_u16, &code)?;
        Ok(json!({ "ok": true }).to_string())
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeIsSafeThemeId(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    theme_id: JString<'_>,
) -> jboolean {
    init_logger_once();
    let ok = catch_unwind(AssertUnwindSafe(|| {
        read_jstring(&mut env, &theme_id)
            .ok()
            .is_some_and(|s| is_safe_theme_id(&s))
    }))
    .unwrap_or(false);
    bool_jni(ok)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeNormalizePrimaryLocale(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        read_jstring(&mut env, &raw)
            .ok()
            .map(|s| normalize_primary_locale(&s))
            .unwrap_or_default()
    }))
    .unwrap_or_default();
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeFormatLocaleLabel(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    tag: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        read_jstring(&mut env, &tag)
            .ok()
            .map(|s| format_locale_label(&s))
            .unwrap_or_default()
    }))
    .unwrap_or_default();
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeDetectFactoryLocale(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_dir: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        read_jstring(&mut env, &key_dir)
            .ok()
            .map(|dir| detect_factory_locale(Path::new(&dir)))
            .unwrap_or_default()
    }))
    .unwrap_or_default();
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeSetDeviceLocale(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_dir: JString<'_>,
    locale_tag: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi đổi ngôn ngữ hệ thống", || {
        let dir = read_jstring(&mut env, &key_dir)?;
        let tag = read_jstring(&mut env, &locale_tag)?;
        let res = set_device_locale(Path::new(&dir), &tag)?;
        Ok(json!({
            "ok": true,
            "exit_code": res.exit_code,
            "stdout": res.stdout,
            "stderr": res.stderr
        })
        .to_string())
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGrantBackgroundExemptions(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_dir: JString<'_>,
    pkg: JString<'_>,
) -> jboolean {
    init_logger_once();
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let dir = read_jstring(&mut env, &key_dir).ok()?;
        let pkg_name = read_jstring(&mut env, &pkg).ok()?;
        Some(grant_background_guard_exemptions(Path::new(&dir), &pkg_name))
    }))
    .ok()
    .flatten()
    .unwrap_or(false);
    bool_jni(ok)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardMigrateLegacy(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
    request_json: JString<'_>,
) {
    init_logger_once();
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let dir = read_jstring(&mut env, &state_dir).ok()?;
        let raw = read_jstring(&mut env, &request_json).ok()?;
        let req: LegacyMigrationRequest = serde_json::from_str(&raw).ok()?;
        migrate_legacy_state(Path::new(&dir), &req);
        Some(())
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardGetState(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi đọc trạng thái chạy ngầm", || {
        let dir = read_jstring(&mut env, &state_dir)?;
        serde_json::to_string(&get_state_view(Path::new(&dir)))
            .map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardResolveTargetThemeId(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
    bundled_mtz_path: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        let dir = read_jstring(&mut env, &state_dir).ok()?;
        let mtz = read_jstring(&mut env, &bundled_mtz_path).ok()?;
        Some(resolve_target_theme_id(Path::new(&dir), Path::new(&mtz)))
    }))
    .ok()
    .flatten()
    .unwrap_or_default();
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardSetAutoKeep(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
    enabled: jboolean,
) -> jboolean {
    init_logger_once();
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let dir = read_jstring(&mut env, &state_dir).ok()?;
        Some(set_auto_keep_enabled(Path::new(&dir), enabled == JNI_TRUE))
    }))
    .ok()
    .flatten()
    .unwrap_or(false);
    bool_jni(ok)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardOnThemeInstalled(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
    theme_id: JString<'_>,
) -> jboolean {
    init_logger_once();
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let dir = read_jstring(&mut env, &state_dir).ok()?;
        let id = read_jstring(&mut env, &theme_id).ok()?;
        Some(on_theme_installed(Path::new(&dir), &id))
    }))
    .ok()
    .flatten()
    .unwrap_or(false);
    bool_jni(ok)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardOnStockReset(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
) {
    init_logger_once();
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let dir = read_jstring(&mut env, &state_dir).ok()?;
        on_stock_reset(Path::new(&dir), true);
        Some(())
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardRecordApplyTriggered(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
) {
    init_logger_once();
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let dir = read_jstring(&mut env, &state_dir).ok()?;
        record_apply_triggered(Path::new(&dir));
        Some(())
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardInspectLive(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request_json: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi kiểm tra trạng thái Việt hoá", || {
        let raw = read_jstring(&mut env, &request_json)?;
        let req: InspectLiveRequest =
            serde_json::from_str(&raw).map_err(|e| format!("Yêu cầu không hợp lệ: {e}"))?;
        let status = inspect_live_request(&req);
        serde_json::to_string(&status).map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardPlanAlarm(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi lập lịch báo thức canh ngầm", || {
        let dir = read_jstring(&mut env, &state_dir)?;
        serde_json::to_string(&plan_alarm_schedule(Path::new(&dir)))
            .map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardPlanRuntimeSync(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
    from_background: jboolean,
    service_running_fg: jboolean,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi đồng bộ vòng đời canh ngầm", || {
        let dir = read_jstring(&mut env, &state_dir)?;
        let plan = plan_runtime_sync(
            Path::new(&dir),
            from_background == JNI_TRUE,
            service_running_fg == JNI_TRUE,
        );
        serde_json::to_string(&plan).map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardMarkHealthy(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
) -> jboolean {
    init_logger_once();
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let dir = read_jstring(&mut env, &state_dir).ok()?;
        Some(mark_healthy_fast(Path::new(&dir)))
    }))
    .ok()
    .flatten()
    .unwrap_or(false);
    bool_jni(ok)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeTrimMemory(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    init_logger_once();
    let _ = catch_unwind(AssertUnwindSafe(trim_native_memory));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardPlanEvent(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
    action: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi lập lịch sự kiện nền", || {
        let dir = read_jstring(&mut env, &state_dir)?;
        let act = read_jstring(&mut env, &action)?;
        serde_json::to_string(&plan_trigger_event(Path::new(&dir), &act))
            .map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardBeginRestore(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request_json: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi khôi phục Việt hoá", || {
        let raw = read_jstring(&mut env, &request_json)?;
        let req: BeginRestoreRequest =
            serde_json::from_str(&raw).map_err(|e| format!("Yêu cầu không hợp lệ: {e}"))?;
        serde_json::to_string(&begin_restore(&req)).map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardFinishDirectRestore(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request_json: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi hoàn tất khôi phục Việt hoá", || {
        let raw = read_jstring(&mut env, &request_json)?;
        let req: FinishDirectRestoreRequest =
            serde_json::from_str(&raw).map_err(|e| format!("Yêu cầu không hợp lệ: {e}"))?;
        serde_json::to_string(&finish_direct_restore(&req))
            .map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeGuardPrepareImmediateRestore(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request_json: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi chuẩn bị áp dụng lại", || {
        let raw = read_jstring(&mut env, &request_json)?;
        let req: ImmediateRestoreRequest =
            serde_json::from_str(&raw).map_err(|e| format!("Yêu cầu không hợp lệ: {e}"))?;
        ok_value_json(prepare_immediate_restore(&req))
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeInstallBundledTheme(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request_json: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi nội bộ khi cài đặt giao diện", || {
        let raw = read_jstring(&mut env, &request_json)?;
        let req: InstallThemeRequest =
            serde_json::from_str(&raw).map_err(|e| format!("Yêu cầu không hợp lệ: {e}"))?;
        ok_value_json(install_bundled_theme(&req)?)
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeResetToStock(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request_json: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi nội bộ khi khôi phục cấu hình gốc", || {
        let raw = read_jstring(&mut env, &request_json)?;
        let req: ResetStockRequest =
            serde_json::from_str(&raw).map_err(|e| format!("Yêu cầu không hợp lệ: {e}"))?;
        ok_value_json(reset_to_stock(&req)?)
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeUpdaterCleanCache(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    updates_dir: JString<'_>,
) {
    init_logger_once();
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let dir = read_jstring(&mut env, &updates_dir).ok()?;
        clean_update_cache(Path::new(&dir));
        Some(())
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeUpdaterCheck(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    current_version: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi kiểm tra bản cập nhật", || {
        let cur = read_jstring(&mut env, &current_version)?;
        let res = check_for_update(&cur);
        trim_native_memory();
        ok_value_json(res?)
    });
    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeUpdaterDownloadAndVerify(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request_json: JString<'_>,
    listener: JObject<'_>,
) -> jstring {
    init_logger_once();
    let out = run_json("Lỗi tải bản cập nhật", || {
        let raw = read_jstring(&mut env, &request_json)?;
        let req: DownloadUpdateRequest =
            serde_json::from_str(&raw).map_err(|e| format!("Yêu cầu tải cập nhật không hợp lệ: {e}"))?;
        let has_listener = !listener.is_null();
        let verified = download_and_verify_in_cache(
            Path::new(&req.updates_dir),
            &req.current_version,
            &req.latest_tag,
            &req.apk_name,
            &req.apk_url,
            req.apk_size,
            &req.sums_url,
            |percent, label| {
                if !has_listener {
                    return;
                }
                let _ = env.with_local_frame(8, |env| {
                    let jlabel = env.new_string(label)?;
                    let _ = env.call_method(
                        &listener,
                        "onProgress",
                        "(ILjava/lang/String;)V",
                        &[JValue::Int(percent), JValue::Object(&jlabel)],
                    );
                    if env.exception_check().unwrap_or(false) {
                        let _ = env.exception_clear();
                    }
                    Ok::<(), jni::errors::Error>(())
                });
            },
        );
        trim_native_memory();
        ok_value_json(verified?)
    });
    to_jstring(&mut env, &out)
}
