package com.k2fsa.sherpa.onnx;

public class OfflineSenseVoiceModelConfig {
    private String model = "";
    private String language = "";
    private boolean useInverseTextNormalization = true;
    private QnnConfig qnnConfig = new QnnConfig();
    public String getModel() { return model; }
    public void setModel(String v) { model = v; }
    public String getLanguage() { return language; }
    public void setLanguage(String v) { language = v; }
    public boolean isUseInverseTextNormalization() { return useInverseTextNormalization; }
    public void setUseInverseTextNormalization(boolean v) { useInverseTextNormalization = v; }
    public QnnConfig getQnnConfig() { return qnnConfig; }
    public void setQnnConfig(QnnConfig v) { qnnConfig = v; }
}
