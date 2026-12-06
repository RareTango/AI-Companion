// JNI bridge between the app (com.raretango.aicompanion.llm.LlamaNative) and llama.cpp.
//
// Text crosses the bridge as UTF-8 byte arrays, not Java strings: JNI's string functions use
// "modified UTF-8", which mangles emoji.
//
// Speed trick: the prompt of each request usually starts exactly like the previous one (same
// persona, same earlier turns), so the tokens already in the KV cache are kept and only the
// new tail is processed. That's the offline version of Claude's prompt caching.

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cstring>
#include <stdexcept>
#include <string>
#include <vector>

#include "chat.h"
#include "ggml-backend.h"
#include "llama.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOG_TAG "companion-llm"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#else
#include <cstdio>
#define LOGE(...) (fprintf(stderr, __VA_ARGS__), fprintf(stderr, "\n"))
#define LOGI(...) (fprintf(stderr, __VA_ARGS__), fprintf(stderr, "\n"))
#endif

namespace {

struct Session {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    common_chat_templates_ptr templates;
    llama_batch_ext * batch = nullptr;
    // Tokens currently in the KV cache (sequence 0), in order.
    std::vector<llama_token> cached;
    std::atomic<bool> abort{false};
};

void throw_java(JNIEnv * env, const char * cls, const std::string & msg) {
    jclass c = env->FindClass(cls);
    if (c != nullptr) env->ThrowNew(c, msg.c_str());
}

std::string bytes_to_string(JNIEnv * env, jbyteArray arr) {
    if (arr == nullptr) return {};
    const jsize n = env->GetArrayLength(arr);
    std::string out(static_cast<size_t>(n), '\0');
    if (n > 0) env->GetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte *>(&out[0]));
    return out;
}

jbyteArray string_to_bytes(JNIEnv * env, const std::string & s) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(s.size()));
    if (arr != nullptr && !s.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    }
    return arr;
}

std::vector<std::string> byte_arrays(JNIEnv * env, jobjectArray arr) {
    std::vector<std::string> out;
    const jsize n = env->GetArrayLength(arr);
    out.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; i++) {
        auto item = static_cast<jbyteArray>(env->GetObjectArrayElement(arr, i));
        out.push_back(bytes_to_string(env, item));
        env->DeleteLocalRef(item);
    }
    return out;
}

// Renders the conversation with the model's own chat template (Jinja when possible), ending
// with the cue for the assistant to speak.
std::string format_prompt(Session * s, const std::vector<std::string> & roles, const std::vector<std::string> & contents) {
    common_chat_templates_inputs in;
    for (size_t i = 0; i < roles.size(); i++) {
        common_chat_msg m;
        m.role = roles[i];
        m.content = contents[i];
        in.messages.push_back(m);
    }
    in.add_generation_prompt = true;
    // Qwen3-style models: answer directly instead of writing a hidden essay first.
    in.enable_thinking = false;

    std::string error;
    for (bool jinja : {true, false}) {
        in.use_jinja = jinja;
        try {
            return common_chat_templates_apply(s->templates.get(), in).prompt.str();
        } catch (const std::exception & e) {
            error = e.what();
        }
    }

    // Last resort: llama.cpp's built-in template matcher, then ChatML.
    std::vector<llama_chat_message> chat;
    for (size_t i = 0; i < roles.size(); i++) chat.push_back({roles[i].c_str(), contents[i].c_str()});
    const char * tmpl = llama_model_chat_template(s->model, nullptr);
    size_t total = 0;
    for (auto & c : contents) total += c.size();
    std::vector<char> buf(total * 2 + 1024);
    int n = llama_chat_apply_template(tmpl, chat.data(), chat.size(), true, buf.data(), static_cast<int32_t>(buf.size()));
    if (n > static_cast<int>(buf.size())) {
        buf.resize(static_cast<size_t>(n));
        n = llama_chat_apply_template(tmpl, chat.data(), chat.size(), true, buf.data(), static_cast<int32_t>(buf.size()));
    }
    if (n >= 0) return std::string(buf.data(), static_cast<size_t>(n));

    LOGE("chat template failed (%s); using ChatML", error.c_str());
    std::string out;
    for (size_t i = 0; i < roles.size(); i++) out += "<|im_start|>" + roles[i] + "\n" + contents[i] + "<|im_end|>\n";
    return out + "<|im_start|>assistant\n";
}

