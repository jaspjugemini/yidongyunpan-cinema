package com.k2fsa.sherpa.onnx;

public class OfflineTtsKittenModelConfig {
    private String model = "";
    private String voices = "";
    private String tokens = "";
    private String dataDir = "";
    private float lengthScale = 1.0f;
    private String lexicon = "";
    public String getModel() { return model; }
    public void setModel(String v) { model = v; }
    public String getVoices() { return voices; }
    public void setVoices(String v) { voices = v; }
    public String getTokens() { return tokens; }
    public void setTokens(String v) { tokens = v; }
    public String getDataDir() { return dataDir; }
    public void setDataDir(String v) { dataDir = v; }
    public float getLengthScale() { return lengthScale; }
    public void setLengthScale(float v) { lengthScale = v; }
    public String getLexicon() { return lexicon; }
    public void setLexicon(String v) { lexicon = v; }
}
