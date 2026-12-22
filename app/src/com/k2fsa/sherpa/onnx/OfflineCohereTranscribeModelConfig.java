package com.k2fsa.sherpa.onnx;

public class OfflineCohereTranscribeModelConfig {
    private String encoder = "";
    private String decoder = "";
    private String language = "";
    private boolean usePunct = true;
    private boolean useItn = true;
    public String getEncoder() { return encoder; }
    public void setEncoder(String v) { encoder = v; }
    public String getDecoder() { return decoder; }
    public void setDecoder(String v) { decoder = v; }
    public String getLanguage() { return language; }
    public void setLanguage(String v) { language = v; }
    public boolean isUsePunct() { return usePunct; }
    public void setUsePunct(boolean v) { usePunct = v; }
    public boolean isUseItn() { return useItn; }
    public void setUseItn(boolean v) { useItn = v; }
}
