// JNI bridge between LiveDictationNative.kt and transcribe.cpp.
//
// One "engine" here is one loaded model plus one session on it. The Kotlin
// side owns two engines at a time: a streaming model that produces words while
// the user is still speaking, and a stronger model that re-transcribes each
// finished phrase with the user's word list. Each engine is only ever used
// from one thread at a time (Kotlin guarantees that), so there is no locking.
#include <jni.h>
#include <android/log.h>

#include <cstring>
#include <string>
#include <vector>

#include "transcribe.h"
#include "transcribe/parakeet.h"

#define TAG "LiveDictation"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct Engine {
    transcribe_model *   model   = nullptr;
    transcribe_session * session = nullptr;
    bool                 takes_vocabulary = false;
    bool                 streams          = false;
};

Engine * engine_of(jlong handle) { return reinterpret_cast<Engine *>(handle); }

std::string to_string(JNIEnv * env, jstring s) {
    if (s == nullptr) return "";
    const char * chars = env->GetStringUTFChars(s, nullptr);
    std::string  out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

// Model output is UTF-8; NewStringUTF wants "modified UTF-8", which differs
// for characters outside the basic plane, so go through a byte array instead.
jstring to_jstring(JNIEnv * env, const char * utf8) {
    if (utf8 == nullptr) utf8 = "";
    const jsize len   = static_cast<jsize>(strlen(utf8));
    jbyteArray  bytes = env->NewByteArray(len);
    env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte *>(utf8));
    jclass    string_class = env->FindClass("java/lang/String");
    jmethodID ctor         = env->GetMethodID(string_class, "<init>", "([BLjava/lang/String;)V");
    jstring   charset      = env->NewStringUTF("UTF-8");
    return static_cast<jstring>(env->NewObject(string_class, ctor, bytes, charset));
}

void free_engine(Engine * e) {
    if (e == nullptr) return;
    if (e->session != nullptr) transcribe_session_free(e->session);
    if (e->model != nullptr) transcribe_model_free(e->model);
    delete e;
}

// True while a model is being loaded. The engine's INFO lines are far too many
// to keep during dictation, but during a load they say how the model was
// opened (memory-mapped or copied, which backend), which is what explains a
// slow or memory-hungry model later.
bool g_loading = false;

void engine_log(transcribe_log_level level, const char * text, void *) {
    if (level == TRANSCRIBE_LOG_LEVEL_WARN || level == TRANSCRIBE_LOG_LEVEL_ERROR) {
        LOGE("engine: %s", text);
    } else if (g_loading && level == TRANSCRIBE_LOG_LEVEL_INFO) {
        LOGI("engine: %s", text);
    }
}

} // namespace

