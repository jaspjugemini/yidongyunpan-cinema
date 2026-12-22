package com.k2fsa.sherpa.onnx;

public class OfflineTtsPocketModelConfig {
    private String lmFlow = "";
    private String lmMain = "";
    private String encoder = "";
    private String decoder = "";
    private String textConditioner = "";
    private String vocabJson = "";
    private String tokenScoresJson = "";
    private int voiceEmbeddingCacheCapacity = 50;
    public String getLmFlow() { return lmFlow; }
    public void setLmFlow(String v) { lmFlow = v; }
    public String getLmMain() { return lmMain; }
    public void setLmMain(String v) { lmMain = v; }
    public String getEncoder() { return encoder; }
    public void setEncoder(String v) { encoder = v; }
    public String getDecoder() { return decoder; }
    public void setDecoder(String v) { decoder = v; }
    public String getTextConditioner() { return textConditioner; }
    public void setTextConditioner(String v) { textConditioner = v; }
    public String getVocabJson() { return vocabJson; }
    public void setVocabJson(String v) { vocabJson = v; }
    public String getTokenScoresJson() { return tokenScoresJson; }
    public void setTokenScoresJson(String v) { tokenScoresJson = v; }
    public int getVoiceEmbeddingCacheCapacity() { return voiceEmbeddingCacheCapacity; }
    public void setVoiceEmbeddingCacheCapacity(int v) { voiceEmbeddingCacheCapacity = v; }
}
