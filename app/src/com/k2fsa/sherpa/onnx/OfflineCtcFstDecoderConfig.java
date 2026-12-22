package com.k2fsa.sherpa.onnx;

public class OfflineCtcFstDecoderConfig {
    private String graph = "";
    private int maxActive = 3000;
    public String getGraph() { return graph; }
    public void setGraph(String v) { graph = v; }
    public int getMaxActive() { return maxActive; }
    public void setMaxActive(int v) { maxActive = v; }
}
