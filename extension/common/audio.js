// Plays the original and the dub with separate volumes, and hands out 16 kHz sound.
var createMixer = function (context, source, onPcm) {
  const original = context.createGain();
  // The original can be held back so that it is heard together with the dub
  const delay = context.createDelay(10);
  source.connect(delay).connect(original).connect(context.destination);
  // How long the translation takes: from the start of a sentence to the start of its dub
  let lag = 3;
  let onset = 0;
  let silentFor = 10;

  // Full loudness first, then the chosen level, so the steps stay even
  const boost = context.createGain();
  boost.gain.value = 4;
  const limiter = context.createDynamicsCompressor();
  limiter.threshold.value = -8;
  limiter.knee.value = 4;
  limiter.ratio.value = 20;
  limiter.attack.value = 0.003;
  limiter.release.value = 0.2;
  const dub = context.createGain();
  boost.connect(limiter).connect(dub).connect(context.destination);

  const processor = context.createScriptProcessor(4096, 2, 1);
  const silent = context.createGain();
  silent.gain.value = 0;
  source.connect(processor);
  processor.connect(silent).connect(context.destination);
  const step = context.sampleRate / 16000;
  processor.onaudioprocess = (event) => {
    const left = event.inputBuffer.getChannelData(0);
    const right = event.inputBuffer.numberOfChannels > 1 ? event.inputBuffer.getChannelData(1) : left;
    let power = 0;
    for (const sample of left) power += sample * sample;
    if (Math.sqrt(power / left.length) > 0.02) {
      if (silentFor > 1) onset = context.currentTime - left.length / context.sampleRate;
      silentFor = 0;
    } else {
      silentFor += left.length / context.sampleRate;
    }
    const length = Math.floor(left.length / step);
    const bytes = new Uint8Array(length * 2);
    const view = new DataView(bytes.buffer);
    for (let i = 0; i < length; i++) {
      const from = Math.floor(i * step);
      const to = Math.max(from + 1, Math.floor((i + 1) * step));
      let sum = 0;
      for (let j = from; j < to; j++) sum += left[j] + right[j];
      const value = Math.max(-1, Math.min(1, sum / (2 * (to - from))));
      view.setInt16(i * 2, value * 32767, true);
    }
    let text = '';
    for (let i = 0; i < bytes.length; i++) text += String.fromCharCode(bytes[i]);
    onPcm(btoa(text));
  };

  let next = 0;
  let quiet = 0;

  /** When the voice is behind the picture, long pauses are cut out of it. */
  function trimPauses(samples) {
    const kept = new Float32Array(samples.length);
    let length = 0;
    for (let at = 0; at < samples.length; at += 480) {
      const frame = samples.subarray(at, at + 480);
      let sum = 0;
      for (const value of frame) sum += value * value;
      quiet = Math.sqrt(sum / frame.length) < 0.01 ? quiet + 1 : 0;
      // 80 ms of each pause stay
      if (quiet > 4) continue;
      kept.set(frame, length);
      length += frame.length;
    }
    return kept.subarray(0, length);
  }
  return {
    /** 24 kHz 16-bit sound from Gemini, as base64. */
    play(data) {
      const text = atob(data);
      let samples = new Float32Array(text.length >> 1);
      for (let i = 0; i < samples.length; i++) {
        const value = text.charCodeAt(2 * i) | (text.charCodeAt(2 * i + 1) << 8);
        samples[i] = (value > 32767 ? value - 65536 : value) / 32768;
      }
      const behind = next - context.currentTime;
      if (onset && behind <= 0) {
        const measured = context.currentTime - onset;
        if (measured > 0.5 && measured < 8) lag = 0.6 * lag + 0.4 * measured;
        onset = 0;
      }
      if (behind > 0.8) samples = trimPauses(samples);
      if (!samples.length) return;
      const buffer = context.createBuffer(1, samples.length, 24000);
      buffer.copyToChannel(samples, 0);
      const player = context.createBufferSource();
      player.buffer = buffer;
      player.connect(boost);
      player.playbackRate.value = behind > 2 ? 1.06 : 1;
      next = Math.max(next, context.currentTime + 0.05);
      player.start(next);
      next += buffer.duration / player.playbackRate.value;
    },
    /** Seconds of dub still to be spoken. */
    behind: () => Math.max(0, next - context.currentTime),
    lag: () => lag,
    delay(seconds) {
      if (Math.abs(delay.delayTime.value - seconds) > 0.4 || !seconds) delay.delayTime.value = seconds;
    },
    /** Both from 0 to 100. Every 5 % of the dub is the same 2 dB step. */
    volumes(dubPercent, originalPercent) {
      dub.gain.value = dubPercent <= 0 ? 0 : Math.pow(10, (dubPercent - 100) * 0.4 / 20);
      original.gain.value = Math.pow(originalPercent / 100, 2);
    },
    /** Stops dubbing and gives the original its normal volume back. */
    stop() {
      processor.onaudioprocess = null;
      source.disconnect(processor);
      processor.disconnect();
      dub.gain.value = 0;
      original.gain.value = 1;
      delay.delayTime.value = 0;
    }
  };
};
