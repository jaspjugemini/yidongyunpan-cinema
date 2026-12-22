package com.k2fsa.sherpa.onnx;

public class OfflineRecognizerConfig {
    private FeatureConfig featConfig = new FeatureConfig();
    private OfflineModelConfig modelConfig = new OfflineModelConfig();
    private HomophoneReplacerConfig hr = new HomophoneReplacerConfig();
    private String decodingMethod = "greedy_search";
    private int maxActivePaths = 4;
    private String hotwordsFile = "";
    private float hotwordsScore = 1.5f;
    private String ruleFsts = "";
    private String ruleFars = "";
    private float blankPenalty = 0.0f;
    private OfflineCtcFstDecoderConfig ctcFstDecoderConfig = new OfflineCtcFstDecoderConfig();
    public FeatureConfig getFeatConfig() { return featConfig; }
    public void setFeatConfig(FeatureConfig v) { featConfig = v; }
    public OfflineModelConfig getModelConfig() { return modelConfig; }
    public void setModelConfig(OfflineModelConfig v) { modelConfig = v; }
    public HomophoneReplacerConfig getHr() { return hr; }
    public void setHr(HomophoneReplacerConfig v) { hr = v; }
    public String getDecodingMethod() { return decodingMethod; }
    public void setDecodingMethod(String v) { decodingMethod = v; }
    public int getMaxActivePaths() { return maxActivePaths; }
    public void setMaxActivePaths(int v) { maxActivePaths = v; }
    public String getHotwordsFile() { return hotwordsFile; }
    public void setHotwordsFile(String v) { hotwordsFile = v; }
    public float getHotwordsScore() { return hotwordsScore; }
    public void setHotwordsScore(float v) { hotwordsScore = v; }
    public String getRuleFsts() { return ruleFsts; }
    public void setRuleFsts(String v) { ruleFsts = v; }
    public String getRuleFars() { return ruleFars; }
    public void setRuleFars(String v) { ruleFars = v; }
    public float getBlankPenalty() { return blankPenalty; }
    public void setBlankPenalty(float v) { blankPenalty = v; }
    public OfflineCtcFstDecoderConfig getCtcFstDecoderConfig() { return ctcFstDecoderConfig; }
    public void setCtcFstDecoderConfig(OfflineCtcFstDecoderConfig v) { ctcFstDecoderConfig = v; }
}
