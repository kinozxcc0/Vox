import { categoryLabels, dateLabel, element, feedback, request } from './ui.js';

const songs = [
  { name: 'Man I Need', artist: 'Olivia Dean', artwork: 'art-olivia', duration: 184 },
  { name: 'After Hours', artist: 'Night Signals', artwork: 'art-three', duration: 224 },
  { name: 'Blue Lines', artist: 'Pale Coast', artwork: 'art-two', duration: 187 },
];
const screens = Object.fromEntries(['home', 'explore', 'library', 'player'].map(
  (name) => [name, document.querySelector(`#phone-${name}`)],
));
const appbar = document.querySelector('#phone-appbar');
const browseNav = document.querySelector('#phone-footer .phone-nav');
const playerNav = document.querySelector('#player-nav');
const modeButtons = [...playerNav.querySelectorAll('[data-player-view]')];
const lyricContainer = document.querySelector('#lyric-lines');
const lyrics = [
  ['Already gave you the time and the place', 'The city glows beyond the window', 'The night is moving slowly'],
  ['Streetlights fade behind me', 'Midnight hums in silver', 'The quiet keeps me company', 'I follow where it goes'],
  ['Blue lines across the water', 'The city slips away', 'We count the passing lanterns', 'And drift into the day'],
];
let lyricIndex = -1;
function renderLyrics() {
  const lines = lyrics[trackIndex];
  const index = Math.floor(seek.valueAsNumber / 4) % lines.length;
  if (index === lyricIndex) return;
  lyricIndex = index;
  lyricContainer.replaceChildren(...[0, 1, 2].map((offset) => {
    const line = element('p', lines[(index + offset) % lines.length]);
    if (!offset) line.setAttribute('aria-current', 'true');
    return line;
  }));
}
function showPlayerView(mode) {
  for (const button of modeButtons) {
    const name = button.dataset.playerView;
    const selected = mode === name;
    document.querySelector(`#player-${name}`).hidden = !selected;
    button.setAttribute('aria-pressed', String(selected));
    if (selected) document.querySelector('#player-mode-title').textContent = button.textContent.trim();
  }
}
modeButtons.forEach((button) => button.addEventListener('click', () => showPlayerView(button.dataset.playerView)));
const seek = document.querySelector('#seek');
const position = document.querySelector('#time');
const duration = document.querySelector('#duration');
const playerArt = document.querySelector('.player-art');
const miniArt = document.querySelector('#mini-art');
const playButtons = [document.querySelector('#mini-play')];
const tabs = [...document.querySelectorAll('[data-screen]')];
const openPlayer = document.querySelector('#open-player');
const closePlayer = document.querySelector('#close-player');
let activeTab = 'home';
let trackIndex = 0;
let playback;

function showScreen(name) {
  if (name !== 'player') activeTab = name;
  for (const [key, screen] of Object.entries(screens)) screen.hidden = key !== name;
  appbar.hidden = browseNav.hidden = name === 'player';
  playerNav.hidden = name !== 'player';
  tabs.forEach((tab) => tab.setAttribute('aria-pressed', String(tab.dataset.screen === activeTab)));
}

function formatTime(seconds) {
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
}
function setTrack(index) {
  trackIndex = (index + songs.length) % songs.length;
  const track = songs[trackIndex];
  document.querySelector('#mini-track').textContent = track.name;
  document.querySelector('#mini-artist').textContent = track.artist;
  playerArt.className = `player-art phone-art ${track.artwork}`;
  miniArt.className = `phone-art ${track.artwork}`;
  document.querySelector('.phone-screen').dataset.artwork = track.artwork;
  seek.max = track.duration;
  seek.value = 0;
  position.textContent = '0:00';
  duration.textContent = formatTime(track.duration);
  lyricIndex = -1;
  renderLyrics();
  document.querySelectorAll('#player-queue .phone-song').forEach((button, index) => {
    button.setAttribute('aria-current', String(index === trackIndex));
  });
}
function renderPlayback(playing) {
  document.querySelector('#phone').classList.toggle('is-playing', playing);
  for (const button of playButtons) {
    button.setAttribute('aria-pressed', String(playing));
    button.setAttribute('aria-label', playing ? 'Pause preview animation' : 'Play preview animation');
  }
}
function stopPreview() {
  clearInterval(playback);
  playback = undefined;
  renderPlayback(false);
}
function togglePlayback() {
  if (playback) return stopPreview();
  renderPlayback(true);
  playback = setInterval(() => {
    if (seek.valueAsNumber >= Number(seek.max)) return setTrack(trackIndex + 1);
    seek.value = seek.valueAsNumber + 1;
    position.textContent = formatTime(seek.valueAsNumber);
    renderLyrics();
  }, 1000);
}

