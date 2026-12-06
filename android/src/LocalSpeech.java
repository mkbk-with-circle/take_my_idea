package net.thoughttodo.app;

import android.content.res.AssetManager;

import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

final class LocalSpeech {
    static final int SAMPLE_RATE = 16000;
    static final int FRAME_SAMPLES = 512;

    private LocalSpeech() {}

    static Vad detector(AssetManager assets) {
        SileroVadModelConfig silero = new SileroVadModelConfig();
        silero.setModel("silero_vad.onnx");
        silero.setWindowSize(FRAME_SAMPLES);
        silero.setMinSilenceDuration(0.45f);
        silero.setMaxSpeechDuration(18.0f);
        VadModelConfig config = new VadModelConfig();
        config.setSileroVadModelConfig(silero);
        config.setSampleRate(SAMPLE_RATE);
        config.setNumThreads(1);
        return new Vad(assets, config);
    }

    static OfflineRecognizer recognizer(AssetManager assets) {
        OfflineSenseVoiceModelConfig senseVoice = new OfflineSenseVoiceModelConfig();
        senseVoice.setModel("sensevoice.int8.onnx");
        senseVoice.setLanguage("auto");
        senseVoice.setUseInverseTextNormalization(true);
        OfflineModelConfig model = new OfflineModelConfig();
        model.setSenseVoice(senseVoice);
        model.setTokens("sensevoice-tokens.txt");
        model.setNumThreads(2);
        OfflineRecognizerConfig config = new OfflineRecognizerConfig();
        config.setModelConfig(model);
        return new OfflineRecognizer(assets, config);
    }

    static String decode(OfflineRecognizer recognizer, float[] samples) {
        OfflineStream stream = recognizer.createStream();
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE);
            recognizer.decode(stream);
            return recognizer.getResult(stream).getText().trim();
        } finally {
            stream.release();
        }
    }
}
