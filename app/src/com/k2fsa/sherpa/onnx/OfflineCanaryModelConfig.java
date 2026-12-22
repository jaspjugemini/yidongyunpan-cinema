package com.k2fsa.sherpa.onnx;

public class OfflineCanaryModelConfig {
    private String encoder = "";
    private String decoder = "";
    private String srcLang = "en";
    private String tgtLang = "en";
    private boolean usePnc = true;
    public String getEncoder() { return encoder; }
    public void setEncoder(String v) { encoder = v; }
    public String getDecoder() { return decoder; }
    public void setDecoder(String v) { decoder = v; }
    public String getSrcLang() { return srcLang; }
    public void setSrcLang(String v) { srcLang = v; }
    public String getTgtLang() { return tgtLang; }
    public void setTgtLang(String v) { tgtLang = v; }
    public boolean isUsePnc() { return usePnc; }
    public void setUsePnc(boolean v) { usePnc = v; }
}
