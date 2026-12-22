package com.k2fsa.sherpa.onnx;

public class OfflineTtsVitsModelConfig {
    private String model = "";
    private String lexicon = "";
    private String tokens = "";
    private String dataDir = "";
    private String dictDir = "";
    private float noiseScale = 0.667f;
    private float noiseScaleW = 0.8f;
    private float lengthScale = 1.0f;
    public String getModel() { return model; }
    public void setModel(String v) { model = v; }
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
    public float getNoiseScaleW() { return noiseScaleW; }
    public void setNoiseScaleW(float v) { noiseScaleW = v; }
    public float getLengthScale() { return lengthScale; }
    public void setLengthScale(float v) { lengthScale = v; }
}
