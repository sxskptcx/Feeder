#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <dlfcn.h>
#include <mutex>
#include <string>
#include <vector>

#include <android/log.h>

#include "ggml-backend.h"
#include "llama.h"

#define TAG "FeederNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct Session {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    std::atomic<bool> cancel{false};
};

std::once_flag g_backend_once;

bool abort_callback(void *data) {
    auto *session = static_cast<Session *>(data);
    return session != nullptr && session->cancel.load();
}

std::string to_utf8(JNIEnv *env, jstring value) {
    if (value == nullptr) return {};
    const jsize length = env->GetStringLength(value);
    const jchar *chars = env->GetStringChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string out;
    out.reserve(static_cast<size_t>(length) * 3);
    for (jsize i = 0; i < length; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < length) {
            const uint32_t low = chars[i + 1];
            if (low >= 0xDC00 && low <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (low - 0xDC00);
                ++i;
            }
        }
        if (cp < 0x80) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }
    env->ReleaseStringChars(value, chars);
    return out;
}

jstring from_utf8(JNIEnv *env, const std::string &text) {
    std::vector<jchar> out;
    out.reserve(text.size());
    size_t i = 0;
    while (i < text.size()) {
        const unsigned char c = static_cast<unsigned char>(text[i]);
        uint32_t cp = 0;
        int extra = 0;
        if (c < 0x80) {
            cp = c;
        } else if ((c & 0xE0) == 0xC0) {
            cp = c & 0x1F;
            extra = 1;
        } else if ((c & 0xF0) == 0xE0) {
            cp = c & 0x0F;
            extra = 2;
        } else if ((c & 0xF8) == 0xF0) {
            cp = c & 0x07;
            extra = 3;
        } else {
            cp = 0xFFFD;
        }
        ++i;
        for (int k = 0; k < extra && i < text.size(); ++k, ++i) {
            cp = (cp << 6) | (static_cast<unsigned char>(text[i]) & 0x3F);
        }
        if (cp >= 0x10000) {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        } else {
            out.push_back(static_cast<jchar>(cp));
        }
    }
    return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

std::string native_lib_dir() {
    Dl_info info{};
    if (dladdr(reinterpret_cast<void *>(&abort_callback), &info) != 0 &&
        info.dli_fname != nullptr) {
        const std::string path(info.dli_fname);
        const auto slash = path.find_last_of('/');
        if (slash != std::string::npos) return path.substr(0, slash);
    }
    return {};
}

void configure_backend_env(const std::string &backend) {
    if (backend.rfind("htp", 0) != 0) return;
    // Retail Android devices allow only one Hexagon virtual session per app.
    // Requesting 1 device for htp1 avoids reserving an unusable second HTP
    // slot while keeping htp2 available for CLI/dev testing.
    const char *device_count = (backend == "htp2") ? "2" : "1";
    setenv("GGML_HEXAGON_DEVICES", device_count, 1);
    // The FastRPC driver loads libggml-htp-vNN.so from ADSP_LIBRARY_PATH.
    // NativeLlama.prepareHexagon() points it at the extracted assets; the
    // native library dir is only a fallback for the adb/CLI setup.
    if (getenv("ADSP_LIBRARY_PATH") == nullptr) {
        const std::string dir = native_lib_dir();
        if (!dir.empty()) setenv("ADSP_LIBRARY_PATH", dir.c_str(), 1);
    }
    LOGI("Hexagon env: devices=%s adsp=%s", device_count, getenv("ADSP_LIBRARY_PATH"));
}

void throw_java_exception(JNIEnv *env, const char *message) {
    if (env == nullptr || env->ExceptionCheck()) return;
    jclass ex_class = env->FindClass("java/lang/IllegalStateException");
    if (ex_class != nullptr) {
        env->ThrowNew(ex_class, message != nullptr ? message : "Native llama.cpp error");
        env->DeleteLocalRef(ex_class);
    }
}

struct SamplerGuard {
    llama_sampler *ptr = nullptr;
    ~SamplerGuard() {
        if (ptr != nullptr) {
            try {
                llama_sampler_free(ptr);
            } catch (...) {
            }
        }
    }
};

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_feeder_ai_NativeLlama_nativeInit(
    JNIEnv *env, jobject, jstring jmodel_path, jstring jbackend,
    jint context_tokens, jint threads) {
    const std::string model_path = to_utf8(env, jmodel_path);
    const std::string backend = to_utf8(env, jbackend);
    configure_backend_env(backend);
    std::call_once(g_backend_once, [] { llama_backend_init(); });

    auto *session = new Session();
    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = backend == "cpu" ? 0 : 99;
    model_params.use_extra_bufts = true;

    std::vector<ggml_backend_dev_t> devices;
    if (backend == "gpu") {
        if (auto *dev = ggml_backend_dev_by_name("GPUOpenCL")) devices.push_back(dev);
    } else if (backend == "htp1" || backend == "htp2") {
        if (auto *dev = ggml_backend_dev_by_name("HTP0")) devices.push_back(dev);
        if (backend == "htp2") {
            if (auto *dev = ggml_backend_dev_by_name("HTP1")) devices.push_back(dev);
        }
    }
    if (!devices.empty()) {
        devices.push_back(nullptr);
        model_params.devices = devices.data();
    } else if (backend != "cpu") {
        LOGE("Requested backend %s not found; falling back to llama.cpp defaults",
             backend.c_str());
    }

    try {
        session->model = llama_model_load_from_file(model_path.c_str(), model_params);
    } catch (const std::exception &error) {
        LOGE("Model load threw: %s", error.what());
        session->model = nullptr;
    } catch (...) {
        LOGE("Model load threw unknown native exception");
        session->model = nullptr;
    }
    if (session->model == nullptr) {
        LOGE("Could not load model %s", model_path.c_str());
        delete session;
        return 0;
    }
    session->vocab = llama_model_get_vocab(session->model);

    const bool is_htp = backend.rfind("htp", 0) == 0;
    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = static_cast<uint32_t>(std::max(512, context_tokens));
    // Smaller batch/ubatch on Hexagon NPU keeps the FastRPC compute buffer
    // well inside the single-session ~3.5 GB VA ceiling.
    ctx_params.n_batch = is_htp ? 256 : 512;
    ctx_params.n_ubatch = is_htp ? 128 : 256;
    ctx_params.n_threads = threads;
    ctx_params.n_threads_batch = threads;
    ctx_params.abort_callback = abort_callback;
    ctx_params.abort_callback_data = session;
    try {
        session->ctx = llama_init_from_model(session->model, ctx_params);
    } catch (const std::exception &error) {
        LOGE("Context init threw: %s", error.what());
        session->ctx = nullptr;
    } catch (...) {
        LOGE("Context init threw unknown native exception");
        session->ctx = nullptr;
    }
    if (session->ctx == nullptr) {
        LOGE("Could not create context");
        try {
            llama_model_free(session->model);
        } catch (...) {
        }
        delete session;
        return 0;
    }
    LOGI("Loaded %s on %s (%d ctx, %d batch, %d threads)",
         model_path.c_str(), backend.c_str(), context_tokens, ctx_params.n_batch, threads);
    return reinterpret_cast<jlong>(session);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_feeder_ai_NativeLlama_nativeGenerate(
    JNIEnv *env, jobject, jlong handle, jstring jprompt, jint max_tokens,
    jfloat temperature, jfloat top_p, jint top_k, jfloat repeat_penalty) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr || session->ctx == nullptr) return from_utf8(env, "");
    session->cancel.store(false);
    const std::string prompt = to_utf8(env, jprompt);

    try {
        llama_memory_clear(llama_get_memory(session->ctx), true);

        int32_t count = llama_tokenize(
            session->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
            nullptr, 0, false, true);
        if (count < 0) count = -count;
        std::vector<llama_token> tokens(count);
        if (count > 0 &&
            llama_tokenize(session->vocab, prompt.c_str(),
                           static_cast<int32_t>(prompt.size()),
                           tokens.data(), count, false, true) < 0) {
            return from_utf8(env, "");
        }

        const int32_t max_prompt = static_cast<int32_t>(llama_n_ctx(session->ctx)) - 16;
        if (max_prompt > 0 && count > max_prompt) {
            LOGI("Truncating prompt from %d to %d tokens to fit context", count, max_prompt);
            count = max_prompt;
        }

        const int32_t batch = std::max<int32_t>(1, static_cast<int32_t>(llama_n_batch(session->ctx)));
        for (int32_t i = 0; i < count; i += batch) {
            if (session->cancel.load()) return from_utf8(env, "");
            const int32_t chunk = std::min(batch, count - i);
            if (llama_decode(session->ctx,
                             llama_batch_get_one(tokens.data() + i, chunk)) != 0) {
                return from_utf8(env, "");
            }
        }

        SamplerGuard sampler_guard;
        sampler_guard.ptr = llama_sampler_chain_init(llama_sampler_chain_default_params());
        llama_sampler *sampler = sampler_guard.ptr;
        if (repeat_penalty > 0.0f && repeat_penalty != 1.0f) {
            llama_sampler_chain_add(
                sampler,
                llama_sampler_init_penalties(
                    llama_vocab_n_tokens(session->vocab), 64, repeat_penalty, 0.0f, 0.0f));
        }
        if (temperature <= 0.0f) {
            llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
        } else {
            llama_sampler_chain_add(sampler, llama_sampler_init_top_k(top_k));
            llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p, 1));
            llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
            llama_sampler_chain_add(
                sampler,
                llama_sampler_init_dist(static_cast<uint32_t>(std::time(nullptr))));
        }

        std::string out;
        std::vector<char> piece(512);
        for (int32_t i = 0; i < max_tokens && !session->cancel.load(); ++i) {
            llama_token id = llama_sampler_sample(sampler, session->ctx, -1);
            llama_sampler_accept(sampler, id);
            if (llama_vocab_is_eog(session->vocab, id)) break;
            int32_t length = llama_token_to_piece(
                session->vocab, id, piece.data(), static_cast<int32_t>(piece.size()), 0, true);
            if (length < 0) {
                piece.resize(-length);
                length = llama_token_to_piece(
                    session->vocab, id, piece.data(), static_cast<int32_t>(piece.size()), 0, true);
            }
            if (length > 0) out.append(piece.data(), length);
            if (llama_decode(session->ctx, llama_batch_get_one(&id, 1)) != 0) break;
        }
        return from_utf8(env, out);
    } catch (const std::exception &error) {
        // Never allow C++ exceptions (e.g. ggml-hex: fastrpc_mmap failed) to
        // cross the JNI boundary and trigger std::terminate / SIGABRT.
        LOGE("nativeGenerate threw: %s", error.what());
        throw_java_exception(env, error.what());
        return nullptr;
    } catch (...) {
        LOGE("nativeGenerate threw unknown native exception");
        throw_java_exception(env, "Unknown native error during generation");
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_feeder_ai_NativeLlama_nativeCancel(JNIEnv *, jobject, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session != nullptr) session->cancel.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_feeder_ai_NativeLlama_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return;
    try {
        if (session->ctx != nullptr) llama_free(session->ctx);
    } catch (const std::exception &error) {
        LOGE("llama_free threw: %s", error.what());
    } catch (...) {
    }
    try {
        if (session->model != nullptr) llama_model_free(session->model);
    } catch (const std::exception &error) {
        LOGE("llama_model_free threw: %s", error.what());
    } catch (...) {
    }
    delete session;
}