extern "C" {

// Returns 0 when the file cannot be loaded; the reason is in logcat.
JNIEXPORT jlong JNICALL Java_org_futo_voiceinput_shared_live_LiveDictationNative_load(
    JNIEnv * env, jobject, jstring model_path, jint threads) {
    static bool log_installed = false;
    if (!log_installed) {
        transcribe_log_set(engine_log, nullptr);
        log_installed = true;
    }

    const std::string path = to_string(env, model_path);
    auto *            e    = new Engine();

    transcribe_model_load_params load;
    transcribe_model_load_params_init(&load);
    load.backend = TRANSCRIBE_BACKEND_CPU;
    g_loading = true;
    transcribe_status status = transcribe_model_load_file(path.c_str(), &load, &e->model);
    g_loading = false;
    if (status != TRANSCRIBE_OK) {
        LOGE("load %s failed: %s", path.c_str(), transcribe_status_string(status));
        free_engine(e);
        return 0;
    }

    transcribe_session_params session;
    transcribe_session_params_init(&session);
    session.n_threads = threads;
    status            = transcribe_session_init(e->model, &session, &e->session);
    if (status != TRANSCRIBE_OK) {
        LOGE("session for %s failed: %s", path.c_str(), transcribe_status_string(status));
        free_engine(e);
        return 0;
    }

    transcribe_capabilities caps;
    transcribe_capabilities_init(&caps);
    if (transcribe_model_get_capabilities(e->model, &caps) == TRANSCRIBE_OK) {
        e->streams          = caps.supports_streaming;
        e->takes_vocabulary = transcribe_model_supports(e->model, TRANSCRIBE_FEATURE_VOCABULARY);
    }
    LOGI("loaded %s (%s) threads=%d streams=%d vocabulary=%d", path.c_str(),
         transcribe_model_variant_string(e->model), threads, e->streams, e->takes_vocabulary);
    return reinterpret_cast<jlong>(e);
}

JNIEXPORT void JNICALL Java_org_futo_voiceinput_shared_live_LiveDictationNative_free(
    JNIEnv *, jobject, jlong handle) {
    free_engine(engine_of(handle));
}

JNIEXPORT jboolean JNICALL Java_org_futo_voiceinput_shared_live_LiveDictationNative_canStream(
    JNIEnv *, jobject, jlong handle) {
    return engine_of(handle)->streams ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_org_futo_voiceinput_shared_live_LiveDictationNative_takesVocabulary(
    JNIEnv *, jobject, jlong handle) {
    return engine_of(handle)->takes_vocabulary ? JNI_TRUE : JNI_FALSE;
}

// Starts (or restarts) a live stream. lookahead_frames is how much future
// audio the streaming model waits for before deciding on a word, in 80 ms
// steps; -1 takes the model's own default.
JNIEXPORT jboolean JNICALL Java_org_futo_voiceinput_shared_live_LiveDictationNative_streamBegin(
    JNIEnv *, jobject, jlong handle, jint lookahead_frames) {
    Engine * e = engine_of(handle);
    transcribe_stream_reset(e->session);

    transcribe_run_params run;
    transcribe_run_params_init(&run);
    run.timestamps = TRANSCRIBE_TIMESTAMPS_NONE;

    transcribe_parakeet_stream_ext lookahead;
    transcribe_parakeet_stream_ext_init(&lookahead);
    lookahead.att_context_right = lookahead_frames;

    transcribe_stream_params stream;
    transcribe_stream_params_init(&stream);
    stream.family = &lookahead.ext;

    const transcribe_status status = transcribe_stream_begin(e->session, &run, &stream);
    if (status != TRANSCRIBE_OK) {
        LOGE("stream begin failed: %s", transcribe_status_string(status));
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static jstring stream_text(JNIEnv * env, Engine * e) {
    transcribe_stream_text text;
    transcribe_stream_text_init(&text);
    if (transcribe_stream_get_text(e->session, &text) != TRANSCRIBE_OK) return nullptr;
    return to_jstring(env, text.full_text);
}

// Feeds 16 kHz mono audio and returns everything heard since streamBegin.
// Returns null on an engine error (reason in logcat).
JNIEXPORT jstring JNICALL Java_org_futo_voiceinput_shared_live_LiveDictationNative_streamFeed(
    JNIEnv * env, jobject, jlong handle, jfloatArray pcm, jint count) {
    Engine * e       = engine_of(handle);
    jfloat * samples = env->GetFloatArrayElements(pcm, nullptr);
    const transcribe_status status = transcribe_stream_feed(e->session, samples, count, nullptr);
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    if (status != TRANSCRIBE_OK) {
        LOGE("stream feed failed: %s", transcribe_status_string(status));
        return nullptr;
    }
    return stream_text(env, e);
}

// Flushes the audio the model was still holding back and returns the final
// text of this stream.
JNIEXPORT jstring JNICALL Java_org_futo_voiceinput_shared_live_LiveDictationNative_streamFinish(
    JNIEnv * env, jobject, jlong handle) {
    Engine * e = engine_of(handle);
    const transcribe_status status = transcribe_stream_finalize(e->session, nullptr);
    if (status != TRANSCRIBE_OK) {
        LOGE("stream finalize failed: %s", transcribe_status_string(status));
        return nullptr;
    }
    return stream_text(env, e);
}

// Transcribes one finished phrase in a single pass. vocabulary is the user's
// word list, most important first; models that cannot use one ignore it.
// Returns null on an engine error (reason in logcat).
JNIEXPORT jstring JNICALL Java_org_futo_voiceinput_shared_live_LiveDictationNative_transcribe(
    JNIEnv * env, jobject, jlong handle, jfloatArray pcm, jint count, jobjectArray vocabulary) {
    Engine * e = engine_of(handle);

    std::vector<std::string>  words;
    std::vector<const char *> word_pointers;
    if (e->takes_vocabulary && vocabulary != nullptr) {
        const jsize n = env->GetArrayLength(vocabulary);
        words.reserve(n);
        for (jsize i = 0; i < n; ++i) {
            auto word = static_cast<jstring>(env->GetObjectArrayElement(vocabulary, i));
            words.push_back(to_string(env, word));
            env->DeleteLocalRef(word);
        }
        for (const auto & w : words) word_pointers.push_back(w.c_str());
    }

    transcribe_run_params run;
    transcribe_run_params_init(&run);
    run.timestamps   = TRANSCRIBE_TIMESTAMPS_NONE;
    run.vocabulary   = word_pointers.empty() ? nullptr : word_pointers.data();
    run.n_vocabulary = static_cast<int32_t>(word_pointers.size());

    jfloat * samples = env->GetFloatArrayElements(pcm, nullptr);
    const transcribe_status status = transcribe_run(e->session, samples, count, &run);
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    if (status != TRANSCRIBE_OK) {
        LOGE("transcribe failed: %s", transcribe_status_string(status));
        return nullptr;
    }
    return to_jstring(env, transcribe_full_text(e->session));
}

} // extern "C"
