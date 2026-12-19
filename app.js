
const audio = document.getElementById('audio');
const fileInput = document.getElementById('fileInput');

const DEFAULT_SETTINGS = {
  style: 'full',
  activeColor: '#e1c58b',
  inactiveColor: '#f5f3ed',
  karaokeEnabled: false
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
let dbReady = null;

const activeObjectURLs = new Set();

function openMusicDB() {
  return new Promise((resolve, reject) => {
    if (!('indexedDB' in window)) {
      reject(new Error('IndexedDB is not supported.'));
      return;
    }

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

      musicDB.onversionchange = () => {
        musicDB.close();
        musicDB = null;
      };

      resolve(musicDB);
    };

    request.onerror = () => {
      reject(request.error || new Error('Database could not be opened.'));
    };

    request.onblocked = () => {
      reject(new Error('Database opening was blocked.'));
    };
  });
}

function saveTrackToDB(track) {
  return new Promise((resolve, reject) => {
    if (!musicDB) {
      reject(new Error('Database is not available.'));
      return;
    }

    const transaction = musicDB.transaction(STORE_NAME, 'readwrite');
    const request = transaction.objectStore(STORE_NAME).add(track);

    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
    transaction.onerror = () => reject(transaction.error);
    transaction.onabort = () => reject(transaction.error);
  });
}

function getAllTracksFromDB() {
  return new Promise((resolve, reject) => {
    if (!musicDB) {
      reject(new Error('Database is not available.'));
      return;
    }

    const transaction = musicDB.transaction(STORE_NAME, 'readonly');
    const request = transaction.objectStore(STORE_NAME).getAll();

    request.onsuccess = () => resolve(request.result || []);
    request.onerror = () => reject(request.error);
    transaction.onerror = () => reject(transaction.error);
  });
}

function updateTrackInDB(track) {
  return new Promise((resolve, reject) => {
    if (!musicDB || !Number.isFinite(track.id)) {
      reject(new Error('Track cannot be updated.'));
      return;
    }

    const transaction = musicDB.transaction(STORE_NAME, 'readwrite');
    const request = transaction.objectStore(STORE_NAME).put(track);

    request.onsuccess = () => resolve();
    request.onerror = () => reject(request.error);
    transaction.onerror = () => reject(transaction.error);
  });
}

function deleteTrackFromDB(id) {
  return new Promise((resolve, reject) => {
    if (!musicDB) {
      reject(new Error('Database is not available.'));
      return;
    }

    const transaction = musicDB.transaction(STORE_NAME, 'readwrite');
    const request = transaction.objectStore(STORE_NAME).delete(id);

    request.onsuccess = () => resolve();
    request.onerror = () => reject(request.error);
    transaction.onerror = () => reject(transaction.error);
  });
}

function createTrackRecord(track) {
  const record = {
    title: track.title,
    artist: track.artist,
    source: track.source,
    favorite: !!track.favorite
  };

  if (track.source === 'local') {
    record.blob = track.blob;
  } else {
    record.url = track.url;
  }

  return record;
}

function createLocalURL(blob) {
  const url = URL.createObjectURL(blob);
  activeObjectURLs.add(url);
  return url;
}

function revokeTrackURL(track) {
  if (
    track &&
    track.source === 'local' &&
    track.url &&
    activeObjectURLs.has(track.url)
  ) {
    URL.revokeObjectURL(track.url);
    activeObjectURLs.delete(track.url);
  }
}

async function restoreLibrary() {
  if (!musicDB) return;

  try {
    const records = await getAllTracksFromDB();
    const restoredTracks = [];

    records.sort((a, b) => a.id - b.id);

    for (const record of records) {
      if (record.source === 'local') {
        if (!record.blob) continue;

        restoredTracks.push({
          id: record.id,
          title: record.title || 'Unknown title',
          artist: record.artist || 'Unknown artist',
          source: 'local',
          favorite: !!record.favorite,
          blob: record.blob,
          url: createLocalURL(record.blob)
        });

      } else if (record.source === 'online' && record.url) {
        restoredTracks.push({
          id: record.id,
          title: record.title || 'Online stream',
          artist: record.artist || 'Online stream',
          source: 'online',
          favorite: !!record.favorite,
          url: record.url
        });
      }
    }

    state.tracks = restoredTracks;
    state.current = -1;

    render();
    updatePlayer();

  } catch (error) {
    console.error('Library restoration failed:', error);
    toast('Could not restore your saved music.');
  }
}