std::vector<llama_token> tokenize(Session * s, const std::string & text) {
    int n = -llama_tokenize(s->vocab, text.data(), static_cast<int32_t>(text.size()), nullptr, 0, true, true);
    if (n <= 0) throw std::runtime_error("tokenizer failed");
    std::vector<llama_token> tokens(static_cast<size_t>(n));
    n = llama_tokenize(s->vocab, text.data(), static_cast<int32_t>(text.size()), tokens.data(), n, true, true);
    if (n < 0) throw std::runtime_error("tokenizer failed");
    tokens.resize(static_cast<size_t>(n));
    // Templates that write the BOS token themselves would otherwise get two.
    const llama_token bos = llama_vocab_bos(s->vocab);
    if (tokens.size() >= 2 && tokens[0] == bos && tokens[1] == bos) tokens.erase(tokens.begin());
    return tokens;
}

void reset_cache(Session * s) {
    llama_memory_clear(llama_get_memory(s->ctx), true);
    s->cached.clear();
}

// Feeds tokens at the end of the cache; logits only for the very last one.
void decode(Session * s, const llama_token * tokens, size_t n) {
    const size_t n_batch = llama_n_batch(s->ctx);
    size_t done = 0;
    while (done < n) {
        const size_t chunk = std::min(n_batch, n - done);
        llama_batch_ext_clear(s->batch);
        for (size_t i = 0; i < chunk; i++) {
            const int32_t idx = llama_batch_ext_add_token(s->batch, 0, tokens[done + i]);
            if (idx < 0) throw std::runtime_error("batch full");
            const llama_pos pos = static_cast<llama_pos>(s->cached.size() + i);
            llama_batch_ext_set_pos(s->batch, idx, &pos);
        }
        if (done + chunk == n) llama_batch_ext_set_output_logits(s->batch, static_cast<int32_t>(chunk - 1), true);
        const int ret = llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch);
        if (ret != 0) {
            reset_cache(s);
            throw std::runtime_error("the model failed to process the text (code " + std::to_string(ret) + ")");
        }
        s->cached.insert(s->cached.end(), tokens + done, tokens + done + chunk);
        done += chunk;
    }
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_raretango_aicompanion_llm_LlamaNative_backendInit(JNIEnv * env, jclass, jbyteArray libDir) {
    llama_log_set([](enum ggml_log_level level, const char * text, void *) {
        if (level >= GGML_LOG_LEVEL_ERROR) LOGE("%s", text);
    }, nullptr);
    const std::string dir = bytes_to_string(env, libDir);
    // Loads the CPU backend variant that best fits this phone's processor.
    if (!dir.empty()) ggml_backend_load_all_from_path(dir.c_str());
    else ggml_backend_load_all();
    llama_backend_init();
}

