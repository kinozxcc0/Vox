//! Connects Android microphone PCM to the existing song recognition pipeline.

use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::time::Duration;

use jni::JNIEnv;
use jni::objects::{JObject, JShortArray};
use jni::sys::{jboolean, jint};

use crate::recognize::capture::{Event, Tx};
use crate::recognize::Problem;

static PERMISSION: Mutex<Option<bool>> = Mutex::new(None);
static CAPTURE: Mutex<Option<(u32, Tx)>> = Mutex::new(None);
static NEXT_ID: AtomicU32 = AtomicU32::new(1);

pub(super) fn request_permission() -> bool {
    super::android_google::call_activity("requestRecognitionMic", None)
}

pub(super) fn take_permission() -> Option<bool> {
    PERMISSION.lock().unwrap().take()
}

pub(crate) fn record(stop: &AtomicBool, tx: &Tx) -> Result<(), Problem> {
    if stop.load(Ordering::Relaxed) {
        return Ok(());
    }
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    {
        let mut capture = CAPTURE.lock().unwrap();
        if capture.is_some() {
            return Err(Problem::NoDevice);
        }
        *capture = Some((id, tx.clone()));
    }
    let token = id.to_string();
    let started = super::android_google::call_activity("startRecognitionMic", Some(&token));
    if started {
        while !stop.load(Ordering::Relaxed) && !tx.is_closed() {
            std::thread::sleep(Duration::from_millis(30));
        }
        super::android_google::call_activity("stopRecognitionMic", Some(&token));
    }
    *CAPTURE.lock().unwrap() = None;
    if started { Ok(()) } else { Err(Problem::NoDevice) }
}

fn send(id: jint, event: Event) {
    if let Some((_, tx)) = CAPTURE.lock().unwrap().as_ref().filter(|(current, _)| *current == id as u32) {
        let _ = tx.send(event);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeRecognitionPermission(
    _env: JNIEnv<'_>, _activity: JObject<'_>, granted: jboolean,
) {
    *PERMISSION.lock().unwrap() = Some(granted != 0);
    super::android_google::repaint();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeRecognitionRate(
    _env: JNIEnv<'_>, _activity: JObject<'_>, id: jint, rate: jint,
) {
    if rate > 0 {
        send(id, Event::Rate(rate as u32));
    } else {
        send(id, Event::Failed(Problem::NoDevice));
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeRecognitionAudio(
    env: JNIEnv<'_>, _activity: JObject<'_>, id: jint, samples: JShortArray<'_>, count: jint,
) {
    if !(1..=4096).contains(&count) {
        return;
    }
    let mut buffer = vec![0i16; count as usize];
    if env.get_short_array_region(&samples, 0, &mut buffer).is_ok() {
        send(id, Event::Audio(buffer.into_iter().map(|sample| f32::from(sample) / 32768.0).collect()));
    }
}
