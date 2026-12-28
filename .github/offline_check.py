import glob
import os
import sherpa_onnx

tts_dir = [p for p in glob.glob("sherpa-onnx-supertonic-3-*") if os.path.isdir(p)][0]
tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(
    supertonic=sherpa_onnx.OfflineTtsSupertonicModelConfig(
        duration_predictor=f"{tts_dir}/duration_predictor.int8.onnx",
        text_encoder=f"{tts_dir}/text_encoder.int8.onnx",
        vector_estimator=f"{tts_dir}/vector_estimator.int8.onnx",
        vocoder=f"{tts_dir}/vocoder.int8.onnx",
        tts_json=f"{tts_dir}/tts.json",
        unicode_indexer=f"{tts_dir}/unicode_indexer.bin",
        voice_style=f"{tts_dir}/voice.bin",
    ), num_threads=4)))
print("voices:", tts.num_speakers)

vad_config = sherpa_onnx.VadModelConfig()
vad_config.silero_vad.model = "silero_vad.onnx"
vad_config.sample_rate = 16000

for lang, text in [("ar", "مرحبا، كيف حالك اليوم؟"), ("fr", "Bonjour, comment allez-vous aujourd'hui ?"), ("en", "Hello, how are you today?")]:
    config = sherpa_onnx.GenerationConfig()
    config.sid = 0
    config.num_steps = 5
    config.extra["lang"] = lang
    audio = tts.generate(text, config)
    print(lang, "spoken seconds:", len(audio.samples) / audio.sample_rate)
    asr = "sherpa-onnx-whisper-base"
    rec = sherpa_onnx.OfflineRecognizer.from_whisper(
        encoder=f"{asr}/base-encoder.int8.onnx", decoder=f"{asr}/base-decoder.int8.onnx",
        tokens=f"{asr}/base-tokens.txt", language="", num_threads=4)
    stream = rec.create_stream()
    stream.accept_waveform(audio.sample_rate, audio.samples)
    rec.decode_stream(stream)
    print(lang, "heard:", stream.result.text, "| detected:", stream.result.lang)
    assert stream.result.text.strip()
