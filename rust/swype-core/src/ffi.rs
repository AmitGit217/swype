//! C ABI + JNI boundary. Every function takes/returns UTF-8 JSON strings and never panics across
//! the boundary on bad input (bad input becomes an error or invalid-action JSON).

use crate::{action, screen, sha256, update};
use serde_json::{json, Value};
use std::ffi::{c_char, CStr, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};

fn guard<F: FnOnce() -> String>(f: F) -> String {
    catch_unwind(AssertUnwindSafe(f))
        .unwrap_or_else(|_| json!({"error": "internal panic"}).to_string())
}

fn action_json(raw: &str) -> String {
    let a = action::parse(raw);
    let mut v = a.to_json();
    if let Some(o) = v.as_object_mut() {
        o.insert("describe".into(), Value::String(a.describe()));
    }
    v.to_string()
}

fn plan_json(raw: &str, screen_len: i64) -> String {
    let len = if screen_len < 0 {
        None
    } else {
        Some(screen_len as usize)
    };
    action::validate_plan(raw, len).to_json().to_string()
}

fn newest_json(list: &str, current: &str) -> String {
    match update::newest_in_list(list) {
        Some(r) => {
            let cur = update::parse_version(Some(current));
            let mut v = r.to_json();
            if let Some(o) = v.as_object_mut() {
                o.insert(
                    "newer".into(),
                    Value::Bool(update::is_newer(Some(r.version), cur)),
                );
            }
            v.to_string()
        }
        None => "null".to_string(),
    }
}

fn version_json(raw: &str) -> String {
    match update::parse_version(Some(raw)) {
        Some(v) => json!({"version": v.to_string()}).to_string(),
        None => "null".to_string(),
    }
}

// ---------------------------------------------------------------- C ABI

unsafe fn read<'a>(p: *const c_char) -> Option<&'a str> {
    if p.is_null() {
        return None;
    }
    CStr::from_ptr(p).to_str().ok()
}

