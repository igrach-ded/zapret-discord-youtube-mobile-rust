//! JNI entry points used by the Android app (`ru.flowseal.zapret_mobile.Engine`).
//!
//! These are exported from `libzapret_core.so`. The Kotlin `Engine` object
//! (`ru.flowseal.zapret_mobile.Engine`) calls them by their mangled names.
//!
//! JNI name-mangling rule that must not be "simplified" here:
//!   - dots in a fully-qualified class name become `_`
//!   - the literal character `_` in the class name must be escaped as `_1`
//! so `ru.flowseal.zapret_mobile.Engine` is exported as
//!   `Java_ru_flowseal_zapret_1mobile_Engine_<method>`
//! (not `_mobile`). The JVM looks for the escaped name, so the
//! unescaped names would never resolve — that was the real cause of the
//! "crashes when the bypass starts" crash (UnsatisfiedLinkError in
//! `Engine.start/stop/running/stats`).
//!
//! Uses the jni 0.22 FFI-safe pattern:
//!   `EnvUnowned` as the first argument (the unowned JVM env of the call),
//!   `JClass` for the static class argument, and `JString`/`JObject` for
//!   reference returns.
//!
//! Robustness notes:
//! - None of these functions is allowed to unwind across the FFI boundary:
//!   a panic there is a native crash (SIGABRT) with nothing in logcat.
//!   Every body below is therefore wrapped in `std::panic::catch_unwind`,
//!   which reports the panic but returns a safe fallback to the caller
//!   instead of killing the process.
//! - `stats()` additionally uses `with_env`, mirroring the jni 0.22
//!   documented pattern, because it is the one entry point that makes
//!   actual JNI calls.

use jni::errors::{LogErrorAndDefault, ThrowRuntimeExAndDefault};
use jni::objects::{JClass, JString};
use jni::EnvUnowned;

/// Run `f` and return its value, or `fallback` if the closure panics.
/// Rust panics unwinding across the FFI boundary abort the process, so
/// we convert them into a normal return value instead.
fn panic_safe<T>(fallback: T, f: impl FnOnce() -> T + std::panic::UnwindSafe) -> T {
    std::panic::catch_unwind(f).unwrap_or(fallback)
}

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_1mobile_Engine_start<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    port: i32,
    strategy: i32,
    log_path: JString<'caller>,
) -> i32 {
    // jni 0.22: `JString::try_to_string(env)` reads a Java String.
    // Any failure (including a panic) means "no logging" — never crash the
    // engine over a log path. `LogErrorAndDefault` logs and returns the
    // default String instead of throwing an exception at the JVM.
    let path = unowned_env
        .with_env(|env| log_path.try_to_string(env))
        .resolve::<LogErrorAndDefault>();
    panic_safe(-1, move || crate::engine::start(port as u16, strategy as usize, &path))
}

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_1mobile_Engine_stop<'caller>(
    _env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) -> i32 {
    panic_safe(-1, move || crate::engine::stop())
}

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_1mobile_Engine_running<'caller>(
    _env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) -> bool {
    panic_safe(false, move || crate::engine::running())
}

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_1mobile_Engine_stats<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) -> JString<'caller> {
    let s = panic_safe("Остановлено".to_string(), move || crate::engine::stats());
    unowned_env
        .with_env(|env| -> jni::errors::Result<_> {
            env.new_string(&s)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}
