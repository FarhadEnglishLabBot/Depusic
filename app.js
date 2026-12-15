const audio = document.getElementById('audio');
const fileInput = document.getElementById('fileInput');
const state = {
  tracks: [], current: -1, view: 'home', deferredInstall: null,
  lyrics: [], lyricsRequest: 0, activeLyric: -1
};
const $ = id => document.getElementById(id);
const fmt = s => {
  if (!Number.isFinite(s)) return '0:00';
  const m = Math.floor(s / 60), sec = Math.floor(s % 60);
  return `${m}:${String(sec).padStart(2, '0')}`;
};
function toast(message) {
  const el = $('toast');
  el.textContent = message;
  el.classList.add('show');
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => el.classList.remove('show'), 2600);
}

// Removes common audio-quality tags accidentally included in filenames/metadata.
function cleanTrackText(value) {
  return String(value || '')
    .replace(/\s*[\[(]\s*\d{2,4}\s*(?:kbps|kbit\/s)?\s*[\])]/ig, '')
    .replace(/\s+\d{2,4}\s*kbps\b/ig, '')
    .replace(/\s+/g, ' ')
    .trim();
}
function parseName(name) {
  const clean = cleanTrackText(String(name).replace(/\.[^.]+$/, ''));
  const parts = clean.split(/\s[-–—]\s/);
  return {
    title: cleanTrackText(parts.length > 1 ? parts.slice(1).join(' - ') : clean),
    artist: cleanTrackText(parts.length > 1 ? parts[0] : 'Unknown artist')
  };
}
function current() { return state.tracks[state.current] || null; }
function addTrack(track) {
  track.title = cleanTrackText(track.title);
  track.artist = cleanTrackText(track.artist);
  state.tracks.push(track);
  render();
  if (state.current < 0) playTrack(0);
  toast('Track added to your library.');
}
function renderList(target, tracks) {
  const el = $(target);
  if (!tracks.length) {
    el.innerHTML = `<div class="empty-state"><span class="empty-icon">♫</span><strong>Nothing here yet</strong><p>Add music to start building your collection.</p></div>`;
    return;
  }
  el.classList.remove('empty-list');
  el.innerHTML = tracks.map(t => {
    const i = state.tracks.indexOf(t);
    return `<div class="track-row"><div class="track-cover">♫</div><div><strong>${escapeHtml(t.title)}</strong><small>${escapeHtml(t.artist)}</small></div><button class="row-play" data-play="${i}" aria-label="Play">▶</button><button class="row-heart ${t.favorite ? 'saved' : ''}" data-fav="${i}" aria-label="Favorite">${t.favorite ? '♥' : '♡'}</button></div>`;
  }).join('');
}
function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, c => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[c]));
}
function render() {
  renderList('recentList', state.tracks.slice(-5).reverse());
  renderList('libraryList', state.tracks);
  renderList('favoritesList', state.tracks.filter(t => t.favorite));
}
function resetLyrics(message = 'Searching for lyrics…') {
  state.lyrics = [];
  state.activeLyric = -1;
  $('lyricsContent').innerHTML = `<p class="lyrics-placeholder">${escapeHtml(message)}</p>`;
}
function playTrack(index) {
  const t = state.tracks[index];
  if (!t) return;
  state.current = index;
  audio.src = t.url;
  audio.play().then(() => { $('playBtn').textContent = 'Ⅱ'; })
    .catch(() => toast('Playback could not start. Tap play to try again.'));
  updatePlayer();
  findLyrics(false);
}
function updatePlayer() {
  const t = current();
  $('playerTitle').textContent = t ? t.title : 'Nothing playing';
  $('playerArtist').textContent = t ? t.artist : 'Choose a track to begin';
  $('lyricsTrackTitle').textContent = t ? t.title : 'No track selected';
  $('lyricsTrackArtist').textContent = t ? t.artist : 'Play a song to look up its lyrics.';
  $('favoriteCurrent').textContent = t && t.favorite ? '♥' : '♡';
  $('favoriteCurrent').classList.toggle('saved', !!(t && t.favorite));
}
function toggleFavorite(index) {
  const t = state.tracks[index];
  if (!t) return;
  t.favorite = !t.favorite;
  render();
  updatePlayer();
}
$('chooseMusicBtn').onclick = () => $('fileInput').click();
$('libraryAddBtn').onclick = () => $('fileInput').click();
fileInput.addEventListener('change', e => {
  [...e.target.files].forEach(file => {
    if (!file.type.startsWith('audio/')) return;
    const meta = parseName(file.name);
    addTrack({ ...meta, url: URL.createObjectURL(file), source: 'local', favorite: false });
  });
  fileInput.value = '';
});
document.addEventListener('click', e => {
  const p = e.target.closest('[data-play]');
  if (p) playTrack(Number(p.dataset.play));
  const f = e.target.closest('[data-fav]');
  if (f) toggleFavorite(Number(f.dataset.fav));
  const nav = e.target.closest('[data-view]');
  if (nav) switchView(nav.dataset.view);
  const go = e.target.closest('[data-go]');
  if (go) switchView(go.dataset.go);
});
function switchView(view) {
  state.view = view;
  document.querySelectorAll('.view').forEach(el => el.hidden = true);
  $(`${view}View`).hidden = false;
  document.querySelectorAll('[data-view]').forEach(el => el.classList.toggle('active', el.dataset.view === view));
  $('pageTitle').textContent = ({ home: 'Good evening.', library: 'Your collection.', lyrics: 'Lyrics and meaning.', favorites: 'Your favorites.' })[view] || 'Depusic';
  if (view === 'lyrics') updatePlayer();
}
$('playBtn').onclick = () => {
  if (!current()) { toast('Add a track first.'); return; }
  if (audio.paused) audio.play().then(() => $('playBtn').textContent = 'Ⅱ');
  else { audio.pause(); $('playBtn').textContent = '▶'; }
};
$('prevBtn').onclick = () => {
  if (state.tracks.length) playTrack((state.current - 1 + state.tracks.length) % state.tracks.length);
};
$('nextBtn').onclick = () => {
  if (state.tracks.length) playTrack((state.current + 1) % state.tracks.length);
};
$('favoriteCurrent').onclick = () => { if (state.current >= 0) toggleFavorite(state.current); };
$('playerLyricsBtn').onclick = () => switchView('lyrics');
$('openLyricsBtn').onclick = () => switchView('lyrics');
audio.addEventListener('play', () => $('playBtn').textContent = 'Ⅱ');
audio.addEventListener('pause', () => $('playBtn').textContent = '▶');
audio.addEventListener('loadedmetadata', () => { $('duration').textContent = fmt(audio.duration); });
audio.addEventListener('timeupdate', () => {
  if (audio.duration) {
    $('seekBar').value = audio.currentTime / audio.duration * 1000;
    $('currentTime').textContent = fmt(audio.currentTime);
    highlightLyric();
  }
});
audio.addEventListener('ended', () => {
  if (state.tracks.length) playTrack((state.current + 1) % state.tracks.length);
});
$('seekBar').addEventListener('input', e => {
  if (audio.duration) audio.currentTime = audio.duration * e.target.value / 1000;
});
$('volumeBar').addEventListener('input', e => audio.volume = Number(e.target.value));
$('streamForm').addEventListener('submit', e => {
  e.preventDefault();
  const url = $('streamUrl').value.trim();
  if (!url) return;
  try { new URL(url); } catch { return toast('Enter a valid URL.'); }
  const name = parseName(url.split('/').pop().split('?')[0] || 'Online stream');
  addTrack({ ...name, artist: 'Online stream', url, source: 'online', favorite: false });
  $('streamUrl').value = '';
});
$('searchToggle').onclick = () => {
  $('searchPanel').hidden = !$('searchPanel').hidden;
  if (!$('searchPanel').hidden) $('searchInput').focus();
};
$('searchInput').addEventListener('input', e => {
  const q = e.target.value.toLowerCase();
  renderList('recentList', state.tracks.filter(t => (t.title + ' ' + t.artist).toLowerCase().includes(q)).reverse());
});

