package com.k2fsa.sherpa.onnx;

public class OfflineTtsZipVoiceModelConfig {
    private String tokens = "";
    private String encoder = "";
    private String decoder = "";
    private String vocoder = "";
    private String dataDir = "";
    private String lexicon = "";
    private float featScale = 0.1f;
    private float tShift = 0.5f;
    private float targetRms = 0.1f;
    private float guidanceScale = 1.0f;
    public String getTokens() { return tokens; }
    public void setTokens(String v) { tokens = v; }
    public String getEncoder() { return encoder; }
    public void setEncoder(String v) { encoder = v; }
    public String getDecoder() { return decoder; }
    public void setDecoder(String v) { decoder = v; }
    public String getVocoder() { return vocoder; }
    public void setVocoder(String v) { vocoder = v; }
    public String getDataDir() { return dataDir; }
    public void setDataDir(String v) { dataDir = v; }
    public String getLexicon() { return lexicon; }
    public void setLexicon(String v) { lexicon = v; }
    public float getFeatScale() { return featScale; }
    public void setFeatScale(float v) { featScale = v; }
    public float getTShift() { return tShift; }
    public void setTShift(float v) { tShift = v; }
    public float getTargetRms() { return targetRms; }
    public void setTargetRms(float v) { targetRms = v; }
    public float getGuidanceScale() { return guidanceScale; }
    public void setGuidanceScale(float v) { guidanceScale = v; }
}
