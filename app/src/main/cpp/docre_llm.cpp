// JNI bridge: load a GGUF model once, then run one prompt -> one reply at a time.
// Based on llama.cpp's examples/llama.android (MIT), trimmed to what DocRe needs:
// no chat history (each question is independent), greedy sampling, optional GBNF grammar.
#include <jni.h>
#ifdef __ANDROID__
#include <android/log.h>
#else  // desktop build for the accuracy test runner (eval/)
#include <cstdio>
enum { ANDROID_LOG_DEBUG = 3, ANDROID_LOG_INFO = 4, ANDROID_LOG_ERROR = 6 };
#define __android_log_print(prio, tag, ...) ((prio) >= ANDROID_LOG_INFO ? fprintf(stderr, __VA_ARGS__) : 0)
#endif
#include <algorithm>
#include <mutex>
#include <string>
#include <vector>

#include "chat.h"
#include "common.h"
#include "llama.h"
#include "sampling.h"

#define TAG "docre-llm"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static std::mutex g_lock;
static llama_model *g_model = nullptr;
static llama_context *g_ctx = nullptr;
static common_chat_templates_ptr g_tmpl;
static constexpr int BATCH = 512;

static void log_cb(ggml_log_level level, const char *text, void *) {
    __android_log_print(level == GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_DEBUG, TAG, "%s", text);
}

static std::string str(JNIEnv *env, jstring s) {
    if (!s) return "";
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

// NewStringUTF wants "modified UTF-8"; build the Java string from real UTF-8 bytes instead.
static jstring jstr(JNIEnv *env, const std::string &s) {
    jbyteArray bytes = env->NewByteArray((jsize) s.size());
    env->SetByteArrayRegion(bytes, 0, (jsize) s.size(), (const jbyte *) s.data());
    jclass cls = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(cls, "<init>", "([BLjava/lang/String;)V");
    return (jstring) env->NewObject(cls, ctor, bytes, env->NewStringUTF("UTF-8"));
}

static void free_all() {
    g_tmpl.reset();
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
}

extern "C" JNIEXPORT void JNICALL
Java_docre_app_LlamaLlm_nativeInit(JNIEnv *env, jclass, jstring libDir) {
    llama_log_set(log_cb, nullptr);
    ggml_backend_load_all_from_path(str(env, libDir).c_str());
    llama_backend_init();
}

// Returns null on success, or an error message.
extern "C" JNIEXPORT jstring JNICALL
Java_docre_app_LlamaLlm_nativeLoad(JNIEnv *env, jclass, jstring path, jint nCtx, jint nThreads) {
    std::lock_guard<std::mutex> lock(g_lock);
    free_all();
    g_model = llama_model_load_from_file(str(env, path).c_str(), llama_model_default_params());
    if (!g_model) return env->NewStringUTF("Could not load the model file.");
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = nCtx;
    cp.n_batch = BATCH;
    cp.n_ubatch = BATCH;
    cp.n_threads = nThreads;
    cp.n_threads_batch = nThreads;
    g_ctx = llama_init_from_model(g_model, cp);
    if (!g_ctx) { free_all(); return env->NewStringUTF("Not enough memory to start the model."); }
    g_tmpl = common_chat_templates_init(g_model, "");
    LOGI("model loaded, n_ctx=%d threads=%d", nCtx, nThreads);
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_docre_app_LlamaLlm_nativeComplete(JNIEnv *env, jclass, jstring jsystem, jstring juser, jstring jgrammar, jint maxTokens) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (!g_ctx) return jstr(env, "ERROR: model not loaded");

    common_chat_templates_inputs in;
    common_chat_msg sys; sys.role = "system"; sys.content = str(env, jsystem);
    common_chat_msg usr; usr.role = "user"; usr.content = str(env, juser);
    in.messages = {sys, usr};
    in.add_generation_prompt = true;
    in.use_jinja = true;
    in.enable_thinking = false;  // Qwen3.5: answer directly, no hidden reasoning text
    std::string prompt;
    try {
        prompt = common_chat_templates_apply(g_tmpl.get(), in).prompt.str();
    } catch (const std::exception &e) {
        LOGE("chat template failed: %s", e.what());
        return jstr(env, std::string("ERROR: chat template failed: ") + e.what());
    }

    std::vector<llama_token> tokens = common_tokenize(g_ctx, prompt, true, true);
    const int n_ctx = (int) llama_n_ctx(g_ctx);
    if ((int) tokens.size() + maxTokens > n_ctx) {
        LOGE("prompt too long: %d tokens", (int) tokens.size());
        return jstr(env, "ERROR: prompt too long");
    }

    llama_memory_clear(llama_get_memory(g_ctx), true);
    common_batch batch(g_ctx);
    for (int i = 0; i < (int) tokens.size(); i += BATCH) {
        const int n = std::min(BATCH, (int) tokens.size() - i);
        batch.clear();
        for (int j = 0; j < n; j++) batch.add(tokens[i + j], i + j, 0, i + j == (int) tokens.size() - 1);
        if (llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) return jstr(env, "ERROR: decode failed");
    }

    common_params_sampling sp;
    sp.temp = 0.0f;  // greedy: same question, same answer
    const std::string grammar = str(env, jgrammar);
    if (!grammar.empty()) sp.grammar = common_grammar(COMMON_GRAMMAR_TYPE_USER, grammar);
    common_sampler *smpl = nullptr;
    try { smpl = common_sampler_init(g_model, sp); } catch (const std::exception &e) { LOGE("sampler: %s", e.what()); }
    if (!smpl) return jstr(env, "ERROR: bad grammar");

    const llama_vocab *vocab = llama_model_get_vocab(g_model);
    std::string out;
    int pos = (int) tokens.size();
    for (int n = 0; n < maxTokens; n++) {
        const llama_token tok = common_sampler_sample(smpl, g_ctx, -1);
        common_sampler_accept(smpl, tok, true);
        if (llama_vocab_is_eog(vocab, tok)) break;
        out += common_token_to_piece(g_ctx, tok);
        batch.clear();
        batch.add(tok, pos++, 0, true);
        if (llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) break;
    }
    common_sampler_free(smpl);
    return jstr(env, out);
}

extern "C" JNIEXPORT void JNICALL
Java_docre_app_LlamaLlm_nativeUnload(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_lock);
    free_all();
}

