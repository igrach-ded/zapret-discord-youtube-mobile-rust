//! JNI entry points used by the Android app (`ru.flowseal.zapret_mobile.Engine`).

use jni::objects::{JClass, JString};
use jni::JNIEnv;

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_mobile_Engine_start(
    mut _env: JNIEnv,
    _class: JClass,
    port: i32,
    strategy: i32,
) -> i32 {
    crate::engine::start(port as u16, strategy as usize)
}

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_mobile_Engine_stop(
    mut _env: JNIEnv,
    _class: JClass,
) -> i32 {
    crate::engine::stop()
}

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_mobile_Engine_running(
    mut _env: JNIEnv,
    _class: JClass,
) -> bool {
    crate::engine::running()
}

#[no_mangle]
pub unsafe extern "system" fn Java_ru_flowseal_zapret_mobile_Engine_stats(
    mut env: JNIEnv,
    _class: JClass,
) -> JString {
    let s = crate::engine::stats();
    env.new_string_utf(s).unwrap()
}
