//! JNI activity bridge for the Vox account, microphone, and Android integration.

use std::sync::{Arc, Mutex};

use jni::objects::{GlobalRef, JObject, JString, JValue};
use jni::{JNIEnv, JavaVM};

static COUNTRY: Mutex<Option<String>> = Mutex::new(None);
static VERSION_NAME: Mutex<Option<String>> = Mutex::new(None);
static LIGHT_DEVICE: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeVoxLightDevice(
    _env: JNIEnv<'_>, _: JObject<'_>, low_ram: jni::sys::jboolean,
) {
    LIGHT_DEVICE.store(low_ram != 0, std::sync::atomic::Ordering::Relaxed);
}

pub(super) fn suggested_theme() -> &'static str {
    if LIGHT_DEVICE.load(std::sync::atomic::Ordering::Relaxed) { "classic" } else { "minimal" }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeVoxVersion(
    mut env: JNIEnv<'_>, _: JObject<'_>, value: JString<'_>,
) {
    let Ok(name) = env.get_string(&value).map(String::from) else { return };
    *VERSION_NAME.lock().unwrap() = (!name.is_empty()).then_some(name);
}

pub(super) fn version_name() -> Option<String> {
    VERSION_NAME.lock().unwrap().clone()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeVoxCountry(
    mut env: JNIEnv<'_>, _: JObject<'_>, value: JString<'_>,
) {
    let Ok(value) = env.get_string(&value).map(String::from) else { return };
    *COUNTRY.lock().unwrap() = Some(value);
}

pub(super) fn device_country() -> Option<String> {
    COUNTRY.lock().unwrap().clone()
}

#[derive(Clone)]
struct Activity {
    vm: Arc<JavaVM>,
    object: GlobalRef,
}

struct Session {
    activity: Option<Activity>,
    context: Option<egui::Context>,
}

static SESSION: Mutex<Session> = Mutex::new(Session { activity: None, context: None });

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeAttachGoogle(
    env: JNIEnv<'_>,
    activity: JObject<'_>,
) {
    let Ok(vm) = env.get_java_vm() else { return };
    let Ok(object) = env.new_global_ref(activity) else { return };
    let previous = {
        let mut session = SESSION.lock().unwrap();
        session.activity.replace(Activity { vm: Arc::new(vm), object })
    };
    drop(previous);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeDetachGoogle(
    _env: JNIEnv<'_>,
    _activity: JObject<'_>,
) {
    let previous = {
        let mut session = SESSION.lock().unwrap();
        session.context = None;
        session.activity.take()
    };
    drop(previous);
}

pub(super) fn repaint() {
    let context = SESSION.lock().unwrap().context.clone();
    if let Some(context) = context {
        context.request_repaint();
    }
}

pub(super) fn attach_context(context: &egui::Context) {
    SESSION.lock().unwrap().context = Some(context.clone());
}

pub(super) fn auto_update_enabled() -> bool {
    let activity = SESSION.lock().unwrap().activity.clone();
    let Some(activity) = activity else { return true };
    let Ok(mut env) = activity.vm.attach_current_thread() else { return true };
    match env.call_method(activity.object.as_obj(), "isVoxAutoUpdateEnabled", "()Z", &[]) {
        Ok(value) => value.z().unwrap_or(true),
        Err(_) => {
            let _ = env.exception_clear();
            true
        }
    }
}

pub(super) fn call_activity(method: &str, argument: Option<&str>) -> bool {
    let activity = SESSION.lock().unwrap().activity.clone();
    activity.is_some_and(|activity| {
        let Ok(mut env) = activity.vm.attach_current_thread() else { return false };
        let result = if let Some(value) = argument {
            let Ok(value) = env.new_string(value) else { return false };
            let value = JObject::from(value);
            env.call_method(activity.object.as_obj(), method, "(Ljava/lang/String;)V", &[JValue::Object(&value)])
        } else {
            env.call_method(activity.object.as_obj(), method, "()V", &[])
        };
        match result {
            Ok(_) => true,
            Err(_) => {
                let _ = env.exception_clear();
                false
            }
        }
    })
}
