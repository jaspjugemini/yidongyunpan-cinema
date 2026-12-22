package com.k2fsa.sherpa.onnx;

public class OfflineNemoEncDecCtcModelConfig {
    private String model = "";
    private QnnConfig qnnConfig = new QnnConfig();
    public String getModel() { return model; }
    public void setModel(String v) { model = v; }
    public QnnConfig getQnnConfig() { return qnnConfig; }
    public void setQnnConfig(QnnConfig v) { qnnConfig = v; }
}