// ---------------- Embeddings (meaning-based search) ----------------
// A second, small model (bge-small) turns text into a vector. Separate lock: it can run
// during ingest while no answer is being generated.

static std::mutex e_lock;
static llama_model *e_model = nullptr;
static llama_context *e_ctx = nullptr;

extern "C" JNIEXPORT jstring JNICALL
Java_docre_app_LlamaLlm_nativeEmbedLoad(JNIEnv *env, jclass, jstring path, jint nThreads) {
    std::lock_guard<std::mutex> lock(e_lock);
    if (e_ctx) { llama_free(e_ctx); e_ctx = nullptr; }
    if (e_model) { llama_model_free(e_model); e_model = nullptr; }
    e_model = llama_model_load_from_file(str(env, path).c_str(), llama_model_default_params());
    if (!e_model) return env->NewStringUTF("Could not load the search model file.");
    llama_context_params cp = llama_context_default_params();
    cp.embeddings = true;
    cp.n_ctx = 512;
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    cp.n_threads = nThreads;
    cp.n_threads_batch = nThreads;
    e_ctx = llama_init_from_model(e_model, cp);
    if (!e_ctx) return env->NewStringUTF("Not enough memory for the search model.");
    return nullptr;
}

// Returns a normalised vector, or null on failure. Text longer than 512 tokens is cut.
extern "C" JNIEXPORT jfloatArray JNICALL
Java_docre_app_LlamaLlm_nativeEmbed(JNIEnv *env, jclass, jstring jtext) {
    std::lock_guard<std::mutex> lock(e_lock);
    if (!e_ctx) return nullptr;
    std::vector<llama_token> tokens = common_tokenize(e_ctx, str(env, jtext), true, false);
    if (tokens.size() > 512) tokens.resize(512);
    llama_memory_clear(llama_get_memory(e_ctx), true);
    common_batch batch(e_ctx);
    for (int i = 0; i < (int) tokens.size(); i++) batch.add(tokens[i], i, 0, true);
    if (llama_process(e_ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) < 0) return nullptr;
    const float *embd = llama_get_embeddings_seq(e_ctx, 0);
    if (!embd) return nullptr;
    const int n = llama_model_n_embd_out(e_model);
    std::vector<float> out(n);
    common_embd_normalize(embd, out.data(), n, 2);
    jfloatArray arr = env->NewFloatArray(n);
    env->SetFloatArrayRegion(arr, 0, n, out.data());
    return arr;
}
