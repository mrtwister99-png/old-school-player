// Old School Player – vlastní JS společného UI.
// Jediný skript stránky. Zobrazuje stav, který posílá nativní engine, a posílá
// omezenou sadu povelů. Nepřehrává žádný zvuk (žádné <audio>) a nevymýšlí čas.
// Všechny texty z knihovny (názvy, tagy) se vkládají přes textContent, nikdy jako HTML.
'use strict';
(() => {
  const bridge = window.ospNative; // WebMessageListener, jen pro origin aplikace
  const send = (msg) => { if (bridge) bridge.postMessage(JSON.stringify(msg)); };

  const $ = (sel) => document.querySelector(sel);
  const player = $('.player');
  const el = {
    status: $('.display-status'),
    title: $('.display-title-text'),
    artist: $('.display-artist'),
    position: $('.display-position'),
    format: $('.display-format'),
    elapsed: $('.time-elapsed'),
    total: $('.time-total'),
    bar: $('.timeline-bar'),
    playPause: $('.btn-play-pause'),
    queueList: $('.queue-list'),
    queueCount: $('.queue-count'),
    artImage: $('.artwork-image'),
    artInitial: $('.artwork-initial'),
    artTitle: $('.artwork-title'),
    message: $('.message'),
    libList: $('.library-list'),
    libEmpty: $('.library-empty'),
    libHeader: $('.library-header'),
    libHeading: $('.library-heading'),
    libActions: $('.library-actions'),
    search: $('.library-search'),
    sort: $('.library-sort'),
    scanText: $('.scan-text'),
    scanCancel: $('[data-action="scan-cancel"]'),
    scanStart: $('[data-action="scan"]'),
    sheet: $('.sheet'),
    sheetTitle: $('.sheet-title'),
    sheetBody: $('.sheet-body'),
    shuffle: $('.btn-shuffle'),
    repeat: $('.btn-repeat'),
    lyrics: $('.lyrics'),
    lyricsList: $('.lyrics-list'),
    sleep: $('.display-sleep'),
  };

  // ------------------------------------------------------------- vizualizace
  // Malé okno (rozdělená obrazovka, na šířku) → data-size="mini" pro skiny.
  const miniQuery = window.matchMedia('(max-height: 480px)');
  const applySize = () => { player.dataset.size = miniQuery.matches ? 'mini' : 'normal'; };
  miniQuery.addEventListener('change', applySize);
  applySize();
  // Systémové omezení pohybu = klidný režim, i když ho uživatel v aplikaci nezapnul.
  const reducedQuery = window.matchMedia('(prefers-reduced-motion: reduce)');
  let calmSetting = false;
  const applyMotion = () => { player.dataset.motion = calmSetting || reducedQuery.matches ? 'calm' : 'full'; };
  reducedQuery.addEventListener('change', applyMotion);
  applyMotion();
  player.dataset.viz = 'on';

  const STATUS_TEXT = {
    idle: 'Připraveno', loading: 'Načítám…', playing: 'Hraje', paused: 'Pauza',
    ended: 'Konec fronty', error: 'Chyba',
  };

  // ----------------------------------------------------------------- pomocníci

  function h(tag, cls, text) {
    const n = document.createElement(tag);
    if (cls) n.className = cls;
    if (text != null) n.textContent = text;
    return n;
  }

  function button(cls, action, label, data = {}) {
    const b = h('button', cls, label);
    b.type = 'button';
    b.dataset.action = action;
    for (const [k, v] of Object.entries(data)) b.dataset[k] = String(v);
    return b;
  }

  function fmtTime(ms) {
    if (!(ms >= 0)) return '--:--';
    const s = Math.floor(ms / 1000);
    const hh = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const sec = String(s % 60).padStart(2, '0');
    return hh ? `${hh}:${String(m).padStart(2, '0')}:${sec}` : `${m}:${sec}`;
  }

  function hueOf(text) {
    let x = 0;
    for (const ch of text) x = (x * 31 + ch.codePointAt(0)) % 360;
    return x;
  }

  function initialOf(text) {
    return ((text || '').match(/\p{L}/u) || ['♪'])[0].toUpperCase();
  }

  function plural(n, one, few, many) {
    return n === 1 ? one : (n >= 2 && n <= 4 ? few : many);
  }

  // Obal: náhled, pokud existuje, jinak typografická karta (nikdy rozbitý obrázek).
  function thumb(albumId, cover, title) {
    if (albumId && cover > 0) {
      const img = h('img', 'lib-thumb');
      img.alt = '';
      img.loading = 'lazy';
      img.decoding = 'async';
      img.src = `/covers/${albumId}-s.jpg?v=${cover}`;
      img.addEventListener('error', () => img.replaceWith(card(title)), { once: true });
      return img;
    }
    return card(title);
  }

  function card(title) {
    const c = h('span', 'lib-thumb lib-thumb-card', initialOf(title));
    c.setAttribute('aria-hidden', 'true');
    c.style.setProperty('--art-hue', String(hueOf(title || 'x')));
    return c;
  }

  // ---------------------------------------------------------- volání knihovny

  let reqSeq = 0;
  const pending = new Map();
  function lib(method, args = {}) {
    const reqId = ++reqSeq;
    return new Promise((resolve, reject) => {
      pending.set(reqId, { resolve, reject });
      send({ cmd: 'lib', method, args, reqId });
    });
  }

  // ------------------------------------------------------------------ přehrávač

  let last = null;
  let messageTimer = 0;

  let seeking = false;
  let lastPos = 0;
  let lastDur = -1;
  function renderPosition(positionMs, durationMs, force) {
    lastPos = positionMs;
    lastDur = durationMs;
    if (sleepInfo) renderSleep(sleepInfo.mode, sleepInfo.left);
    if (seeking && !force) return;
    highlightLyric(positionMs);
    el.bar.setAttribute('aria-valuetext', fmtTime(positionMs));
    el.elapsed.textContent = fmtTime(positionMs);
    el.total.textContent = durationMs > 0 ? fmtTime(durationMs) : '--:--';
    const p = durationMs > 0 ? Math.min(1, Math.max(0, positionMs / durationMs)) : 0;
    player.style.setProperty('--progress', p.toFixed(4));
    el.bar.setAttribute('aria-valuenow', String(Math.round(p * 100)));
  }

  function renderQueue(titles) {
    el.queueList.replaceChildren(...titles.map((title, i) => {
      const li = h('li', 'queue-item');
      li.dataset.index = String(i);
      const btn = button('queue-button', 'play-index', null, { index: i });
      btn.append(h('span', 'queue-number', String(i + 1).padStart(2, '0')), h('span', 'queue-title', title));
      const up = button('queue-tool queue-up', 'queue-move', '▲');
      up.lib = { from: i, to: i - 1 };
      up.disabled = i === 0;
      up.setAttribute('aria-label', `Ve frontě výš: ${title}`);
      const down = button('queue-tool queue-down', 'queue-move', '▼');
      down.lib = { from: i, to: i + 1 };
      down.disabled = i === titles.length - 1;
      down.setAttribute('aria-label', `Ve frontě níž: ${title}`);
      const rm = button('queue-tool queue-remove', 'queue-remove', '✕');
      rm.lib = { index: i };
      rm.setAttribute('aria-label', `Odebrat z fronty: ${title}`);
      li.append(btn, up, down, rm);
      return li;
    }));
  }

  function renderState(s) {
    if (Array.isArray(s.queue)) renderQueue(s.queue);
    player.dataset.state = s.status;
    player.dataset.want = String(!!s.playWhenReady);
    player.dataset.empty = String(s.count === 0);
    player.dataset.shuffle = String(!!s.shuffle);
    player.dataset.repeat = s.repeat || 'off';
    player.dataset.lyrics = String(!!s.hasLyrics);
    sleepInfo = { mode: s.sleepMode || 'OFF', left: s.sleepRemainingMs };
    renderSleep(sleepInfo.mode, sleepInfo.left);
    el.shuffle.setAttribute('aria-pressed', String(!!s.shuffle));
    el.repeat.setAttribute('aria-pressed', String(s.repeat && s.repeat !== 'off'));
    el.repeat.setAttribute('aria-label', `Opakování: ${({ off: 'vypnuto', all: 'celá fronta', one: 'jedna skladba' })[s.repeat] || 'vypnuto'}`);
    if (!s.hasLyrics && player.dataset.view === 'lyrics') setView('player');

    const playing = s.status === 'playing' || (s.status === 'loading' && s.playWhenReady);
    el.playPause.setAttribute('aria-label', playing ? 'Pozastavit' : 'Přehrát');
    el.playPause.setAttribute('aria-pressed', String(playing));

    el.status.textContent = s.error ? `${STATUS_TEXT[s.status] || ''} – ${s.error}` : (STATUS_TEXT[s.status] || '');
    const title = s.title || (s.count ? '' : 'Vyber hudbu v knihovně');
    el.title.textContent = title;
    el.artist.textContent = [s.artist, s.album].filter(Boolean).join(' — ');
    el.position.textContent = s.count ? `${s.index + 1}/${s.count}` : '';
    const parts = [];
    if (s.format) parts.push(s.format);
    if (s.sampleRate) parts.push(`${(s.sampleRate / 1000).toLocaleString('cs-CZ')} kHz`);
    if (s.channels) parts.push(s.channels === 1 ? 'mono' : s.channels === 2 ? 'stereo' : `${s.channels} kan.`);
    el.format.textContent = parts.join(' · ');
    el.queueCount.textContent = s.count ? String(s.count) : '';

    el.artInitial.textContent = initialOf(title);
    el.artTitle.textContent = title;
    player.style.setProperty('--art-hue', String(hueOf(title || 'x')));
    if (s.cover) {
      if (el.artImage.getAttribute('src') !== s.cover) el.artImage.src = s.cover;
      el.artImage.hidden = false;
      player.dataset.cover = 'true';
    } else {
      el.artImage.hidden = true;
      el.artImage.removeAttribute('src');
      player.dataset.cover = 'false';
    }

    if (!last || last.index !== s.index || Array.isArray(s.queue)) {
      for (const li of el.queueList.children) {
        if (Number(li.dataset.index) === s.index) {
          li.setAttribute('aria-current', 'true');
          // Posunout jen samotný seznam (má-li vlastní posuvník), nikdy celou stránku –
          // ve skinech bez posuvníku fronty by jinak odjel obal a ovládání.
          const list = el.queueList;
          if (list.scrollHeight > list.clientHeight + 1) {
            const top = li.offsetTop - list.offsetTop;
            if (top < list.scrollTop || top + li.offsetHeight > list.scrollTop + list.clientHeight) {
              list.scrollTop = Math.max(0, top - list.clientHeight / 2);
            }
          }
        } else {
          li.removeAttribute('aria-current');
        }
      }
    }
    renderPosition(s.positionMs, s.durationMs);
    if (!last && !s.count) setView('library'); // prázdná fronta → rovnou knihovna
    last = s;
  }

  el.artImage.addEventListener('error', () => {
    el.artImage.hidden = true;
    player.dataset.cover = 'false';
  });

  function showMessage(text) {
    el.message.textContent = text;
    el.message.hidden = false;
    clearTimeout(messageTimer);
    messageTimer = setTimeout(() => { el.message.hidden = true; }, 4000);
  }

  // Přepnutí skinu: nový stylesheet se připojí vedle starého a starý se odpojí
  // teprve po úspěšném načtení. Při chybě zůstane původní vzhled.
  let pendingSkin = null;
  function applySkin(id, href) {
    const current = document.querySelector('link[data-skin]:not([data-pending])');
    if (current && current.dataset.skin === id && current.getAttribute('href') === href) {
      send({ cmd: 'skin-applied', id });
      return;
    }
    if (pendingSkin) pendingSkin.remove();
    const link = document.createElement('link');
    link.rel = 'stylesheet';
    link.dataset.skin = id;
    link.dataset.pending = 'true';
    link.addEventListener('load', () => {
      if (pendingSkin !== link) return;
      pendingSkin = null;
      delete link.dataset.pending;
      for (const old of document.querySelectorAll('link[data-skin]')) if (old !== link) old.remove();
      document.documentElement.dataset.skin = id;
      send({ cmd: 'skin-applied', id });
    });
    link.addEventListener('error', () => {
      if (pendingSkin !== link) return;
      pendingSkin = null;
      link.remove();
      send({ cmd: 'skin-failed', id });
    });
    pendingSkin = link;
    link.href = href;
    document.head.append(link);
  }

  // ------------------------------------------------------------------- pohledy

  function setView(view) {
    player.dataset.view = view;
    for (const b of document.querySelectorAll('.view-button')) {
      b.setAttribute('aria-pressed', String(b.dataset.view === view));
    }
    if (view === 'library' && !libStarted) openTab(currentTab);
  }

  // ------------------------------------------------------------------ knihovna

  const SORTS = {
    tracks: [['title', 'Název'], ['artist', 'Interpret'], ['album', 'Album'], ['added', 'Nově přidané'], ['duration', 'Délka']],
    albums: [['title', 'Název'], ['artist', 'Interpret'], ['year', 'Rok']],
  };
  const sortChoice = { tracks: 'title', albums: 'title' };
  let currentTab = 'tracks';
  let libStarted = false;
  let stack = []; // stránky; poslední je zobrazená
  let renderToken = 0;
  let perfFirstSent = false;
  let playlistsCache = [];

  /** Stránka: { kind, title, args, searchable, actions } */
  function openTab(tab) {
    libStarted = true;
    currentTab = tab;
    for (const t of document.querySelectorAll('.library-tab')) {
      t.setAttribute('aria-selected', String(t.dataset.tab === tab));
    }
    player.dataset.tab = tab;
    stack = [{ kind: tab, title: '', root: true }];
    el.search.value = '';
    loadPage();
  }

  function push(page) {
    stack.push(page);
    loadPage();
  }

  function back() {
    if (stack.length > 1) {
      stack.pop();
      loadPage();
    }
  }

  function setupToolbar(page) {
    const searchable = page.root && ['tracks', 'albums', 'artists'].includes(page.kind);
    el.search.hidden = !searchable;
    const sorts = page.root ? SORTS[page.kind] : null;
    el.sort.hidden = !sorts;
    if (sorts) {
      el.sort.replaceChildren(...sorts.map(([v, label]) => {
        const o = h('option', null, label);
        o.value = v;
        return o;
      }));
      el.sort.value = sortChoice[page.kind];
    }
    el.libHeader.hidden = page.root;
    el.libHeading.textContent = page.title || '';
    el.libActions.replaceChildren(...(page.actions || []));
  }

  async function loadPage(perfName) {
    const page = stack[stack.length - 1];
    const token = ++renderToken;
    setupToolbar(page);
    const t0 = performance.now();
    const q = el.search.hidden ? '' : el.search.value;
    let rows = [];
    try {
      switch (page.kind) {
        case 'tracks':
          rows = trackRows(await lib('tracks', { q, sort: sortChoice.tracks }), {});
          break;
        case 'albums':
          rows = (await lib('albums', { q, sort: sortChoice.albums })).map(albumRow);
          break;
        case 'artists':
          rows = (await lib('artists', { q })).map(artistRow);
          break;
        case 'album':
          rows = trackRows(await lib('album_tracks', { id: page.id }), { numbered: true });
          break;
        case 'artist':
          rows = trackRows(await lib('artist_tracks', { id: page.id }), {});
          break;
        case 'folders': {
          const roots = await lib('roots');
          rows = roots.map(rootRow);
          if (!roots.length) emptyText = 'Žádná složka. Přidej ji tlačítkem „Přidat složku“.';
          break;
        }
        case 'folder': {
          const data = await lib('folders', { rootId: page.rootId, path: page.path });
          rows = data.folders.map((f) => folderRow(page.rootId, f)).concat(trackRows(data.tracks, {}));
          break;
        }
        case 'playlists': {
          playlistsCache = await lib('playlists');
          rows = [newPlaylistRow()].concat(playlistsCache.map(playlistRow));
          break;
        }
        case 'playlist': {
          const data = await lib('playlist_items', { id: page.id });
          page.title = data.name;
          el.libHeading.textContent = data.name;
          rows = playlistItemRows(data.items);
          break;
        }
      }
    } catch (e) {
      if (token !== renderToken) return;
      el.libList.replaceChildren();
      el.libEmpty.hidden = false;
      el.libEmpty.textContent = `Knihovnu nelze načíst: ${e}`;
      return;
    }
    if (token !== renderToken) return; // mezitím přišel novější požadavek
    const tQuery = performance.now();
    renderRows(rows, token, () => {
      const tDone = performance.now();
      if (!perfFirstSent && page.root) {
        perfFirstSent = true;
        send({ cmd: 'perf', name: 'first-list', ms: Math.round(tDone), rows: rows.length });
      }
      if (perfName) {
        send({ cmd: 'perf', name: perfName, ms: Math.round(tDone - t0), rows: rows.length, query: Math.round(tQuery - t0) });
      }
    });
    el.libEmpty.hidden = rows.length > 0;
    if (!rows.length) {
      el.libEmpty.textContent = emptyText || (q ? `Nic neodpovídá „${q}“.` : 'Knihovna je prázdná. Přidej složku s hudbou.');
    }
    emptyText = '';
  }
  let emptyText = '';

  // Dlouhé seznamy se vykreslují po dávkách, aby byl první úsek hned použitelný.
  function renderRows(rows, token, done) {
    el.libList.replaceChildren();
    let i = 0;
    const CHUNK = 250;
    let first = true;
    const step = () => {
      if (token !== renderToken) return;
      const frag = document.createDocumentFragment();
      for (const end = Math.min(rows.length, i + CHUNK); i < end; i++) frag.append(rows[i]);
      el.libList.append(frag);
      if (first) {
        first = false;
        done();
      }
      if (i < rows.length) setTimeout(step, 0);
    };
    step();
  }

  // --- řádky ---

  /** Řádky skladeb; klepnutí přehraje celý tento seznam od dané skladby. */
  function trackRows(tracks, opts) {
    const ids = tracks.map((t) => t.id);
    return tracks.map((t, i) => trackRow(t, i, ids, opts));
  }

  function trackRow(t, i, contextIds, opts) {
    const li = h('li', 'lib-row lib-track');
    li.dataset.kind = 'track';
    if (!t.available) li.dataset.unavailable = 'true';
    const main = button('lib-main', 'lib-play', null);
    main.lib = { ids: contextIds, index: i };
    if (opts.numbered) {
      main.append(h('span', 'lib-number', t.trackNo ? String(t.trackNo).padStart(2, '0') : '··'));
    } else {
      main.append(thumb(t.albumId, t.cover, t.album || t.title));
    }
    const text = h('span', 'lib-text');
    text.append(h('span', 'lib-title', t.title));
    const sub = [t.artist, opts.numbered ? null : t.album].filter(Boolean).join(' · ');
    text.append(h('span', 'lib-sub', t.available ? (sub || t.format) : 'Nedostupné – soubor nebyl nalezen'));
    main.append(text, h('span', 'lib-meta', t.durationMs ? fmtTime(t.durationMs) : ''));
    main.setAttribute('aria-label', [t.title, t.artist, t.durationMs ? fmtTime(t.durationMs) : ''].filter(Boolean).join(', '));
    const more = button('lib-more', 'lib-more', '⋯');
    more.setAttribute('aria-label', `Další akce: ${t.title}`);
    more.lib = { track: t };
    li.append(main, more);
    if (opts.item) {
      const up = button('lib-move lib-up', 'pl-move', '▲');
      up.setAttribute('aria-label', `Posunout výš: ${t.title}`);
      up.lib = { itemId: t.itemId, to: t.position - 1 };
      up.disabled = t.position === 0;
      const down = button('lib-move lib-down', 'pl-move', '▼');
      down.setAttribute('aria-label', `Posunout níž: ${t.title}`);
      down.lib = { itemId: t.itemId, to: t.position + 1 };
      down.disabled = opts.last;
      const rm = button('lib-remove', 'pl-remove', '✕');
      rm.setAttribute('aria-label', `Odebrat z playlistu: ${t.title}`);
      rm.lib = { itemId: t.itemId };
      li.append(up, down, rm);
    }
    return li;
  }

  function playlistItemRows(items) {
    const ids = items.map((t) => t.id);
    return items.map((t, i) => trackRow(t, i, ids, { item: true, last: i === items.length - 1 }));
  }

  function albumRow(a) {
    const li = h('li', 'lib-row lib-album');
    li.dataset.kind = 'album';
    const main = button('lib-main', 'lib-open');
    main.lib = { page: { kind: 'album', id: a.id, title: a.title } };
    const text = h('span', 'lib-text');
    text.append(h('span', 'lib-title', a.title));
    text.append(h('span', 'lib-sub', [a.artist, a.year].filter(Boolean).join(' · ')));
    main.append(thumb(a.id, a.cover, a.title), text,
      h('span', 'lib-meta', `${a.trackCount} ${plural(a.trackCount, 'skladba', 'skladby', 'skladeb')}`));
    li.append(main);
    return li;
  }

  function artistRow(a) {
    const li = h('li', 'lib-row lib-artist');
    li.dataset.kind = 'artist';
    const main = button('lib-main', 'lib-open');
    main.lib = { page: { kind: 'artist', id: a.id, title: a.name } };
    const text = h('span', 'lib-text');
    text.append(h('span', 'lib-title', a.name));
    text.append(h('span', 'lib-sub', `${a.albumCount} ${plural(a.albumCount, 'album', 'alba', 'alb')}`));
    main.append(card(a.name), text, h('span', 'lib-meta', `${a.trackCount} ${plural(a.trackCount, 'skladba', 'skladby', 'skladeb')}`));
    li.append(main);
    return li;
  }

  function rootRow(r) {
    const li = h('li', 'lib-row lib-folder lib-root');
    li.dataset.kind = 'root';
    const main = button('lib-main', 'lib-open');
    main.lib = { page: { kind: 'folder', rootId: r.id, path: '', title: r.name } };
    const text = h('span', 'lib-text');
    text.append(h('span', 'lib-title', `📁 ${r.name}`));
    const when = r.lastScanAt ? new Date(r.lastScanAt).toLocaleString('cs-CZ') : 'zatím neskenováno';
    text.append(h('span', 'lib-sub', `${r.trackCount} ${plural(r.trackCount, 'skladba', 'skladby', 'skladeb')} · ${when}${r.lastScanOk === false ? ' · sken nedokončen' : ''}`));
    main.append(text);
    const rm = button('lib-remove', 'root-remove', '✕');
    rm.setAttribute('aria-label', `Odebrat složku ${r.name} z knihovny`);
    rm.lib = { id: r.id, name: r.name };
    li.append(main, rm);
    return li;
  }

  function folderRow(rootId, f) {
    const li = h('li', 'lib-row lib-folder');
    li.dataset.kind = 'folder';
    const main = button('lib-main', 'lib-open');
    main.lib = { page: { kind: 'folder', rootId, path: f.path, title: f.name } };
    const text = h('span', 'lib-text');
    text.append(h('span', 'lib-title', `📁 ${f.name}`));
    main.append(text, h('span', 'lib-meta', String(f.trackCount)));
    li.append(main);
    return li;
  }

  function newPlaylistRow() {
    const li = h('li', 'lib-row lib-new');
    li.append(button('lib-main', 'pl-new', '＋ Nový playlist'));
    return li;
  }

  function playlistRow(p) {
    const li = h('li', 'lib-row lib-playlist');
    li.dataset.kind = 'playlist';
    const main = button('lib-main', 'lib-open');
    main.lib = { page: { kind: 'playlist', id: p.id, title: p.name } };
    const text = h('span', 'lib-text');
    text.append(h('span', 'lib-title', p.name));
    const missing = p.itemCount - p.availableCount;
    text.append(h('span', 'lib-sub', `${p.itemCount} ${plural(p.itemCount, 'položka', 'položky', 'položek')}${missing ? ` · ${missing} nedostupných` : ''}`));
    main.append(card(p.name), text);
    li.append(main);
    return li;
  }

  function pageActions(page) {
    const acts = [];
    if (['album', 'artist', 'folder', 'playlist'].includes(page.kind)) {
      acts.push(button('btn btn-small', 'lib-play-all', 'Přehrát vše'));
    }
    if (page.kind === 'playlist') {
      const r = button('btn btn-small', 'pl-rename', 'Přejmenovat');
      r.lib = { id: page.id };
      const d = button('btn btn-small', 'pl-delete', 'Smazat');
      d.lib = { id: page.id };
      acts.push(r, d);
    }
    return acts;
  }

  // --- panel akcí (sheet) ---

  function openSheet(title, nodes) {
    el.sheetTitle.textContent = title;
    el.sheetBody.replaceChildren(...nodes);
    el.sheet.hidden = false;
    player.dataset.sheet = 'open';
    const focus = el.sheetBody.querySelector('input, button');
    if (focus) focus.focus();
  }

  function closeSheet() {
    skinsOpen = false;
    settingsOpen = false;
    if (editing) { audioSettings = editing; editing = null; }
    el.sheet.hidden = true;
    delete player.dataset.sheet;
  }

  function nameForm(label, value, onOk) {
    const form = h('form', 'sheet-form');
    const input = h('input', 'sheet-input');
    input.type = 'text';
    input.maxLength = 100;
    input.value = value || '';
    input.setAttribute('aria-label', label);
    input.placeholder = label;
    const ok = h('button', 'btn sheet-ok', 'Uložit');
    ok.type = 'submit';
    form.append(input, ok);
    form.addEventListener('submit', (e) => {
      e.preventDefault();
      const v = input.value.trim();
      if (v) onOk(v);
    });
    return form;
  }

  async function trackSheet(t) {
    const lists = await lib('playlists');
    const pn = button('btn sheet-option', 'play-next', 'Přehrát jako další');
    pn.lib = { ids: [t.id] };
    const aq = button('btn sheet-option', 'add-queue', 'Přidat na konec fronty');
    aq.lib = { ids: [t.id] };
    const nodes = [pn, aq, h('p', 'sheet-text', 'Přidat do playlistu:')];
    for (const p of lists) {
      const b = button('btn sheet-option', 'pl-add', p.name);
      b.lib = { playlistId: p.id, trackId: t.id, name: p.name };
      nodes.push(b);
    }
    nodes.push(nameForm('Nový playlist', '', async (name) => {
      try {
        const { id } = await lib('playlist_create', { name });
        await lib('playlist_add', { id, trackIds: [t.id] });
        closeSheet();
        showMessage(`Přidáno do nového playlistu „${name}“`);
      } catch (e) { showMessage(String(e)); }
    }));
    openSheet(t.title, nodes);
  }

  // ------------------------------------------------------------------- události

  document.addEventListener('click', async (e) => {
    const btn = e.target.closest('[data-action]');
    if (!btn) {
      if (e.target === el.sheet) closeSheet();
      return;
    }
    const a = btn.dataset.action;
    const d = btn.lib || {};
    const page = stack[stack.length - 1];
    try {
      switch (a) {
        case 'play-index': send({ cmd: a, index: Number(btn.dataset.index) }); break;
        case 'view': setView(btn.dataset.view); break;
        case 'audio-open': openAudioSheet(); break;
        case 'tab': openTab(btn.dataset.tab); break;
        case 'lib-back': back(); break;
        case 'lib-open': push({ ...d.page, actions: pageActions(d.page) }); break;
        case 'lib-play': send({ cmd: 'play-tracks', ids: d.ids, index: d.index }); break;
        case 'lib-play-all': {
          const first = el.libList.querySelector('.lib-track .lib-main');
          if (first && first.lib) send({ cmd: 'play-tracks', ids: first.lib.ids, index: 0 });
          break;
        }
        case 'lib-more': await trackSheet(d.track); break;
        case 'pl-add':
          await lib('playlist_add', { id: d.playlistId, trackIds: [d.trackId] });
          closeSheet();
          showMessage(`Přidáno do „${d.name}“`);
          break;
        case 'pl-new':
          openSheet('Nový playlist', [nameForm('Název playlistu', '', async (name) => {
            try {
              await lib('playlist_create', { name });
              closeSheet();
              loadPage();
            } catch (err) { showMessage(String(err)); }
          })]);
          break;
        case 'pl-rename':
          openSheet('Přejmenovat playlist', [nameForm('Název playlistu', page.title, async (name) => {
            try {
              await lib('playlist_rename', { id: d.id, name });
              page.title = name;
              closeSheet();
              loadPage();
            } catch (err) { showMessage(String(err)); }
          })]);
          break;
        case 'pl-delete': {
          const yes = button('btn sheet-option sheet-danger', 'pl-delete-yes', `Smazat „${page.title}“`);
          yes.lib = { id: d.id };
          openSheet('Smazat playlist?', [h('p', 'sheet-text', 'Smaže se jen playlist, skladby zůstanou v knihovně.'), yes]);
          break;
        }
        case 'pl-delete-yes':
          await lib('playlist_delete', { id: d.id });
          closeSheet();
          back();
          break;
        case 'pl-move':
          await lib('playlist_move_item', { itemId: d.itemId, to: d.to });
          await loadPage();
          break;
        case 'pl-remove':
          await lib('playlist_remove_item', { itemId: d.itemId });
          await loadPage();
          break;
        case 'root-remove': send({ cmd: 'root-remove', id: d.id, name: d.name }); break;
        case 'queue-move': send({ cmd: a, from: d.from, to: d.to }); break;
        case 'queue-remove': send({ cmd: a, index: d.index }); break;
        case 'play-next':
        case 'add-queue':
          send({ cmd: a, ids: d.ids });
          closeSheet();
          break;
        case 'lyric-seek': send({ cmd: 'seek', ms: d.t }); break;
        case 'skin-use': send({ cmd: a, id: d.id }); break;
        case 'sleep-set':
          send({ cmd: a, mode: d.mode, minutes: d.minutes || 0 });
          closeSheet();
          break;
        case 'covers-clear': send({ cmd: a }); break;
        case 'skin-delete': send({ cmd: a, id: d.id }); break;
        case 'sheet-close': closeSheet(); break;
        default: send({ cmd: a }); // play-pause, next, prev, pick-folder, scan, scan-cancel
      }
    } catch (err) {
      showMessage(String(err));
    }
  });

  let searchTimer = 0;
  el.search.addEventListener('input', () => {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => loadPage('search'), 150);
  });
  el.sort.addEventListener('change', () => {
    const page = stack[stack.length - 1];
    sortChoice[page.kind] = el.sort.value;
    loadPage('sort');
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && !el.sheet.hidden) closeSheet();
  });

  let refreshTimer = 0;
  function renderScan(m) {
    player.dataset.scanning = String(!!m.running);
    el.scanCancel.hidden = !m.running;
    el.scanStart.hidden = !!m.running;
    if (m.running) {
      el.scanText.textContent = `${m.phase} · ${m.root} · ${m.found} skladeb` + (m.failed ? ` · ${m.failed} chyb` : '');
    } else {
      el.scanText.textContent = m.message || '';
    }
  }

  // ------------------------------------------------------------- časová osa
  // Tažení po ose jen posouvá náhled; seek se pošle až po puštění (jeden přesný seek).
  function fractionAt(e) {
    const r = el.bar.getBoundingClientRect();
    return Math.min(1, Math.max(0, (e.clientX - r.left) / r.width));
  }
  function previewSeek(f) {
    if (!(lastDur > 0)) return;
    const ms = Math.round(f * lastDur);
    player.style.setProperty('--progress', f.toFixed(4));
    el.elapsed.textContent = fmtTime(ms);
    return ms;
  }
  el.bar.addEventListener('pointerdown', (e) => {
    if (!(lastDur > 0)) return;
    seeking = true;
    player.dataset.seeking = 'true';
    el.bar.setPointerCapture(e.pointerId);
    previewSeek(fractionAt(e));
  });
  el.bar.addEventListener('pointermove', (e) => { if (seeking) previewSeek(fractionAt(e)); });
  const endSeek = (e, commit) => {
    if (!seeking) return;
    seeking = false;
    delete player.dataset.seeking;
    if (commit) {
      const ms = previewSeek(fractionAt(e));
      if (ms != null) send({ cmd: 'seek', ms });
    } else {
      renderPosition(lastPos, lastDur, true);
    }
  };
  el.bar.addEventListener('pointerup', (e) => endSeek(e, true));
  el.bar.addEventListener('pointercancel', (e) => endSeek(e, false));
  el.bar.addEventListener('keydown', (e) => {
    if (!(lastDur > 0)) return;
    const step = e.key === 'ArrowRight' ? 5000 : e.key === 'ArrowLeft' ? -5000 : 0;
    if (!step) return;
    e.preventDefault();
    send({ cmd: 'seek', ms: Math.max(0, Math.min(lastDur, lastPos + step)) });
  });

  // ------------------------------------------------------------------- text
  let lyricLines = [];
  let lyricCurrent = -1;
  function renderLyrics(lines) {
    lyricLines = lines;
    lyricCurrent = -1;
    el.lyricsList.replaceChildren(...lines.map((l, i) => {
      const li = h('li', 'lyrics-item');
      li.dataset.index = String(i);
      const b = button('lyrics-line', 'lyric-seek', l.text || '♪');
      b.lib = { t: l.t };
      b.setAttribute('aria-label', `${fmtTime(l.t)} ${l.text || 'mezihra'} – přeskočit sem`);
      li.append(b);
      return li;
    }));
    highlightLyric(lastPos);
  }
  function highlightLyric(ms) {
    if (!lyricLines.length) return;
    let i = -1;
    for (let k = 0; k < lyricLines.length && lyricLines[k].t <= ms; k++) i = k;
    if (i === lyricCurrent) return;
    const items = el.lyricsList.children;
    if (lyricCurrent >= 0 && items[lyricCurrent]) items[lyricCurrent].removeAttribute('aria-current');
    lyricCurrent = i;
    if (i >= 0 && items[i]) {
      items[i].setAttribute('aria-current', 'true');
      // Posunout jen seznam textu, nikdy celou stránku.
      const box = el.lyrics;
      if (box.scrollHeight > box.clientHeight + 1) {
        box.scrollTop = Math.max(0, items[i].offsetTop - box.offsetTop - box.clientHeight / 3);
      }
    }
  }

  // ------------------------------------------------------------ nastavení zvuku
  let audioSettings = null;
  let audioDisplay = null;
  let audioTimer = 0;
  const BAND_LABELS = ['31', '62', '125', '250', '500', '1k', '2k', '4k', '8k', '16k'];
  const PRESET_LABELS = { flat: 'Plochý', bass: 'Basy', treble: 'Výšky', voice: 'Hlas', loudness: 'Loudness', warm: 'Teplý', custom: 'Vlastní' };

  // Odesílá vždy objekt, který panel právě upravuje (ne poslední odpověď nativní strany).
  let editing = null;
  function pushAudio() {
    clearTimeout(audioTimer);
    const st = editing;
    audioTimer = setTimeout(() => send({ cmd: 'audio-set', settings: st }), 120);
  }

  function rangeInput(min, max, step, value, label) {
    const r = h('input');
    r.type = 'range';
    r.min = String(min);
    r.max = String(max);
    r.step = String(step);
    r.value = String(value);
    r.setAttribute('aria-label', label);
    return r;
  }

  function openAudioSheet() {
    if (!audioSettings) { send({ cmd: 'audio-get' }); return; }
    const st = JSON.parse(JSON.stringify(audioSettings));
    editing = st;
    const nodes = [];

    // Crossfade
    const cfRow = h('div', 'audio-row');
    const cfLabel = h('label');
    const cfText = () => (st.crossfadeMs ? `Prolínání skladeb: ${st.crossfadeMs / 1000} s` : 'Prolínání skladeb: vypnuto');
    cfLabel.textContent = cfText();
    const cf = rangeInput(0, 10, 1, Math.round(st.crossfadeMs / 1000), 'Prolínání skladeb v sekundách');
    cf.addEventListener('input', () => { st.crossfadeMs = Number(cf.value) * 1000; cfLabel.textContent = cfText(); pushAudio(); });
    cfRow.append(cfLabel, cf);
    nodes.push(cfRow);

    // ReplayGain
    const rgRow = h('div', 'audio-row');
    const rgLabel = h('label', null, 'Vyrovnání hlasitosti (ReplayGain)');
    const rg = h('select');
    rg.setAttribute('aria-label', 'Vyrovnání hlasitosti');
    for (const [v, t] of [['off', 'Vypnuto'], ['track', 'Podle skladby'], ['album', 'Podle alba']]) {
      const o = h('option', null, t);
      o.value = v;
      rg.append(o);
    }
    rg.value = st.replayGain;
    rg.addEventListener('change', () => { st.replayGain = rg.value; pushAudio(); });
    rgRow.append(rgLabel, rg);
    nodes.push(rgRow);

    // EQ
    const eqRow = h('div', 'audio-row');
    const eqLabel = h('label', null, 'Ekvalizér');
    const eqOn = h('input');
    eqOn.type = 'checkbox';
    eqOn.checked = !!st.eqEnabled;
    eqOn.setAttribute('aria-label', 'Zapnout ekvalizér');
    const preset = h('select');
    preset.setAttribute('aria-label', 'Předvolba ekvalizéru');
    for (const k of [...Object.keys(st.presets), 'custom']) {
      const o = h('option', null, PRESET_LABELS[k] || k);
      o.value = k;
      preset.append(o);
    }
    preset.value = st.eqPreset in st.presets ? st.eqPreset : 'custom';
    eqRow.append(eqLabel, eqOn, preset);
    nodes.push(eqRow);

    const grid = h('div', 'audio-eq');
    const sliders = st.eqGainsDb.map((g, i) => {
      const box = h('div', 'audio-band');
      const r = rangeInput(-12, 12, 1, g, `${BAND_LABELS[i]} Hz, zisk v dB`);
      const val = h('span', 'audio-band-value', `${g > 0 ? '+' : ''}${g}`);
      r.addEventListener('input', () => {
        st.eqGainsDb[i] = Number(r.value);
        val.textContent = `${r.value > 0 ? '+' : ''}${r.value}`;
        st.eqPreset = 'custom';
        preset.value = 'custom';
        pushAudio();
      });
      box.append(h('span', null, BAND_LABELS[i]), r, val);
      grid.append(box);
      return { r, val };
    });
    nodes.push(grid);

    const preRow = h('div', 'audio-row');
    const preLabel = h('label', null, `Předzesílení EQ: ${st.eqPreampDb} dB`);
    const pre = rangeInput(-12, 6, 1, st.eqPreampDb, 'Předzesílení ekvalizéru v dB');
    pre.addEventListener('input', () => { st.eqPreampDb = Number(pre.value); preLabel.textContent = `Předzesílení EQ: ${pre.value} dB`; pushAudio(); });
    preRow.append(preLabel, pre);
    nodes.push(preRow);

    eqOn.addEventListener('change', () => { st.eqEnabled = eqOn.checked; pushAudio(); });
    preset.addEventListener('change', () => {
      if (preset.value === 'custom') return;
      st.eqPreset = preset.value;
      st.eqGainsDb = [...st.presets[preset.value]];
      sliders.forEach((s2, i) => { s2.r.value = String(st.eqGainsDb[i]); s2.val.textContent = `${st.eqGainsDb[i] > 0 ? '+' : ''}${st.eqGainsDb[i]}`; });
      pushAudio();
    });

    const disp = audioDisplay || { viz: true, calm: false };
    const vizRow = h('div', 'audio-row');
    const vizLabel = h('label', null, 'Vizualizace ve skinu (měřič podle hudby)');
    const vizOn = h('input');
    vizOn.type = 'checkbox';
    vizOn.checked = !!disp.viz;
    vizOn.setAttribute('aria-label', 'Vizualizace ve skinu');
    vizOn.addEventListener('change', () => send({ cmd: 'display-set', viz: vizOn.checked }));
    vizRow.append(vizLabel, vizOn);
    const calmRow = h('div', 'audio-row');
    const calmLabel = h('label', null, 'Klidný režim (méně pohybu, bez blikání)');
    const calmOn = h('input');
    calmOn.type = 'checkbox';
    calmOn.checked = !!disp.calm;
    calmOn.setAttribute('aria-label', 'Klidný režim');
    calmOn.addEventListener('change', () => send({ cmd: 'display-set', calm: calmOn.checked }));
    calmRow.append(calmLabel, calmOn);
    nodes.push(h('p', 'sheet-text', 'Zobrazení:'), vizRow, calmRow);

    nodes.push(h('p', 'sheet-text', 'Nastavení patří přehrávači – skin zvuk nemění. Proti přebuzení chrání limiter.'));
    openSheet('Zvuk a přehrávání', nodes);
  }

  // ------------------------------------------------------------ časovač spánku
  let sleepInfo = null;
  function renderSleep(mode, left) {
    player.dataset.sleep = (mode || 'OFF').toLowerCase();
    let t = '';
    if (mode === 'MINUTES') t = `☾ ${Math.max(1, Math.ceil(left / 60000))} min`;
    else if (mode === 'END_OF_TRACK') t = '☾ konec skladby';
    else if (mode === 'END_OF_ALBUM') t = '☾ konec alba';
    el.sleep.textContent = t;
    el.sleep.hidden = !t;
  }

  function sleepSheet() {
    const opts = [
      ['MINUTES', 15, 'Za 15 minut'], ['MINUTES', 30, 'Za 30 minut'], ['MINUTES', 45, 'Za 45 minut'],
      ['MINUTES', 60, 'Za hodinu'], ['MINUTES', 90, 'Za 90 minut'],
      ['END_OF_TRACK', 0, 'Na konci skladby'], ['END_OF_ALBUM', 0, 'Na konci alba'], ['OFF', 0, 'Vypnout časovač'],
    ];
    const nodes = [];
    if (sleepInfo && sleepInfo.mode !== 'OFF') nodes.push(h('p', 'sheet-text', `Teď: ${el.sleep.textContent.replace('☾ ', '')}`));
    for (const [mode, minutes, label] of opts) {
      const b = button('btn sheet-option', 'sleep-set', label);
      b.lib = { mode, minutes };
      nodes.push(b);
    }
    nodes.push(h('p', 'sheet-text', 'Po vypršení se hudba pozastaví (minutový časovač ji poslední 3 s ztlumí). Přehrát pak pokračuje.'));
    openSheet('Časovač spánku', nodes);
  }

  // ------------------------------------------------------- knihovna a úložiště
  let settingsOpen = false;
  function librarySettingsSheet(m) {
    const nodes = [h('p', 'sheet-text', 'Povolené složky s hudbou:')];
    for (const r of m.roots || []) {
      const row = h('div', 'settings-root');
      const text = h('span', 'lib-text');
      text.append(h('span', 'lib-title', `📁 ${r.name}`));
      text.append(h('span', 'lib-sub', `${r.trackCount} skladeb${r.lastScanOk === false ? ' · sken nedokončen' : ''}`));
      const rm = button('btn btn-small', 'root-remove', 'Odebrat');
      rm.lib = { id: r.id, name: r.name };
      rm.setAttribute('aria-label', `Odebrat složku ${r.name}`);
      row.append(text, rm);
      nodes.push(row);
    }
    if (!(m.roots || []).length) nodes.push(h('p', 'sheet-text', 'Zatím žádná.'));
    nodes.push(button('btn sheet-option', 'pick-folder', 'Přidat složku…'), button('btn sheet-option', 'scan', 'Přeskenovat všechny složky'));

    const scanRow = h('div', 'audio-row');
    const scanLabel = h('label', null, 'Přeskenovat při spuštění aplikace');
    const scanOn = h('input');
    scanOn.type = 'checkbox';
    scanOn.checked = !!m.scanOnStart;
    scanOn.setAttribute('aria-label', 'Přeskenovat při spuštění aplikace');
    scanOn.addEventListener('change', () => send({ cmd: 'library-settings-set', scanOnStart: scanOn.checked }));
    scanRow.append(scanLabel, scanOn);
    nodes.push(scanRow);

    const mb = (m.cacheBytes / 1024 / 1024).toLocaleString('cs-CZ', { maximumFractionDigits: 1 });
    nodes.push(h('p', 'sheet-text', `Náhledy obalů: ${mb} MB (${m.cacheFiles} souborů)`));
    const limRow = h('div', 'audio-row');
    const limLabel = h('label', null, 'Limit cache obalů');
    const lim = h('select');
    lim.setAttribute('aria-label', 'Limit cache obalů');
    for (const [v, t] of [[0, 'Bez limitu'], [25, '25 MB'], [50, '50 MB'], [100, '100 MB'], [250, '250 MB']]) {
      const o = h('option', null, t);
      o.value = String(v);
      lim.append(o);
    }
    lim.value = String(m.coverLimitMb || 0);
    lim.addEventListener('change', () => send({ cmd: 'library-settings-set', coverLimitMb: Number(lim.value) }));
    limRow.append(limLabel, lim);
    nodes.push(limRow, button('btn sheet-option', 'covers-clear', 'Vymazat náhledy obalů (při dalším skenu se vytvoří znovu)'));
    openSheet('Knihovna a úložiště', nodes);
    settingsOpen = true;
  }

  // ------------------------------------------------------------ správce skinů
  let skinsOpen = false;
  function skinsSheet(items) {
    const nodes = items.map((it) => {
      const row = h('div', 'skin-item');
      if (it.active) row.dataset.active = 'true';
      let pic;
      if (it.preview) {
        pic = h('img', 'skin-preview');
        pic.alt = '';
        pic.loading = 'lazy';
        pic.src = it.preview;
        pic.addEventListener('error', () => pic.replaceWith(card(it.name)), { once: true });
      } else {
        pic = card(it.name);
        pic.classList.add('skin-preview');
      }
      const text = h('div', 'skin-text');
      text.append(h('span', 'skin-name', it.name));
      text.append(h('span', 'skin-meta', [it.builtin ? 'vestavěný' : (it.author || 'neznámý autor'), `verze ${it.version}`].join(' · ')));
      if (it.description) text.append(h('span', 'skin-desc', it.description));
      const acts = h('div', 'skin-actions');
      const use = button('btn btn-small skin-use', 'skin-use', it.active ? 'Používá se' : 'Použít');
      use.lib = { id: it.id };
      use.disabled = !!it.active;
      acts.append(use);
      if (!it.builtin) {
        const del = button('btn btn-small skin-delete', 'skin-delete', 'Smazat');
        del.lib = { id: it.id };
        del.setAttribute('aria-label', `Smazat skin ${it.name}`);
        acts.append(del);
      }
      row.append(pic, text, acts);
      return row;
    });
    const imp = button('btn sheet-option', 'skin-import', 'Importovat skin (ZIP)…');
    const starter = button('btn sheet-option', 'skin-starter', 'Uložit vzor skinu (ZIP)…');
    nodes.push(imp, starter, h('p', 'sheet-text', 'Skin mění jen vzhled a rozložení. Nemůže spouštět skripty, sahat na internet ani měnit zvuk.'));
    openSheet('Skiny', nodes);
    skinsOpen = true;
  }

  /** Hodnoty měřiče z nativní strany (jen čtyři čísla). */
  function meterSet(l, b, m, t) {
    const st = player.style;
    st.setProperty('--level', l);
    st.setProperty('--bass', b);
    st.setProperty('--mid', m);
    st.setProperty('--treble', t);
  }

  window.osp = {
    meter: meterSet,
    /** Systémové „Zpět“: vrací true, pokud ho UI zpracovalo (jinak se aplikace zavře). */
    back() {
      if (!el.sheet.hidden) { closeSheet(); return true; }
      if (player.dataset.view === 'library' && stack.length > 1) { back(); return true; }
      if (player.dataset.view === 'library' && last && last.count) { setView('player'); return true; }
      if (player.dataset.view === 'lyrics') { setView('player'); return true; }
      return false;
    },
    receive(json) {
      let m;
      try { m = JSON.parse(json); } catch { return; }
      switch (m.type) {
        case 'state': renderState(m); break;
        case 'position':
          if (m.sleepMode) sleepInfo = { mode: m.sleepMode, left: m.sleepRemainingMs };
          renderPosition(m.positionMs, m.durationMs);
          break;
        case 'sleep-open': sleepSheet(); break;
        case 'display':
          player.dataset.viz = m.viz ? 'on' : 'off';
          calmSetting = !!m.calm;
          applyMotion();
          player.dataset.fullscreen = String(!!m.fullscreen);
          if (!m.viz) meterSet(0, 0, 0, 0);
          break;
        case 'library-settings':
          if (m.open || (settingsOpen && !el.sheet.hidden)) librarySettingsSheet(m);
          break;
        case 'skin': applySkin(m.id, m.href); break;
        case 'message': showMessage(m.text); break;
        case 'scan': renderScan(m); break;
        case 'lyrics': renderLyrics(m.lines || []); break;
        case 'skins':
          if (m.open || (skinsOpen && !el.sheet.hidden)) skinsSheet(m.items || []);
          break;
        case 'audio':
          // Během úprav v panelu platí hodnoty z panelu; odpověď nativní strany je nepřepíše.
          if (!editing || el.sheet.hidden) audioSettings = m.settings;
          if (m.display) audioDisplay = m.display;
          if (m.open) openAudioSheet();
          break;
        case 'library-changed':
          if (libStarted && el.sheet.hidden) {
            clearTimeout(refreshTimer);
            refreshTimer = setTimeout(() => loadPage(), 400);
          }
          break;
        case 'lib-result': {
          const p = pending.get(m.reqId);
          if (!p) break;
          pending.delete(m.reqId);
          if (m.ok) p.resolve(m.data); else p.reject(m.error);
          break;
        }
      }
    },
  };

  player.dataset.view = 'player';
  // Po (znovu)vytvoření stránky si UI jen vyžádá aktuální stav – nic neotevírá.
  send({ cmd: 'ready' });
})();
