package com.k2fsa.sherpa.onnx;

public class OfflineTtsSupertonicModelConfig {
    private String durationPredictor = "";
    private String textEncoder = "";
    private String vectorEstimator = "";
    private String vocoder = "";
    private String ttsJson = "";
    private String unicodeIndexer = "";
    private String voiceStyle = "";
    public String getDurationPredictor() { return durationPredictor; }
    public void setDurationPredictor(String v) { durationPredictor = v; }
    public String getTextEncoder() { return textEncoder; }
    public void setTextEncoder(String v) { textEncoder = v; }
    public String getVectorEstimator() { return vectorEstimator; }
    public void setVectorEstimator(String v) { vectorEstimator = v; }
    public String getVocoder() { return vocoder; }
    public void setVocoder(String v) { vocoder = v; }
    public String getTtsJson() { return ttsJson; }
    public void setTtsJson(String v) { ttsJson = v; }
    public String getUnicodeIndexer() { return unicodeIndexer; }
    public void setUnicodeIndexer(String v) { unicodeIndexer = v; }
    public String getVoiceStyle() { return voiceStyle; }
    public void setVoiceStyle(String v) { voiceStyle = v; }
}
