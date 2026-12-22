package com.k2fsa.sherpa.onnx;

public class OfflineQwen3AsrModelConfig {
    private String convFrontend = "";
    private String encoder = "";
    private String decoder = "";
    private String tokenizer = "";
    private int maxTotalLen = 512;
    private int maxNewTokens = 128;
    private float temperature = 1e-6f;
    private float topP = 0.8f;
    private int seed = 42;
    private String hotwords = "";
    public String getConvFrontend() { return convFrontend; }
    public void setConvFrontend(String v) { convFrontend = v; }
    public String getEncoder() { return encoder; }
    public void setEncoder(String v) { encoder = v; }
    public String getDecoder() { return decoder; }
    public void setDecoder(String v) { decoder = v; }
    public String getTokenizer() { return tokenizer; }
    public void setTokenizer(String v) { tokenizer = v; }
    public int getMaxTotalLen() { return maxTotalLen; }
    public void setMaxTotalLen(int v) { maxTotalLen = v; }
    public int getMaxNewTokens() { return maxNewTokens; }
    public void setMaxNewTokens(int v) { maxNewTokens = v; }
    public float getTemperature() { return temperature; }
    public void setTemperature(float v) { temperature = v; }
    public float getTopP() { return topP; }
    public void setTopP(float v) { topP = v; }
    public int getSeed() { return seed; }
    public void setSeed(int v) { seed = v; }
    public String getHotwords() { return hotwords; }
    public void setHotwords(String v) { hotwords = v; }
}
