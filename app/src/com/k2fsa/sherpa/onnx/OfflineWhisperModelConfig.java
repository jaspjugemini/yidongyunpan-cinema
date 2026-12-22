package com.k2fsa.sherpa.onnx;

public class OfflineWhisperModelConfig {
    private String encoder = "";
    private String decoder = "";
    private String language = "en";
    private String task = "transcribe";
    private int tailPaddings = 1000;
    private boolean enableTokenTimestamps = false;
    private boolean enableSegmentTimestamps = false;
    private QnnConfig qnnConfig = new QnnConfig();
    public String getEncoder() { return encoder; }
    public void setEncoder(String v) { encoder = v; }
    public String getDecoder() { return decoder; }
    public void setDecoder(String v) { decoder = v; }
    public String getLanguage() { return language; }
    public void setLanguage(String v) { language = v; }
    public String getTask() { return task; }
    public void setTask(String v) { task = v; }
    public int getTailPaddings() { return tailPaddings; }
    public void setTailPaddings(int v) { tailPaddings = v; }
    public boolean isEnableTokenTimestamps() { return enableTokenTimestamps; }
    public void setEnableTokenTimestamps(boolean v) { enableTokenTimestamps = v; }
    public boolean isEnableSegmentTimestamps() { return enableSegmentTimestamps; }
    public void setEnableSegmentTimestamps(boolean v) { enableSegmentTimestamps = v; }
    public QnnConfig getQnnConfig() { return qnnConfig; }
    public void setQnnConfig(QnnConfig v) { qnnConfig = v; }
}
