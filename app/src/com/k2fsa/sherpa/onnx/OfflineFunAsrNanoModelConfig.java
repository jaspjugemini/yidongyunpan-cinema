package com.k2fsa.sherpa.onnx;

public class OfflineFunAsrNanoModelConfig {
    private String encoderAdaptor = "";
    private String llm = "";
    private String embedding = "";
    private String tokenizer = "";
    private String systemPrompt = "You are a helpful assistant.";
    private String userPrompt = "语音转写：";
    private int maxNewTokens = 512;
    private float temperature = 1e-6f;
    private float topP = 0.8f;
    private int seed = 42;
    private String language = "";
    private boolean itn = true;
    private String hotwords = "";
    public String getEncoderAdaptor() { return encoderAdaptor; }
    public void setEncoderAdaptor(String v) { encoderAdaptor = v; }
    public String getLlm() { return llm; }
    public void setLlm(String v) { llm = v; }
    public String getEmbedding() { return embedding; }
    public void setEmbedding(String v) { embedding = v; }
    public String getTokenizer() { return tokenizer; }
    public void setTokenizer(String v) { tokenizer = v; }
    public String getSystemPrompt() { return systemPrompt; }
    public void setSystemPrompt(String v) { systemPrompt = v; }
    public String getUserPrompt() { return userPrompt; }
    public void setUserPrompt(String v) { userPrompt = v; }
    public int getMaxNewTokens() { return maxNewTokens; }
    public void setMaxNewTokens(int v) { maxNewTokens = v; }
    public float getTemperature() { return temperature; }
    public void setTemperature(float v) { temperature = v; }
    public float getTopP() { return topP; }
    public void setTopP(float v) { topP = v; }
    public int getSeed() { return seed; }
    public void setSeed(int v) { seed = v; }
    public String getLanguage() { return language; }
    public void setLanguage(String v) { language = v; }
    public boolean isItn() { return itn; }
    public void setItn(boolean v) { itn = v; }
    public String getHotwords() { return hotwords; }
    public void setHotwords(String v) { hotwords = v; }
}
