
const audio = document.getElementById('audio');
const fileInput = document.getElementById('fileInput');

const DEFAULT_SETTINGS = {
  style: 'full',
  activeColor: '#e1c58b',
  inactiveColor: '#f5f3ed'
};

const state = {
  tracks: [],
  current: -1,
  view: 'home',
  deferredInstall: null,
  lyrics: [],
  translations: [],
  translationOn: false,
  translationBusy: false,
  settings: { ...DEFAULT_SETTINGS }
};
let lyricsRequestId = 0;
let translationRequestId = 0;

/* LOCAL MUSIC DATABASE */

const DB_NAME = 'DepusicDatabase';
const DB_VERSION = 1;
const STORE_NAME = 'tracks';

let musicDB = null;

function openMusicDB() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DB_NAME, DB_VERSION);

    request.onupgradeneeded = event => {
      const db = event.target.result;

      if (!db.objectStoreNames.contains(STORE_NAME)) {
        db.createObjectStore(STORE_NAME, {
          keyPath: 'id',
          autoIncrement: true
        });
      }
    };

    request.onsuccess = event => {
      musicDB = event.target.result;
      resolve(musicDB);
    };

    request.onerror = () => {
      reject(request.error);
    };
  });
}

function saveTrackToDB(track) {
  return new Promise((resolve, reject) => {
    const transaction = musicDB.transaction(
      STORE_NAME,
      'readwrite'
    );

    const store = transaction.objectStore(STORE_NAME);
    const request = store.add(track);

    request.onsuccess = () => {
      resolve(request.result);
    };

    request.onerror = () => {
      reject(request.error);
    };
  });
}

function getAllTracksFromDB() {
  return new Promise((resolve, reject) => {
    const transaction = musicDB.transaction(
      STORE_NAME,
      'readonly'
    );

    const request = transaction
      .objectStore(STORE_NAME)
      .getAll();

    request.onsuccess = () => {
      resolve(request.result);
    };

    request.onerror = () => {
      reject(request.error);
    };
  });
}

function updateTrackInDB(track) {
  return new Promise((resolve, reject) => {
    const transaction = musicDB.transaction(
      STORE_NAME,
      'readwrite'
    );

    const request = transaction
      .objectStore(STORE_NAME)
      .put(track);

    request.onsuccess = () => resolve();
    request.onerror = () => reject(request.error);
  });
}

function deleteTrackFromDB(id) {
  return new Promise((resolve, reject) => {
    const transaction = musicDB.transaction(
      STORE_NAME,
      'readwrite'
    );

    const request = transaction
      .objectStore(STORE_NAME)
      .delete(id);

    request.onsuccess = () => resolve();
    request.onerror = () => reject(request.error);
  });
}

const $ = id => document.getElementById(id);

const fmt = s => {
  if (!Number.isFinite(s)) return '0:00';
  const m = Math.floor(s / 60);
  const sec = Math.floor(s % 60);
  return `${m}:${String(sec).padStart(2, '0')}`;
};

function toast(message) {
  const el = $('toast');
  el.textContent = message;
  el.classList.add('show');
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => el.classList.remove('show'), 2600);
}

/* SETTINGS */

function loadSettings() {
  try {
    const saved = localStorage.getItem('depusicLyricsSettings');

    if (saved) {
      const parsed = JSON.parse(saved);

      state.settings = {
        style: ['full', 'three-line', 'single-line', 'typewriter'].includes(parsed.style)
          ? parsed.style
          : DEFAULT_SETTINGS.style,

        activeColor: /^#[0-9a-f]{6}$/i.test(parsed.activeColor)
          ? parsed.activeColor
          : DEFAULT_SETTINGS.activeColor,

        inactiveColor: /^#[0-9a-f]{6}$/i.test(parsed.inactiveColor)
          ? parsed.inactiveColor
          : DEFAULT_SETTINGS.inactiveColor
      };
    }
  } catch (error) {
    state.settings = { ...DEFAULT_SETTINGS };
  }

  updateSettingsControls();
  applyLyricsSettings();
}

function updateSettingsControls() {
  if (!$('lyricsStyle')) return;

  $('lyricsStyle').value = state.settings.style;
  $('activeLyricColor').value = state.settings.activeColor;
  $('inactiveLyricColor').value = state.settings.inactiveColor;

  $('activeColorValue').textContent =
    state.settings.activeColor.toUpperCase();

  $('inactiveColorValue').textContent =
    state.settings.inactiveColor.toUpperCase();
}

