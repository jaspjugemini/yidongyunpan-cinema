package com.k2fsa.sherpa.onnx;

public class OfflineModelConfig {
    private OfflineTransducerModelConfig transducer = new OfflineTransducerModelConfig();
    private OfflineParaformerModelConfig paraformer = new OfflineParaformerModelConfig();
    private OfflineWhisperModelConfig whisper = new OfflineWhisperModelConfig();
    private OfflineFireRedAsrModelConfig fireRedAsr = new OfflineFireRedAsrModelConfig();
    private OfflineMoonshineModelConfig moonshine = new OfflineMoonshineModelConfig();
    private OfflineNemoEncDecCtcModelConfig nemo = new OfflineNemoEncDecCtcModelConfig();
    private OfflineSenseVoiceModelConfig senseVoice = new OfflineSenseVoiceModelConfig();
    private OfflineDolphinModelConfig dolphin = new OfflineDolphinModelConfig();
    private OfflineZipformerCtcModelConfig zipformerCtc = new OfflineZipformerCtcModelConfig();
    private OfflineWenetCtcModelConfig wenetCtc = new OfflineWenetCtcModelConfig();
    private OfflineOmnilingualAsrCtcModelConfig omnilingual = new OfflineOmnilingualAsrCtcModelConfig();
    private OfflineMedAsrCtcModelConfig medasr = new OfflineMedAsrCtcModelConfig();
    private OfflineFunAsrNanoModelConfig funasrNano = new OfflineFunAsrNanoModelConfig();
    private OfflineQwen3AsrModelConfig qwen3Asr = new OfflineQwen3AsrModelConfig();
    private OfflineFireRedAsrCtcModelConfig fireRedAsrCtc = new OfflineFireRedAsrCtcModelConfig();
    private OfflineCanaryModelConfig canary = new OfflineCanaryModelConfig();
    private OfflineCohereTranscribeModelConfig cohereTranscribe = new OfflineCohereTranscribeModelConfig();
    private OfflineW2vBertCtcModelConfig w2vBertCtc = new OfflineW2vBertCtcModelConfig();
    private KaldiModelConfig kaldi = new KaldiModelConfig();
    private String teleSpeech = "";
    private int numThreads = 1;
    private boolean debug = false;
    private String provider = "cpu";
    private String modelType = "";
    private String tokens = "";
    private String modelingUnit = "";
    private String bpeVocab = "";
    public OfflineTransducerModelConfig getTransducer() { return transducer; }
    public void setTransducer(OfflineTransducerModelConfig v) { transducer = v; }
    public OfflineParaformerModelConfig getParaformer() { return paraformer; }
    public void setParaformer(OfflineParaformerModelConfig v) { paraformer = v; }
    public OfflineWhisperModelConfig getWhisper() { return whisper; }
    public void setWhisper(OfflineWhisperModelConfig v) { whisper = v; }
    public OfflineFireRedAsrModelConfig getFireRedAsr() { return fireRedAsr; }
    public void setFireRedAsr(OfflineFireRedAsrModelConfig v) { fireRedAsr = v; }
    public OfflineMoonshineModelConfig getMoonshine() { return moonshine; }
    public void setMoonshine(OfflineMoonshineModelConfig v) { moonshine = v; }
    public OfflineNemoEncDecCtcModelConfig getNemo() { return nemo; }
    public void setNemo(OfflineNemoEncDecCtcModelConfig v) { nemo = v; }
    public OfflineSenseVoiceModelConfig getSenseVoice() { return senseVoice; }
    public void setSenseVoice(OfflineSenseVoiceModelConfig v) { senseVoice = v; }
    public OfflineDolphinModelConfig getDolphin() { return dolphin; }
    public void setDolphin(OfflineDolphinModelConfig v) { dolphin = v; }
    public OfflineZipformerCtcModelConfig getZipformerCtc() { return zipformerCtc; }
    public void setZipformerCtc(OfflineZipformerCtcModelConfig v) { zipformerCtc = v; }
    public OfflineWenetCtcModelConfig getWenetCtc() { return wenetCtc; }
    public void setWenetCtc(OfflineWenetCtcModelConfig v) { wenetCtc = v; }
    public OfflineOmnilingualAsrCtcModelConfig getOmnilingual() { return omnilingual; }
    public void setOmnilingual(OfflineOmnilingualAsrCtcModelConfig v) { omnilingual = v; }
    public OfflineMedAsrCtcModelConfig getMedasr() { return medasr; }
    public void setMedasr(OfflineMedAsrCtcModelConfig v) { medasr = v; }
    public OfflineFunAsrNanoModelConfig getFunasrNano() { return funasrNano; }
    public void setFunasrNano(OfflineFunAsrNanoModelConfig v) { funasrNano = v; }
    public OfflineQwen3AsrModelConfig getQwen3Asr() { return qwen3Asr; }
    public void setQwen3Asr(OfflineQwen3AsrModelConfig v) { qwen3Asr = v; }
    public OfflineFireRedAsrCtcModelConfig getFireRedAsrCtc() { return fireRedAsrCtc; }
    public void setFireRedAsrCtc(OfflineFireRedAsrCtcModelConfig v) { fireRedAsrCtc = v; }
    public OfflineCanaryModelConfig getCanary() { return canary; }
    public void setCanary(OfflineCanaryModelConfig v) { canary = v; }
    public OfflineCohereTranscribeModelConfig getCohereTranscribe() { return cohereTranscribe; }
    public void setCohereTranscribe(OfflineCohereTranscribeModelConfig v) { cohereTranscribe = v; }
    public OfflineW2vBertCtcModelConfig getW2vBertCtc() { return w2vBertCtc; }
    public void setW2vBertCtc(OfflineW2vBertCtcModelConfig v) { w2vBertCtc = v; }
    public KaldiModelConfig getKaldi() { return kaldi; }
    public void setKaldi(KaldiModelConfig v) { kaldi = v; }
    public String getTeleSpeech() { return teleSpeech; }
    public void setTeleSpeech(String v) { teleSpeech = v; }
    public int getNumThreads() { return numThreads; }
    public void setNumThreads(int v) { numThreads = v; }
    public boolean isDebug() { return debug; }
    public void setDebug(boolean v) { debug = v; }
    public String getProvider() { return provider; }
    public void setProvider(String v) { provider = v; }
    public String getModelType() { return modelType; }
    public void setModelType(String v) { modelType = v; }
    public String getTokens() { return tokens; }
    public void setTokens(String v) { tokens = v; }
    public String getModelingUnit() { return modelingUnit; }
    public void setModelingUnit(String v) { modelingUnit = v; }
    public String getBpeVocab() { return bpeVocab; }
    public void setBpeVocab(String v) { bpeVocab = v; }
}
