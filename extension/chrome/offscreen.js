// Lives as long as the dubbing: the popup can be closed.
let live, mixer;
const tell = (message) => chrome.runtime.sendMessage(message);

async function start(streamId, settings) {
  try {
    const stream = await navigator.mediaDevices.getUserMedia({
      audio: { mandatory: { chromeMediaSource: 'tab', chromeMediaSourceId: streamId } }
    });
    const context = new AudioContext();
    await context.resume();
    mixer = createMixer(context, context.createMediaStreamSource(stream), (data) => live.send(data));
    mixer.volumes(settings.dub, settings.original);
    live = new Live({
      key: settings.key,
      lang: settings.lang,
      onAudio: (data) => mixer.play(data),
      onStatus: (status) => tell({ type: 'status', status }),
      onTokens: (count) => tell({ type: 'tokens', count })
    });
    // The tab was closed or its capture ended
    stream.getAudioTracks()[0].onended = () => tell({ type: 'status', status: 'stopped' });
  } catch (e) {
    tell({ type: 'status', status: 'error:' + e.message });
  }
}

chrome.runtime.onMessage.addListener((message) => {
  if (message.to !== 'offscreen') return;
  if (message.type === 'start') start(message.streamId, message.settings);
  if (message.type === 'volumes') mixer?.volumes(message.dub, message.original);
});