function normalizeForMatch(value) {
  return cleanTrackText(value).toLowerCase()
    .replace(/\([^)]*\)|\[[^\]]*\]/g, ' ')
    .replace(/[^a-z0-9\u0600-\u06ff]+/g, ' ')
    .trim();
}
function resultScore(item, track) {
  const title = normalizeForMatch(item.trackName || '');
  const artist = normalizeForMatch(item.artistName || '');
  const wantedTitle = normalizeForMatch(track.title);
  const wantedArtist = normalizeForMatch(track.artist);
  let score = title === wantedTitle ? 10 : (title.includes(wantedTitle) || wantedTitle.includes(title) ? 5 : 0);
  if (wantedArtist && wantedArtist !== 'unknown artist' && wantedArtist !== 'online stream') {
    score += artist === wantedArtist ? 6 : (artist.includes(wantedArtist) || wantedArtist.includes(artist) ? 3 : 0);
  }
  if (item.syncedLyrics) score += 2;
  else if (item.plainLyrics) score += 1;
  return score;
}
function parseLrc(text) {
  const lines = [];
  const pattern = /\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?\]/g;
  String(text || '').split(/\r?\n/).forEach(line => {
    const matches = [...line.matchAll(pattern)];
    if (!matches.length) return;
    const lyricText = line.replace(pattern, '').trim();
    matches.forEach(match => {
      const fraction = match[3] ? Number(`0.${match[3]}`) : 0;
      lines.push({ time: Number(match[1]) * 60 + Number(match[2]) + fraction, text: lyricText });
    });
  });
  return lines.sort((a, b) => a.time - b.time);
}
async function findLyrics(showMessage = true) {
  const t = current();
  if (!t) {
    if (showMessage) toast('Play a track first.');
    return;
  }
  const requestId = ++state.lyricsRequest;
  resetLyrics();
  try {
    const params = new URLSearchParams({ track_name: cleanTrackText(t.title) });
    const artist = cleanTrackText(t.artist);
    if (artist && artist !== 'Unknown artist' && artist !== 'Online stream') {
      params.set('artist_name', artist);
    }
    const res = await fetch('https://lrclib.net/api/search?' + params.toString());
    if (!res.ok) throw new Error('Lyrics service unavailable');
    const results = await res.json();
    if (requestId !== state.lyricsRequest || t !== current()) return;
    if (!Array.isArray(results) || !results.length) {
      $('lyricsContent').innerHTML = '<p class="lyrics-placeholder">No lyrics found for this track.</p>';
      return;
    }
    const exact = results.slice().sort((a, b) => resultScore(b, t) - resultScore(a, t))[0];
    const synced = parseLrc(exact.syncedLyrics || '');
    state.lyrics = synced;
    state.activeLyric = -1;
    if (synced.length) {
      $('lyricsContent').innerHTML = synced.map((line, i) =>
        `<span class="lyric-line" data-lyric="${i}">${escapeHtml(line.text || '♪')}</span>`
      ).join('');
      highlightLyric();
    } else if (exact.plainLyrics) {
      $('lyricsContent').textContent = exact.plainLyrics;
    } else {
      $('lyricsContent').innerHTML = '<p class="lyrics-placeholder">Lyrics are not available for this version.</p>';
    }
    if (showMessage) toast(synced.length ? 'Synced lyrics loaded.' : 'Lyrics loaded.');
  } catch (err) {
    if (requestId !== state.lyricsRequest) return;
    $('lyricsContent').innerHTML = '<p class="lyrics-placeholder">Could not reach the lyrics service. Check your connection and try again.</p>';
    if (showMessage) toast('Lyrics lookup failed.');
  }
}
function highlightLyric() {
  if (!state.lyrics.length) return;
  let active = -1;
  state.lyrics.forEach((line, i) => { if (line.time <= audio.currentTime) active = i; });
  if (active === state.activeLyric) return;
  state.activeLyric = active;
  document.querySelectorAll('[data-lyric]').forEach(el => {
    const on = Number(el.dataset.lyric) === active;
    el.classList.toggle('active', on);
  });
  if (active >= 0) {
    const activeElement = $('lyricsContent').querySelector(`[data-lyric="${active}"]`);
    if (activeElement) activeElement.scrollIntoView({ block: 'center', behavior: 'smooth' });
  }
}
$('findLyricsBtn').onclick = () => findLyrics(true);
window.addEventListener('beforeinstallprompt', e => {
  e.preventDefault();
  state.deferredInstall = e;
  $('installBtn').hidden = false;
});
$('installBtn').onclick = async () => {
  if (!state.deferredInstall) return;
  state.deferredInstall.prompt();
  await state.deferredInstall.userChoice;
  state.deferredInstall = null;
  $('installBtn').hidden = true;
};
if ('serviceWorker' in navigator && location.protocol !== 'file:') {
  window.addEventListener('load', () => navigator.serviceWorker.register('./service-worker.js').catch(() => {}));
}
render();
