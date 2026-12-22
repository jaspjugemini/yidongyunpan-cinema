package com.k2fsa.sherpa.onnx;

public class OfflineTransducerModelConfig {
    private String encoder = "";
    private String decoder = "";
    private String joiner = "";
    private QnnConfig qnnConfig = new QnnConfig();
    public String getEncoder() { return encoder; }
    public void setEncoder(String v) { encoder = v; }
    public String getDecoder() { return decoder; }
    public void setDecoder(String v) { decoder = v; }
    public String getJoiner() { return joiner; }
    public void setJoiner(String v) { joiner = v; }
    public QnnConfig getQnnConfig() { return qnnConfig; }
    public void setQnnConfig(QnnConfig v) { qnnConfig = v; }
}
