// Holds the connection; the page only captures and plays the sound.
let port = null, live = null, waiting = null;

function stop(status = 'stopped') {
  clearTimeout(waiting);
  live?.close();
  live = null;
  const old = port;
  port = null;
  if (old) { old.postMessage({ type: 'stop' }); old.disconnect(); }
  setStatus(status);
}

async function start(tabId) {
  stop('connecting');
  // Every frame looks for a playing video; the first one that has it answers
  let problem = 'novideo';
  const listen = (message, sender) => { if (message.type === 'problem' && sender.tab?.id === tabId) problem = message.problem; };
  browser.runtime.onMessage.addListener(listen);
  waiting = setTimeout(() => { browser.runtime.onMessage.removeListener(listen); if (!port) stop(problem); }, 2500);
  try {
    await browser.tabs.executeScript(tabId, { file: 'audio.js', allFrames: true });
    await browser.tabs.executeScript(tabId, { file: 'content.js', allFrames: true });
  } catch (e) {
    stop('error:' + e.message);
  }
}

browser.runtime.onConnect.addListener(async (incoming) => {
  if (port) { incoming.postMessage({ type: 'stop' }); return incoming.disconnect(); }
  port = incoming;
  clearTimeout(waiting);
  const settings = await load();
  if (port !== incoming) return;
  port.postMessage({ type: 'volumes', dub: settings.dub, original: settings.original });
  live = new Live({
    key: settings.key,
    lang: settings.lang,
    onAudio: (data) => port?.postMessage({ type: 'audio', data }),
    onStatus: (status) => (status.startsWith('error:') ? stop(status) : setStatus(status)),
    onTokens: countTokens
  });
  port.onMessage.addListener((message) => live?.send(message.data));
  port.onDisconnect.addListener(() => { if (port === incoming) { port = null; stop(); } });
});

browser.runtime.onMessage.addListener((message) => {
  if (message.type === 'start') start(message.tabId);
  if (message.type === 'stop') stop();
  if (message.type === 'check' && !port) load().then((s) => {
    if (['ready', 'reconnecting'].includes(s.status)) setStatus('stopped');
  });
});

browser.storage.onChanged.addListener(async (changes) => {
  if (!('dub' in changes || 'original' in changes) || !port) return;
  const { dub, original } = await load();
  port?.postMessage({ type: 'volumes', dub, original });
});