JNIEXPORT jlong JNICALL
Java_com_raretango_aicompanion_llm_LlamaNative_load(JNIEnv * env, jclass, jbyteArray path, jint nCtx, jint nThreads) {
    const std::string file = bytes_to_string(env, path);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    llama_model * model = llama_model_load_from_file(file.c_str(), mp);
    if (model == nullptr) {
        throw_java(env, "java/lang/IllegalArgumentException", "Couldn't load the model. Is it a valid .gguf file this version supports?");
        return 0;
    }
    llama_context_params cp = llama_context_default_params();
    const int train = llama_model_n_ctx_train(model);
    cp.n_ctx = static_cast<uint32_t>(train > 0 ? std::min<int>(nCtx, train) : nCtx);
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    cp.n_threads = nThreads;
    cp.n_threads_batch = nThreads;
    llama_context * ctx = llama_init_from_model(model, cp);
    if (ctx == nullptr) {
        llama_model_free(model);
        throw_java(env, "java/lang/IllegalStateException", "Not enough memory for this model. Try a smaller model or a shorter context.");
        return 0;
    }
    auto * s = new Session();
    s->model = model;
    s->ctx = ctx;
    s->vocab = llama_model_get_vocab(model);
    s->batch = llama_batch_ext_init(ctx);
    try {
        s->templates = common_chat_templates_init(model, "");
    } catch (const std::exception & e) {
        LOGE("no usable chat template: %s", e.what());
    }
    LOGI("model loaded, context %u", llama_n_ctx(ctx));
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL
Java_com_raretango_aicompanion_llm_LlamaNative_free(JNIEnv *, jclass, jlong handle) {
    auto * s = reinterpret_cast<Session *>(handle);
    if (s == nullptr) return;
    if (s->batch) llama_batch_ext_free(s->batch);
    s->templates.reset();
    if (s->ctx) llama_free(s->ctx);
    if (s->model) llama_model_free(s->model);
    delete s;
}

JNIEXPORT jbyteArray JNICALL
Java_com_raretango_aicompanion_llm_LlamaNative_describe(JNIEnv * env, jclass, jlong handle) {
    auto * s = reinterpret_cast<Session *>(handle);
    char buf[256] = {0};
    llama_model_desc(s->model, buf, sizeof(buf));
    return string_to_bytes(env, std::string(buf) + ", context " + std::to_string(llama_n_ctx(s->ctx)));
}

JNIEXPORT jint JNICALL
Java_com_raretango_aicompanion_llm_LlamaNative_contextSize(JNIEnv *, jclass, jlong handle) {
    return static_cast<jint>(llama_n_ctx(reinterpret_cast<Session *>(handle)->ctx));
}

JNIEXPORT void JNICALL
Java_com_raretango_aicompanion_llm_LlamaNative_abort(JNIEnv *, jclass, jlong handle) {
    auto * s = reinterpret_cast<Session *>(handle);
    if (s != nullptr) s->abort = true;
}

// Writes a reply. Returns the whole reply as UTF-8; [sink].onPiece(bytes) gets each piece as
// it's written and can return false to stop early. Throws IllegalStateException with a message
// starting "TOO_LONG" when the conversation doesn't fit in the context.
JNIEXPORT jbyteArray JNICALL
Java_com_raretango_aicompanion_llm_LlamaNative_generate(
        JNIEnv * env, jclass, jlong handle, jobjectArray roles, jobjectArray contents,
        jint maxTokens, jfloat temperature, jobject sink) {
    auto * s = reinterpret_cast<Session *>(handle);
    s->abort = false;
    jmethodID onPiece = nullptr;
    if (sink != nullptr) {
        jclass cls = env->GetObjectClass(sink);
        onPiece = env->GetMethodID(cls, "onPiece", "([B)Z");
        env->DeleteLocalRef(cls);
        if (onPiece == nullptr) return nullptr;  // NoSuchMethodError is pending
    }

    llama_sampler * smpl = nullptr;
    try {
        const auto r = byte_arrays(env, roles);
        const auto c = byte_arrays(env, contents);
        if (r.size() != c.size() || r.empty()) throw std::invalid_argument("roles and contents must match");
        const std::string prompt = format_prompt(s, r, c);
        const std::vector<llama_token> tokens = tokenize(s, prompt);

        const int n_ctx = static_cast<int>(llama_n_ctx(s->ctx));
        const int reserve = std::min<int>(std::max(64, static_cast<int>(maxTokens)), n_ctx / 3);
        if (static_cast<int>(tokens.size()) + reserve > n_ctx) {
            throw_java(env, "java/lang/IllegalStateException",
                       "TOO_LONG: " + std::to_string(tokens.size()) + " tokens, context " + std::to_string(n_ctx));
            return nullptr;
        }
        const int budget = std::min<int>(maxTokens, n_ctx - static_cast<int>(tokens.size()) - 1);

        // Keep the part of the cache that matches the start of this prompt.
        size_t keep = 0;
        while (keep < s->cached.size() && keep < tokens.size() && s->cached[keep] == tokens[keep]) keep++;
        if (keep == tokens.size() && keep > 0) keep--;  // something must be processed to get logits
        if (keep < s->cached.size()) {
            if (!llama_memory_seq_rm(llama_get_memory(s->ctx), 0, static_cast<llama_pos>(keep), -1)) {
                reset_cache(s);
                keep = 0;
            } else {
                s->cached.resize(keep);
            }
        }
        decode(s, tokens.data() + keep, tokens.size() - keep);

        smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
        llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(s->vocab), 64, 1.1f, 0.0f, 0.0f));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.95f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_min_p(0.05f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

        std::string reply;
        for (int i = 0; i < budget && !s->abort; i++) {
            const llama_token tok = llama_sampler_sample(smpl, s->ctx, -1);
            if (llama_vocab_is_eog(s->vocab, tok)) break;
            char buf[256];
            int n = llama_token_to_piece(s->vocab, tok, buf, sizeof(buf), 0, false);
            std::string piece;
            if (n < 0) {
                std::vector<char> big(static_cast<size_t>(-n));
                n = llama_token_to_piece(s->vocab, tok, big.data(), static_cast<int32_t>(big.size()), 0, false);
                if (n > 0) piece.assign(big.data(), static_cast<size_t>(n));
            } else {
                piece.assign(buf, static_cast<size_t>(n));
            }
            reply += piece;
            decode(s, &tok, 1);
            if (onPiece != nullptr && !piece.empty()) {
                jbyteArray arr = string_to_bytes(env, piece);
                const jboolean go = env->CallBooleanMethod(sink, onPiece, arr);
                env->DeleteLocalRef(arr);
                if (env->ExceptionCheck() || !go) break;
            }
        }
        llama_sampler_free(smpl);
        smpl = nullptr;
        if (env->ExceptionCheck()) return nullptr;
        return string_to_bytes(env, reply);
    } catch (const std::exception & e) {
        if (smpl) llama_sampler_free(smpl);
        if (!env->ExceptionCheck()) throw_java(env, "java/lang/IllegalStateException", std::string("Offline model error: ") + e.what());
        return nullptr;
    }
}

}  // extern "C"
