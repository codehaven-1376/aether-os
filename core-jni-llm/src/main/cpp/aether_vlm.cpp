// AETHER-OS local VLM: SmolVLM-256M-Instruct GGUF via llama.cpp + libmtmd
// (pinned tag b6500, see CMakeLists.txt). This is the on-device AI judge:
// screenshot + intended action in, strict JSON verdict out; also screen
// description. Everything runs on the phone; nothing is uploaded.
//
// API shape follows tools/mtmd/mtmd-cli.cpp at b6500, minus the common
// library: chat template via llama_chat_apply_template, prompt eval via
// mtmd_helper_eval_chunks, greedy sampling via llama_sampler chain.
// Every failure path returns null/false to Kotlin; never crashes the app.

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define LOG_TAG "AetherVlm"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex g_mutex;
llama_model * g_model = nullptr;
llama_context * g_lctx = nullptr;
mtmd_context * g_mtmd = nullptr;
bool g_backend_init = false;

constexpr int32_t kContextTokens = 8192;
constexpr int32_t kBatch = 512;
constexpr int32_t kThreads = 4;

void free_locked() {
    if (g_mtmd != nullptr) {
        mtmd_free(g_mtmd);
        g_mtmd = nullptr;
    }
    if (g_lctx != nullptr) {
        llama_free(g_lctx);
        g_lctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
}

std::string jstring_to_string(JNIEnv * env, jstring value) {
    if (value == nullptr) return "";
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return "";
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

// Apply the model's own chat template to one user message. Falls back to
// the raw content when the template cannot be applied (llama_chat_apply_
// template only supports a predefined template list).
std::string format_prompt(const std::string & content) {
    const char * tmpl = llama_model_chat_template(g_model, nullptr);
    llama_chat_message messages[1] = {{"user", content.c_str()}};
    std::vector<char> buf(content.size() * 2 + 1024);
    int32_t written = llama_chat_apply_template(
        tmpl, messages, 1, /*add_ass=*/true, buf.data(),
        static_cast<int32_t>(buf.size()));
    if (written < 0) {
        return content;
    }
    if (written > static_cast<int32_t>(buf.size())) {
        buf.resize(static_cast<size_t>(written) + 1);
        written = llama_chat_apply_template(
            tmpl, messages, 1, /*add_ass=*/true, buf.data(),
            static_cast<int32_t>(buf.size()));
        if (written < 0) return content;
    }
    return std::string(buf.data(), static_cast<size_t>(written));
}

// Greedy generation from an already-evaluated prompt. Caller holds
// g_mutex and has cleared KV. Empty string on any failure.
std::string generate_locked(llama_pos start_past, int32_t max_tokens) {
    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    llama_sampler * sampler = llama_sampler_chain_init(
        llama_sampler_chain_default_params());
    if (sampler == nullptr) return "";
    // Greedy: the judge verdict must be deterministic, not creative.
    llama_sampler_chain_add(sampler, llama_sampler_init_greedy());

    llama_batch batch = llama_batch_init(1, 0, 1);
    std::string output;
    llama_pos n_past = start_past;
    bool ok = true;
    for (int32_t i = 0; i < max_tokens; ++i) {
        if (n_past >= kContextTokens - 1) break;
        const llama_token token = llama_sampler_sample(sampler, g_lctx, -1);
        llama_sampler_accept(sampler, token);
        if (llama_vocab_is_eog(vocab, token)) break;

        char piece[256];
        const int32_t piece_len = llama_token_to_piece(
            vocab, token, piece, static_cast<int32_t>(sizeof(piece)),
            /*lstrip=*/0, /*special=*/false);
        if (piece_len > 0) {
            output.append(piece, static_cast<size_t>(piece_len));
        }

        batch.n_tokens = 1;
        batch.token[0] = token;
        batch.pos[0] = n_past;
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = 1;
        if (llama_decode(g_lctx, batch) != 0) {
            LOGE("llama_decode failed during generation");
            ok = false;
            break;
        }
        ++n_past;
    }
    llama_batch_free(batch);
    llama_sampler_free(sampler);
    return ok ? output : "";
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_aetheros_jnillm_VlmBridge_nativeLoadModel(JNIEnv * env, jobject /*thiz*/,
                                                   jstring model_path,
                                                   jstring mmproj_path) {
    std::lock_guard<std::mutex> lock(g_mutex);
    const std::string model_file = jstring_to_string(env, model_path);
    const std::string mmproj_file = jstring_to_string(env, mmproj_path);
    if (model_file.empty() || mmproj_file.empty()) return JNI_FALSE;

    free_locked();

    if (!g_backend_init) {
        llama_backend_init();
        g_backend_init = true;
    }

    llama_model_params model_params = llama_model_default_params();
    model_params.use_mmap = true;
    model_params.n_gpu_layers = 0;  // CPU only: predictable on every phone
    g_model = llama_model_load_from_file(model_file.c_str(), model_params);
    if (g_model == nullptr) {
        LOGE("failed to load VLM model %s", model_file.c_str());
        free_locked();
        return JNI_FALSE;
    }

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = kContextTokens;
    ctx_params.n_batch = kBatch;
    ctx_params.n_threads = kThreads;
    ctx_params.n_threads_batch = kThreads;
    g_lctx = llama_init_from_model(g_model, ctx_params);
    if (g_lctx == nullptr) {
        LOGE("failed to create VLM context");
        free_locked();
        return JNI_FALSE;
    }

    mtmd_context_params mtmd_params = mtmd_context_params_default();
    mtmd_params.use_gpu = false;
    mtmd_params.print_timings = false;
    mtmd_params.n_threads = kThreads;
    g_mtmd = mtmd_init_from_file(mmproj_file.c_str(), g_model, mtmd_params);
    if (g_mtmd == nullptr || !mtmd_support_vision(g_mtmd)) {
        LOGE("failed to load mmproj %s", mmproj_file.c_str());
        free_locked();
        return JNI_FALSE;
    }

    LOGI("VLM loaded (SmolVLM via llama.cpp b6500, CPU, ctx=%d)", kContextTokens);
    return JNI_TRUE;
}

// rgb: width*height*3 bytes, RGBRGBRGB. Returns generated text or null.
JNIEXPORT jstring JNICALL
Java_com_aetheros_jnillm_VlmBridge_nativeDescribe(JNIEnv * env, jobject /*thiz*/,
                                                  jbyteArray rgb, jint width,
                                                  jint height, jstring prompt,
                                                  jint max_tokens) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_model == nullptr || g_lctx == nullptr || g_mtmd == nullptr) {
        return nullptr;
    }
    if (rgb == nullptr || width <= 0 || height <= 0 || max_tokens <= 0) {
        return nullptr;
    }
    const jsize expected = static_cast<jsize>(width) * height * 3;
    if (env->GetArrayLength(rgb) < expected) return nullptr;

    std::vector<unsigned char> pixels(static_cast<size_t>(expected));
    env->GetByteArrayRegion(rgb, 0, expected,
                            reinterpret_cast<jbyte *>(pixels.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }

    const std::string question = jstring_to_string(env, prompt);
    const std::string content =
        std::string(mtmd_default_marker()) + "\n" + question;
    const std::string formatted = format_prompt(content);

    // Fresh KV cache per call: the judge must not carry state between
    // actions, and one heavy model serves one question at a time.
    llama_memory_clear(llama_get_memory(g_lctx), /*data=*/true);

    mtmd_bitmap * bitmap = mtmd_bitmap_init(
        static_cast<uint32_t>(width), static_cast<uint32_t>(height),
        pixels.data());
    if (bitmap == nullptr) return nullptr;

    mtmd_input_chunks * chunks = mtmd_input_chunks_init();
    if (chunks == nullptr) {
        mtmd_bitmap_free(bitmap);
        return nullptr;
    }

    mtmd_input_text text;
    text.text = formatted.c_str();
    text.add_special = true;
    text.parse_special = true;
    const mtmd_bitmap * bitmaps[1] = {bitmap};
    const int32_t tokenize_res =
        mtmd_tokenize(g_mtmd, chunks, &text, bitmaps, 1);
    mtmd_bitmap_free(bitmap);
    if (tokenize_res != 0) {
        LOGE("mtmd_tokenize failed res=%d", tokenize_res);
        mtmd_input_chunks_free(chunks);
        return nullptr;
    }

    llama_pos new_n_past = 0;
    const int32_t eval_res = mtmd_helper_eval_chunks(
        g_mtmd, g_lctx, chunks, /*n_past=*/0, /*seq_id=*/0, kBatch,
        /*logits_last=*/true, &new_n_past);
    mtmd_input_chunks_free(chunks);
    if (eval_res != 0) {
        LOGE("mtmd_helper_eval_chunks failed res=%d", eval_res);
        return nullptr;
    }

    const std::string output = generate_locked(new_n_past, max_tokens);
    if (output.empty()) return nullptr;
    return env->NewStringUTF(output.c_str());
}

// Text-only generation: the Tier-1 machine-format judge. The screen
// arrives as a ScenePacket text rendering, so no screenshot is taken
// and the vision tower never runs — prompt eval + ~40 tokens out.
JNIEXPORT jstring JNICALL
Java_com_aetheros_jnillm_VlmBridge_nativeGenerate(JNIEnv * env, jobject /*thiz*/,
                                                  jstring prompt,
                                                  jint max_tokens) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_model == nullptr || g_lctx == nullptr || max_tokens <= 0) {
        return nullptr;
    }
    const std::string question = jstring_to_string(env, prompt);
    if (question.empty()) return nullptr;
    const std::string formatted = format_prompt(question);

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    const int32_t needed = -llama_tokenize(
        vocab, formatted.c_str(), static_cast<int32_t>(formatted.size()),
        nullptr, 0, /*add_special=*/true, /*parse_special=*/true);
    if (needed <= 0 || needed >= kContextTokens - max_tokens) return nullptr;
    std::vector<llama_token> tokens(static_cast<size_t>(needed));
    const int32_t count = llama_tokenize(
        vocab, formatted.c_str(), static_cast<int32_t>(formatted.size()),
        tokens.data(), needed, /*add_special=*/true, /*parse_special=*/true);
    if (count <= 0) return nullptr;
    tokens.resize(static_cast<size_t>(count));

    llama_memory_clear(llama_get_memory(g_lctx), /*data=*/true);
    llama_batch batch = llama_batch_init(kBatch, 0, 1);
    llama_pos n_past = 0;
    bool ok = true;
    while (ok && n_past < count) {
        const int32_t chunk = std::min(kBatch, count - n_past);
        batch.n_tokens = chunk;
        for (int32_t i = 0; i < chunk; ++i) {
            batch.token[i] = tokens[static_cast<size_t>(n_past + i)];
            batch.pos[i] = n_past + i;
            batch.n_seq_id[i] = 1;
            batch.seq_id[i][0] = 0;
            batch.logits[i] = (n_past + i == count - 1) ? 1 : 0;
        }
        if (llama_decode(g_lctx, batch) != 0) {
            LOGE("llama_decode failed during prompt eval");
            ok = false;
            break;
        }
        n_past += chunk;
    }
    llama_batch_free(batch);
    if (!ok) return nullptr;

    const std::string output = generate_locked(n_past, max_tokens);
    if (output.empty()) return nullptr;
    return env->NewStringUTF(output.c_str());
}

JNIEXPORT void JNICALL
Java_com_aetheros_jnillm_VlmBridge_nativeFree(JNIEnv * /*env*/,
                                              jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_mutex);
    free_locked();
}

}  // extern "C"
