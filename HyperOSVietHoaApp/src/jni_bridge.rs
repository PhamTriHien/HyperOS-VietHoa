use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::sync::Once;

use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jstring};
use serde_json::json;

use crate::adb_client::{exec_shell, probe_adb};
use crate::adb_pairing::pair_wireless;
use crate::mtz_importer::{
    build_install_script, build_reset_script, find_expected_sha256, inspect_mtz, is_newer_version,
    prepare_theme_data, verify_sha256,
};

static LOGGER_INIT: Once = Once::new();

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

fn error_json(msg: &str) -> String {
    json!({ "ok": false, "error": msg }).to_string()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeInspectMtz(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    mtz_path: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        let path_str: String = env
            .get_string(&mtz_path)
            .map_err(|e| format!("Lỗi đọc đường dẫn gói theme: {e}"))?
            .into();
        let summary = inspect_mtz(Path::new(&path_str))?;
        let mut obj =
            serde_json::to_value(summary).map_err(|e| format!("Lỗi đóng gói dữ liệu: {e}"))?;
        if let Some(map) = obj.as_object_mut() {
            map.insert("ok".to_owned(), serde_json::Value::Bool(true));
        }
        Ok::<String, String>(obj.to_string())
    }))
    .unwrap_or_else(|_| Err("Lỗi nội bộ khi đọc gói theme".to_owned()))
    .unwrap_or_else(|e| error_json(&e));

    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativePrepareThemeData(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    mtz_path: JString<'_>,
    staging_dir: JString<'_>,
    target_platform: jint,
    target_adapter: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        let mtz_str: String = env
            .get_string(&mtz_path)
            .map_err(|e| format!("Lỗi đọc đường dẫn gói theme: {e}"))?
            .into();
        let stage_str: String = env
            .get_string(&staging_dir)
            .map_err(|e| format!("Lỗi đọc thư mục tạm: {e}"))?
            .into();
        let adapter_str: String = env
            .get_string(&target_adapter)
            .map_err(|e| format!("Lỗi đọc phiên bản adapter: {e}"))?
            .into();
        let platform_u32 = u32::try_from(target_platform.max(0)).unwrap_or(0);
        let prepared = prepare_theme_data(
            Path::new(&mtz_str),
            Path::new(&stage_str),
            platform_u32,
            &adapter_str,
        )?;
        let mut obj = serde_json::to_value(prepared)
            .map_err(|e| format!("Lỗi đóng gói kết quả chuẩn bị: {e}"))?;
        if let Some(map) = obj.as_object_mut() {
            map.insert("ok".to_owned(), serde_json::Value::Bool(true));
        }
        Ok::<String, String>(obj.to_string())
    }))
    .unwrap_or_else(|_| Err("Lỗi nội bộ khi chuẩn bị dữ liệu chủ đề".to_owned()))
    .unwrap_or_else(|e| error_json(&e));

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
        let p: String = env.get_string(&path).ok()?.into();
        let exp: String = env.get_string(&expected_hex).ok()?.into();
        verify_sha256(Path::new(&p), &exp).ok()
    }))
    .ok()
    .flatten()
    .unwrap_or(false);

    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeBuildInstallScript(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    staging_data_dir: JString<'_>,
    staging_mtz_path: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        let data_str: String = env
            .get_string(&staging_data_dir)
            .map_err(|e| format!("Lỗi đọc staging_data_dir: {e}"))?
            .into();
        let mtz_str: String = env
            .get_string(&staging_mtz_path)
            .map_err(|e| format!("Lỗi đọc staging_mtz_path: {e}"))?
            .into();
        Ok::<String, String>(build_install_script(&data_str, &mtz_str))
    }))
    .unwrap_or_else(|_| Err(String::new()))
    .unwrap_or_default();

    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeBuildResetScript(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    current_theme_id: JString<'_>,
    last_theme_id: JString<'_>,
    mtz_sha1: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        let cur_id: String = env.get_string(&current_theme_id).ok().map(Into::into).unwrap_or_default();
        let last_id: String = env.get_string(&last_theme_id).ok().map(Into::into).unwrap_or_default();
        let sha1: String = env.get_string(&mtz_sha1).ok().map(Into::into).unwrap_or_default();
        build_reset_script(&cur_id, &last_id, &sha1)
    }))
    .unwrap_or_default();

    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeIsNewerVersion(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    current_version: JString<'_>,
    latest_tag: JString<'_>,
) -> jboolean {
    init_logger_once();
    let newer = catch_unwind(AssertUnwindSafe(|| {
        let cur: String = env.get_string(&current_version).ok()?.into();
        let lat: String = env.get_string(&latest_tag).ok()?.into();
        Some(is_newer_version(&cur, &lat))
    }))
    .ok()
    .flatten()
    .unwrap_or(false);

    if newer { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeFindExpectedSha256(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    sums_text: JString<'_>,
    asset_name: JString<'_>,
) -> jstring {
    init_logger_once();
    let found = catch_unwind(AssertUnwindSafe(|| {
        let sums: String = env.get_string(&sums_text).ok()?.into();
        let name: String = env.get_string(&asset_name).ok()?.into();
        find_expected_sha256(&sums, &name)
    }))
    .ok()
    .flatten()
    .unwrap_or_default();

    to_jstring(&mut env, &found)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeAdbProbe(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_dir: JString<'_>,
    host: JString<'_>,
    port: jint,
    allow_prompt: jboolean,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        let dir: String = env
            .get_string(&key_dir)
            .map_err(|e| format!("Lỗi đọc key_dir: {e}"))?
            .into();
        let host_str: String = env
            .get_string(&host)
            .map_err(|e| format!("Lỗi đọc host: {e}"))?
            .into();
        let port_u16 = u16::try_from(port).map_err(|_| "Cổng ADB không hợp lệ".to_owned())?;
        let res = probe_adb(Path::new(&dir), &host_str, port_u16, allow_prompt == JNI_TRUE);
        serde_json::to_string(&res).map_err(|e| format!("Lỗi mã hóa JSON: {e}"))
    }))
    .unwrap_or_else(|_| Err("Lỗi nội bộ khi kiểm tra ADB".to_owned()))
    .unwrap_or_else(|e| {
        json!({ "status": "ERROR", "banner": "", "error": e }).to_string()
    });

    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeAdbExec(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_dir: JString<'_>,
    host: JString<'_>,
    port: jint,
    command: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        let dir: String = env
            .get_string(&key_dir)
            .map_err(|e| format!("Lỗi đọc key_dir: {e}"))?
            .into();
        let host_str: String = env
            .get_string(&host)
            .map_err(|e| format!("Lỗi đọc host: {e}"))?
            .into();
        let cmd_str: String = env
            .get_string(&command)
            .map_err(|e| format!("Lỗi đọc lệnh ADB: {e}"))?
            .into();
        let port_u16 = u16::try_from(port).map_err(|_| "Cổng ADB không hợp lệ".to_owned())?;
        let res = exec_shell(Path::new(&dir), &host_str, port_u16, &cmd_str)?;
        Ok::<String, String>(
            json!({
                "ok": true,
                "exit_code": res.exit_code,
                "stdout": res.stdout,
                "stderr": res.stderr
            })
            .to_string(),
        )
    }))
    .unwrap_or_else(|_| Err("Lỗi nội bộ khi thực thi lệnh ADB".to_owned()))
    .unwrap_or_else(|e| error_json(&e));

    to_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_hypervh_mi_NativeThemeEngine_nativeAdbPair(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_dir: JString<'_>,
    host: JString<'_>,
    port: jint,
    pairing_code: JString<'_>,
) -> jstring {
    init_logger_once();
    let out = catch_unwind(AssertUnwindSafe(|| {
        let dir: String = env
            .get_string(&key_dir)
            .map_err(|e| format!("Lỗi đọc key_dir: {e}"))?
            .into();
        let host_str: String = env
            .get_string(&host)
            .map_err(|e| format!("Lỗi đọc host: {e}"))?
            .into();
        let code_str: String = env
            .get_string(&pairing_code)
            .map_err(|e| format!("Lỗi đọc mã ghép nối: {e}"))?
            .into();
        let port_u16 = u16::try_from(port).map_err(|_| "Cổng ghép nối không hợp lệ".to_owned())?;
        pair_wireless(Path::new(&dir), &host_str, port_u16, &code_str)?;
        Ok::<String, String>(json!({ "ok": true }).to_string())
    }))
    .unwrap_or_else(|_| Err("Lỗi nội bộ khi ghép nối ADB".to_owned()))
    .unwrap_or_else(|e| error_json(&e));

    to_jstring(&mut env, &out)
}
