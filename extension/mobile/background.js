// Holds the connection to Gemini. The page captures and plays the sound.
importScripts('state.js', 'live.js');

let port = null, live = null;

function halt(status = 'stopped') {
  live?.close();
  live = null;
  const old = port;
  port = null;
  if (old) { old.postMessage({ type: 'stop' }); old.disconnect(); }
  setStatus(status);
}

chrome.runtime.onConnect.addListener(async (incoming) => {
  // One dubbing at a time: the newest video takes over
  if (port) halt('connecting');
  port = incoming;
  incoming.onMessage.addListener((message) => { if (port === incoming) live?.send(message.data); });
  incoming.onDisconnect.addListener(() => { if (port === incoming) { port = null; halt(); } });
  const settings = await load();
  if (port !== incoming) return;
  if (!settings.key) return halt('nokey');
  live = new Live({
    key: settings.key,
    lang: settings.lang,
    onAudio: (data) => port?.postMessage({ type: 'audio', data }),
    onStatus: (status) => (status.startsWith('error:') ? halt(status) : setStatus(status)),
    onTokens: countTokens
  });
});

chrome.runtime.onMessage.addListener((message) => {
  if (message.type === 'start') {
    chrome.tabs.sendMessage(message.tabId, { type: 'start' }).catch(() => setStatus('novideo'));
  }
  if (message.type === 'stop') halt();
  if (message.type === 'check' && !port) load().then((s) => {
    if (['connecting', 'ready', 'reconnecting'].includes(s.status)) setStatus('stopped');
  });
});
