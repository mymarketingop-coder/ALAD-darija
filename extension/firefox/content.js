(async () => {
  const media = [...document.querySelectorAll('video, audio')]
    .filter((el) => !el.paused && !el.muted && el.readyState >= 2)
    .sort((a, b) => b.clientWidth * b.clientHeight - a.clientWidth * a.clientHeight)[0];
  if (!media) return;
  const fail = (problem) => browser.runtime.sendMessage({ type: 'problem', problem });

  // A player can be wired only once per page, so the wiring is kept
  window.aladWires ||= new WeakMap();
  let wire = window.aladWires.get(media);
  if (!wire) {
    // Sound from another site would come out silent: better not to touch it
    const url = media.currentSrc;
    if (!media.mediaKeys && url && !url.startsWith('blob:') && new URL(url, location.href).origin !== location.origin && !media.crossOrigin) {
      return fail('protected');
    }
    if (media.mediaKeys) return fail('protected');
    const context = new AudioContext();
    await Promise.race([context.resume(), new Promise((done) => setTimeout(done, 800))]);
    if (context.state !== 'running') { context.close(); return fail('click'); }
    try {
      wire = { context, source: context.createMediaElementSource(media) };
    } catch (e) {
      context.close();
      return fail('protected');
    }
    window.aladWires.set(media, wire);
  }
  await wire.context.resume();
  wire.source.disconnect();

  const port = browser.runtime.connect();
  const mixer = createMixer(wire.context, wire.source, (data) => port.postMessage({ data }));
  let done = false;
  const finish = () => { if (!done) { done = true; mixer.stop(); } };
  port.onMessage.addListener((message) => {
    if (message.type === 'audio') mixer.play(message.data);
    if (message.type === 'volumes') mixer.volumes(message.dub, message.original);
    if (message.type === 'stop') finish();
  });
  port.onDisconnect.addListener(finish);
})();
