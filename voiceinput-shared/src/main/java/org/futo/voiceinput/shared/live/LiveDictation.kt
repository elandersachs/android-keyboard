package org.futo.voiceinput.shared.live

import android.content.Context
import android.util.Log
import com.konovalov.vad.Vad
import com.konovalov.vad.config.FrameSize
import com.konovalov.vad.config.Mode
import com.konovalov.vad.config.Model
import com.konovalov.vad.config.SampleRate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One dictation, from mic button to stop, with text appearing as it is spoken.
 *
 * Two models work at the same time:
 *
 *  - the LIVE model streams: every 100 ms of audio goes in and the words heard
 *    so far come out, so text follows the voice by about half a second;
 *  - the FINAL model is stronger and knows the user's word list, but needs a
 *    whole phrase. Each time the speaker pauses, the phrase just finished is
 *    handed to it in the background, and its answer replaces the live text of
 *    that phrase while the speaker carries on.
 *
 * The text shown is therefore: final text of the phrases already rewritten,
 * live text of the phrases still waiting, then the live text of the phrase
 * being spoken. [onText] receives that whole string each time any part of it
 * changes; the keyboard keeps it as one pending (underlined) block until
 * [finish], so a rewrite can change words anywhere in it.
 *
 * Threads: [feed] and [finish] are called by the recorder. Each model has its
 * own single worker thread, which keeps the engine calls in order.
 */
