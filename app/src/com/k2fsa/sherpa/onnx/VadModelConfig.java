package com.k2fsa.sherpa.onnx;

public class VadModelConfig {
    private SileroVadModelConfig sileroVadModelConfig = new SileroVadModelConfig();
    private TenVadModelConfig tenVadModelConfig = new TenVadModelConfig();
    private int sampleRate = 16000;
    private int numThreads = 1;
    private String provider = "cpu";
    private boolean debug = false;
    public SileroVadModelConfig getSileroVadModelConfig() { return sileroVadModelConfig; }
    public void setSileroVadModelConfig(SileroVadModelConfig v) { sileroVadModelConfig = v; }
    public TenVadModelConfig getTenVadModelConfig() { return tenVadModelConfig; }
    public void setTenVadModelConfig(TenVadModelConfig v) { tenVadModelConfig = v; }
    public int getSampleRate() { return sampleRate; }
    public void setSampleRate(int v) { sampleRate = v; }
    public int getNumThreads() { return numThreads; }
    public void setNumThreads(int v) { numThreads = v; }
    public String getProvider() { return provider; }
    public void setProvider(String v) { provider = v; }
    public boolean isDebug() { return debug; }
    public void setDebug(boolean v) { debug = v; }
}
