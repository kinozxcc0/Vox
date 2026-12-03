//! Vox accounts and the Android library. YouTube playback uses the existing backend.

use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex};

use jni::JNIEnv;
use jni::objects::{JObject, JString};
use serde::Deserialize;
use serde_json::json;

use super::{Action, App, LibTab, android_google, widgets};
use crate::model::{Card, Target, Thumb, Track};
use crate::theme::{self, icon};

#[derive(Deserialize)]
struct Summary {
    id: String,
    title: String,
    #[serde(default)]
    covers: Vec<Track>,
}

#[derive(Deserialize)]
struct Playlist {
    id: String,
    title: String,
    tracks: Vec<Track>,
}

#[derive(Deserialize)]
struct Playback {
    tracks: Vec<Track>,
    shuffle: bool,
    #[serde(default)]
    download_id: String,
    #[serde(default)]
    title: String,
}

#[derive(Default, Deserialize)]
struct Snapshot {
    email: String,
    #[serde(default)]
    display_name: String,
    #[serde(default)]
    avatar: String,
    notice: String,
    playlists: Vec<Summary>,
    selection: Option<Playlist>,
    #[serde(default)]
    liked_tracks: Vec<Track>,
    #[serde(skip)]
    liked_ids: HashSet<String>,
    #[serde(default)]
    saved_cards: HashMap<String, Vec<Card>>,
    #[serde(default)]
    library_notice: String,
    #[serde(default)]
    library_error: String,
    playback: Option<Playback>,
}

struct View {
    ctx: Option<egui::Context>,
    snapshot: Option<Arc<Snapshot>>,
    playback: Vec<Playback>,
    library_error: Option<String>,
    opening_playlist: Option<String>,
}

static VIEW: Mutex<View> = Mutex::new(View {
    ctx: None, snapshot: None, playback: Vec::new(), library_error: None, opening_playlist: None,
});

pub(super) fn attach_context(ctx: &egui::Context) {
    VIEW.lock().unwrap().ctx = Some(ctx.clone());
}

