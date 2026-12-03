//! Android media controls backed by the same player and queue as the main UI.

use std::collections::VecDeque;
use std::cell::RefCell;
use std::rc::Rc;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use jni::JNIEnv;
use jni::objects::JObject;
use jni::sys::jstring;
use serde::Serialize;
use souvlaki::MediaControlEvent;

use crate::audio::{AudioCmd, AudioHandle};

use super::App;

// The UI and audio queue stay on the same thread. In the background, winit calls
// this subset of the normal update without drawing to a suspended Android surface.
pub(super) struct BackgroundPlayer {
    app: Rc<RefCell<App>>,
    context: Rc<RefCell<Option<egui::Context>>>,
}

impl BackgroundPlayer {
    pub(super) fn new(app: App) -> Self {
        let app = Rc::new(RefCell::new(app));
        let weak = Rc::downgrade(&app);
        let context = Rc::new(RefCell::<Option<egui::Context>>::new(None));
        let background_context = context.clone();
        let mut last_frame: Option<(f64, Instant)> = None;
        winit::platform::android::set_vox_background_tick(move || {
            if TASK_REMOVED.load(Ordering::Acquire) { return false; }
            let Some(app) = weak.upgrade() else { return false };
            let Some(ctx) = background_context.borrow().clone() else { return false };
            let mut app = app.borrow_mut();
            let frame_time = ctx.input(|input| input.time);
            let (_, instant) = last_frame.filter(|(time, _)| *time == frame_time)
                .unwrap_or((frame_time, Instant::now()));
            last_frame = Some((frame_time, instant));
            let now = frame_time + instant.elapsed().as_secs_f64();
            super::android_vox::sync_library(&mut app);
            app.pump(&ctx, now);
            app.sync_sleep();
            app.sync_staged();
            app.skip_segments(&ctx, now);
            app.keep_looping(&ctx);
            if TASK_REMOVED.load(Ordering::Acquire) {
                app.audio.send(AudioCmd::Stop);
                return false;
            }
            sync(&app, &ctx);
            app.current().is_some() || app.play_pending.is_some()
        });
        Self { app, context }
    }
}

impl eframe::App for BackgroundPlayer {
    fn logic(&mut self, ctx: &egui::Context, frame: &mut eframe::Frame) {
        if self.context.borrow().is_none() {
            self.context.replace(Some(ctx.clone()));
        }
        self.app.borrow_mut().logic(ctx, frame);
    }

    fn ui(&mut self, ui: &mut egui::Ui, frame: &mut eframe::Frame) {
        self.app.borrow_mut().ui(ui, frame);
    }

    fn raw_input_hook(&mut self, ctx: &egui::Context, input: &mut egui::RawInput) {
        self.app.borrow_mut().raw_input_hook(ctx, input);
    }

    fn clear_color(&self, visuals: &egui::Visuals) -> [f32; 4] {
        self.app.borrow().clear_color(visuals)
    }

    fn persist_egui_memory(&self) -> bool {
        self.app.borrow().persist_egui_memory()
    }

    fn save(&mut self, storage: &mut dyn eframe::Storage) {
        self.app.borrow_mut().save(storage);
    }

    fn on_exit(&mut self, gl: Option<&eframe::glow::Context>) {
        self.app.borrow_mut().on_exit(gl);
    }
}

#[derive(Serialize)]
struct Track {
    id: String,
    title: String,
    artist: String,
    duration_ms: u64,
    artwork_url: Option<String>,
}

struct Session {
    track: Track,
    audio: AudioHandle,
    context: egui::Context,
    generation: u64,
    buffering: bool,
    buffering_at: Duration,
    resume_at: Option<Duration>,
    guest: bool,
    theme_accent: u32,
}

static TASK_REMOVED: AtomicBool = AtomicBool::new(false);

static SESSION: Mutex<Option<Session>> = Mutex::new(None);
static COMMANDS: Mutex<VecDeque<MediaControlEvent>> = Mutex::new(VecDeque::new());

pub(super) fn take_command() -> Option<MediaControlEvent> {
    COMMANDS.lock().unwrap().pop_front()
}

