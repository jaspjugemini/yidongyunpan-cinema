package com.k2fsa.sherpa.onnx;

public class FeatureConfig {
    private int sampleRate = 16000;
    private int featureDim = 80;
    private float dither = 0.0f;
    public int getSampleRate() { return sampleRate; }
    public void setSampleRate(int v) { sampleRate = v; }
    public int getFeatureDim() { return featureDim; }
    public void setFeatureDim(int v) { featureDim = v; }
    public float getDither() { return dither; }
    public void setDither(float v) { dither = v; }
}
