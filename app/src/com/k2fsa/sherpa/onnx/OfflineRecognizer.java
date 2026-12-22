package com.k2fsa.sherpa.onnx;
import android.content.res.AssetManager;
public class OfflineRecognizer {
    private long ptr;
    private final OfflineRecognizerConfig config;
    public OfflineRecognizer(OfflineRecognizerConfig config) {
        this.config = config;
        ptr = newFromFile(config);
        if (ptr == 0) throw new IllegalStateException("Invalid OfflineRecognizerConfig");
    }
    public OfflineRecognizer(AssetManager assetManager, OfflineRecognizerConfig config) {
        this.config = config;
        ptr = newFromAsset(assetManager, config);
        if (ptr == 0) throw new IllegalStateException("Invalid OfflineRecognizerConfig");
    }
    public OfflineRecognizerConfig getConfig() { return config; }
    public void release() { if (ptr != 0) { delete(ptr); ptr = 0; } }
    public OfflineStream createStream() { return new OfflineStream(createStream(ptr)); }
    public OfflineStream createStream(String hotwords) {
        return new OfflineStream(createStreamWithHotwords(ptr, hotwords));
    }
    public OfflineRecognizerResult getResult(OfflineStream stream) { return getResult(stream.getPtr()); }
    public void decode(OfflineStream stream) { decode(ptr, stream.getPtr()); }
    public void setConfig(OfflineRecognizerConfig config) { setConfig(ptr, config); }
    private native void delete(long ptr);
    private native long createStream(long ptr);
    private native long createStreamWithHotwords(long ptr, String hotwords);
    private native void setConfig(long ptr, OfflineRecognizerConfig config);
    private native long newFromAsset(AssetManager assetManager, OfflineRecognizerConfig config);
    private native long newFromFile(OfflineRecognizerConfig config);
    private native void decode(long ptr, long streamPtr);
    private native OfflineRecognizerResult getResult(long streamPtr);
    public static native void prependAdspLibraryPath(String newPath);
    static { System.loadLibrary("sherpa-onnx-jni"); }
}
