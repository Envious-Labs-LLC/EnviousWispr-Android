package com.envi.wispr.asr;

import com.envi.wispr.asr.IAsrCallback;

interface IAsrService {
    void transcribeFile(String audioFilePath, IAsrCallback callback);
    // Legacy — will hit AIDL 1MB limit for recordings >30s
    void transcribe(in byte[] audioData, IAsrCallback callback);
    boolean isReady();

    // APPENDED (issue #176). Never reorder or rename anything above this line (architecture-rules.md RULE:
    // aidl-is-append-only): an older installed test APK calls these methods through the app's own
    // generated classes (#330), so a removed or renamed one fails when that test invokes it.

    /**
     * transcribeFile plus the take's id, answering a failure with
     * IAsrCallback.onFailure (a closed code) instead of onError (a sentence). takeId is the owner's
     * per-take UUID; the service keeps it as request context and never persists it.
     */
    void transcribeFileForTake(String audioFilePath, String takeId, IAsrCallback callback);

    // Exact invocation identity: retries share a takeId but carry a fresh callback Binder.
    void cancelTranscription(String takeId, IAsrCallback callback);

    /** One spent recovery authorization. onResult carries EWR-RESULT-1, never ordinary dictated text. */
    void transcribeRecovery(String takeId, String storeId, int slot, long generation, String attempt,
        in byte[] contextDigest, IAsrCallback callback);

    // APPENDED (issue #644). The same two requests naming the engine wanted (SpeechEngine.id). The other installed engine answers
    // when that one cannot run. An ordinary request answers onEngineResult or onEngineFailure.
    void transcribeFileWithEngine(String audioFilePath, String takeId, String engineId, IAsrCallback callback);
    void transcribeRecoveryWithEngine(String takeId, String storeId, int slot, long generation, String attempt,
        in byte[] contextDigest, String engineId, IAsrCallback callback);
}
