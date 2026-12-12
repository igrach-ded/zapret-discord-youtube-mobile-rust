//! JNI entry points used by the Android app (`ru.flowseal.zapret_mobile.Engine`).
//!
//! These are exported from `libzapret_core.so`. The Kotlin `Engine` object
//! (`ru.flowseal.zapret_mobile.Engine`) calls them by their mangled names.
//!
//! Uses the jni 0.22 FFI-safe pattern:
//!   `EnvUnowned` as the first argument (the unowned JVM env of the call),
//!   `JClass` for the static class argument, and `JString`/`JObject` for
//!   reference returns.

use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JString};
use jni::EnvUnowned;

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_mobile_Engine_start<'caller>(
    _env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    port: i32,
    strategy: i32,
) -> i32 {
    crate::engine::start(port as u16, strategy as usize)
}

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_mobile_Engine_stop<'caller>(
    _env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) -> i32 {
    crate::engine::stop()
}

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_mobile_Engine_running<'caller>(
    _env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) -> bool {
    crate::engine::running()
}

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_mobile_Engine_stats<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) -> JString<'caller> {
    let s = crate::engine::stats();
    unowned_env
        .with_env(|env| -> jni::errors::Result<_> {
            env.new_string(&s)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}
