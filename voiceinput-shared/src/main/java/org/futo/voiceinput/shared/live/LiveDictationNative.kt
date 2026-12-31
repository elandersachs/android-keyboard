package org.futo.voiceinput.shared.live

/**
 * The speech engine (transcribe.cpp), reached through liblive_dictation.so.
 *
 * A handle is one loaded model. A handle must only be used from one thread at
 * a time; [LiveDictation] gives each model its own single worker thread.
 * Functions that return a nullable String return null when the engine reported
 * an error; the reason is written to logcat under the tag "LiveDictation".
 */
internal object LiveDictationNative {
    init {
        System.loadLibrary("live_dictation")
    }

    /** Returns 0 when the file could not be loaded. */
    external fun load(modelPath: String, threads: Int): Long
    external fun free(handle: Long)

    external fun canStream(handle: Long): Boolean
    external fun takesVocabulary(handle: Long): Boolean

    /** [lookaheadFrames] is in 80 ms steps; -1 takes the model's default. */
    external fun streamBegin(handle: Long, lookaheadFrames: Int): Boolean
    /** Returns all text heard since [streamBegin]. */
    external fun streamFeed(handle: Long, pcm: FloatArray, count: Int): String?
    external fun streamFinish(handle: Long): String?

    /** One-pass transcription of a finished phrase, steered by [vocabulary]. */
    external fun transcribe(handle: Long, pcm: FloatArray, count: Int, vocabulary: Array<String>): String?
}
