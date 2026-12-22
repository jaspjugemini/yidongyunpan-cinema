package com.k2fsa.sherpa.onnx;

public class OfflineTtsModelConfig {
    private OfflineTtsVitsModelConfig vits = new OfflineTtsVitsModelConfig();
    private OfflineTtsMatchaModelConfig matcha = new OfflineTtsMatchaModelConfig();
    private OfflineTtsKokoroModelConfig kokoro = new OfflineTtsKokoroModelConfig();
    private OfflineTtsZipVoiceModelConfig zipvoice = new OfflineTtsZipVoiceModelConfig();
    private OfflineTtsKittenModelConfig kitten = new OfflineTtsKittenModelConfig();
    private OfflineTtsPocketModelConfig pocket = new OfflineTtsPocketModelConfig();
    private OfflineTtsSupertonicModelConfig supertonic = new OfflineTtsSupertonicModelConfig();
    private int numThreads = 1;
    private boolean debug = false;
    private String provider = "cpu";
    public OfflineTtsVitsModelConfig getVits() { return vits; }
    public void setVits(OfflineTtsVitsModelConfig v) { vits = v; }
    public OfflineTtsMatchaModelConfig getMatcha() { return matcha; }
    public void setMatcha(OfflineTtsMatchaModelConfig v) { matcha = v; }
    public OfflineTtsKokoroModelConfig getKokoro() { return kokoro; }
    public void setKokoro(OfflineTtsKokoroModelConfig v) { kokoro = v; }
    public OfflineTtsZipVoiceModelConfig getZipvoice() { return zipvoice; }
    public void setZipvoice(OfflineTtsZipVoiceModelConfig v) { zipvoice = v; }
    public OfflineTtsKittenModelConfig getKitten() { return kitten; }
    public void setKitten(OfflineTtsKittenModelConfig v) { kitten = v; }
    public OfflineTtsPocketModelConfig getPocket() { return pocket; }
    public void setPocket(OfflineTtsPocketModelConfig v) { pocket = v; }
    public OfflineTtsSupertonicModelConfig getSupertonic() { return supertonic; }
    public void setSupertonic(OfflineTtsSupertonicModelConfig v) { supertonic = v; }
    public int getNumThreads() { return numThreads; }
    public void setNumThreads(int v) { numThreads = v; }
    public boolean isDebug() { return debug; }
    public void setDebug(boolean v) { debug = v; }
    public String getProvider() { return provider; }
    public void setProvider(String v) { provider = v; }
}
