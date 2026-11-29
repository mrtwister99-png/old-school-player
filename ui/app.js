// Old School Player – vlastní JS společného UI.
// Jediný skript stránky. Zobrazuje stav, který posílá nativní engine, a posílá
// omezenou sadu povelů. Nepřehrává žádný zvuk (žádné <audio>) a nevymýšlí čas.
'use strict';
(() => {
  const bridge = window.ospNative; // WebMessageListener, jen pro origin aplikace
  const send = (msg) => { if (bridge) bridge.postMessage(JSON.stringify(msg)); };

  const $ = (sel) => document.querySelector(sel);
  const player = $('.player');
  const el = {
    status: $('.display-status'),
    title: $('.display-title-text'),
    position: $('.display-position'),
    format: $('.display-format'),
    elapsed: $('.time-elapsed'),
    total: $('.time-total'),
    bar: $('.timeline-bar'),
    playPause: $('.btn-play-pause'),
    queueList: $('.queue-list'),
    queueCount: $('.queue-count'),
    artInitial: $('.artwork-initial'),
    artTitle: $('.artwork-title'),
    message: $('.message'),
  };

  const STATUS_TEXT = {
    idle: 'Připraveno', loading: 'Načítám…', playing: 'Hraje', paused: 'Pauza',
    ended: 'Konec fronty', error: 'Chyba',
  };

  let last = null;
  let queue = [];
  let messageTimer = 0;

  function fmtTime(ms) {
    if (!(ms >= 0)) return '--:--';
    const s = Math.floor(ms / 1000);
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const sec = String(s % 60).padStart(2, '0');
    return h ? `${h}:${String(m).padStart(2, '0')}:${sec}` : `${m}:${sec}`;
  }

  function hueOf(text) {
    let h = 0;
    for (const ch of text) h = (h * 31 + ch.codePointAt(0)) % 360;
    return h;
  }

  function renderPosition(positionMs, durationMs) {
    el.elapsed.textContent = fmtTime(positionMs);
    el.total.textContent = durationMs > 0 ? fmtTime(durationMs) : '--:--';
    const p = durationMs > 0 ? Math.min(1, Math.max(0, positionMs / durationMs)) : 0;
    player.style.setProperty('--progress', p.toFixed(4));
    el.bar.setAttribute('aria-valuenow', String(Math.round(p * 100)));
  }

  function renderQueue(titles) {
    queue = titles;
    el.queueList.replaceChildren(...titles.map((title, i) => {
      const li = document.createElement('li');
      li.className = 'queue-item';
      li.dataset.index = String(i);
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'queue-button';
      btn.dataset.action = 'play-index';
      btn.dataset.index = String(i);
      const num = document.createElement('span');
      num.className = 'queue-number';
      num.textContent = String(i + 1).padStart(2, '0');
      const name = document.createElement('span');
      name.className = 'queue-title';
      name.textContent = title; // textContent: názvy souborů nikdy jako HTML
      btn.append(num, name);
      li.append(btn);
      return li;
    }));
  }

  function renderState(s) {
    if (Array.isArray(s.queue)) renderQueue(s.queue);
    player.dataset.state = s.status;
    player.dataset.want = String(!!s.playWhenReady);
    player.dataset.empty = String(s.count === 0);

    const playing = s.status === 'playing' || (s.status === 'loading' && s.playWhenReady);
    el.playPause.setAttribute('aria-label', playing ? 'Pozastavit' : 'Přehrát');
    el.playPause.setAttribute('aria-pressed', String(playing));

    el.status.textContent = s.error ? `${STATUS_TEXT[s.status] || ''} – ${s.error}` : (STATUS_TEXT[s.status] || '');
    const title = s.title || (s.count ? '' : 'Vyber složku s hudbou');
    el.title.textContent = title;
    el.position.textContent = s.count ? `${s.index + 1}/${s.count}` : '';
    const parts = [];
    if (s.format) parts.push(s.format);
    if (s.sampleRate) parts.push(`${(s.sampleRate / 1000).toLocaleString('cs-CZ')} kHz`);
    if (s.channels) parts.push(s.channels === 1 ? 'mono' : s.channels === 2 ? 'stereo' : `${s.channels} kan.`);
    el.format.textContent = parts.join(' · ');
    el.queueCount.textContent = s.count ? String(s.count) : '';

    // První písmeno názvu (čísla stop na začátku souboru přeskočí).
    el.artInitial.textContent = (title.match(/\p{L}/u) || ['♪'])[0].toUpperCase();
    el.artTitle.textContent = title;
    player.style.setProperty('--art-hue', String(hueOf(title || 'x')));

    if (!last || last.index !== s.index || Array.isArray(s.queue)) {
      for (const li of el.queueList.children) {
        if (Number(li.dataset.index) === s.index) {
          li.setAttribute('aria-current', 'true');
          li.scrollIntoView({ block: 'nearest' });
        } else {
          li.removeAttribute('aria-current');
        }
      }
    }
    renderPosition(s.positionMs, s.durationMs);
    last = s;
  }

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

  document.addEventListener('click', (e) => {
    const btn = e.target.closest('[data-action]');
    if (!btn) return;
    const action = btn.dataset.action;
    if (action === 'play-index') send({ cmd: action, index: Number(btn.dataset.index) });
    else send({ cmd: action });
  });

  window.osp = {
    receive(json) {
      let m;
      try { m = JSON.parse(json); } catch { return; }
      switch (m.type) {
        case 'state': renderState(m); break;
        case 'position': renderPosition(m.positionMs, m.durationMs); break;
        case 'skin': applySkin(m.id, m.href); break;
        case 'message': showMessage(m.text); break;
      }
    },
  };

  // Po (znovu)vytvoření stránky si UI jen vyžádá aktuální stav – nic neotevírá.
  send({ cmd: 'ready' });
})();
