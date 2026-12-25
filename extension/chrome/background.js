importScripts('state.js');

const hasOffscreen = () => chrome.offscreen.hasDocument();

async function stop(status = 'stopped') {
  if (await hasOffscreen()) await chrome.offscreen.closeDocument();
  await setStatus(status);
}

async function start(tabId) {
  await stop('connecting');
  try {
    const streamId = await chrome.tabCapture.getMediaStreamId({ targetTabId: tabId });
    await chrome.offscreen.createDocument({
      url: 'offscreen.html',
      reasons: ['USER_MEDIA', 'AUDIO_PLAYBACK'],
      justification: 'Capture the sound of the tab and play the translation'
    });
    await chrome.runtime.sendMessage({ to: 'offscreen', type: 'start', streamId, settings: await load() });
  } catch (e) {
    await stop('error:' + e.message);
  }
}

chrome.runtime.onMessage.addListener((message, sender, respond) => {
  if (message.to === 'offscreen') return;
  if (message.type === 'start') start(message.tabId);
  if (message.type === 'stop') stop();
  if (message.type === 'status') {
    // The document stays after an error until it is closed here
    if (message.status.startsWith('error:') || message.status === 'stopped') stop(message.status);
    else setStatus(message.status);
  }
  if (message.type === 'tokens') countTokens(message.count);
  if (message.type === 'check') hasOffscreen().then((yes) => { if (!yes) load().then((s) => {
    if (['connecting', 'ready', 'reconnecting'].includes(s.status)) setStatus('stopped');
  }); });
});

chrome.storage.onChanged.addListener(async (changes) => {
  if (!('dub' in changes || 'original' in changes) || !(await hasOffscreen())) return;
  const { dub, original } = await load();
  chrome.runtime.sendMessage({ to: 'offscreen', type: 'volumes', dub, original });
});