fn out(s: String) -> *mut c_char {
    CString::new(s.replace('\0', ""))
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

/// Library version, static string (do not free).
#[no_mangle]
pub extern "C" fn swype_core_version() -> *const c_char {
    concat!(env!("CARGO_PKG_VERSION"), "\0").as_ptr() as *const c_char
}

/// Parse one model reply (lenient, same rules as Kotlin AgentProtocol.parse). Returns JSON action.
///
/// # Safety
/// input must be null or a valid NUL-terminated UTF-8 string. Free the result with swype_core_free.
#[no_mangle]
pub unsafe extern "C" fn swype_core_parse_action(input: *const c_char) -> *mut c_char {
    out(guard(|| action_json(read(input).unwrap_or(""))))
}

/// Strict plan validation. screen_len < 0 disables the index bounds check.
///
/// # Safety
/// input must be null or a valid NUL-terminated UTF-8 string. Free the result with swype_core_free.
#[no_mangle]
pub unsafe extern "C" fn swype_core_validate_plan(
    input: *const c_char,
    screen_len: i64,
) -> *mut c_char {
    out(guard(|| plan_json(read(input).unwrap_or(""), screen_len)))
}

/// Screen scoring / pruning. Input: array of elements or {"elements":[...],"task":..,"limit":..,"screen":[w,h]}.
///
/// # Safety
/// input must be null or a valid NUL-terminated UTF-8 string. Free the result with swype_core_free.
#[no_mangle]
pub unsafe extern "C" fn swype_core_prune_screen(input: *const c_char) -> *mut c_char {
    out(guard(|| screen::prune_json(read(input).unwrap_or(""))))
}

/// Parse a version tag. Returns {"version":"x.y.z"} or null.
///
/// # Safety
/// input must be null or a valid NUL-terminated UTF-8 string. Free the result with swype_core_free.
#[no_mangle]
pub unsafe extern "C" fn swype_core_parse_version(input: *const c_char) -> *mut c_char {
    out(guard(|| version_json(read(input).unwrap_or(""))))
}

/// Newest installable APK release in a GitHub releases list, plus "newer" vs current version.
///
/// # Safety
/// Both pointers must be null or valid NUL-terminated UTF-8 strings. Free the result with swype_core_free.
#[no_mangle]
pub unsafe extern "C" fn swype_core_newest_release(
    list_json: *const c_char,
    current: *const c_char,
) -> *mut c_char {
    out(guard(|| {
        newest_json(read(list_json).unwrap_or(""), read(current).unwrap_or(""))
    }))
}

/// Lowercase hex SHA-256 of a UTF-8 string.
///
/// # Safety
/// input must be null or a valid NUL-terminated UTF-8 string. Free the result with swype_core_free.
#[no_mangle]
pub unsafe extern "C" fn swype_core_sha256_hex(input: *const c_char) -> *mut c_char {
    out(guard(|| {
        sha256::sha256_hex(read(input).unwrap_or("").as_bytes())
    }))
}

/// Free a string returned by this library.
///
/// # Safety
/// p must be null or a pointer returned by one of the swype_core_* functions, freed once.
#[no_mangle]
pub unsafe extern "C" fn swype_core_free(p: *mut c_char) {
    if !p.is_null() {
        drop(CString::from_raw(p));
    }
}

// ---------------------------------------------------------------- JNI (com.draven.phonecontroller.SwypeCore)

#[cfg(target_os = "android")]
mod jni_exports {
    use jni::objects::{JClass, JString};
    use jni::sys::{jint, jstring};
    use jni::JNIEnv;

    fn get(env: &mut JNIEnv, s: &JString) -> String {
        env.get_string(s).map(|v| v.into()).unwrap_or_default()
    }

    fn put(env: &mut JNIEnv, s: String) -> jstring {
        env.new_string(s)
            .map(|j| j.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }

    #[no_mangle]
    pub extern "system" fn Java_com_draven_phonecontroller_SwypeCore_nativeVersion<'l>(
        mut env: JNIEnv<'l>,
        _class: JClass<'l>,
    ) -> jstring {
        put(&mut env, crate::VERSION.to_string())
    }

    #[no_mangle]
    pub extern "system" fn Java_com_draven_phonecontroller_SwypeCore_nativeParseAction<'l>(
        mut env: JNIEnv<'l>,
        _class: JClass<'l>,
        input: JString<'l>,
    ) -> jstring {
        let s = get(&mut env, &input);
        let r = super::guard(|| super::action_json(&s));
        put(&mut env, r)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_draven_phonecontroller_SwypeCore_nativeValidatePlan<'l>(
        mut env: JNIEnv<'l>,
        _class: JClass<'l>,
        input: JString<'l>,
        screen_len: jint,
    ) -> jstring {
        let s = get(&mut env, &input);
        let r = super::guard(|| super::plan_json(&s, screen_len as i64));
        put(&mut env, r)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_draven_phonecontroller_SwypeCore_nativePruneScreen<'l>(
        mut env: JNIEnv<'l>,
        _class: JClass<'l>,
        input: JString<'l>,
    ) -> jstring {
        let s = get(&mut env, &input);
        let r = super::guard(|| crate::screen::prune_json(&s));
        put(&mut env, r)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_draven_phonecontroller_SwypeCore_nativeParseVersion<'l>(
        mut env: JNIEnv<'l>,
        _class: JClass<'l>,
        input: JString<'l>,
    ) -> jstring {
        let s = get(&mut env, &input);
        let r = super::guard(|| super::version_json(&s));
        put(&mut env, r)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_draven_phonecontroller_SwypeCore_nativeNewestRelease<'l>(
        mut env: JNIEnv<'l>,
        _class: JClass<'l>,
        list: JString<'l>,
        current: JString<'l>,
    ) -> jstring {
        let l = get(&mut env, &list);
        let c = get(&mut env, &current);
        let r = super::guard(|| super::newest_json(&l, &c));
        put(&mut env, r)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_draven_phonecontroller_SwypeCore_nativeSha256Hex<'l>(
        mut env: JNIEnv<'l>,
        _class: JClass<'l>,
        input: JString<'l>,
    ) -> jstring {
        let s = get(&mut env, &input);
        let r = super::guard(|| crate::sha256::sha256_hex(s.as_bytes()));
        put(&mut env, r)
    }
}