for (const list of document.querySelectorAll('[data-track-list]')) {
  list.append(...songs.map((song, index) => {
    const button = element('button', null, 'phone-song');
    button.type = 'button';
    const text = element('span');
    text.append(element('strong', song.name), element('small', song.artist));
    const action = element('span', '▸', 'phone-song-action');
    action.setAttribute('aria-hidden', 'true');
    button.append(element('span', null, `phone-art ${song.artwork}`), text, action);
    button.addEventListener('click', () => {
      setTrack(index);
      showScreen('player');
      if (list.closest('#player-queue')) return;
      showPlayerView('artwork');
      modeButtons[0].focus();
    });
    return button;
  }));
}
setTrack(0);
seek.addEventListener('input', () => {
  position.textContent = formatTime(seek.valueAsNumber);
  renderLyrics();
});
document.querySelectorAll('[data-skip]').forEach((button) => {
  button.addEventListener('click', () => setTrack(trackIndex + Number(button.dataset.skip)));
});
playButtons.forEach((button) => button.addEventListener('click', togglePlayback));
document.addEventListener('visibilitychange', () => { if (document.hidden) stopPreview(); });
tabs.forEach((button) => button.addEventListener('click', () => showScreen(button.dataset.screen)));
function openNowPlaying() {
  showScreen('player');
  showPlayerView('artwork');
  modeButtons[0].focus();
}
openPlayer.addEventListener('click', openNowPlaying);
document.querySelector('#headphones').addEventListener('click', openNowPlaying);
closePlayer.addEventListener('click', () => {
  showScreen(activeTab);
  openPlayer.focus();
});

request('/api/release').then(({ release }) => {
  if (!release) {
    document.querySelector('#release-note').textContent = 'Download opens when the APK and its source are published.';
    return;
  }
  document.querySelector('#release-note').textContent = `${release.version} · ${dateLabel(release.date)}`;
  const download = document.querySelector('[data-download]');
  download.href = '/download';
  download.replaceChildren('Download Vox.apk ', element('span', '↓'));
  const apk = element('a', 'Download Vox.apk', 'button primary');
  apk.href = '/download';
  const source = element('a', 'Source code for this version (GPL-3.0)', 'text-link');
  source.href = release.sourceUrl;
  const link = element('a', 'Full release notes', 'text-link');
  link.href = release.notesUrl;
  document.querySelector('#release').replaceChildren(
    element('p', 'Android APK', 'eyebrow'), element('h3', release.version),
    ...(Number.isSafeInteger(release.downloadCount) ? [
      element('p', `${release.downloadCount.toLocaleString()} APK ${release.downloadCount === 1 ? 'download' : 'downloads'} for this version`),
    ] : []),
    element('p', release.notes || 'See the release notes for the full changelog.', 'preserve-lines'), apk, document.createElement('br'), source, document.createElement('br'), link,
  );
}).catch(() => {
  document.querySelector('#release-note').textContent = 'Check GitHub for the latest release.';
});

request('/api/announcements').then(({ entries }) => {
  document.querySelector('#announcements').append(...entries.map((entry) => {
    const article = element('article', null, 'card update-card');
    article.append(element('p', `${categoryLabels[entry.category]} · ${dateLabel(entry.published_at)}`, 'eyebrow'),
      element('h3', entry.title), element('p', entry.body, 'preserve-lines'));
    return article;
  }));
}).catch(() => { /* Release links remain usable if announcements are unavailable. */ });

const report = document.querySelector('#report-form');
const reportStatus = document.querySelector('#report-status');
report.addEventListener('submit', async (event) => {
  event.preventDefault();
  const inputs = report.querySelector('fieldset');
  const body = Object.fromEntries(new FormData(report));
  inputs.disabled = true;
  feedback(reportStatus, 'Sending report…');
  try {
    const result = await request('/api/reports', { method: 'POST', body });
    report.reset();
    feedback(reportStatus, result.message);
  } catch (error) {
    feedback(reportStatus, error.message, true);
  } finally {
    inputs.disabled = false;
  }
});

const themeImages = document.querySelectorAll('[data-theme-image]');
const paletteButtons = [...document.querySelectorAll('[data-theme]')];
for (const button of paletteButtons) {
  button.addEventListener('click', () => {
    const theme = button.dataset.theme;
    document.body.dataset.previewTheme = theme;
    for (const image of themeImages) {
      const view = image.dataset.themeImage;
      image.src = `/assets/theme-previews/${theme}-${view}.webp`;
      image.alt = `${button.querySelector('strong').textContent} ${view} screen`;
    }
    for (const item of paletteButtons) item.setAttribute('aria-pressed', String(item === button));
  });
}
for (const card of document.querySelectorAll('.feature')) {
  card.addEventListener('pointermove', (event) => {
    if (event.pointerType === 'touch') return;
    const bounds = card.getBoundingClientRect();
    card.style.setProperty('--glow-x', `${event.clientX - bounds.left}px`);
    card.style.setProperty('--glow-y', `${event.clientY - bounds.top}px`);
  });
}

const navMenu = document.querySelector('.nav-menu');
navMenu.addEventListener('click', (event) => {
  if (event.target.closest('a')) navMenu.open = false;
});
