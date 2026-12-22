package com.k2fsa.sherpa.onnx;

public class QnnConfig {
    private String backendLib = "";
    private String contextBinary = "";
    private String systemLib = "";
    private boolean htpPerfMode = false;
    public String getBackendLib() { return backendLib; }
    public void setBackendLib(String v) { backendLib = v; }
    public String getContextBinary() { return contextBinary; }
    public void setContextBinary(String v) { contextBinary = v; }
    public String getSystemLib() { return systemLib; }
    public void setSystemLib(String v) { systemLib = v; }
    public boolean isHtpPerfMode() { return htpPerfMode; }
    public void setHtpPerfMode(boolean v) { htpPerfMode = v; }
}
