package com.k2fsa.sherpa.onnx;

public class HomophoneReplacerConfig {
    private String dictDir = "";
    private String lexicon = "";
    private String ruleFsts = "";
    public String getDictDir() { return dictDir; }
    public void setDictDir(String v) { dictDir = v; }
    public String getLexicon() { return lexicon; }
    public void setLexicon(String v) { lexicon = v; }
    public String getRuleFsts() { return ruleFsts; }
    public void setRuleFsts(String v) { ruleFsts = v; }
}
