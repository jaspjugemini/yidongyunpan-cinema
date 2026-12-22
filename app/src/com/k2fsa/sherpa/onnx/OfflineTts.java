package com.k2fsa.sherpa.onnx;
import android.content.res.AssetManager;
public class OfflineTts {
    private long ptr;
    private final OfflineTtsConfig config;
    public OfflineTts(OfflineTtsConfig config) {
        this.config = config;
        ptr = newFromFile(config);
        if (ptr == 0) throw new IllegalStateException("Invalid OfflineTtsConfig");
    }
    public OfflineTts(AssetManager assetManager, OfflineTtsConfig config) {
        this.config = config;
        ptr = newFromAsset(assetManager, config);
        if (ptr == 0) throw new IllegalStateException("Invalid OfflineTtsConfig");
    }
    public OfflineTtsConfig getConfig() { return config; }
    public int sampleRate() { return getSampleRate(ptr); }
    public int numSpeakers() { return getNumSpeakers(ptr); }
    public GeneratedAudio generate(String text, int sid, float speed) {
        return generateImpl(ptr, text, sid, speed);
    }
    public void release() { if (ptr != 0) { delete(ptr); ptr = 0; } }
    private native long newFromAsset(AssetManager assetManager, OfflineTtsConfig config);
    private native long newFromFile(OfflineTtsConfig config);
    private native void delete(long ptr);
    private native int getSampleRate(long ptr);
    private native int getNumSpeakers(long ptr);
    private native GeneratedAudio generateImpl(long ptr, String text, int sid, float speed);
    static { System.loadLibrary("sherpa-onnx-jni"); }
}