function applyLyricsSettings() {
  document.documentElement.style.setProperty(
    '--active-lyric-color',
    state.settings.activeColor
  );

  document.documentElement.style.setProperty(
    '--inactive-lyric-color',
    state.settings.inactiveColor
  );

  if (state.lyrics.length) {
    highlightLyric();
  }
}

function saveLyricsSettings() {
  const style = $('lyricsStyle').value;

  if (!['full', 'three-line', 'single-line', 'typewriter'].includes(style)) {
    toast('This display style is not available yet.');
    return;
  }

  state.settings = {
    style,
    activeColor: $('activeLyricColor').value,
    inactiveColor: $('inactiveLyricColor').value
  };

  try {
    localStorage.setItem(
      'depusicLyricsSettings',
      JSON.stringify(state.settings)
    );

    applyLyricsSettings();
    toast('Lyrics settings saved.');
  } catch (error) {
    toast('Could not save settings.');
  }
}

function resetLyricsSettings() {
  state.settings = { ...DEFAULT_SETTINGS };

  updateSettingsControls();

  try {
    localStorage.setItem(
      'depusicLyricsSettings',
      JSON.stringify(state.settings)
    );
  } catch (error) {}

  applyLyricsSettings();
  toast('Settings restored to default.');
}

$('activeLyricColor').addEventListener('input', e => {
  $('activeColorValue').textContent = e.target.value.toUpperCase();
});

$('inactiveLyricColor').addEventListener('input', e => {
  $('inactiveColorValue').textContent = e.target.value.toUpperCase();
});

$('saveLyricsSettings').onclick = saveLyricsSettings;
$('resetLyricsSettings').onclick = resetLyricsSettings;

/* GENERAL */

function cleanMeta(value) {
  return String(value || '')
    .replace(/\s*\((?:\d{2,4}\s?(?:kbps|kbit\/s)?|\d{3})\)\s*$/i, '')
    .replace(/\s*\[(?:\d{2,4}\s?(?:kbps|kbit\/s)?|\d{3})\]\s*$/i, '')
    .replace(/\s+/g, ' ')
    .trim();
}

function parseName(name) {
  const clean = cleanMeta(name.replace(/\.[^.]+$/, ''));
  const parts = clean.split(/\s[-–—]\s/);

  return {
    title: cleanMeta(parts.length > 1 ? parts.slice(1).join(' - ') : clean),
    artist: cleanMeta(parts.length > 1 ? parts[0] : 'Unknown artist')
  };
}

function current() {
  return state.tracks[state.current] || null;
}

function addTrack(track) {
  state.tracks.push(track);
  render();

  if (state.current < 0) {
    playTrack(0);
  }

  toast('Track added to your library.');
}

function renderList(target, tracks) {
  const el = $(target);

  if (!tracks.length) {
    el.innerHTML = `
      <div class="empty-state">
        <span class="empty-icon">♫</span>
        <strong>Nothing here yet</strong>
        <p>Add music to start building your collection.</p>
      </div>
    `;
    return;
  }

  el.classList.remove('empty-list');

  el.innerHTML = tracks.map(t => {
    const i = state.tracks.indexOf(t);

    return `
      <div class="track-row">
        <div class="track-cover">♫</div>
        <div>
          <strong>${escapeHtml(t.title)}</strong>
          <small>${escapeHtml(t.artist)}</small>
        </div>
        <button class="row-play" data-play="${i}" aria-label="Play">▶</button>
        <button class="row-heart ${t.favorite ? 'saved' : ''}" data-fav="${i}" aria-label="Favorite">
          ${t.favorite ? '♥' : '♡'}
        </button>
      </div>
    `;
  }).join('');
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, c => ({
    '&': '&amp;',
    '<': '&lt;',
    '>': '&gt;',
    '"': '&quot;',
    "'": '&#39;'
  }[c]));
}

function render() {
  renderList('recentList', state.tracks.slice(-5).reverse());
  renderList('libraryList', state.tracks);
  renderList('favoritesList', state.tracks.filter(t => t.favorite));
}

