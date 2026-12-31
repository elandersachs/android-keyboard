package org.futo.voiceinput.shared.live

import android.content.Context
import android.util.Log
import java.io.File

/**
 * The model files and word list live dictation runs on, and the loaded models.
 *
 * Everything is read from one folder the user can reach with a file manager or
 * over USB:
 *
 *     Android/data/<this app>/files/live-dictation/
 *         live.gguf    streaming model: words appear while you speak
 *         final.gguf   stronger model: rewrites each phrase at a pause
 *         words.txt    one word or phrase per line the final model should
 *                      prefer (names, places, drugs); "#" starts a comment
 *
 * Either model may be absent. With only live.gguf there is no rewrite; with
 * only final.gguf text appears phrase by phrase at pauses. With neither, live
 * dictation is unavailable and the keyboard uses its built-in voice input.
 *
 * Loaded models stay loaded for [KEEP_LOADED_MINUTES] after the last dictation,
 * so dictating again within that time starts at once and at full speed. The
 * weights are memory-mapped from the files, which lets the phone take that
 * memory back whenever it needs it, so keeping them loaded costs little; the
 * first phrases after a fresh load are the slow ones, while the weights are
 * still being read in.
 */
internal object LiveDictationModels {
    private const val TAG = "LiveDictation"

    // Split of the phone's fast cores between the two models, which run at the
    // same time. Giving either model the slow cores makes it slower, not faster.
    private const val LIVE_THREADS = 2
    private const val FINAL_THREADS = 4

    /**
     * [live] and [final] are engine handles, 0 when that model is absent.
     * A handle tolerates one caller at a time, and a dictation that was
     * abandoned mid-phrase can still be inside the engine when the next one
     * starts, so every engine call is made while holding that model's lock.
     */
    class Loaded(val live: Long, val final: Long, val words: List<String>) {
        val liveLock = Any()
        val finalLock = Any()
    }

    private const val KEEP_LOADED_MINUTES = 10L

    private var loaded: Loaded? = null

    private val releaseTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor {
        Thread(it, "LiveDictation-release").apply { isDaemon = true }
    }
    private var pendingRelease: java.util.concurrent.ScheduledFuture<*>? = null
    private var dictationsRunning = 0

    /** A dictation is starting: the models must not be released under it. */
    @Synchronized
    fun dictationStarted() {
        dictationsRunning++
        pendingRelease?.cancel(false)
        pendingRelease = null
    }

    /** A dictation ended: release the models if no other starts in time. */
    @Synchronized
    fun dictationEnded() {
        dictationsRunning = (dictationsRunning - 1).coerceAtLeast(0)
        if (dictationsRunning > 0) return
        pendingRelease?.cancel(false)
        pendingRelease = releaseTimer.schedule({ releaseIfIdle() }, KEEP_LOADED_MINUTES, java.util.concurrent.TimeUnit.MINUTES)
    }

    @Synchronized
    private fun releaseIfIdle() {
        if (dictationsRunning == 0) release()
    }

    private fun folder(context: Context): File? = context.getExternalFilesDir("live-dictation")

    /** True when at least one model file is present, without loading anything. */
    fun filesPresent(context: Context): Boolean {
        val dir = folder(context) ?: return false
        return File(dir, "live.gguf").isFile || File(dir, "final.gguf").isFile
    }

    /**
     * Loads whatever is in the folder (slow the first time, instant after).
     * Returns null, with the reason in logcat, when nothing usable loaded.
     */
    @Synchronized
    fun obtain(context: Context): Loaded? {
        loaded?.let { return it }
        val dir = folder(context) ?: return null

        var live = loadIfPresent(File(dir, "live.gguf"), LIVE_THREADS)
        if (live != 0L && !LiveDictationNative.canStream(live)) {
            Log.e(TAG, "live.gguf is not a streaming model; ignoring it")
            LiveDictationNative.free(live)
            live = 0L
        }
        val final = loadIfPresent(File(dir, "final.gguf"), FINAL_THREADS)
        if (live == 0L && final == 0L) {
            Log.e(TAG, "no usable model in $dir")
            return null
        }

        val words = readWords(File(dir, "words.txt"))
        if (final != 0L && words.isNotEmpty() && !LiveDictationNative.takesVocabulary(final)) {
            Log.w(TAG, "final.gguf cannot use a word list; words.txt has no effect with this model")
        }
        Log.i(TAG, "ready: live=${live != 0L} final=${final != 0L} words=${words.size}")
        return Loaded(live, final, words).also { loaded = it }
    }

    @Synchronized
    private fun release() {
        loaded?.let {
            if (it.live != 0L) synchronized(it.liveLock) { LiveDictationNative.free(it.live) }
            if (it.final != 0L) synchronized(it.finalLock) { LiveDictationNative.free(it.final) }
            Log.i(TAG, "models released after $KEEP_LOADED_MINUTES minutes without dictation")
        }
        loaded = null
    }

    private fun loadIfPresent(file: File, threads: Int): Long {
        if (!file.isFile) return 0L
        // A file copied in from a computer (adb, USB) can belong to another
        // user on the phone, in which case it is visible here but cannot be
        // opened, and the engine would only report a vague load error.
        if (!file.canRead()) {
            Log.e(TAG, "${file.name}: present but this app is not allowed to read it " +
                "(file permissions). Make it world-readable or copy it in with a file manager.")
            return 0L
        }
        val started = System.currentTimeMillis()
        val handle = LiveDictationNative.load(file.absolutePath, threads)
        Log.i(TAG, "${file.name}: ${if (handle != 0L) "loaded" else "FAILED"} in ${System.currentTimeMillis() - started} ms")
        return handle
    }

    private fun readWords(file: File): List<String> {
        if (!file.isFile) return emptyList()
        return file.readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }
}
