// Connection to Gemini live translation, same protocol as the Android app.
const GEMINI_URL = 'wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent';

class Live {
  constructor({ key, lang, onAudio, onStatus, onTokens }) {
    Object.assign(this, { key, lang, onAudio, onStatus, onTokens });
    this.attempts = 0;
    this.pending = [];
    this.handle = null;
    this.closed = false;
    this.open();
  }

  open() {
    this.ready = false;
    this.onStatus(this.attempts ? 'reconnecting' : 'connecting');
    const socket = new WebSocket(`${GEMINI_URL}?key=${encodeURIComponent(this.key)}`);
    socket.binaryType = 'arraybuffer';
    this.socket = socket;
    socket.onopen = () => socket.send(JSON.stringify({
      setup: {
        model: 'models/gemini-3.5-live-translate-preview',
        generationConfig: {
          responseModalities: ['AUDIO'],
          speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName: 'Puck' } } },
          translationConfig: { targetLanguageCode: this.lang, echoTargetLanguage: true }
        },
        inputAudioTranscription: {},
        outputAudioTranscription: {},
        sessionResumption: this.handle ? { handle: this.handle } : {}
      }
    }));
    socket.onmessage = (event) => {
      if (socket !== this.socket) return;
      let message;
      try {
        message = JSON.parse(typeof event.data === 'string' ? event.data : new TextDecoder().decode(event.data));
      } catch (e) { return; }
      const handle = message.sessionResumptionUpdate?.newHandle;
      if (handle) this.handle = handle;
      const used = message.usageMetadata?.totalTokenCount;
      if (used > 0) this.onTokens(used);
      if (message.setupComplete) {
        this.ready = true;
        this.readyAt = Date.now();
        this.pending.splice(0).forEach((data) => this.sendNow(data));
        this.onStatus('ready');
      }
      for (const part of message.serverContent?.modelTurn?.parts || []) {
        if (part.inlineData) this.onAudio(part.inlineData.data);
      }
      if (message.error) this.onStatus('error:' + (message.error.message || ''));
    };
    socket.onclose = (event) => this.lost(socket, event.code, event.reason);
  }

  lost(socket, code, reason) {
    if (this.closed || socket !== this.socket) return;
    this.ready = false;
    // A connection that lasted resets the count; one that drops at once does not
    if (this.readyAt && Date.now() - this.readyAt > 20000) this.attempts = 0;
    this.readyAt = 0;
    const refused = /api key|quota|exhaust/i.test(reason) ||
      ((code === 1007 || code === 1008) && !this.handle && this.attempts >= 2);
    if (refused || this.attempts >= 20) {
      this.closed = true;
      this.onStatus('error:' + (reason || code));
      return;
    }
    if (this.attempts >= 1) this.handle = null;
    const wait = Math.min(1000 * 2 ** Math.min(this.attempts, 4), 15000);
    this.attempts++;
    this.onStatus('reconnecting');
    this.timer = setTimeout(() => this.open(), wait);
  }

  send(data) {
    if (this.closed) return;
    if (!this.ready) {
      this.pending.push(data);
      if (this.pending.length > 35) this.pending.shift();
      return;
    }
    this.sendNow(data);
  }

  sendNow(data) {
    if (this.socket.readyState === 1) {
      this.socket.send(JSON.stringify({ realtimeInput: { audio: { mimeType: 'audio/pcm;rate=16000', data } } }));
    }
  }

  close() {
    this.closed = true;
    clearTimeout(this.timer);
    this.socket.close(1000);
  }
}