function playTrack(index) {
  const t = state.tracks[index];
  if (!t) return;

  state.current = index;
  audio.src = t.url;

  audio.play()
    .then(() => {
      $('playBtn').textContent = 'Ⅱ';
    })
    .catch(() => {
      toast('Playback could not start. Tap play to try again.');
    });

  updatePlayer();
  findLyrics(false);
}

function updatePlayer() {
  const t = current();

  $('playerTitle').textContent = t ? t.title : 'Nothing playing';
  $('playerArtist').textContent = t ? t.artist : 'Choose a track to begin';

  $('lyricsTrackTitle').textContent = t ? t.title : 'No track selected';
  $('lyricsTrackArtist').textContent = t
    ? t.artist
    : 'Play a song to look up its lyrics.';

  $('favoriteCurrent').textContent = t && t.favorite ? '♥' : '♡';

  $('favoriteCurrent').classList.toggle(
    'saved',
    !!(t && t.favorite)
  );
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

    addTrack({
      ...meta,
      url: URL.createObjectURL(file),
      source: 'local',
      favorite: false
    });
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

  document.querySelectorAll('.view').forEach(el => {
    el.hidden = true;
  });

  const target = $(`${view}View`);

  if (!target) return;

  target.hidden = false;

  document.querySelectorAll('[data-view]').forEach(el => {
    el.classList.toggle('active', el.dataset.view === view);
  });

  $('pageTitle').textContent = ({
    home: 'Good evening.',
    library: 'Your collection.',
    lyrics: 'Lyrics and meaning.',
    favorites: 'Your favorites.',
    settings: 'Settings.'
  })[view] || 'Depusic';

  if (view === 'lyrics') updatePlayer();
}

$('playBtn').onclick = () => {
  if (!current()) {
    toast('Add a track first.');
    return;
  }

  if (audio.paused) {
    audio.play().then(() => {
      $('playBtn').textContent = 'Ⅱ';
    });
  } else {
    audio.pause();
    $('playBtn').textContent = '▶';
  }
};

$('prevBtn').onclick = () => {
  if (state.tracks.length) {
    playTrack((state.current - 1 + state.tracks.length) % state.tracks.length);
  }
};

$('nextBtn').onclick = () => {
  if (state.tracks.length) {
    playTrack((state.current + 1) % state.tracks.length);
  }
};

$('favoriteCurrent').onclick = () => {
  if (state.current >= 0) toggleFavorite(state.current);
};

$('playerLyricsBtn').onclick = () => switchView('lyrics');
$('openLyricsBtn').onclick = () => switchView('lyrics');

audio.addEventListener('play', () => {
  $('playBtn').textContent = 'Ⅱ';
});

audio.addEventListener('pause', () => {
  $('playBtn').textContent = '▶';
});

audio.addEventListener('loadedmetadata', () => {
  $('duration').textContent = fmt(audio.duration);
});

audio.addEventListener('timeupdate', () => {
  if (audio.duration) {
    $('seekBar').value = audio.currentTime / audio.duration * 1000;
    $('currentTime').textContent = fmt(audio.currentTime);
    highlightLyric();
  }
});

audio.addEventListener('ended', () => {
  if (state.tracks.length) {
    playTrack((state.current + 1) % state.tracks.length);
  }
});

$('seekBar').addEventListener('input', e => {
  if (audio.duration) {
    audio.currentTime = audio.duration * e.target.value / 1000;
  }
});

$('volumeBar').addEventListener('input', e => {
  audio.volume = Number(e.target.value);
});

$('streamForm').addEventListener('submit', e => {
  e.preventDefault();

  const url = $('streamUrl').value.trim();
  if (!url) return;

  try {
    new URL(url);
  } catch {
    return toast('Enter a valid URL.');
  }

  const name = parseName(url.split('/').pop().split('?')[0] || 'Online stream');

  addTrack({
    ...name,
    artist: 'Online stream',
    url,
    source: 'online',
    favorite: false
  });

  $('streamUrl').value = '';
});

$('searchToggle').onclick = () => {
  $('searchPanel').hidden = !$('searchPanel').hidden;

  if (!$('searchPanel').hidden) {
    $('searchInput').focus();
  }
};

$('searchInput').addEventListener('input', e => {
  const q = e.target.value.toLowerCase();

  renderList(
    'recentList',
    state.tracks.filter(t =>
      (t.title + ' ' + t.artist).toLowerCase().includes(q)
    ).reverse()
  );
});

/* LYRICS SEARCH */

