package com.k2fsa.sherpa.onnx;

public class GenerationConfig {
    private float silenceScale = 0.2f;
    private float speed = 1.0f;
    private int sid = 0;
    private float[] referenceAudio = null;
    private int referenceSampleRate = 0;
    private String referenceText = null;
    private int numSteps = 5;
    private java.util.Map<String,String> extra = null;
    private int[][] phonemeCodepoints = null;
    private String[][] tokens = null;
    public float getSilenceScale() { return silenceScale; }
    public void setSilenceScale(float v) { silenceScale = v; }
    public float getSpeed() { return speed; }
    public void setSpeed(float v) { speed = v; }
    public int getSid() { return sid; }
    public void setSid(int v) { sid = v; }
    public float[] getReferenceAudio() { return referenceAudio; }
    public void setReferenceAudio(float[] v) { referenceAudio = v; }
    public int getReferenceSampleRate() { return referenceSampleRate; }
    public void setReferenceSampleRate(int v) { referenceSampleRate = v; }
    public String getReferenceText() { return referenceText; }
    public void setReferenceText(String v) { referenceText = v; }
    public int getNumSteps() { return numSteps; }
    public void setNumSteps(int v) { numSteps = v; }
    public java.util.Map<String,String> getExtra() { return extra; }
    public void setExtra(java.util.Map<String,String> v) { extra = v; }
    public int[][] getPhonemeCodepoints() { return phonemeCodepoints; }
    public void setPhonemeCodepoints(int[][] v) { phonemeCodepoints = v; }
    public String[][] getTokens() { return tokens; }
    public void setTokens(String[][] v) { tokens = v; }
}
