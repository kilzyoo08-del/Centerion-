#include <jni.h>
#include "llama.h"

#include <algorithm>
#include <mutex>
#include <string>
#include <vector>

namespace {
std::mutex g_mutex;
llama_model * g_model = nullptr;
llama_context * g_context = nullptr;
bool g_backend_initialized = false;

void release_model_locked() {
    if (g_context) {
        llama_free(g_context);
        g_context = nullptr;
    }
    if (g_model) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
}

std::string from_jstring(JNIEnv * env, jstring value) {
    if (!value) return {};
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mykolzyai_studio_CenterionLocalEngine_nativeLoadModel(
        JNIEnv * env, jobject /* thiz */, jstring model_path) {
    const std::string path = from_jstring(env, model_path);
    if (path.empty()) return JNI_FALSE;

    std::lock_guard<std::mutex> lock(g_mutex);
    release_model_locked();

    if (!g_backend_initialized) {
        llama_backend_init();
        g_backend_initialized = true;
    }

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0; // CPU inference for broad Android compatibility.
    g_model = llama_model_load_from_file(path.c_str(), model_params);
    if (!g_model) return JNI_FALSE;

    llama_context_params context_params = llama_context_default_params();
    context_params.n_ctx = 2048;
    context_params.n_batch = 512;
    context_params.n_ubatch = 512;
    context_params.n_threads = 4;
    context_params.n_threads_batch = 4;
    context_params.offload_kqv = false;

    g_context = llama_init_from_model(g_model, context_params);
    if (!g_context) {
        release_model_locked();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_mykolzyai_studio_CenterionLocalEngine_nativeGenerate(
        JNIEnv * env, jobject /* thiz */, jstring user_text) {
    const std::string question = from_jstring(env, user_text);
    if (question.empty()) return env->NewStringUTF("");

    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_model || !g_context) {
        return env->NewStringUTF("Локальная модель ещё не загружена.");
    }

    llama_memory_clear(llama_get_memory(g_context), true);

    const std::string prompt =
        "<|im_start|>system\n"
        "Ты — Центерион, отдельный ИИ-проект. Отвечай на русском языке, ясно и по делу. "
        "Не называй себя именем базовой модели и не приписывай себе неподтверждённого разработчика. "
        "Не выдумывай факты и возможности.\n"
        "<|im_end|>\n"
        "<|im_start|>user\n" + question + " /no_think\n"
        "<|im_end|>\n"
        "<|im_start|>assistant\n";

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    std::vector<llama_token> tokens(prompt.size() + 16);
    int32_t token_count = llama_tokenize(
        vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
        tokens.data(), static_cast<int32_t>(tokens.size()), true, true);
    if (token_count < 0) {
        tokens.resize(static_cast<size_t>(-token_count));
        token_count = llama_tokenize(
            vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
            tokens.data(), static_cast<int32_t>(tokens.size()), true, true);
    }
    if (token_count <= 0 || token_count > static_cast<int32_t>(context_params.n_ctx)) {
        // Keep a useful error rather than passing an invalid batch to llama.cpp.
        return env->NewStringUTF("Сообщение слишком длинное для локального контекста. Сократи запрос и повтори.");
    }

    llama_batch batch = llama_batch_get_one(tokens.data(), token_count);
    if (llama_decode(g_context, batch) != 0) {
        return env->NewStringUTF("Не удалось обработать запрос локальной моделью.");
    }

    llama_sampler * sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(0.9f, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    std::string answer;
    answer.reserve(2048);
    for (int i = 0; i < 256; ++i) {
        const llama_token token = llama_sampler_sample(sampler, g_context, -1);
        llama_sampler_accept(sampler, token);
        if (llama_vocab_is_eog(vocab, token)) break;

        char piece[512];
        int32_t piece_size = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, true);
        if (piece_size < 0) {
            std::vector<char> larger(static_cast<size_t>(-piece_size));
            piece_size = llama_token_to_piece(vocab, token, larger.data(),
                                              static_cast<int32_t>(larger.size()), 0, true);
            if (piece_size > 0) answer.append(larger.data(), static_cast<size_t>(piece_size));
        } else if (piece_size > 0) {
            answer.append(piece, static_cast<size_t>(piece_size));
        }

        batch = llama_batch_get_one(const_cast<llama_token *>(&token), 1);
        if (llama_decode(g_context, batch) != 0) break;
    }

    llama_sampler_free(sampler);
    while (!answer.empty() && (answer.back() == '\n' || answer.back() == ' ')) answer.pop_back();
    return env->NewStringUTF(answer.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_mykolzyai_studio_CenterionLocalEngine_nativeRelease(
        JNIEnv * /* env */, jobject /* thiz */) {
    std::lock_guard<std::mutex> lock(g_mutex);
    release_model_locked();
}