class LiveDictation(
    private val context: Context,
    /** Words from the keyboard's personal dictionary; they go ahead of words.txt. */
    private val personalWords: List<String>,
    private val onText: (String) -> Unit
) {
    companion object {
        private const val TAG = "LiveDictation"
        private const val SAMPLE_RATE = 16000
        private const val VAD_FRAME_SAMPLES = 480 // 30 ms, the size the detector wants

        // How long the live model waits for following audio before settling a
        // word, in 80 ms steps. 6 (480 ms) measured clearly more accurate than
        // 1 and no worse than 13, so it is the best trade of delay for accuracy.
        private const val LOOKAHEAD_FRAMES = 6

        // The speech detector itself only reports silence after 300 ms of it,
        // so these counts come on top of that: 10 more frames is a 600 ms pause.
        private const val PAUSE_FRAMES = 10
        // Someone who talks without pausing would otherwise never be rewritten.
        // After 10 s the first short gap ends the phrase; at 20 s it is cut
        // regardless, which can split a word but keeps the rewrite coming.
        private const val LONG_PHRASE_SAMPLES = 10 * SAMPLE_RATE
        private const val MAX_PHRASE_SAMPLES = 20 * SAMPLE_RATE
        private const val LONG_PHRASE_PAUSE_FRAMES = 1
        // The live model reports a word up to about a second after it was
        // spoken, in bursts. Only when its text has stood still this long is
        // the speaker really pausing rather than mid-sentence.
        private const val LIVE_QUIET_SAMPLES = SAMPLE_RATE
        // Audio kept while nobody seems to be speaking. It has to reach back
        // past the live model's delay: if the speech detector misses a quiet
        // voice, the first sign of speech is live text arriving, and the audio
        // of those words must still be here for the rewrite.
        private const val LEAD_IN_SAMPLES = 2 * SAMPLE_RATE

        // An open mic nobody is talking into keeps a model running; stop it.
        private const val IDLE_STOP_SAMPLES = 30 * SAMPLE_RATE
        // At stop, how long to wait for rewrites still running before keeping
        // the live text for those phrases instead.
        private const val FINISH_WAIT_MS = 10_000L

        /** Whether model files are installed; when false the caller uses built-in voice input. */
        fun available(context: Context): Boolean = LiveDictationModels.filesPresent(context)

    }

    private class Phrase(val number: Int, val audioMs: Long, val detectorSpeechMs: Long) {
        var liveText = ""
        var finalText: String? = null
    }

    private val liveWorker = Executors.newSingleThreadExecutor { Thread(it, "LiveDictation-live") }
    private val finalWorker = Executors.newSingleThreadExecutor { Thread(it, "LiveDictation-final") }

    // --- shared between the workers, guarded by textLock ---
    private val textLock = Any()
    private val phrases = ArrayList<Phrase>()
    private var currentLiveText = ""
    private var lastPublished = ""

    @Volatile private var models: LiveDictationModels.Loaded? = null
    @Volatile private var vocabulary: Array<String> = emptyArray()
    @Volatile private var stopped = false

    /** True when the model files were present but none could be loaded. */
    @Volatile var loadFailed = false
        private set

    /** True once nobody has spoken for long enough that the recorder should stop. */
    @Volatile var idleTooLong = false
        private set

    // --- recorder side, guarded by recorderLock ---
    private val recorderLock = Any()
    private val speechDetector = Vad.builder().setModel(Model.WEB_RTC_GMM).setMode(Mode.VERY_AGGRESSIVE)
        .setFrameSize(FrameSize.FRAME_SIZE_480).setSampleRate(SampleRate.SAMPLE_RATE_16K)
        .setSpeechDurationMs(150).setSilenceDurationMs(300).build()
    private val detectorFrame = ShortArray(VAD_FRAME_SAMPLES)
    private var detectorFill = 0
    private val phraseAudio = GrowingFloats()
    private var phraseHasSpeech = false
    private var silentFrames = 0
    private var samplesSinceSpeech = 0
    private var phraseCount = 0
    private var phraseDetectorSpeechFrames = 0

    // What the live model has said about the phrase now being spoken. Written
    // by the live worker, read by the recorder to decide where phrases end.
    // phraseEpoch counts phrases, so audio fed before a phrase closed cannot
    // mark the next phrase as having text when the worker gets to it late.
    @Volatile private var phraseEpoch = 0
    @Volatile private var liveHasText = false
    @Volatile private var liveTextChangedAtSample = 0L

    // Diagnostics: how far the live model is behind the microphone.
    @Volatile private var samplesFed = 0L
    @Volatile private var samplesHeardByLive = 0L

    init {
        LiveDictationModels.dictationStarted()
        liveWorker.execute {
            val loaded = LiveDictationModels.obtain(context)
            if (loaded == null) {
                loadFailed = true
                return@execute
            }
            vocabulary = (personalWords + loaded.words).distinct().toTypedArray()
            if (loaded.live != 0L) {
                synchronized(loaded.liveLock) { LiveDictationNative.streamBegin(loaded.live, LOOKAHEAD_FRAMES) }
            }
            models = loaded
            Log.i(TAG, "dictation started: live=${loaded.live != 0L} final=${loaded.final != 0L} words=${vocabulary.size}")
        }
    }

    /** Takes the next [count] samples of 16 kHz mono audio from the microphone. */
    fun feed(samples: ShortArray, count: Int) {
        synchronized(recorderLock) { feedLocked(samples, count) }
    }

    private fun feedLocked(samples: ShortArray, count: Int) {
        if (stopped) return
        val chunk = FloatArray(count) { samples[it] / 32768f }
        phraseAudio.append(chunk)
        samplesFed += count
        val epoch = phraseEpoch
        liveWorker.execute { hearLive(chunk, epoch) }

        for (i in 0 until count) {
            detectorFrame[detectorFill++] = samples[i]
            if (detectorFill == VAD_FRAME_SAMPLES) {
                detectorFill = 0
                if (speechDetector.isSpeech(detectorFrame)) {
                    phraseHasSpeech = true
                    phraseDetectorSpeechFrames++
                    silentFrames = 0
                    samplesSinceSpeech = 0
                } else {
                    silentFrames++
                    samplesSinceSpeech += VAD_FRAME_SAMPLES
                }
            }
        }
        if (samplesSinceSpeech >= IDLE_STOP_SAMPLES) idleTooLong = true

        // Two witnesses to speech: the detector, and the live model having
        // produced words. Either is enough. The rewrite replaces the live text
        // of the whole phrase, so the audio kept for it must cover every word
        // the live model heard, including ones the detector missed.
        val liveModel = models?.live ?: 0L
        if (!phraseHasSpeech && !liveHasText) {
            // Still waiting for the speaker: keep only the lead-in.
            phraseAudio.keepLast(LEAD_IN_SAMPLES)
            return
        }
        val length = phraseAudio.size
        val liveQuiet = liveModel == 0L || samplesFed - liveTextChangedAtSample >= LIVE_QUIET_SAMPLES
        val phraseEnded = (silentFrames >= PAUSE_FRAMES && liveQuiet) ||
            (length >= LONG_PHRASE_SAMPLES && silentFrames >= LONG_PHRASE_PAUSE_FRAMES) ||
            length >= MAX_PHRASE_SAMPLES
        if (phraseEnded) closePhrase(rewrite = true)
    }

    /**
     * Ends the dictation and returns its final text. Blocks while rewrites
     * that are still running finish (normally a second or two).
     */
    fun finish(): String {
        synchronized(recorderLock) {
            if (stopped) return composeText()
            // Speech too short for the detector to have noticed is still in the
            // live model; flush it, but do not send near-silence for a rewrite.
            closePhrase(rewrite = phraseHasSpeech || liveHasText)
            stopped = true
        }
        // Rewrites are queued by the live worker, so it has to drain first.
        liveWorker.shutdown()
        val liveDone = liveWorker.awaitTermination(FINISH_WAIT_MS, TimeUnit.MILLISECONDS)
        finalWorker.shutdown()
        val finalDone = finalWorker.awaitTermination(FINISH_WAIT_MS, TimeUnit.MILLISECONDS)
        speechDetector.close()
        LiveDictationModels.dictationEnded()

        val text = composeText()
        synchronized(textLock) {
            val kept = phrases.count { it.finalText == null && it.liveText.isNotBlank() }
            Log.i(TAG, "dictation finished: ${phrases.size} phrases, $kept kept as live text" +
                (if (!liveDone || !finalDone) " (gave up waiting after $FINISH_WAIT_MS ms)" else "") +
                ", ${text.length} characters")
        }
        return text
    }

    /** Abandons the dictation; nothing more is reported. */
    fun cancel() {
        synchronized(recorderLock) {
            if (stopped) return
            stopped = true
        }
        liveWorker.shutdownNow()
        finalWorker.shutdownNow()
        speechDetector.close()
        LiveDictationModels.dictationEnded()
    }

    // Recorder thread, recorderLock held.
    private fun closePhrase(rewrite: Boolean) {
        val audio = phraseAudio.toArray()
        phraseAudio.clear()
        val phrase = Phrase(
            number = ++phraseCount,
            audioMs = audio.size * 1000L / SAMPLE_RATE,
            detectorSpeechMs = phraseDetectorSpeechFrames * 30L
        )
        phraseHasSpeech = false
        silentFrames = 0
        phraseDetectorSpeechFrames = 0
        phraseEpoch++
        liveHasText = false
        liveTextChangedAtSample = samplesFed
        liveWorker.execute { endLivePhrase(phrase, if (rewrite) audio else null) }
    }

    // Live worker.
    private fun hearLive(chunk: FloatArray, epoch: Int) {
        val loaded = models ?: return
        if (loaded.live == 0L) return
        val text = synchronized(loaded.liveLock) { LiveDictationNative.streamFeed(loaded.live, chunk, chunk.size) }
        samplesHeardByLive += chunk.size
        if (text == null) return
        val trimmed = text.trim()
        val changed = synchronized(textLock) {
            val different = trimmed != currentLiveText
            currentLiveText = trimmed
            different
        }
        if (changed && epoch == phraseEpoch) {
            liveHasText = trimmed.isNotEmpty()
            liveTextChangedAtSample = samplesFed
        }
        publish()
    }

    // Live worker. Settles the live text of [phrase], restarts the stream for
    // the next one, and queues the rewrite when [audio] is given.
    private fun endLivePhrase(phrase: Phrase, audio: FloatArray?) {
        val loaded = models ?: return
        val lagMs = (samplesFed - samplesHeardByLive) * 1000 / SAMPLE_RATE
        var liveText = synchronized(textLock) { currentLiveText }
        if (loaded.live != 0L) {
            synchronized(loaded.liveLock) {
                LiveDictationNative.streamFinish(loaded.live)?.let { liveText = it.trim() }
                LiveDictationNative.streamBegin(loaded.live, LOOKAHEAD_FRAMES)
            }
        }
        synchronized(textLock) {
            phrase.liveText = liveText
            phrases.add(phrase)
            currentLiveText = ""
        }
        publish()
        Log.i(TAG, "phrase ${phrase.number}: ${phrase.audioMs} ms of audio, speech detector heard " +
            "${phrase.detectorSpeechMs} ms of speech, live text ${liveText.length} characters, " +
            "live model was $lagMs ms behind the mic")

        // A phrase the live model heard no words in is a noise: a click, a
        // cough, a beat of music the speech detector took for a voice. The
        // stronger model, made to transcribe it anyway, invents a word
        // ("Four", "Oh"), so such a phrase is not sent to it at all.
        if (loaded.live != 0L && liveText.isBlank()) {
            if (audio != null) Log.i(TAG, "phrase ${phrase.number}: no words from the live model; treated as noise, not rewritten")
            return
        }
        if (audio != null && loaded.final != 0L) {
            finalWorker.execute { rewritePhrase(loaded, phrase, audio) }
        }
    }

    // Final worker.
    private fun rewritePhrase(loaded: LiveDictationModels.Loaded, phrase: Phrase, audio: FloatArray) {
        val started = System.currentTimeMillis()
        val text = synchronized(loaded.finalLock) {
            LiveDictationNative.transcribe(loaded.final, audio, audio.size, vocabulary)
        }
        val tookMs = System.currentTimeMillis() - started
        val audioMs = phrase.audioMs
        if (text == null) {
            Log.e(TAG, "phrase ${phrase.number}: rewrite failed after $tookMs ms; live text kept")
            return
        }
        val changed = synchronized(textLock) {
            phrase.finalText = text.trim()
            phrase.finalText != phrase.liveText
        }
        Log.i(TAG, "phrase ${phrase.number}: rewrote $audioMs ms of audio in $tookMs ms, " +
            (if (changed) "text changed" else "text unchanged") + ", now ${text.trim().length} characters")
        publish()
    }

    private fun composeText(): String = synchronized(textLock) {
        (phrases.map { it.finalText ?: it.liveText } + currentLiveText)
            .map { SpokenText.tidy(it) }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            // A spoken "new line" ends its phrase with the break; the joining
            // space would otherwise indent the next line.
            .replace("\n ", "\n")
    }

    private fun publish() {
        if (stopped) return
        val text = composeText()
        synchronized(textLock) {
            if (text == lastPublished) return
            lastPublished = text
        }
        onText(text)
    }

    /** A float buffer that grows as audio arrives. */
    private class GrowingFloats {
        private var data = FloatArray(SAMPLE_RATE * 12)
        var size = 0
            private set

        fun append(more: FloatArray) {
            if (size + more.size > data.size) data = data.copyOf(maxOf(data.size * 2, size + more.size))
            more.copyInto(data, size)
            size += more.size
        }

        fun keepLast(count: Int) {
            if (size <= count) return
            data.copyInto(data, 0, size - count, size)
            size = count
        }

        fun toArray(): FloatArray = data.copyOf(size)
        fun clear() { size = 0 }
    }
}