fn snapshot() -> Arc<Snapshot> {
    VIEW.lock().unwrap().snapshot.clone().unwrap_or_default()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeVoxState(
    mut env: JNIEnv<'_>,
    _activity: JObject<'_>,
    payload: JString<'_>,
) {
    let Ok(text) = env.get_string(&payload).map(String::from) else { return };
    let Ok(mut next) = serde_json::from_str::<Snapshot>(&text) else {
        log::warn!("Vox account returned an invalid library response");
        return;
    };
    next.liked_ids = next.liked_tracks.iter().map(|track| track.id.clone()).collect();
    let ctx = {
        let mut view = VIEW.lock().unwrap();
        if view.snapshot.as_ref().is_none_or(|previous| previous.email != next.email) {
            view.playback.clear();
            view.library_error = None;
            view.opening_playlist = None;
        }
        if !next.email.is_empty() && let Some(playback) = next.playback.take() {
            view.playback.push(playback);
        }
        if !next.library_error.is_empty() {
            view.library_error = Some(std::mem::take(&mut next.library_error));
        }
        if view.opening_playlist.as_ref().is_some_and(|id| {
            next.selection.as_ref().is_some_and(|selection| &selection.id == id)
                || !next.notice.is_empty()
        }) {
            view.opening_playlist = None;
        }
        view.snapshot = Some(Arc::new(next));
        view.ctx.clone()
    };
    if let Some(ctx) = ctx {
        ctx.request_repaint();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeClearVox(
    _env: JNIEnv<'_>,
    _activity: JObject<'_>,
) {
    let mut view = VIEW.lock().unwrap();
    view.snapshot = None;
    view.playback.clear();
    view.library_error = None;
    view.opening_playlist = None;
}

fn send(mut value: serde_json::Value) {
    let argb = |c: egui::Color32| 0xff000000_u32 | (u32::from(c.r()) << 16) | (u32::from(c.g()) << 8) | u32::from(c.b());
    let ctx = VIEW.lock().unwrap().ctx.clone();
    let accent = ctx.and_then(|ctx| ctx.data(|d| d.get_temp::<egui::Color32>(egui::Id::unique("accent"))))
        .unwrap_or(egui::Color32::from_rgb(228, 90, 114));
    value["palette"] = json!({
        "panel": argb(theme::panel(1.0)), "text": argb(theme::text()), "accent": argb(accent)
    });
    if !android_google::call_activity("voxAccountCommand", Some(&value.to_string())) {
        let ctx = {
            let mut view = VIEW.lock().unwrap();
            view.snapshot = Some(Arc::new(Snapshot {
                notice: "Vox account is unavailable. Install the matching Android update.".into(),
                ..Snapshot::default()
            }));
            view.ctx.clone()
        };
        if let Some(ctx) = ctx {
            ctx.request_repaint();
        }
    }
}

fn command(action: &str) {
    send(json!({ "action": action }));
}

#[derive(serde::Serialize, serde::Deserialize)]
pub(super) struct PlaybackProfile {
    queue: Option<String>,
    resume: super::resume::Points,
}

pub(super) fn save_profile(app: &mut App) {
    let Some(scope) = app.vox_scope.clone() else { return };
    app.note_where_left();
    let profile = PlaybackProfile { queue: app.session_json(), resume: app.resume.clone() };
    app.vox_playback.insert(scope, profile);
}

fn sync_profile(app: &mut App, state: Option<&Snapshot>) {
    if state.is_none() && app.vox_scope.is_none() {
        return;
    }
    let scope = state.map_or_else(|| "guest".to_owned(), scope_for);
    if app.vox_scope.as_ref() == Some(&scope) {
        return;
    }
    // The first native snapshot may arrive after a tap. No previous account
    // was loaded in this process, so keep an explicitly started track.
    if app.vox_scope.is_none() && app.current().is_some() {
        app.local_history = super::android_history::History::load(app.backend.data_dir(), &scope);
        app.vox_scope = Some(scope);
        return;
    }
    save_profile(app);
    app.reset_profile_playback();
    let profile = app.vox_playback.remove(&scope);
    app.local_history = super::android_history::History::load(app.backend.data_dir(), &scope);
    app.vox_scope = Some(scope);
    app.back.clear();
    app.forward.clear();
    app.search = None;
    app.scoped.clear();
    app.search_all = None;
    if matches!(app.page, super::Page::Search(_) | super::Page::Playlist(_)) {
        app.go(super::Page::Home);
        app.back.clear();
    }
    app.search_text.clear();
    app.search_focused = false;
    app.suggestions = Default::default();
    app.suggest_sel = None;
    if let Some(profile) = profile {
        app.resume = profile.resume;
        if let Some(queue) = profile.queue {
            app.restore_session(&queue);
        }
    }
}

pub(super) fn sync_library(app: &mut App) {
    let (state, playback, error) = {
        let mut view = VIEW.lock().unwrap();
        (view.snapshot.clone(), std::mem::take(&mut view.playback), view.library_error.take())
    };
    sync_profile(app, state.as_deref());
    if let Some(state) = state {
        if app.liked != state.liked_ids {
            app.liked.clone_from(&state.liked_ids);
        }
    } else {
        app.liked.clear();
    }
    if let Some(error) = error {
        app.toast(error);
    }
    for request in playback {
        if request.tracks.is_empty() {
            app.toast("This playlist has no songs yet.");
        } else if !request.download_id.is_empty() {
            app.apply(Action::DownloadMany(Some(Target::Playlist(request.download_id)), request.title, Some(request.tracks)));
        } else {
            app.apply(if request.shuffle {
                Action::Shuffle(request.tracks)
            } else {
                Action::PlayFound(request.tracks, 0)
            });
        }
    }
}

pub(super) fn refresh_library() {
    if !snapshot().email.is_empty() {
        command("sync-library");
    }
}

pub(super) fn set_likes(app: &mut App, tracks: Vec<Track>, save: bool) {
    if snapshot().email.is_empty() {
        app.toast("Sign in to Vox from the profile sidebar.");
        return;
    }
    let mut items = Vec::new();
    for track in tracks {
        if !save && let Some(id) = &track.stands_for {
            items.push(json!({ "id": id }));
        }
        items.push(if save {
            json!({ "id": track.id, "payload": track })
        } else {
            json!({ "id": track.id })
        });
    }
    if !items.is_empty() {
        send(json!({ "action": "save-items", "kind": "song", "items": items, "save": save }));
    }
}

pub(super) fn saved(kind: &str, target: &Target) -> bool {
    snapshot().saved_cards.get(kind).is_some_and(|cards| cards.iter().any(|card| &card.target == target))
}

pub(super) fn set_card(app: &mut App, kind: &str, card: Card, save: bool) {
    if snapshot().email.is_empty() {
        app.toast("Sign in to Vox from the profile sidebar.");
        return;
    }
    let id = match &card.target {
        Target::Album(id) | Target::Artist(id) | Target::Playlist(id) => id,
        Target::Song(_) => return,
    };
    send(json!({
        "action": "save-items", "kind": kind, "save": save,
        "items": [{ "id": id, "payload": card }]
    }));
}

pub(super) fn owns_playlist(id: &str) -> bool {
    snapshot().playlists.iter().any(|playlist| playlist.id == id)
}

pub(super) fn playlist_command(action: &str, id: &str) {
    send(json!({ "action": action, "id": id }));
}

pub(super) fn playlist_menu(ui: &mut egui::Ui, id: &str, actions: &mut Vec<Action>) {
    for (glyph, label, command) in [
        (icon::LIST_PLUS, "Add songs", "add"),
        (icon::LIST_MUSIC, "Rename playlist", "rename"),
        (icon::SHUFFLE, "Shuffle play", "shuffle"),
        (icon::LINK, "Share playlist", "share"),
        (icon::DOWNLOAD, "Download playlist", "download"),
        (icon::TRASH_2, "Delete playlist", "delete"),
    ] {
        if widgets::menu_action(ui, Some(glyph), label) {
            actions.push(Action::VoxPlaylist(command, id.to_owned()));
        }
    }
}

pub(super) fn append_song(id: &str, track: Track) {
    send(json!({ "action": "append", "id": id, "tracks": [track] }));
}

pub(super) fn add_song_results(app: &mut App, ui: &mut egui::Ui, query: &str, playlist: &str, _now: f64) {
    ui.horizontal(|ui| {
        if widgets::icon_button(ui, icon::CHEVRON_LEFT, 20.0, "Back to playlists", false).clicked() {
            app.actions.push(Action::Go(super::Page::Library(LibTab::Playlists)));
        }
        ui.heading("Add songs");
    });
    let state = snapshot();
    let Some(results) = app.search.as_ref().filter(|results| results.query == query) else {
        if !query.trim().is_empty() { ui.spinner(); } else { note(ui, "Search for a song."); }
        return;
    };
    if results.tracks.is_empty() {
        note(ui, "No songs found.");
    }
    for track in &results.tracks {
        if app.hide_explicit && track.explicit { continue; }
        let already_added = state.selection.as_ref().is_some_and(|selection| {
            selection.id == playlist && selection.tracks.iter().any(|song| song.id == track.id)
        });
        ui.horizontal(|ui| {
            let (cover, _) = ui.allocate_exact_size(egui::Vec2::splat(40.0), egui::Sense::hover());
            widgets::paint_cover(ui, cover, &track.thumbs, 6.0, 1.0);
            let width = (ui.available_width() - 44.0).max(20.0);
            ui.add_sized([width, 44.0], egui::Label::new(track.title.as_str()).truncate());
            if !already_added && widgets::icon_button(ui, icon::LIST_PLUS, 18.0, "Add song", false).clicked() {
                append_song(playlist, track.clone());
            } else if already_added {
                ui.label("✓");
            }
        });
    }
    if state.notice == "Added to playlist." {
        note(ui, &state.notice);
    }
}

pub(super) fn open_playlist(id: &str) {
    VIEW.lock().unwrap().opening_playlist = Some(id.to_owned());
    send(json!({ "action": "open", "id": id }));
}

pub(super) fn play_playlist(id: &str, shuffle: bool) {
    send(json!({ "action": "play", "id": id, "shuffle": shuffle }));
}

pub(super) fn search_history_scope() -> String {
    scope_for(&snapshot())
}

fn scope_for(state: &Snapshot) -> String {
    let email = state.email.trim();
    if email.is_empty() {
        "guest".to_owned()
    } else {
        format!("account:{}", email.to_ascii_lowercase())
    }
}

pub(super) fn account_label() -> Option<String> {
    let state = snapshot();
    (!state.email.is_empty()).then(|| {
        if state.display_name.is_empty() { state.email.clone() } else { state.display_name.clone() }
    })
}

pub(super) fn avatar() -> Option<String> {
    let state = snapshot();
    (!state.email.is_empty() && !state.avatar.is_empty()).then(|| state.avatar.clone())
}

pub(super) fn account() {
    command("account");
}

pub(super) fn sign_out() {
    command("confirm-signout");
}

pub(super) fn pick_playlist(tracks: Vec<Track>) {
    send(json!({ "action": "pick", "tracks": tracks }));
}

pub(super) fn new_playlist(tracks: Vec<Track>) {
    send(json!({ "action": "new", "tracks": tracks }));
}

pub(super) fn playlist_open() -> bool {
    let view = VIEW.lock().unwrap();
    view.opening_playlist.is_some() || view.snapshot.as_ref().is_some_and(|state| state.selection.is_some())
}

pub(super) fn close_playlist() {
    VIEW.lock().unwrap().opening_playlist = None;
    command("close");
}

pub(super) fn remove_tracks(rows: &[usize]) {
    let state = snapshot();
    if let Some(playlist) = &state.selection {
        for track in rows.iter().filter_map(|&i| playlist.tracks.get(i)) {
            send(json!({ "action": "remove-track", "id": playlist.id, "video": track.id }));
        }
    }
}

fn note(ui: &mut egui::Ui, message: &str) {
    widgets::note(ui, message, theme::regular(13.0), theme::text_dim());
}

fn track_rows(app: &mut App, ui: &mut egui::Ui, tracks: &[Track], removable: bool) {
    let current = app.current_id().map(str::to_owned);
    let playing = app.playing();
    let accent = app.accent_color();
    let time = ui.input(|i| i.time);
    widgets::visible_rows(ui, tracks.len(), |ui, i| {
        let track = &tracks[i];
        let current = current.as_deref() == Some(track.id.as_str());
        let options = widgets::RowOpts {
            number: None, show_album: false, plays_col: false, current, playing: current && playing,
            accent, time, liked: app.liked.contains(&track.id), added: None, pick: false, selected: None,
            remove: removable.then_some(i), queue_remove: None, queue_order: None,
        };
        if widgets::track_row(ui, track, &options, &mut app.actions).clicked() {
            app.actions.push(Action::PlayFound(tracks.to_vec(), i));
        }
    });
}

fn cards(app: &mut App, ui: &mut egui::Ui, cards: impl IntoIterator<Item = Card>) {
    let gap = 12.0;
    let width = ((ui.available_width() - gap) / 2.0).clamp(72.0, 180.0);
    ui.horizontal_wrapped(|ui| {
        ui.spacing_mut().item_spacing = egui::vec2(gap, 18.0);
        for card in cards {
            let id = match &card.target {
                Target::Album(id) | Target::Playlist(id) | Target::Artist(id) => id.as_str(),
                Target::Song(track) => track.id.as_str(),
            };
            ui.push_id(id, |ui| widgets::card(ui, &card, width, false, None, &mut app.actions));
        }
    });
}

pub(super) fn paint_card_cover(ui: &egui::Ui, rect: egui::Rect, id: &str, radius: f32) -> bool {
    let state = snapshot();
    let Some(playlist) = state.playlists.iter().find(|playlist| playlist.id == id) else { return false; };
    paint_playlist_cover(ui, rect, &playlist.covers, radius);
    true
}

fn paint_playlist_cover(ui: &egui::Ui, rect: egui::Rect, tracks: &[Track], radius: f32) {
    let covers: Vec<&[Thumb]> = tracks.iter().take(4).filter_map(|track| {
        (!track.thumbs.is_empty()).then_some(track.thumbs.as_slice())
    }).collect();
    let mid = rect.center();
    let (left, right) = (rect.with_max_x(mid.x), rect.with_min_x(mid.x));
    let tiles = match covers.len() {
        2 => vec![left, right],
        3 => vec![left, right.with_max_y(mid.y), right.with_min_y(mid.y)],
        4 => vec![left.with_max_y(mid.y), right.with_max_y(mid.y), left.with_min_y(mid.y), right.with_min_y(mid.y)],
        _ => {
            widgets::paint_cover(ui, rect, covers.first().copied().unwrap_or_default(), radius, 1.0);
            return;
        }
    };
    for (slot, images) in tiles.into_iter().zip(covers) {
        widgets::paint_cover(ui, slot.shrink(1.0), images, 3.5, 1.0);
    }
}

fn playlist_detail(app: &mut App, ui: &mut egui::Ui, playlist: &Playlist) {
    ui.horizontal(|ui| {
        if widgets::icon_button(ui, icon::CHEVRON_LEFT, 20.0, "Back to playlists", false).clicked() {
            close_playlist();
        }
        ui.label(egui::RichText::new("Playlist").font(theme::semibold(16.0)).color(theme::text()));
        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
            let more = widgets::icon_button(ui, icon::ELLIPSIS_VERTICAL, 20.0, "Playlist options", false);
            widgets::menu_popup(&more).show(|ui| {
                widgets::menu_body(ui, 190.0);
                playlist_menu(ui, &playlist.id, &mut app.actions);
            });
        });
    });
    ui.add_space(8.0);
    ui.vertical_centered(|ui| {
        let size = ui.available_width().clamp(72.0, 210.0);
        let (rect, _) = ui.allocate_exact_size(egui::Vec2::splat(size), egui::Sense::hover());
        paint_playlist_cover(ui, rect, &playlist.tracks, theme::card_radius());
        ui.add_space(8.0);
        ui.heading(&playlist.title);
        note(ui, &format!("{} songs", playlist.tracks.len()));
    });
    ui.add_space(8.0);
    let tracks = &playlist.tracks;
    ui.horizontal_wrapped(|ui| {
        ui.add_enabled_ui(!tracks.is_empty(), |ui| {
            if widgets::pill(ui, "Play", Some(icon::PLAY), true).clicked() {
                app.actions.push(Action::PlayFound(tracks.clone(), 0));
            }
            if widgets::pill(ui, "Shuffle", Some(icon::SHUFFLE), false).clicked() {
                app.actions.push(Action::Shuffle(tracks.clone()));
            }
        });
    });
    if tracks.is_empty() {
        ui.add_space(12.0);
        empty_library(ui);
    }
    track_rows(app, ui, tracks, true);
}

pub(super) fn empty_library_id() -> egui::Id {
    egui::Id::unique("vox-library-empty")
}

pub(super) fn empty_library(ui: &mut egui::Ui) {
    use egui::{Align2, Stroke, pos2, vec2};
    ui.data_mut(|data| data.insert_temp(empty_library_id(), true));
    let clip = ui.clip_rect().intersect(ui.ctx().content_rect());
    let top = ui.cursor().min.y.max(clip.top());
    let bottom = (clip.bottom() - super::shell::MOBILE_NAV_HEIGHT
        - super::shell::MOBILE_PLAYER_HEIGHT).max(top);
    let label = pos2(clip.center().x, top + (bottom - top) * 0.44);
    let corner = pos2(clip.right() - 4.0, top + 4.0);
    let stroke = Stroke::new(1.15, theme::glass(0.30));
    let p = ui.painter();
    let point = |spoke: usize, radius: f32| {
        let angle = std::f32::consts::FRAC_PI_2 * spoke as f32 / 7.0;
        corner + vec2(-angle.cos(), angle.sin()) * radius
    };
    for spoke in 0..=7 {
        p.line_segment([corner, point(spoke, 76.0)], stroke);
    }
    for radius in [14.0, 26.0, 39.0, 53.0, 68.0] {
        for spoke in 0..7 {
            let a = point(spoke, radius);
            let b = point(spoke + 1, radius);
            let mid = corner + (a.lerp(b, 0.5) - corner) * 0.94;
            p.add(egui::Shape::line(vec![a, mid, b], stroke));
        }
    }
    p.text(label, Align2::CENTER_CENTER, "Nothing in Here", theme::semibold(17.0), theme::text_dim());
}

pub(super) fn library(app: &mut App, ui: &mut egui::Ui, tab: LibTab) {
    let state = snapshot();
    if state.email.is_empty() {
        empty_library(ui);
        return;
    }
    if tab == LibTab::Playlists {
        let opening = VIEW.lock().unwrap().opening_playlist.clone();
        if let Some(id) = opening {
            ui.horizontal(|ui| {
                if widgets::icon_button(ui, icon::CHEVRON_LEFT, 20.0, "Back to playlists", false).clicked() {
                    close_playlist();
                }
                let title = state.playlists.iter().find(|playlist| playlist.id == id)
                    .map_or("Playlist", |playlist| playlist.title.as_str());
                ui.heading(title);
                ui.spinner();
            });
        } else if let Some(playlist) = &state.selection {
            playlist_detail(app, ui, playlist);
        } else {
            ui.add_space(16.0);
            let own = state.playlists.iter().map(|playlist| Card {
                title: playlist.title.clone(),
                subtitle: "Vox playlist".into(),
                thumbs: playlist.covers.first().map(|track| track.thumbs.clone()).unwrap_or_default(),
                target: Target::Playlist(playlist.id.clone()),
                round: false,
                links: Vec::new(),
            });
            let saved = state.saved_cards.get("playlist").into_iter().flatten();
            if state.playlists.is_empty() && saved.clone().next().is_none() {
                empty_library(ui);
            }
            cards(app, ui, own.chain(saved.cloned()));
        }
        if !state.notice.is_empty() && !state.notice.starts_with("Signed in") {
            note(ui, &state.notice);
        }
        return;
    }
    let tracks = &state.liked_tracks;
    ui.horizontal_wrapped(|ui| {
        if tab == LibTab::Songs && !tracks.is_empty() {
            ui.scope(|ui| {
                if widgets::pill(ui, "Play", Some(icon::PLAY), true).clicked() {
                    app.actions.push(Action::PlayFound(tracks.clone(), 0));
                }
                if widgets::pill(ui, "Shuffle", Some(icon::SHUFFLE), false).clicked() {
                    app.actions.push(Action::Shuffle(tracks.clone()));
                }
            });
        }
    });
    if !state.library_notice.is_empty() {
        note(ui, &state.library_notice);
    }
    if tab == LibTab::Songs {
        if tracks.is_empty() { empty_library(ui); }
        else { track_rows(app, ui, tracks, false); }
    } else {
        let kind = match tab {
            LibTab::Albums => "album",
            LibTab::Artists => "artist",
            LibTab::Podcasts => "podcast",
            _ => return,
        };
        if let Some(items) = state.saved_cards.get(kind).filter(|items| !items.is_empty()) {
            cards(app, ui, items.iter().cloned());
        } else if state.library_notice.is_empty() {
            empty_library(ui);
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_ytmandroid_YtmNativeActivity_nativeImportSong(
    mut env: JNIEnv<'_>, _: JObject<'_>, path: JString<'_>, title: JString<'_>, duration_ms: jni::sys::jlong,
) -> jni::sys::jboolean {
    let Ok(path) = env.get_string(&path).map(String::from) else { return 0 };
    let Ok(title) = env.get_string(&title).map(String::from) else { return 0 };
    match crate::downloads::import_android(std::path::Path::new(&path), title, duration_ms.max(0) as u64) {
        Ok(()) => {
            let ctx = VIEW.lock().unwrap().ctx.clone();
            if let Some(ctx) = ctx { ctx.request_repaint(); }
            1
        }
        Err(error) => {
            log::warn!("Vox audio import failed: {error}");
            0
        }
    }
}

pub(super) fn new_playlist_button(ui: &mut egui::Ui) {
    if widgets::pill(ui, "New playlist", None, true).clicked() {
        command("new");
    }
}
