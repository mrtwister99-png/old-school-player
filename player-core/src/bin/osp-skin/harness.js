// osp-skin náhled – ovládací panel a náhrada nativní strany aplikace.
// Odpovídá na povely stránky aplikace (iframe) ukázkovými daty. NIC SE NEPŘEHRÁVÁ: čas běží
// jen jako simulace a měřič v režimu „simulace“ je výpočet z času, ne zvuk.
'use strict';
(() => {
  const $ = (s) => document.querySelector(s);
  const frame = $('#app');
  const log = (t) => { $('#log').textContent = t; };

  // -------------------------------------------------------------- ukázková data
  const TRACKS = [
    ['Ranní vlak', 'Kazetový klub', 'Strana A', 214000],
    ['Neonové město', 'Kazetový klub', 'Strana A', 187000],
    ['Pomalé tango', 'Kazetový klub', 'Strana A', 243000],
    ['Signál z věže', 'Rádio Pražák', 'Krátké vlny', 198000],
    ['Šumění', 'Rádio Pražák', 'Krátké vlny', 305000],
    ['Dlouhá noc u moře', 'Lenka a Pásky', 'Léto 89', 226000],
    ['Plážový tranzistor', 'Lenka a Pásky', 'Léto 89', 171000],
    ['Poslední stopa', 'Lenka a Pásky', 'Léto 89', 259000],
  ].map(([title, artist, album, durationMs], i) => ({
    id: i + 1, title, artist, album, durationMs, albumId: album.length, cover: 0,
    trackNo: (i % 3) + 1, available: true, format: 'FLAC',
  }));
  const LONG = 'Velmi dlouhý název skladby, který se na displej nevejde ani na šířku tabletu (remaster 2026)';
  const LYRICS = ['Ráno na nádraží', 'světla blikají', '', 'kazeta se točí', 'pásek nespí', 'a vlak jede dál'];

  const st = {
    queue: TRACKS.map((t) => t.id), index: 0, positionMs: 32000, status: 'playing',
    shuffle: false, repeat: 'off', queueVersion: 1, sentQueue: 0,
  };
  const track = () => TRACKS.find((t) => t.id === st.queue[st.index]);
  const opt = (id) => $(id).checked;

  // Obal: vygenerovaný obrázek (data:image/png) – ve skutečné aplikaci je to obal alba.
  const covers = new Map();
  function coverFor(t) {
    if (!covers.has(t.album)) {
      const c = document.createElement('canvas');
      c.width = c.height = 480;
      const g = c.getContext('2d');
      const hue = [...t.album].reduce((a, ch) => (a * 31 + ch.charCodeAt(0)) % 360, 7);
      const grd = g.createLinearGradient(0, 0, 480, 480);
      grd.addColorStop(0, `hsl(${hue} 60% 55%)`);
      grd.addColorStop(1, `hsl(${(hue + 60) % 360} 55% 25%)`);
      g.fillStyle = grd;
      g.fillRect(0, 0, 480, 480);
      g.fillStyle = '#fff3';
      for (let i = 0; i < 9; i++) g.fillRect(0, 40 + i * 48, 480, 14);
      g.fillStyle = '#fff';
      g.font = 'bold 44px system-ui, sans-serif';
      g.fillText(t.album, 28, 420);
      g.font = '24px system-ui, sans-serif';
      g.fillText(t.artist, 30, 456);
      covers.set(t.album, c.toDataURL('image/png'));
    }
    return covers.get(t.album);
  }

  // ------------------------------------------------------------ do stránky
  function toApp(m) {
    const w = frame.contentWindow;
    if (w && w.osp) w.osp.receive(JSON.stringify(m));
  }

  function status() {
    const s = document.querySelector('input[name="status"]:checked').value;
    return s === 'empty' ? 'idle' : s;
  }

  function sendState() {
    const empty = document.querySelector('input[name="status"]:checked').value === 'empty';
    const t = empty ? null : track();
    const s = status();
    const m = {
      type: 'state', status: s, playWhenReady: s === 'playing' || s === 'loading',
      index: empty ? -1 : st.index, count: empty ? 0 : st.queue.length,
      title: t ? (opt('#longTitle') && st.index === 0 ? LONG : t.title) : '',
      artist: t ? t.artist : null, album: t ? t.album : null,
      cover: t && opt('#cover') ? coverFor(t) : null,
      format: t ? 'FLAC' : '', sampleRate: t ? 44100 : 0, channels: t ? 2 : 0,
      positionMs: t ? st.positionMs : 0, durationMs: t ? t.durationMs : -1,
      error: s === 'error' ? 'soubor nelze přečíst (ukázka)' : null,
      queueVersion: st.queueVersion, shuffle: st.shuffle, repeat: st.repeat,
      hasLyrics: !!t && opt('#lyrics'), trackId: t ? t.id : null,
      sleepMode: opt('#sleep') ? 'MINUTES' : 'OFF', sleepRemainingMs: opt('#sleep') ? 14 * 60000 : 0,
    };
    if (st.sentQueue !== st.queueVersion || empty) {
      m.queue = empty ? [] : st.queue.map((id) => TRACKS.find((x) => x.id === id).title);
      st.sentQueue = empty ? 0 : st.queueVersion;
    }
    toApp(m);
    toApp({ type: 'lyrics', lines: m.hasLyrics ? LYRICS.map((text, i) => ({ t: i * 8000, text })) : [] });
    sendPosition();
  }

  function sendPosition() {
    const t = track();
    const empty = document.querySelector('input[name="status"]:checked').value === 'empty';
    toApp({ type: 'position', positionMs: empty ? 0 : st.positionMs, durationMs: empty ? -1 : t.durationMs,
            sleepMode: opt('#sleep') ? 'MINUTES' : 'OFF', sleepRemainingMs: opt('#sleep') ? 14 * 60000 : 0 });
  }

  function sendDisplay() {
    toApp({ type: 'display', viz: opt('#viz'), calm: opt('#calm'), fullscreen: opt('#fullscreen') });
  }

  function go(index) {
    st.index = (index + st.queue.length) % st.queue.length;
    st.positionMs = 0;
    sendState();
  }

  function libData(method, a) {
    const q = (a.q || '').toLowerCase();
    const match = (t) => !q || `${t.title} ${t.artist} ${t.album}`.toLowerCase().includes(q);
    const albums = [...new Set(TRACKS.map((t) => t.album))].map((title) => {
      const ts = TRACKS.filter((t) => t.album === title);
      return { id: title.length, title, artist: ts[0].artist, year: 1989, trackCount: ts.length, cover: 0 };
    });
    const artists = [...new Set(TRACKS.map((t) => t.artist))].map((name, i) => {
      const ts = TRACKS.filter((t) => t.artist === name);
      return { id: i + 1, name, albumCount: new Set(ts.map((t) => t.album)).size, trackCount: ts.length };
    });
    switch (method) {
      case 'tracks': return TRACKS.filter(match);
      case 'albums': return albums.filter((x) => !q || x.title.toLowerCase().includes(q));
      case 'artists': return artists.filter((x) => !q || x.name.toLowerCase().includes(q));
      case 'album_tracks': return TRACKS.filter((t) => t.albumId === a.id);
      case 'artist_tracks': return TRACKS.filter((t) => t.artist === (artists.find((x) => x.id === a.id) || {}).name);
      case 'roots': return [{ id: 1, name: 'Hudba (ukázka)', trackCount: TRACKS.length, lastScanAt: Date.now(), lastScanOk: true }];
      case 'folders': return { folders: [{ name: 'Kazetový klub', path: 'Kazetový klub', trackCount: 3 }], tracks: TRACKS.slice(3) };
      case 'playlists': return [{ id: 1, name: 'Na cestu', itemCount: 3, availableCount: 3 }];
      case 'playlist_items': return { name: 'Na cestu', items: TRACKS.slice(0, 3).map((t, i) => ({ ...t, itemId: i + 1, position: i })) };
      default: return null; // úpravy playlistů se v náhledu neukládají
    }
  }

  // Povely ze stránky aplikace (stejné, jaké dostává nativní strana v telefonu).
  window.addEventListener('message', (e) => {
    if (e.origin !== location.origin || e.source !== frame.contentWindow || !e.data || typeof e.data.osp !== 'string') return;
    let m;
    try { m = JSON.parse(e.data.osp); } catch { return; }
    switch (m.cmd) {
      case 'ready':
        sendDisplay();
        st.sentQueue = 0;
        sendState();
        if (lastGood) applySkin(true);
        break;
      case 'play-pause': {
        const cur = status();
        setStatus(cur === 'playing' || cur === 'loading' ? 'paused' : 'playing');
        break;
      }
      case 'next': go(st.index + 1); break;
      case 'prev': if (st.positionMs > 3000) { st.positionMs = 0; sendState(); } else go(st.index - 1); break;
      case 'play-index': go(m.index); break;
      case 'play-tracks': go(Math.max(0, st.queue.indexOf(m.ids[m.index]))); break;
      case 'seek': st.positionMs = Math.max(0, m.ms); sendState(); break;
      case 'shuffle': st.shuffle = !st.shuffle; sendState(); break;
      case 'repeat': st.repeat = ({ off: 'all', all: 'one', one: 'off' })[st.repeat]; sendState(); break;
      case 'queue-move': {
        const [x] = st.queue.splice(m.from, 1);
        st.queue.splice(m.to, 0, x);
        if (st.index === m.from) st.index = m.to;
        st.queueVersion++;
        sendState();
        break;
      }
      case 'queue-remove':
        if (st.queue.length > 1) { st.queue.splice(m.index, 1); st.index = Math.min(st.index, st.queue.length - 1); st.queueVersion++; }
        sendState();
        break;
      case 'lib': toApp({ type: 'lib-result', reqId: m.reqId, ok: true, data: libData(m.method, m.args || {}) }); break;
      case 'audio-get':
        toApp({ type: 'audio', open: true, display: { viz: opt('#viz'), calm: opt('#calm') }, settings: {
          crossfadeMs: 0, replayGain: 'off', replayGainPreampDb: 0, eqEnabled: false, eqPreset: 'flat', eqPreampDb: 0,
          eqGainsDb: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0], presets: { flat: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0] } } });
        break;
      case 'skins-list':
        toApp({ type: 'skins', open: false, items: [{ id: 'preview', name: skinName, builtin: false, version: '', active: true }] });
        break;
      case 'skin-applied': log(`Skin načten ve stránce (${new Date().toLocaleTimeString('cs-CZ')}).`); break;
      case 'skin-failed': log('Stránka skin nenačetla – zůstává předchozí vzhled.'); break;
      case 'perf': case 'audio-set': case 'display-set': break;
      default:
        toApp({ type: 'message', text: `„${m.cmd}“ – v náhledu se nic nepřehrává ani neukládá` });
    }
    showAttrs();
  });

  function setStatus(s) {
    document.querySelector(`input[name="status"][value="${s}"]`).checked = true;
    sendState();
  }

  // ------------------------------------------------------------- čas a měřič
  let lastTick = performance.now();
  setInterval(() => {
    const now = performance.now();
    if (status() === 'playing' && document.querySelector('input[name="status"]:checked').value !== 'empty') {
      st.positionMs += now - lastTick;
      if (st.positionMs >= track().durationMs) go(st.index + 1); else sendPosition();
    }
    lastTick = now;
  }, 250);

  const manual = () => [...document.querySelectorAll('[data-m]')].map((i) => Number(i.value));
  let meterTimer = 0;
  function meterLoop() {
    clearTimeout(meterTimer);
    if (opt('#viz')) {
      const w = frame.contentWindow;
      let v;
      if (document.querySelector('input[name="meter"]:checked').value === 'manual') v = manual();
      else if (status() !== 'playing') v = [0, 0, 0, 0];
      else {
        const t = performance.now() / 1000;
        const beat = Math.max(0, Math.sin(t * Math.PI * 2 * 2)) ** 4; // simulace – NE skutečný zvuk
        v = [0.55 + 0.3 * Math.sin(t * 1.3) * 0.5 + 0.25 * beat, 0.35 + 0.6 * beat, 0.45 + 0.25 * Math.sin(t * 3.1), 0.25 + 0.2 * Math.sin(t * 7.3)]
          .map((x) => Math.min(1, Math.max(0, x)));
      }
      if (w && w.osp && w.osp.meter) w.osp.meter(...v.map((x) => x.toFixed(3)));
    }
    meterTimer = setTimeout(meterLoop, opt('#calm') ? 200 : 33);
  }
  meterLoop();
  $('#meterManual').hidden = true;
  for (const r of document.querySelectorAll('input[name="meter"]')) {
    r.addEventListener('change', () => { $('#meterManual').hidden = r.value !== 'manual' || !r.checked; });
  }

  // --------------------------------------------------------- ovládací panel
  function applySize() {
    const [w, h] = $('#size').value.split('x').map(Number);
    const d = $('#device');
    d.style.width = `${w + 20}px`;
    d.style.height = `${h + 20}px`;
  }
  $('#size').addEventListener('change', applySize);
  applySize();

  for (const i of document.querySelectorAll('input[name="status"], #cover, #lyrics, #longTitle, #sleep')) {
    i.addEventListener('change', () => { if (i.id === 'longTitle') st.sentQueue = 0; sendState(); });
  }
  for (const i of document.querySelectorAll('#viz, #calm, #fullscreen')) {
    i.addEventListener('change', () => { sendDisplay(); if (!opt('#viz')) frame.contentWindow.osp.meter(0, 0, 0, 0); });
  }
  for (const b of document.querySelectorAll('[data-view]')) {
    b.addEventListener('click', () => {
      const btn = frame.contentDocument.querySelector(`.view-button[data-view="${b.dataset.view}"]`);
      if (btn && !btn.hidden) btn.click(); else log(`Pohled „${b.dataset.view}“ teď není dostupný (např. skladba bez textu).`);
      showAttrs();
    });
  }

  function showAttrs() {
    const p = frame.contentDocument && frame.contentDocument.querySelector('.player');
    if (!p) return;
    $('#attrs').textContent = Object.entries(p.dataset).map(([k, v]) => `data-${k.replace(/[A-Z]/g, (c) => `-${c.toLowerCase()}`)}="${v}"`).join('\n');
  }
  setInterval(showAttrs, 1000);

  // ------------------------------------------------- skin a hlídání změn
  let lastGood = 0;
  let skinName = '–';
  function applySkin(force) {
    if (!lastGood) return;
    toApp({ type: 'skin', id: 'preview', href: `/skin/style.css?v=${lastGood}` });
    if (!force) log(`Nová verze skinu ${lastGood} (${new Date().toLocaleTimeString('cs-CZ')}).`);
  }

  async function poll() {
    try {
      const s = await (await fetch('/__status', { cache: 'no-store' })).json();
      if (s.version && s.version !== lastGood) {
        lastGood = s.version;
        skinName = s.manifest ? `${s.manifest.name} (${s.manifest.id}) v${s.manifest.version}` : '–';
        $('#skinName').textContent = skinName;
        applySkin(false);
      }
      const err = $('#error');
      if (s.error) {
        const e = s.error;
        $('#errorWhere').textContent = [e.file, e.line ? `řádek ${e.line}` : null].filter(Boolean).join(', ') || '(celý skin)';
        $('#errorMsg').textContent = `${e.message} [${e.code}]`;
        err.querySelector('.error-title').textContent = lastGood
          ? 'Chyba ve skinu – náhled ukazuje poslední funkční verzi'
          : 'Chyba ve skinu – zatím není žádná funkční verze, náhled je bez skinu';
        err.hidden = false;
      } else {
        err.hidden = true;
      }
    } catch {
      log('osp-skin preview neběží – spusť ho znovu a obnov stránku.');
    }
    setTimeout(poll, 400);
  }
  poll();
})();
