package com.envi.wispr.asr;

interface IAsrCallback {
    // Plain text for ordinary requests; EWR-RESULT-1 envelope only for transcribeRecovery.
    void onResult(String text);
    void onError(String message);

    // APPENDED (issue #176). Never reorder or rename anything above this line (architecture-rules.md RULE:
    // aidl-is-append-only): an older installed test APK calls these methods through the app's own
    // generated classes (#330), so a removed or renamed one fails when that test invokes it.

    /**
     * A typed failure for transcribeFileForTake or transcribeRecovery.
     * reason is AsrFailureReason.code; detail is local diagnostic text and must never leave the phone.
     * The legacy transcribeFile/transcribe requests keep answering onResult/onError exactly as before.
     */
    void onFailure(int reason, String detail);

    // APPENDED (issue #644): the answers to transcribeFileWithEngine, with what ran. modelId is the ModelManifest id, empty when no
    // model opened; start and fallback are SpeechRunFacts tokens, empty when unknown or none; a time of -1 was not measured.
    void onEngineResult(String text, String modelId, String start, String fallback, long loadMs, long decodeMs,
        int repeatStops, int limitHits);
    void onEngineFailure(int reason, String detail, String modelId, String start, String fallback, long loadMs);
}
