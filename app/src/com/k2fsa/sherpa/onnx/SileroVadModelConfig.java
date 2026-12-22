package com.k2fsa.sherpa.onnx;

public class SileroVadModelConfig {
    private String model = "";
    private float threshold = 0.5f;
    private float minSilenceDuration = 0.25f;
    private float minSpeechDuration = 0.25f;
    private int windowSize = 512;
    private float maxSpeechDuration = 5.0f;
    public String getModel() { return model; }
    public void setModel(String v) { model = v; }
    public float getThreshold() { return threshold; }
    public void setThreshold(float v) { threshold = v; }
    public float getMinSilenceDuration() { return minSilenceDuration; }
    public void setMinSilenceDuration(float v) { minSilenceDuration = v; }
    public float getMinSpeechDuration() { return minSpeechDuration; }
    public void setMinSpeechDuration(float v) { minSpeechDuration = v; }
    public int getWindowSize() { return windowSize; }
    public void setWindowSize(int v) { windowSize = v; }
    public float getMaxSpeechDuration() { return maxSpeechDuration; }
    public void setMaxSpeechDuration(float v) { maxSpeechDuration = v; }
}
