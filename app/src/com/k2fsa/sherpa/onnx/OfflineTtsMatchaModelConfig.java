package com.k2fsa.sherpa.onnx;

public class OfflineTtsMatchaModelConfig {
    private String acousticModel = "";
    private String vocoder = "";
    private String lexicon = "";
    private String tokens = "";
    private String dataDir = "";
    private String dictDir = "";
    private float noiseScale = 1.0f;
    private float lengthScale = 1.0f;
    public String getAcousticModel() { return acousticModel; }
    public void setAcousticModel(String v) { acousticModel = v; }
    public String getVocoder() { return vocoder; }
    public void setVocoder(String v) { vocoder = v; }
    public String getLexicon() { return lexicon; }
    public void setLexicon(String v) { lexicon = v; }
    public String getTokens() { return tokens; }
    public void setTokens(String v) { tokens = v; }
    public String getDataDir() { return dataDir; }
    public void setDataDir(String v) { dataDir = v; }
    public String getDictDir() { return dictDir; }
    public void setDictDir(String v) { dictDir = v; }
    public float getNoiseScale() { return noiseScale; }
    public void setNoiseScale(float v) { noiseScale = v; }
    public float getLengthScale() { return lengthScale; }
    public void setLengthScale(float v) { lengthScale = v; }
}
