//! System bar insets and Back events forwarded by the Android NativeActivity.

use std::ffi::c_void;
use std::sync::Mutex;

struct WindowState {
    context: Option<egui::Context>,
    insets: Option<[i32; 4]>,
    back_available: bool,
    back_pending: u8,
}

impl WindowState {
    const EMPTY: Self = Self {
        context: None,
        insets: None,
        back_available: false,
        back_pending: 0,
    };
}

static WINDOW: Mutex<WindowState> = Mutex::new(WindowState::EMPTY);

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeReset(
    _env: *mut c_void,
    _activity: *mut c_void,
) {
    *WINDOW.lock().unwrap() = WindowState::EMPTY;
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeSetInsets(
    _env: *mut c_void,
    _activity: *mut c_void,
    left: i32,
    top: i32,
    right: i32,
    bottom: i32,
) {
    let context = {
        let mut window = WINDOW.lock().unwrap();
        let new_insets = Some([left, top, right, bottom]);
        if window.insets == new_insets {
            return;
        }
        window.insets = new_insets;
        window.context.clone()
    };
    if let Some(context) = context {
        context.request_repaint();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeBack(
    _env: *mut c_void,
    _activity: *mut c_void,
) -> u8 {
    let context = {
        let mut window = WINDOW.lock().unwrap();
        if !window.back_available {
            return 0;
        }
        let Some(context) = window.context.clone() else { return 0 };
        window.back_pending = window.back_pending.saturating_add(1).min(2);
        context
    };
    context.request_repaint();
    1
}

pub(super) fn apply_window_insets(context: &egui::Context, raw: &mut egui::RawInput) {
    let insets = {
        let mut window = WINDOW.lock().unwrap();
        window.context = Some(context.clone());
        window.insets
    };
    let scale = raw.viewport().native_pixels_per_point.unwrap_or(1.0) * context.zoom_factor();
    let points = |px: i32| px.max(0) as f32 / scale.max(0.01);
    if let Some([left, top, right, bottom]) = insets {
        raw.safe_area_insets = Some(egui::SafeAreaInsets(egui::epaint::MarginF32 {
            left: points(left),
            right: points(right),
            top: points(top) + 4.0,
            bottom: points(bottom) + 4.0,
        }));
    } else {
        // NativeActivity may receive its first frame before Android delivers WindowInsets.
        let margin = raw.safe_area_insets.unwrap_or_default().0;
        raw.safe_area_insets = Some(egui::SafeAreaInsets(egui::epaint::MarginF32 {
            left: margin.left,
            right: margin.right,
            top: margin.top.max(28.0),
            bottom: margin.bottom.max(24.0),
        }));
    }
}

pub(super) fn set_back_available(available: bool) {
    WINDOW.lock().unwrap().back_available = available;
}

pub(super) fn take_back_presses() -> u8 {
    std::mem::take(&mut WINDOW.lock().unwrap().back_pending)
}
