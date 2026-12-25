// Watches for videos, dubs the one that plays, and shows a floating pause / play button.
(() => {
  const wires = new WeakMap();
  let settings = { key: '', auto: true, bubble: 56, sync: 'auto', dub: 100, original: 30 };
  let media = null, session = null, button = null, stoppedByUser = false, starting = false;

  const audible = (el) => !el.muted && el.volume > 0;
  // Thumbnails and previews are not dubbed
  const real = (el) => el.tagName === 'VIDEO' && el.clientWidth >= 200;
  const find = () => [...document.querySelectorAll('video')].filter((el) => el.currentSrc && real(el))
    .sort((a, b) => (!b.paused) - (!a.paused) || b.clientWidth - a.clientWidth)[0];

  async function wire(el) {
    let w = wires.get(el);
    if (w) { await w.context.resume(); return w; }
    const url = el.currentSrc;
    // Protected or foreign sound would come out silent: better not to touch it
    if (el.mediaKeys || (!url.startsWith('blob:') && new URL(url, location.href).origin !== location.origin && !el.crossOrigin)) return null;
    const context = new AudioContext();
    await Promise.race([context.resume(), new Promise((done) => setTimeout(done, 800))]);
    // The browser wants a touch first: the floating button gives one
    if (context.state !== 'running') { context.close(); return null; }
    try {
      w = { context, source: context.createMediaElementSource(el) };
    } catch (e) {
      context.close();
      return null;
    }
    wires.set(el, w);
    return w;
  }

  async function start(el) {
    if (session || starting || !el) return;
    starting = true;
    const w = await wire(el);
    starting = false;
    media = el;
    show();
    if (!w || session) return;
    w.source.disconnect();
    const port = chrome.runtime.connect();
    const mixer = createMixer(w.context, w.source, (data) => {
      // Nothing is sent while the video is paused: it would only cost tokens
      if (!el.paused) port.postMessage({ data });
    });
    mixer.volumes(settings.dub, settings.original);
    let slowed = 0;
    const timer = setInterval(() => {
      const sync = settings.sync;
      mixer.delay(sync === 'auto' ? mixer.lag() : Number(sync));
      // A recorded video waits a little when the dub has fallen behind
      const behind = mixer.behind();
      if (!slowed && sync !== '0' && behind > 1.5 && Number.isFinite(el.duration)) {
        slowed = el.playbackRate;
        el.playbackRate = slowed * 0.9;
      } else if (slowed && behind < 0.4) {
        el.playbackRate = slowed;
        slowed = 0;
      }
      if (!el.isConnected) end();
    }, 500);
    const finish = () => {
      if (!session || session.port !== port) return;
      clearInterval(timer);
      if (slowed) el.playbackRate = slowed;
      mixer.stop();
      session = null;
      draw();
    };
    const end = () => { port.disconnect(); finish(); };
    session = { port, mixer, end };
    port.onMessage.addListener((message) => {
      if (message.type === 'audio') mixer.play(message.data);
      // Stopped from the menu or by an error: do not start again by itself
      if (message.type === 'stop') { stoppedByUser = true; finish(); }
    });
    port.onDisconnect.addListener(finish);
    draw();
  }

  function draw() {
    if (!button) return;
    const size = settings.bubble;
    button.style.width = button.style.height = size + 'px';
    button.style.fontSize = size * 0.42 + 'px';
    button.textContent = session ? '❚❚' : '▶';
    button.style.background = session ? 'rgba(198,47,69,.85)' : 'rgba(79,70,229,.85)';
  }

  function show() {
    if (!button) {
      button = document.createElement('button');
      button.id = 'alad-bubble';
      button.setAttribute('aria-label', 'ALAD Direct');
      button.style.cssText = 'all:initial;position:fixed;right:12px;top:40%;z-index:2147483647;border-radius:50%;color:#fff;display:flex;align-items:center;justify-content:center;cursor:pointer;touch-action:none;box-shadow:0 2px 8px rgba(0,0,0,.5);font-family:sans-serif';
      let from = null, moved = false;
      // A drag moves the button out of the way; a tap pauses or plays the dubbing
      button.onpointerdown = (e) => {
        const box = button.getBoundingClientRect();
        from = { x: e.clientX, y: e.clientY, left: box.left, top: box.top };
        moved = false;
        button.setPointerCapture(e.pointerId);
      };
      button.onpointermove = (e) => {
        if (!from) return;
        const dx = e.clientX - from.x, dy = e.clientY - from.y;
        if (Math.abs(dx) + Math.abs(dy) > 10) moved = true;
        if (!moved) return;
        button.style.right = 'auto';
        button.style.left = Math.max(0, Math.min(innerWidth - button.offsetWidth, from.left + dx)) + 'px';
        button.style.top = Math.max(0, Math.min(innerHeight - button.offsetHeight, from.top + dy)) + 'px';
      };
      button.onpointerup = () => { from = null; };
      button.onclick = (e) => {
        e.preventDefault();
        e.stopPropagation();
        if (moved) return;
        if (session) { stoppedByUser = true; session.end(); }
        else { stoppedByUser = false; start(find() || media); }
      };
    }
    // In full screen only what is inside the full screen element is shown
    const home = document.fullscreenElement && document.fullscreenElement.tagName !== 'VIDEO'
      ? document.fullscreenElement : document.documentElement;
    if (button.parentNode !== home) home.appendChild(button);
    draw();
  }

  function seen(el) {
    if (!(el instanceof HTMLMediaElement) || !real(el) || el.paused || !audible(el)) return;
    media = el;
    show();
    if (settings.auto && settings.key && !stoppedByUser) start(el);
  }
  for (const type of ['playing', 'volumechange']) document.addEventListener(type, (e) => seen(e.target), true);
  document.addEventListener('fullscreenchange', () => button && show());

  chrome.runtime.onMessage.addListener((message) => {
    if (message.type === 'start') { stoppedByUser = false; start(find()); }
  });
  chrome.storage.onChanged.addListener((changes) => {
    for (const name in settings) if (name in changes) settings[name] = changes[name].newValue;
    session?.mixer.volumes(settings.dub, settings.original);
    draw();
  });
  chrome.storage.local.get(settings).then((stored) => {
    settings = stored;
    document.querySelectorAll('video').forEach(seen);
  });
})();
