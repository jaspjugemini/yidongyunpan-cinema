package com.k2fsa.sherpa.onnx;

public class OfflineTtsConfig {
    private OfflineTtsModelConfig model = new OfflineTtsModelConfig();
    private String ruleFsts = "";
    private String ruleFars = "";
    private int maxNumSentences = 1;
    private float silenceScale = 0.2f;
    public OfflineTtsModelConfig getModel() { return model; }
    public void setModel(OfflineTtsModelConfig v) { model = v; }
    public String getRuleFsts() { return ruleFsts; }
    public void setRuleFsts(String v) { ruleFsts = v; }
    public String getRuleFars() { return ruleFars; }
    public void setRuleFars(String v) { ruleFars = v; }
    public int getMaxNumSentences() { return maxNumSentences; }
    public void setMaxNumSentences(int v) { maxNumSentences = v; }
    public float getSilenceScale() { return silenceScale; }
    public void setSilenceScale(float v) { silenceScale = v; }
}