function normalizeForMatch(value) {
  return cleanMeta(value)
    .normalize('NFD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLocaleLowerCase()
    .replace(/ı/g, 'i')
    .replace(/[^a-z0-9\s]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

async function requestLyricsSearch(params) {
  const url = 'https://lrclib.net/api/search?' +
    new URLSearchParams(params).toString();

  const response = await fetch(url, {
    headers: {
      'X-User-Agent': 'Depusic/1.1 (https://farhadenglishlab.github.io/Depusic/)'
    }
  });

  if (!response.ok) {
    throw new Error('Lyrics service unavailable (' + response.status + ')');
  }

  const type = response.headers.get('content-type') || '';

  if (!type.includes('application/json')) {
    throw new Error('Invalid lyrics response');
  }

  return response.json();
}

function chooseLyricsResult(results, title, artist) {
  if (!Array.isArray(results) || !results.length) return null;

  const wantedTitle = normalizeForMatch(title);
  const wantedArtist = normalizeForMatch(artist);

  return results.map(item => {
    const gotTitle = normalizeForMatch(item.trackName || item.name || '');
    const gotArtist = normalizeForMatch(item.artistName || '');

    let score = 0;

    if (gotTitle === wantedTitle) score += 100;
    else if (gotTitle.includes(wantedTitle) || wantedTitle.includes(gotTitle)) {
      score += 45;
    }

    if (wantedArtist && wantedArtist !== 'unknown artist') {
      if (gotArtist === wantedArtist) score += 60;
      else if (gotArtist.includes(wantedArtist) || wantedArtist.includes(gotArtist)) {
        score += 25;
      }
    }

    if (item.syncedLyrics) score += 8;
    if (item.plainLyrics) score += 3;

    return { item, score };
  }).sort((a, b) => b.score - a.score)[0]?.item || null;
}

/* LYRICS DISPLAY */

function renderLyrics() {
  const content = $('lyricsContent');

  if (!state.lyrics.length) {
    content.innerHTML = '<p class="lyrics-placeholder">Lyrics are not available.</p>';
    return;
  }

  content.scrollTop = 0;
  content.innerHTML = state.lyrics.map((line, i) => `
    <div class="lyric-row" data-lyric="${i}">
      <span class="lyric-line">${escapeHtml(line.text)}</span>
      ${
        state.translationOn && state.translations[i]
          ? `<span class="lyric-translation">${escapeHtml(state.translations[i])}</span>`
          : ''
      }
    </div>
  `).join('');

  highlightLyric();
}

// زمان شروع هر خط
function getLyricStartTime(index) {
  const line = state.lyrics[index];

  if (Number.isFinite(line?.time)) {
    return line.time;
  }

  if (!Number.isFinite(audio.duration) || audio.duration <= 0) {
    return 0;
  }

  return (audio.duration * index) / state.lyrics.length;
}

// زمان پایان هر خط
function getLyricEndTime(index) {
  if (index + 1 < state.lyrics.length) {
    return getLyricStartTime(index + 1);
  }

  if (
    !Number.isFinite(state.lyrics[index]?.time) &&
    Number.isFinite(audio.duration) &&
    audio.duration > 0
  ) {
    return audio.duration;
  }

  return getLyricStartTime(index) + 4;
}

// تشخیص خط فعال
function getActiveLyricIndex() {
  if (!state.lyrics.length) return -1;

  if (
    !Number.isFinite(state.lyrics[0]?.time) &&
    (!Number.isFinite(audio.duration) || audio.duration <= 0)
  ) {
    return 0;
  }

  let active = 0;

  for (let i = 0; i < state.lyrics.length; i++) {
    if (getLyricStartTime(i) <= audio.currentTime) {
      active = i;
    } else {
      break;
    }
  }

  return active;
}

// اسکرول خودکار
function scrollActiveLyric(row, content, style) {
  if (!row || !content || style === 'three-line') return;

  const contentRect = content.getBoundingClientRect();
  const rowRect = row.getBoundingClientRect();

  if (style === 'single-line' || style === 'typewriter') {
    const targetTop =
      row.offsetTop - (content.clientHeight - row.offsetHeight) / 2;

    content.scrollTop = Math.max(0, targetTop);
    return;
  }

  const above = rowRect.top < contentRect.top + 12;
  const below = rowRect.bottom > contentRect.bottom - 12;

  if (above) {
    content.scrollTop -= contentRect.top - rowRect.top + 12;
  } else if (below) {
    content.scrollTop += rowRect.bottom - contentRect.bottom + 12;
  }
}

// نمایش و برجسته‌سازی متن
function highlightLyric() {
  if (!state.lyrics.length) return;

  const content = $('lyricsContent');
  const rows = content.querySelectorAll('[data-lyric]');
  const style = state.settings.style;
  const active = getActiveLyricIndex();

  let firstVisible = 0;
  let lastVisible = state.lyrics.length - 1;

  if (style === 'three-line') {
    const maxStart = Math.max(0, state.lyrics.length - 3);

    firstVisible = Math.min(
      Math.max(0, active - 1),
      maxStart
    );

    lastVisible = Math.min(
      state.lyrics.length - 1,
      firstVisible + 2
    );

  } else if (style === 'single-line' || style === 'typewriter') {
    firstVisible = active;
    lastVisible = active;
  }

  rows.forEach((row, index) => {
    const isActive = index === active;
    const visible = index >= firstVisible && index <= lastVisible;

    row.style.display = visible ? 'block' : 'none';
    row.classList.toggle('active', isActive);

    if (style === 'three-line') {
      row.style.padding = '2px 8px';
      row.style.margin = '0';
    } else {
      row.style.padding = '';
      row.style.margin = '';
    }

    const lineElement = row.querySelector('.lyric-line');

    if (!lineElement) return;

    if (style === 'typewriter' && isActive) {
      const start = getLyricStartTime(index);
      const end = Math.max(start + 0.1, getLyricEndTime(index));

      const progress = Math.max(
        0,
        Math.min(
          1,
          (audio.currentTime - start) / (end - start)
        )
      );

      const visibleCharacters = Math.ceil(
        state.lyrics[index].text.length * progress
      );

      lineElement.textContent =
        state.lyrics[index].text.slice(0, visibleCharacters);

    } else {
      lineElement.textContent = state.lyrics[index].text;
    }
  });

  const activeRow = content.querySelector(
    `[data-lyric="${active}"]`
  );

  if (activeRow) {
    scrollActiveLyric(activeRow, content, style);
  }
}

/* TRANSLATION */

async function translateLyrics() {
  if (!state.lyrics.length) {
    toast('Load lyrics first.');
    return;
  }

  if (state.translationBusy) return;

  if (state.translationOn) {
    state.translationOn = false;
    $('translateLyricsBtn').setAttribute('aria-pressed', 'false');
    $('translateLyricsBtn').textContent = 'ترجمه فارسی';
    renderLyrics();
    return;
  }

  if (state.translations.length === state.lyrics.length) {
    state.translationOn = true;
    $('translateLyricsBtn').setAttribute('aria-pressed', 'true');
    $('translateLyricsBtn').textContent = 'پنهان کردن ترجمه';
    renderLyrics();
    return;
  }

  const requestId = ++translationRequestId;
  const lyricsAtStart = state.lyrics;
  const trackAtStart = current();
  const lines = lyricsAtStart.map(x => x.text);

  state.translationBusy = true;
  $('translateLyricsBtn').disabled = true;
  $('translateLyricsBtn').textContent = 'در حال ترجمه…';

  try {
    const translated = [];

    for (let i = 0; i < lines.length; i += 8) {
      const chunk = lines.slice(i, i + 8);

      const url =
        'https://translate.googleapis.com/translate_a/single' +
        '?client=gtx&sl=auto&tl=fa&dt=t&q=' +
        encodeURIComponent(chunk.join('\n'));

      const response = await fetch(url);

      if (
        requestId !== translationRequestId ||
        current() !== trackAtStart ||
        state.lyrics !== lyricsAtStart
      ) return;

      if (!response.ok) {
        throw new Error('Translation unavailable');
      }

      const data = await response.json();

      if (
        requestId !== translationRequestId ||
        current() !== trackAtStart ||
        state.lyrics !== lyricsAtStart
      ) return;

      const joined = (data[0] || [])
        .map(part => part[0] || '')
        .join('');

      const parts = joined.split(/\n/);

      chunk.forEach((line, j) => {
        translated.push(parts[j] || '');
      });
    }

    if (
      requestId !== translationRequestId ||
      current() !== trackAtStart ||
      state.lyrics !== lyricsAtStart
    ) return;

    state.translations = translated;
    state.translationOn = true;

    $('translateLyricsBtn').setAttribute('aria-pressed', 'true');
    $('translateLyricsBtn').textContent = 'پنهان کردن ترجمه';

    renderLyrics();

  } catch (err) {
    if (
      requestId === translationRequestId &&
      current() === trackAtStart &&
      state.lyrics === lyricsAtStart
    ) {
      toast('ترجمه فعلاً در دسترس نیست.');
      $('translateLyricsBtn').textContent = 'تلاش دوباره برای ترجمه';
    }
  } finally {
    if (requestId === translationRequestId) {
      state.translationBusy = false;
      $('translateLyricsBtn').disabled = false;
    }
  }
}

/* FIND LYRICS */

async function findLyrics(showMessage = true) {
  const t = current();

  if (!t) {
    if (showMessage) toast('Play a track first.');
    return;
  }

  const requestId = ++lyricsRequestId;

  // Cancel any translation belonging to the previous lyrics.
  ++translationRequestId;
  state.translationBusy = false;
  $('translateLyricsBtn').disabled = false;

  const content = $('lyricsContent');

  content.innerHTML =
    '<p class="lyrics-placeholder">Searching for lyrics…</p>';

  state.lyrics = [];
  state.translations = [];
  state.translationOn = false;

  $('translateLyricsBtn').hidden = true;
  $('translateLyricsBtn').textContent = 'ترجمه فارسی';
  $('translateLyricsBtn').setAttribute('aria-pressed', 'false');

  const title = cleanMeta(t.title);
  const artist = cleanMeta(t.artist);

  const requestIsCurrent = () =>
    requestId === lyricsRequestId && current() === t;

  try {
    let results = [];

    try {
      results = await requestLyricsSearch({
        track_name: title,
        artist_name: artist
      });
    } catch (e) {}

    if (!requestIsCurrent()) return;

    let match = chooseLyricsResult(results, title, artist);

    if (!match) {
      results = await requestLyricsSearch({
        q: [title, artist === 'Unknown artist' ? '' : artist]
          .filter(Boolean)
          .join(' ')
      });

      if (!requestIsCurrent()) return;

      match = chooseLyricsResult(results, title, artist);
    }

    if (!match) {
      results = await requestLyricsSearch({ q: title });

      if (!requestIsCurrent()) return;

      match = chooseLyricsResult(results, title, artist);
    }

    if (!requestIsCurrent()) return;

    if (!match || (!match.syncedLyrics && !match.plainLyrics)) {
      content.innerHTML =
        '<p class="lyrics-placeholder">No lyrics found for this track.</p>';
      return;
    }

    if (match.syncedLyrics) {
      state.lyrics = match.syncedLyrics
        .split(/\r?\n/)
        .flatMap(line => {
          const found = [...line.matchAll(/\[(\d+):(\d+(?:\.\d+)?)\]/g)];

          const text = line
            .replace(/\[\d+:\d+(?:\.\d+)?\]/g, '')
            .trim();

          return found.map(m => ({
            time: Number(m[1]) * 60 + Number(m[2]),
            text: text || '♪'
          }));
        })
        .sort((a, b) => a.time - b.time);

    } else {
      state.lyrics = match.plainLyrics
        .split(/\r?\n/)
        .filter(line => line.trim())
        .map(text => ({
          time: null,
          text
        }));
    }

    if (!requestIsCurrent()) return;

    if (state.lyrics.length) {
      $('translateLyricsBtn').hidden = false;
      renderLyrics();
    } else {
      content.innerHTML =
        '<p class="lyrics-placeholder">Lyrics are not available.</p>';
    }

    if (showMessage) toast('Lyrics loaded.');

  } catch (err) {
    if (!requestIsCurrent()) return;

    content.innerHTML =
      '<p class="lyrics-placeholder">Could not reach the lyrics service. Check your connection and try again.</p>';

    if (showMessage) toast('Lyrics lookup failed.');
  }
}

$('findLyricsBtn').onclick = () => findLyrics(true);
$('translateLyricsBtn').onclick = translateLyrics;

/* INSTALL APP */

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

/* SERVICE WORKER */

if ('serviceWorker' in navigator && location.protocol !== 'file:') {
  window.addEventListener('load', () => {
    navigator.serviceWorker.register('./service-worker.js').catch(() => {});
  });
}

/* START */

loadSettings();
render();
