//! Local playback history for the current Vox profile.

use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use egui::{RichText, Ui};
use serde::{Deserialize, Serialize};

use crate::model::Track;
use crate::theme;

use super::{Action, App, pages::Rows, widgets};

#[derive(Deserialize, Serialize)]
struct Play {
    when: i64,
    track: Track,
}

pub(super) struct History {
    path: PathBuf,
    plays: Vec<Play>,
    generation: Option<u64>,
}

impl History {
    pub(super) fn load(data_dir: &Path, scope: &str) -> Self {
        use sha2::{Digest, Sha256};
        let profile = Sha256::digest(scope.as_bytes());
        let path = data_dir.join(format!("playback-history-{profile:x}.jsonl"));
        let plays = std::fs::File::open(&path).ok().map_or_else(Vec::new, |file| {
            BufReader::new(file).lines().map_while(Result::ok)
                .filter_map(|line| serde_json::from_str(&line).ok()).collect()
        });
        Self { path, plays, generation: None }
    }

    fn push(&mut self, generation: u64, track: Track) {
        let when = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs() as i64;
        let play = Play { when, track };
        let result = (|| -> anyhow::Result<()> {
            let mut entry = vec![b'\n'];
            serde_json::to_writer(&mut entry, &play)?;
            entry.push(b'\n');
            std::fs::OpenOptions::new().create(true).append(true).open(&self.path)?.write_all(&entry)?;
            Ok(())
        })();
        if let Err(error) = result {
            log::warn!("could not save Android playback history: {error:#}");
        }
        self.generation = Some(generation);
        self.plays.push(play);
    }
}

pub(super) fn record(app: &mut App) {
    let generation = app.generation;
    if app.local_history.generation != Some(generation)
        && app.audio.status.started(generation)
        && let Some(track) = app.playing_track().cloned()
    {
        app.local_history.push(generation, track);
    }
}

fn local_date(seconds: i64) -> String {
    let time = seconds as libc::time_t;
    let mut date = std::mem::MaybeUninit::<libc::tm>::uninit();
    let result = unsafe { libc::localtime_r(&time, date.as_mut_ptr()) };
    if result.is_null() {
        return crate::tr!("android-history-unknown-date").to_owned();
    }
    let date = unsafe { date.assume_init() };
    let month = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]
        .get(date.tm_mon as usize).copied().unwrap_or("?");
    format!("{month} {}, {}", date.tm_mday, date.tm_year + 1900)
}

pub(super) fn page(app: &mut App, ui: &mut Ui, now: f64) {
    ui.label(RichText::new(crate::tr!("nav-history")).font(theme::bold(26.0)));
    ui.add_space(8.0);
    let rows = Rows::new(app, now);
    let mut last_day = None;
    let mut seen = std::collections::HashSet::new();
    for (index, play) in app.local_history.plays.iter().enumerate().rev() {
        if !rows.shows(&play.track) {
            continue;
        }
        let day = local_date(play.when);
        if !seen.insert((day.clone(), play.track.id.as_str())) {
            continue;
        }
        if last_day.as_ref() != Some(&day) {
            ui.add_space(8.0);
            ui.label(RichText::new(&day).font(theme::semibold(15.0)).color(theme::text_dim()));
            last_day = Some(day);
        }
        let options = rows.opts(&app.liked, &play.track, None, false);
        if ui.push_id(index, |ui| widgets::track_row(ui, &play.track, &options, &mut app.actions)).inner.clicked() {
            app.actions.push(Action::Play(vec![play.track.clone()], 0));
        }
    }
    if last_day.is_none() {
        ui.label(RichText::new(crate::tr!("android-history-empty")).color(theme::text_dim()));
    }
}