pub(super) fn sync(app: &App, context: &egui::Context) {
    let mut session = SESSION.lock().unwrap();
    if TASK_REMOVED.load(Ordering::Acquire) { return; }
    let Some(track) = app.current() else {
        *session = None;
        return;
    };

    let [r, g, b, _] = app.accent_color().to_array();
    let theme_accent = 0xff00_0000 | (u32::from(r) << 16) | (u32::from(g) << 8) | u32::from(b);
    if session.as_ref().is_none_or(|s| s.track.id != track.id) {
        *session = Some(Session {
            track: Track {
                id: track.id.clone(),
                title: track.title.clone(),
                artist: track.artist_line(),
                duration_ms: track.duration.map_or(0, |seconds| u64::from(seconds) * 1000),
                artwork_url: track.thumbs.iter().filter(|thumb| thumb.url.starts_with("https://")).min_by_key(|thumb| thumb.width.abs_diff(512)).map(|thumb| thumb.url.clone()),
            },
            audio: app.audio.clone(),
            context: context.clone(),
            generation: app.generation,
            buffering: app.buffering,
            buffering_at: app.buffering_at,
            resume_at: app.resume_at,
            guest: app.jam.guest(),
            theme_accent,
        });
    } else if let Some(session) = session.as_mut() {
        session.generation = app.generation;
        session.buffering = app.buffering;
        session.buffering_at = app.buffering_at;
        session.resume_at = app.resume_at;
        session.guest = app.jam.guest();
        session.theme_accent = theme_accent;
    }
}

#[derive(Serialize)]
struct Snapshot<'a> {
    #[serde(flatten)]
    track: &'a Track,
    playing: bool,
    buffering: bool,
    position_ms: u64,
    measured_duration_ms: Option<u64>,
    theme_accent: u32,
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_VoxPlaybackService_nativeMediaSnapshot(
    env: JNIEnv<'_>,
    _activity: JObject<'_>,
) -> jstring {
    let session = SESSION.lock().unwrap();
    let Some(session) = session.as_ref() else { return std::ptr::null_mut() };
    let audio = &session.audio.status;
    let buffering = session.buffering && !audio.started(session.generation);
    let playing = !buffering && audio.playing.load(Ordering::Relaxed) && session.resume_at.is_none();
    let position = session.resume_at.unwrap_or_else(|| {
        if buffering { session.buffering_at } else { audio.position_smooth() }
    });
    let snapshot = Snapshot {
        track: &session.track,
        theme_accent: session.theme_accent,
        playing,
        buffering,
        position_ms: position.as_millis() as u64,
        measured_duration_ms: audio.stream_duration(session.generation).map(|d| d.as_millis() as u64),
    };
    let Ok(json) = serde_json::to_string(&snapshot) else { return std::ptr::null_mut() };
    env.new_string(json).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_VoxPlaybackService_nativeMediaCommand(
    _env: JNIEnv<'_>,
    _activity: JObject<'_>,
    command: i32,
    position_ms: i64,
) {
    let session = {
        let session = SESSION.lock().unwrap();
        session.as_ref().map(|s| (s.audio.clone(), s.context.clone(),
            !s.guest && !s.buffering && s.resume_at.is_none()))
    };
    let Some((audio, context, direct)) = session else { return };
    match command {
        0 if direct => audio.send(AudioCmd::Resume),
        1 if direct => audio.send(AudioCmd::Pause),
        _ => {
            let event = match command {
                0 => MediaControlEvent::Play,
                1 => MediaControlEvent::Pause,
                2 => MediaControlEvent::Previous,
                3 => MediaControlEvent::Next,
                4 => MediaControlEvent::SetPosition(souvlaki::MediaPosition(Duration::from_millis(position_ms.max(0) as u64))),
                _ => return,
            };
            COMMANDS.lock().unwrap().push_back(event);
        }
    }
    context.request_repaint();
}

fn stop_removed_task() {
    TASK_REMOVED.store(true, Ordering::Release);
    if let Some(session) = SESSION.lock().unwrap().take() {
        session.audio.send(AudioCmd::Stop);
    }
    COMMANDS.lock().unwrap().clear();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeClearMedia(
    _env: JNIEnv<'_>, _: JObject<'_>,
) {
    stop_removed_task();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeOpenPlayback(
    _env: JNIEnv<'_>, _: JObject<'_>,
) {
    TASK_REMOVED.store(false, Ordering::Release);
}