async function initializeDatabase() {
  try {
    await openMusicDB();
    await restoreLibrary();
  } catch (error) {
    console.error('Database initialization failed:', error);
    toast('Music storage is unavailable. Added music may not be saved.');
  }
}

/* GENERAL HELPERS */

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

  toast.timer = setTimeout(() => {
    el.classList.remove('show');
  }, 2600);
}

/* SETTINGS */

function loadSettings() {
  try {
    const saved = localStorage.getItem('depusicLyricsSettings');

    if (saved) {
      const parsed = JSON.parse(saved);

      state.settings = {
        style: [
          'full',
          'three-line',
          'single-line',
          'typewriter'
        ].includes(parsed.style)
          ? parsed.style
          : DEFAULT_SETTINGS.style,

        activeColor: /^#[0-9a-f]{6}$/i.test(parsed.activeColor)
          ? parsed.activeColor
          : DEFAULT_SETTINGS.activeColor,

        inactiveColor: /^#[0-9a-f]{6}$/i.test(parsed.inactiveColor)
          ? parsed.inactiveColor
          : DEFAULT_SETTINGS.inactiveColor,

        karaokeEnabled: parsed.karaokeEnabled === true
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
  const karaokeToggle = document.getElementById('karaokeEnabled');

if (karaokeToggle) {
  karaokeToggle.checked = !!state.settings.karaokeEnabled;
}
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

  if (![
    'full',
    'three-line',
    'single-line',
    'typewriter'
  ].includes(style)) {
    toast('This display style is not available yet.');
    return;
  }

  state.settings = {
    style,
    activeColor: $('activeLyricColor').value,
    inactiveColor: $('inactiveLyricColor').value,
    karaokeEnabled: $('karaokeEnabled').checked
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

/* MUSIC METADATA */

function cleanMeta(value) {
  return String(value || '')
    .replace(/\s*\((?:\d{2,4}\s?(?:kbps|kbit\/s)?|\d{3})\s*\)\s*$/i, '')
    .replace(/\s*\[(?:\d{2,4}\s?(?:kbps|kbit\/s)?|\d{3})\s*\]\s*$/i, '')
    .replace(/\s+/g, ' ')
    .trim();
}

function parseName(name) {
  const clean = cleanMeta(name.replace(/\.[^.]+$/, ''));
  const parts = clean.split(/\s[-–—]\s/);

  return {
    title: cleanMeta(
      parts.length > 1 ? parts.slice(1).join(' - ') : clean
    ),
    artist: cleanMeta(
      parts.length > 1 ? parts[0] : 'Unknown artist'
    )
  };
}

function current() {
  return state.tracks[state.current] || null;
}

/* ADD TRACK */

async function addTrack(track) {
  await dbReady;

  if (track.source === 'local' && !track.blob) {
    toast('This audio file could not be loaded.');
    return;
  }

  if (track.source === 'local') {
    track.url = createLocalURL(track.blob);
  }

  let savedId = null;

  if (musicDB) {
    try {
      savedId = await saveTrackToDB(createTrackRecord(track));
    } catch (error) {
      console.error('Track could not be saved:', error);
      toast('Track added, but could not be saved permanently.');
    }
  }

  track.id = savedId;

  state.tracks.push(track);

  render();

  if (state.current < 0) {
    playTrack(state.tracks.length - 1);
  }

  toast('Track added to your library.');
}

/* SEARCH NORMALIZATION */

function normalizeLibrarySearch(value) {
  return String(value || '')
    .normalize('NFD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLocaleLowerCase()
    .replace(/ı/g, 'i')
    .replace(/\s+/g, ' ')
    .trim();
}

function getLibrarySearchResults() {
  const query = normalizeLibrarySearch(
    $('searchInput')?.value || ''
  );

  if (!query) return state.tracks;

  return state.tracks.filter(track => {
    const title = normalizeLibrarySearch(track.title);
    const artist = normalizeLibrarySearch(track.artist);

    return title.includes(query) || artist.includes(query);
  });
}

/* TRACK LISTS */

function renderList(target, tracks) {
  const el = $(target);

  if (!tracks.length) {
    el.classList.add('empty-list');

    const isLibrary = target === 'libraryList';
    const hasSearch = isLibrary &&
      normalizeLibrarySearch($('searchInput')?.value || '');

    el.innerHTML = `
      <div class="empty-state">
        <span class="empty-icon">${hasSearch ? '⌕' : '♫'}</span>
        <strong>${hasSearch ? 'No matching tracks' : 'Nothing here yet'}</strong>
        <p>${hasSearch
          ? 'Try another song title or artist name.'
          : 'Add music to start building your collection.'
        }</p>
      </div>
    `;

    return;
  }

  el.classList.remove('empty-list');

  el.innerHTML = tracks.map(t => {
    const i = state.tracks.indexOf(t);
    const isLibrary = target === 'libraryList';

    return `
      <div class="track-row">
        <div class="track-cover">♫</div>

        <div class="track-info">
          <strong>${escapeHtml(t.title)}</strong>
          <small>${escapeHtml(t.artist)}</small>
        </div>

        <button
          class="row-play"
          data-play="${i}"
          aria-label="Play"
        >▶</button>

        <button
          class="row-heart ${t.favorite ? 'saved' : ''}"
          data-fav="${i}"
          aria-label="Favorite"
        >${t.favorite ? '♥' : '♡'}</button>

        ${isLibrary ? `
          <button
            class="row-delete"
            data-delete="${i}"
            aria-label="Delete track"
            title="Delete track"
          >×</button>
        ` : ''}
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

  renderList(
    'libraryList',
    getLibrarySearchResults()
  );

  renderList(
    'favoritesList',
    state.tracks.filter(t => t.favorite)
  );
}

/* PLAYBACK */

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

  $('playerTitle').textContent = t
    ? t.title
    : 'Nothing playing';

  $('playerArtist').textContent = t
    ? t.artist
    : 'Choose a track to begin';

  $('lyricsTrackTitle').textContent = t
    ? t.title
    : 'No track selected';

  $('lyricsTrackArtist').textContent = t
    ? t.artist
    : 'Play a song to look up its lyrics.';

  $('favoriteCurrent').textContent =
    t && t.favorite ? '♥' : '♡';

  $('favoriteCurrent').classList.toggle(
    'saved',
    !!(t && t.favorite)
  );
}

/* FAVORITES */

async function toggleFavorite(index) {
  const t = state.tracks[index];

  if (!t) return;

  t.favorite = !t.favorite;

  render();
  updatePlayer();

  if (musicDB && Number.isFinite(t.id)) {
    try {
      const record = createTrackRecord(t);
      record.id = t.id;

      await updateTrackInDB(record);

    } catch (error) {
      console.error('Favorite update failed:', error);
      toast('Favorite changed, but could not be saved.');
    }
  }
}

/* REMOVE TRACK */

async function removeTrack(index) {
  const track = state.tracks[index];

  if (!track) return;

  const confirmed = window.confirm(
    `Remove "${track.title}" from your library?`
  );

  if (!confirmed) return;

  if (Number.isFinite(track.id) && musicDB) {
    try {
      await deleteTrackFromDB(track.id);
    } catch (error) {
      console.error('Track deletion failed:', error);
      toast('Could not remove the saved track.');
      return;
    }
  }

  const wasCurrent = index === state.current;

  revokeTrackURL(track);
  state.tracks.splice(index, 1);

  if (wasCurrent) {
    audio.pause();
    audio.removeAttribute('src');
    audio.load();

    state.current = -1;

    state.lyrics = [];
    state.translations = [];
    state.translationOn = false;

    $('lyricsContent').innerHTML =
      '<p class="lyrics-placeholder">Your lyrics will appear here.</p>';

    $('translateLyricsBtn').hidden = true;

    updatePlayer();

    if (state.tracks.length) {
      playTrack(Math.min(index, state.tracks.length - 1));
    }

  } else if (index < state.current) {
    state.current--;
  }

  render();
  updatePlayer();

  toast('Track removed from your library.');
}

/* FILE INPUT */

$('chooseMusicBtn').onclick = () => $('fileInput').click();
$('libraryAddBtn').onclick = () => $('fileInput').click();

fileInput.addEventListener('change', async e => {
  const files = [...e.target.files];

  for (const file of files) {
    if (!file.type.startsWith('audio/')) continue;

    const meta = parseName(file.name);

    await addTrack({
      ...meta,
      blob: file,
      source: 'local',
      favorite: false
    });
  }

  fileInput.value = '';
});

/* CLICK EVENTS */

document.addEventListener('click', e => {
  const p = e.target.closest('[data-play]');

  if (p) {
    playTrack(Number(p.dataset.play));
  }

  const f = e.target.closest('[data-fav]');

  if (f) {
    toggleFavorite(Number(f.dataset.fav));
  }

  const d = e.target.closest('[data-delete]');

  if (d) {
    removeTrack(Number(d.dataset.delete));
  }

  const nav = e.target.closest('[data-view]');

  if (nav) {
    switchView(nav.dataset.view);
  }

  const go = e.target.closest('[data-go]');

  if (go) {
    switchView(go.dataset.go);
  }
});

/* NAVIGATION */

function switchView(view) {
  state.view = view;

  document.querySelectorAll('.view').forEach(el => {
    el.hidden = true;
  });

  const target = $(`${view}View`);

  if (!target) return;

  target.hidden = false;

  document.querySelectorAll('[data-view]').forEach(el => {
    el.classList.toggle(
      'active',
      el.dataset.view === view
    );
  });

  $('pageTitle').textContent = ({
    home: 'Good evening.',
    library: 'Your collection.',
    lyrics: 'Lyrics and meaning.',
    favorites: 'Your favorites.',
    settings: 'Settings.'
  })[view] || 'Depusic';

  if (view === 'lyrics') {
    updatePlayer();
  }
}

/* PLAYER CONTROLS */

$('playBtn').onclick = () => {
  if (!current()) {
    toast('Add a track first.');
    return;
  }

  if (audio.paused) {
    audio.play().then(() => {
      $('playBtn').textContent = 'Ⅱ';
    }).catch(() => {
      toast('Playback could not start.');
    });

  } else {
    audio.pause();
    $('playBtn').textContent = '▶';
  }
};

$('prevBtn').onclick = () => {
  if (state.tracks.length) {
    playTrack(
      (state.current - 1 + state.tracks.length) %
      state.tracks.length
    );
  }
};

$('nextBtn').onclick = () => {
  if (state.tracks.length) {
    playTrack(
      (state.current + 1) % state.tracks.length
    );
  }
};

$('favoriteCurrent').onclick = () => {
  if (state.current >= 0) {
    toggleFavorite(state.current);
  }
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
    $('seekBar').value =
      audio.currentTime / audio.duration * 1000;

    $('currentTime').textContent = fmt(audio.currentTime);

    highlightLyric();
  }
});

audio.addEventListener('ended', () => {
  if (state.tracks.length) {
    playTrack(
      (state.current + 1) % state.tracks.length
    );
  }
});

$('seekBar').addEventListener('input', e => {
  if (audio.duration) {
    audio.currentTime =
      audio.duration * e.target.value / 1000;
  }
});

$('volumeBar').addEventListener('input', e => {
  audio.volume = Number(e.target.value);
});

/* ONLINE STREAMS */

$('streamForm').addEventListener('submit', async e => {
  e.preventDefault();

  const url = $('streamUrl').value.trim();

  if (!url) return;

  try {
    const parsedURL = new URL(url);

    if (!['http:', 'https:'].includes(parsedURL.protocol)) {
      return toast('Enter a valid audio URL.');
    }

  } catch {
    return toast('Enter a valid URL.');
  }

  const name = parseName(
    url.split('/').pop().split('?')[0] || 'Online stream'
  );

  await addTrack({
    ...name,
    artist: 'Online stream',
    url,
    source: 'online',
    favorite: false
  });

  $('streamUrl').value = '';
});

/* SEARCH */

$('searchToggle').onclick = () => {
  $('searchPanel').hidden = !$('searchPanel').hidden;

  if (!$('searchPanel').hidden) {
    $('searchInput').focus();
  }
};

$('searchInput').addEventListener('input', e => {
  const query = normalizeLibrarySearch(e.target.value);

  if (query) {
    switchView('library');
  }

  render();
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
  const url =
    'https://lrclib.net/api/search?' +
    new URLSearchParams(params).toString();

  const response = await fetch(url, {
    headers: {
      'X-User-Agent':
        'Depusic/1.1 (https://farhadenglishlab.github.io/Depusic/)'
    }
  });

  if (!response.ok) {
    throw new Error(
      'Lyrics service unavailable (' + response.status + ')'
    );
  }

  const type = response.headers.get('content-type') || '';

  if (!type.includes('application/json')) {
    throw new Error('Invalid lyrics response');
  }

  return response.json();
}

function chooseLyricsResult(results, title, artist) {
  if (!Array.isArray(results) || !results.length) {
    return null;
  }

  const wantedTitle = normalizeForMatch(title);
  const wantedArtist = normalizeForMatch(artist);

  return results.map(item => {
    const gotTitle = normalizeForMatch(
      item.trackName || item.name || ''
    );

    const gotArtist = normalizeForMatch(
      item.artistName || ''
    );

    let score = 0;

    if (gotTitle === wantedTitle) {
      score += 100;

    } else if (
      gotTitle.includes(wantedTitle) ||
      wantedTitle.includes(gotTitle)
    ) {
      score += 45;
    }

    if (wantedArtist && wantedArtist !== 'unknown artist') {
      if (gotArtist === wantedArtist) {
        score += 60;

      } else if (
        gotArtist.includes(wantedArtist) ||
        wantedArtist.includes(gotArtist)
      ) {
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
    content.innerHTML =
      '<p class="lyrics-placeholder">Lyrics are not available.</p>';
    return;
  }

  content.scrollTop = 0;

  content.innerHTML = state.lyrics.map((line, i) => {
    const words = line.text.match(/\S+|\s+/g) || [];

    let charPosition = 0;
    let wordIndex = 0;

    const wordHTML = words.map(token => {
      const start = charPosition;
      charPosition += token.length;

      if (/^\s+$/.test(token)) {
        return escapeHtml(token);
      }

      const index = wordIndex++;

      return `
        <span
          class="lyric-word"
          data-word-index="${index}"
          data-char-start="${start}"
          data-char-end="${charPosition}"
        >${escapeHtml(token)}</span>
      `;
    }).join('');

    return `
      <div class="lyric-row" data-lyric="${i}">
        <span class="lyric-line">${wordHTML}</span>
        ${
          state.translationOn && state.translations[i]
            ? `<span class="lyric-translation">${escapeHtml(state.translations[i])}</span>`
            : ''
        }
      </div>
    `;
  }).join('');

  highlightLyric();
}

/* LYRIC TIMING */

function getLyricStartTime(index) {
  const line = state.lyrics[index];

  if (Number.isFinite(line?.time)) {
    return line.time;
  }

  const duration = audio.duration;

  if (
    !Number.isFinite(duration) ||
    duration <= 0 ||
    !state.lyrics.length
  ) {
    return 0;
  }

  return duration * index / state.lyrics.length;
}

function getLyricEndTime(index) {
  if (index + 1 < state.lyrics.length) {
    const nextStart = getLyricStartTime(index + 1);
    const currentStart = getLyricStartTime(index);

    return Math.max(nextStart, currentStart + 0.1);
  }

  if (
    Number.isFinite(audio.duration) &&
    audio.duration > 0
  ) {
    return audio.duration;
  }

  return getLyricStartTime(index) + 4;
}

function getActiveLyricIndex() {
  if (!state.lyrics.length) return -1;

  const duration = audio.duration;

  if (
    !Number.isFinite(state.lyrics[0]?.time) &&
    (!Number.isFinite(duration) || duration <= 0)
  ) {
    return 0;
  }

  let active = 0;
  const currentTime = audio.currentTime || 0;

  for (let i = 0; i < state.lyrics.length; i++) {
    if (getLyricStartTime(i) <= currentTime) {
      active = i;
    } else {
      break;
    }
  }

  return active;
}

/* AUTOMATIC LYRIC SCROLL */

function scrollActiveLyric(row, content, style) {
  if (!row || !content) return;

  if (style === 'three-line') {
    // The three visible lines stay together at the top.
    content.scrollTop = 0;
    return;
  }

  if (style === 'single-line' || style === 'typewriter') {
    // Only the active line is visible in these modes.
    content.scrollTop = 0;
    return;
  }

  // Full-text mode: keep the active line inside the visible area.
  const contentRect = content.getBoundingClientRect();
  const rowRect = row.getBoundingClientRect();

  const topLimit = contentRect.top + 35;
  const bottomLimit = contentRect.bottom - 35;

  if (rowRect.top < topLimit) {
    content.scrollTop -= topLimit - rowRect.top;
  } else if (rowRect.bottom > bottomLimit) {
    content.scrollTop += rowRect.bottom - bottomLimit;
  }
}

/* LYRIC HIGHLIGHTING */


function highlightLyric() {
  if (!state.lyrics.length) return;

  const content = $('lyricsContent');
  if (!content) return;

  const rows = content.querySelectorAll('.lyric-row');
  if (!rows.length) return;

  const style = state.settings.style;
  const karaokeEnabled = state.settings.karaokeEnabled;
  const currentTime = audio.currentTime;
  const active = getActiveLyricIndex();

  if (active < 0) return;

  let firstVisible = 0;
  let lastVisible = state.lyrics.length - 1;

  if (style === 'three-line') {
    firstVisible = Math.max(0, active - 1);
    lastVisible = Math.min(
      state.lyrics.length - 1,
      active + 1
    );

    if (active === 0) {
      lastVisible = Math.min(2, state.lyrics.length - 1);
    }

    if (active === state.lyrics.length - 1) {
      firstVisible = Math.max(0, state.lyrics.length - 3);
    }

  } else if (
    style === 'single-line' ||
    style === 'typewriter'
  ) {
    firstVisible = active;
    lastVisible = active;
  }

  let activeRow = null;

  rows.forEach((row, index) => {
    const isActive = index === active;

    const visible =
      index >= firstVisible &&
      index <= lastVisible;

    row.style.display = visible ? 'block' : 'none';
    row.classList.toggle('active', isActive);

    if (style === 'three-line') {
      row.style.padding = '2px 8px';
      row.style.margin = '0';
    } else {
      row.style.padding = '';
      row.style.margin = '';
    }

    if (isActive) activeRow = row;

    const lineElement = row.querySelector('.lyric-line');
if (!lineElement) return;

lineElement.classList.toggle(
  'karaoke-line',
  karaokeEnabled && isActive
);

const words = lineElement.querySelectorAll('.lyric-word');
    const originalText = state.lyrics[index].text;

    const lineStart = getLyricStartTime(index);
    const lineEnd = getLyricEndTime(index);
    const duration = Math.max(0.01, lineEnd - lineStart);

    const progress = Math.max(
      0,
      Math.min(1, (currentTime - lineStart) / duration)
    );

    if (style === 'typewriter' && isActive) {
      const visibleCharacters = Math.floor(
        originalText.length * progress
      );

      words.forEach(word => {
        const start = Number(word.dataset.charStart);
        const end = Number(word.dataset.charEnd);

        word.textContent = originalText.slice(
          start,
          Math.max(start, Math.min(end, visibleCharacters))
        );
      });

    } else {
      words.forEach(word => {
        const start = Number(word.dataset.charStart);
        const end = Number(word.dataset.charEnd);

        word.textContent = originalText.slice(start, end);
      });
    }

    words.forEach(word => {
      word.classList.remove('karaoke-active');
    });

    if (!karaokeEnabled || !isActive || !words.length) {
      return;
    }

    const totalWeight = Array.from(words).reduce(
      (sum, word) => {
        const start = Number(word.dataset.charStart);
        const end = Number(word.dataset.charEnd);

        return sum + originalText.slice(start, end).length;
      },
      0
    );

    if (!totalWeight) return;

    let accumulatedWeight = 0;

    words.forEach((word, wordIndex) => {
      const start = Number(word.dataset.charStart);
      const end = Number(word.dataset.charEnd);

      const wordText = originalText.slice(start, end);
      const weight = wordText.length;

      const wordStart =
        lineStart +
        duration * (accumulatedWeight / totalWeight);

      accumulatedWeight += weight;

      const wordEnd =
        lineStart +
        duration * (accumulatedWeight / totalWeight);

      const isLastWord = wordIndex === words.length - 1;

      if (
        currentTime >= wordStart &&
        (
          currentTime < wordEnd ||
          (isLastWord && currentTime <= wordEnd)
        )
      ) {
        word.classList.add('karaoke-active');
      }
    });
  });

  if (activeRow) {
    scrollActiveLyric(activeRow, content, style);
  }
}


/* PERSIAN TRANSLATION */

async function translateLyrics() {
  if (!state.lyrics.length) {
    toast('Load lyrics first.');
    return;
  }

  if (state.translationBusy) return;

  if (state.translationOn) {
    state.translationOn = false;

    $('translateLyricsBtn').setAttribute(
      'aria-pressed',
      'false'
    );

    $('translateLyricsBtn').textContent = 'ترجمه فارسی';

    renderLyrics();
    return;
  }

  if (state.translations.length === state.lyrics.length) {
    state.translationOn = true;

    $('translateLyricsBtn').setAttribute(
      'aria-pressed',
      'true'
    );

    $('translateLyricsBtn').textContent =
      'پنهان کردن ترجمه';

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
      ) {
        return;
      }

      if (!response.ok) {
        throw new Error('Translation unavailable');
      }

      const data = await response.json();

      if (
        requestId !== translationRequestId ||
        current() !== trackAtStart ||
        state.lyrics !== lyricsAtStart
      ) {
        return;
      }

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
    ) {
      return;
    }

    state.translations = translated;
    state.translationOn = true;

    $('translateLyricsBtn').setAttribute(
      'aria-pressed',
      'true'
    );

    $('translateLyricsBtn').textContent =
      'پنهان کردن ترجمه';

    renderLyrics();

  } catch (err) {
    if (
      requestId === translationRequestId &&
      current() === trackAtStart &&
      state.lyrics === lyricsAtStart
    ) {
      toast('ترجمه فعلاً در دسترس نیست.');

      $('translateLyricsBtn').textContent =
        'تلاش دوباره برای ترجمه';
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
    if (showMessage) {
      toast('Play a track first.');
    }

    return;
  }

  const requestId = ++lyricsRequestId;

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

  $('translateLyricsBtn').textContent =
    'ترجمه فارسی';

  $('translateLyricsBtn').setAttribute(
    'aria-pressed',
    'false'
  );

  const title = cleanMeta(t.title);
  const artist = cleanMeta(t.artist);

  const requestIsCurrent = () =>
    requestId === lyricsRequestId &&
    current() === t;

  try {
    let results = [];

    try {
      results = await requestLyricsSearch({
        track_name: title,
        artist_name: artist
      });
    } catch (e) {}

    if (!requestIsCurrent()) return;

    let match = chooseLyricsResult(
      results,
      title,
      artist
    );

    if (!match) {
      results = await requestLyricsSearch({
        q: [
          title,
          artist === 'Unknown artist' ? '' : artist
        ].filter(Boolean).join(' ')
      });

      if (!requestIsCurrent()) return;

      match = chooseLyricsResult(
        results,
        title,
        artist
      );
    }

    if (!match) {
      results = await requestLyricsSearch({
        q: title
      });

      if (!requestIsCurrent()) return;

      match = chooseLyricsResult(
        results,
        title,
        artist
      );
    }

    if (!requestIsCurrent()) return;

    if (
      !match ||
      (!match.syncedLyrics && !match.plainLyrics)
    ) {
      content.innerHTML =
        '<p class="lyrics-placeholder">No lyrics found for this track.</p>';

      return;
    }

    if (match.syncedLyrics) {
      state.lyrics = match.syncedLyrics
        .split(/\r?\n/)
        .flatMap(line => {
          const found = [
            ...line.matchAll(/\[(\d+):(\d+(?:\.\d+)?)\]/g)
          ];

          const text = line
            .replace(/\[\d+:\d+(?:\.\d+)?\]/g, '')
            .trim();

          return found.map(m => ({
            time:
              Number(m[1]) * 60 +
              Number(m[2]),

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

    if (showMessage) {
      toast('Lyrics loaded.');
    }

  } catch (err) {
    if (!requestIsCurrent()) return;

    content.innerHTML =
      '<p class="lyrics-placeholder">Could not reach the lyrics service. Check your connection and try again.</p>';

    if (showMessage) {
      toast('Lyrics lookup failed.');
    }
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

if (
  'serviceWorker' in navigator &&
  location.protocol !== 'file:'
) {
  window.addEventListener('load', () => {
    navigator.serviceWorker
      .register('./service-worker.js')
      .catch(() => {});
  });
}

/* CLEANUP */

window.addEventListener('beforeunload', () => {
  activeObjectURLs.forEach(url => {
    URL.revokeObjectURL(url);
  });

  activeObjectURLs.clear();
});

/* START */

loadSettings();

dbReady = initializeDatabase();

render();
updatePlayer();
