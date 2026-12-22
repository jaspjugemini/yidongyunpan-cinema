package com.k2fsa.sherpa.onnx;

public class OfflineMoonshineModelConfig {
    private String preprocessor = "";
    private String encoder = "";
    private String uncachedDecoder = "";
    private String cachedDecoder = "";
    private String mergedDecoder = "";
    private QnnConfig qnnConfig = new QnnConfig();
    public String getPreprocessor() { return preprocessor; }
    public void setPreprocessor(String v) { preprocessor = v; }
    public String getEncoder() { return encoder; }
    public void setEncoder(String v) { encoder = v; }
    public String getUncachedDecoder() { return uncachedDecoder; }
    public void setUncachedDecoder(String v) { uncachedDecoder = v; }
    public String getCachedDecoder() { return cachedDecoder; }
    public void setCachedDecoder(String v) { cachedDecoder = v; }
    public String getMergedDecoder() { return mergedDecoder; }
    public void setMergedDecoder(String v) { mergedDecoder = v; }
    public QnnConfig getQnnConfig() { return qnnConfig; }
    public void setQnnConfig(QnnConfig v) { qnnConfig = v; }
}
