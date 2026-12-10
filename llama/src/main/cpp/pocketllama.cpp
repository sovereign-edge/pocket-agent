// JNI bridge between dev.pocketagent.llama.LlamaEngine and llama.cpp.
//
// One Engine owns a model, a context and the chat templates. Each generate() call renders the conversation with the
// model's own chat template (including OpenAI-style tools), reuses whatever prefix of the prompt is already in the
// KV cache, samples with the template's tool-call grammar, and returns the reply parsed into content, reasoning and
// tool calls. Deltas stream to Kotlin as the partial parse grows.

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "chat.h"
#include "common.h"
#include "ggml-backend.h"
#include "llama.h"
#include "sampling.h"

#define TAG "pocketllama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct Engine {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    common_chat_templates_ptr templates;
    int n_batch = 512;
    std::atomic<bool> cancel{false};

    // Tokens currently held in the KV cache for sequence 0.
    std::vector<llama_token> cached;

    // Recurrent and hybrid models (e.g. Qwen3.5) can't rewind their memory to an arbitrary position, so after each
    // prompt the full sequence state is snapshotted and restored when the next prompt shares that prefix.
    bool needs_checkpoints = false;
    std::vector<uint8_t> checkpoint;
    std::vector<llama_token> checkpoint_tokens;
};

// ---- JNI string helpers (real UTF-8, not JNI's "modified UTF-8", so emoji survive) ---------------------------------

std::string to_std(JNIEnv * env, jstring value) {
    if (value == nullptr) return {};
    jclass string_class = env->GetObjectClass(value);
    jmethodID get_bytes = env->GetMethodID(string_class, "getBytes", "(Ljava/lang/String;)[B");
    jstring charset = env->NewStringUTF("UTF-8");
    auto bytes = (jbyteArray) env->CallObjectMethod(value, get_bytes, charset);
    jsize length = env->GetArrayLength(bytes);
    std::string out((size_t) length, '\0');
    env->GetByteArrayRegion(bytes, 0, length, (jbyte *) out.data());
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(string_class);
    return out;
}

jstring to_jstring(JNIEnv * env, const std::string & value) {
    jbyteArray bytes = env->NewByteArray((jsize) value.size());
    env->SetByteArrayRegion(bytes, 0, (jsize) value.size(), (const jbyte *) value.data());
    jclass string_class = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(string_class, "<init>", "([BLjava/lang/String;)V");
    jstring charset = env->NewStringUTF("UTF-8");
    auto out = (jstring) env->NewObject(string_class, ctor, bytes, charset);
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(string_class);
    return out;
}

void throw_java(JNIEnv * env, const char * class_name, const std::string & message) {
    jclass cls = env->FindClass(class_name);
    if (cls != nullptr) env->ThrowNew(cls, message.c_str());
}

/** Length of the longest prefix of [s] that doesn't end in the middle of a UTF-8 sequence. */
size_t utf8_complete_length(const std::string & s) {
    const size_t n = s.size();
    for (size_t back = 1; back <= 4 && back <= n; back++) {
        auto c = (unsigned char) s[n - back];
        if ((c & 0xC0) == 0x80) continue; // continuation byte
        size_t need = c < 0x80 ? 1 : (c >> 5) == 0x6 ? 2 : (c >> 4) == 0xE ? 3 : (c >> 3) == 0x1E ? 4 : 1;
        return back >= need ? n : n - back;
    }
    return n;
}

bool ends_with(const std::string & text, const std::string & suffix) {
    return text.size() >= suffix.size() && text.compare(text.size() - suffix.size(), suffix.size(), suffix) == 0;
}

void log_callback(ggml_log_level level, const char * text, void *) {
    int priority = level >= GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : level >= GGML_LOG_LEVEL_WARN ? ANDROID_LOG_WARN : ANDROID_LOG_DEBUG;
    __android_log_print(priority, TAG, "%s", text);
}

// ---- KV cache reuse --------------------------------------------------------------------------------------------------

/** Makes the cache hold a prefix of [tokens] and returns how many tokens are already in it. */
size_t prepare_cache(Engine * e, const std::vector<llama_token> & tokens) {
    llama_memory_t mem = llama_get_memory(e->ctx);
    size_t common = 0;
    while (common < e->cached.size() && common < tokens.size() && e->cached[common] == tokens[common]) common++;
    // At least one token must be decoded to get fresh logits for the next token.
    if (common == tokens.size() && common > 0) common--;

    if (common == e->cached.size()) return common;

    if (!e->needs_checkpoints && llama_memory_seq_rm(mem, 0, (llama_pos) common, -1)) {
        e->cached.resize(common);
        return common;
    }

    const size_t saved = e->checkpoint_tokens.size();
    if (!e->checkpoint.empty() && saved <= common && saved < tokens.size() &&
        std::equal(e->checkpoint_tokens.begin(), e->checkpoint_tokens.end(), tokens.begin())) {
        llama_memory_clear(mem, true);
        if (llama_state_seq_set_data(e->ctx, e->checkpoint.data(), e->checkpoint.size(), 0) > 0) {
            e->cached = e->checkpoint_tokens;
            return saved;
        }
    }

    llama_memory_clear(mem, true);
    e->cached.clear();
    return 0;
}

void save_checkpoint(Engine * e) {
    if (!e->needs_checkpoints) return;
    const size_t size = llama_state_seq_get_size(e->ctx, 0);
    e->checkpoint.resize(size);
    if (llama_state_seq_get_data(e->ctx, e->checkpoint.data(), size, 0) == size) {
        e->checkpoint_tokens = e->cached;
    } else {
        e->checkpoint.clear();
        e->checkpoint_tokens.clear();
    }
}

// ---- Streaming deltas ------------------------------------------------------------------------------------------------

struct DeltaSink {
    JNIEnv * env;
    jobject listener;
    jmethodID on_delta;
    std::string sent_content;
    std::string sent_reasoning;

    static std::string tail(const std::string & full, std::string & sent) {
        if (full.size() <= sent.size() || full.compare(0, sent.size(), sent) != 0) return {};
        std::string next = full.substr(0, utf8_complete_length(full));
        if (next.size() <= sent.size()) return {};
        std::string delta = next.substr(sent.size());
        sent = next;
        return delta;
    }

    /** Returns false if the Java listener threw. */
    bool push(const common_chat_msg & msg) {
        std::string content = tail(msg.content, sent_content);
        std::string reasoning = tail(msg.reasoning_content, sent_reasoning);
        if (content.empty() && reasoning.empty()) return true;
        jstring jcontent = to_jstring(env, content);
        jstring jreasoning = to_jstring(env, reasoning);
        env->CallVoidMethod(listener, on_delta, jcontent, jreasoning);
        env->DeleteLocalRef(jcontent);
        env->DeleteLocalRef(jreasoning);
        return !env->ExceptionCheck();
    }
};

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_dev_pocketagent_llama_LlamaEngine_nativeInitBackends(JNIEnv * env, jclass, jstring native_library_dir) {
    llama_log_set(log_callback, nullptr);
    const std::string dir = to_std(env, native_library_dir);
    ggml_backend_load_all_from_path(dir.c_str());
    llama_backend_init();
    LOGI("backends loaded from %s", dir.c_str());
}

JNIEXPORT jlong JNICALL
Java_dev_pocketagent_llama_LlamaEngine_nativeLoad(JNIEnv * env, jclass, jstring model_path, jint context_tokens, jint threads, jint batch_tokens) {
    const std::string path = to_std(env, model_path);

    llama_model_params model_params = llama_model_default_params();
    model_params.load_mode = LLAMA_LOAD_MODE_MMAP;
    llama_model * model = llama_model_load_from_file(path.c_str(), model_params);
    if (model == nullptr) {
        LOGE("failed to load model %s", path.c_str());
        return 0;
    }

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = (uint32_t) context_tokens;
    ctx_params.n_batch = (uint32_t) batch_tokens;
    ctx_params.n_ubatch = (uint32_t) batch_tokens;
    ctx_params.n_seq_max = 1;
    ctx_params.n_threads = threads;
    ctx_params.n_threads_batch = threads;
    llama_context * ctx = llama_init_from_model(model, ctx_params);
    if (ctx == nullptr) {
        LOGE("failed to create context (n_ctx=%d)", context_tokens);
        llama_model_free(model);
        return 0;
    }

    auto * engine = new Engine();
    engine->model = model;
    engine->ctx = ctx;
    engine->n_batch = batch_tokens;
    engine->templates = common_chat_templates_init(model, "");
    engine->needs_checkpoints = llama_model_is_recurrent(model) || llama_model_is_hybrid(model);
    LOGI("model loaded: n_ctx=%d threads=%d checkpoints=%d", context_tokens, threads, engine->needs_checkpoints ? 1 : 0);
    return (jlong) engine;
}

JNIEXPORT jstring JNICALL
Java_dev_pocketagent_llama_LlamaEngine_nativeGenerate(JNIEnv * env, jobject, jlong handle, jstring messages_json,
                                                      jstring tools_json, jstring options_json, jobject listener) {
    auto * e = (Engine *) handle;
    // The cancel flag is cleared by nativeResetCancel before the turn is active, not here: a cancel that arrives
    // between the Kotlin side entering generate() and this line belongs to this turn.

    try {
        const common_json messages = common_json::parse(to_std(env, messages_json));
        const common_json tools = common_json::parse(to_std(env, tools_json));
        const common_json options = common_json::parse(to_std(env, options_json));
        const int max_tokens = options.value("max_tokens", 2048);
        const bool thinking = options.value("enable_thinking", false);

        common_chat_templates_inputs inputs;
        inputs.messages = common_chat_msgs_parse_oaicompat(messages);
        inputs.tools = common_chat_tools_parse_oaicompat(tools);
        inputs.tool_choice = COMMON_CHAT_TOOL_CHOICE_AUTO;
        inputs.parallel_tool_calls = false;
        inputs.enable_thinking = thinking;
        inputs.reasoning_format = COMMON_REASONING_FORMAT_AUTO;
        inputs.add_generation_prompt = true;
        inputs.use_jinja = true;
        const common_chat_params chat = common_chat_templates_apply(e->templates.get(), inputs);

        const llama_vocab * vocab = llama_model_get_vocab(e->model);
        const std::vector<llama_token> prompt = common_tokenize(vocab, chat.prompt, true, true);
        const int n_ctx = (int) llama_n_ctx(e->ctx);
        if ((int) prompt.size() >= n_ctx - 64) {
            throw_java(env, "java/lang/IllegalStateException",
                       "This chat is too long for the on-device model (" + std::to_string(prompt.size()) + " of " +
                       std::to_string(n_ctx) + " tokens). Start a new chat.");
            return nullptr;
        }

        // Sampling, constrained by the template's tool-call grammar the same way llama-server does it.
        common_params_sampling sampling;
        sampling.temp = options.value("temperature", 0.7f);
        sampling.top_p = options.value("top_p", 0.9f);
        sampling.top_k = options.value("top_k", 40);
        sampling.min_p = options.value("min_p", 0.0f);
        sampling.penalty_present = options.value("presence_penalty", 0.0f);
        sampling.generation_prompt = chat.generation_prompt;
        if (!chat.grammar.empty()) {
            sampling.grammar = common_grammar(COMMON_GRAMMAR_TYPE_TOOL_CALLS, chat.grammar);
            sampling.grammar_lazy = chat.grammar_lazy;
            for (const auto & preserved : chat.preserved_tokens) {
                const auto ids = common_tokenize(vocab, preserved, false, true);
                if (ids.size() == 1) sampling.preserved_tokens.insert(ids[0]);
            }
            for (const auto & trigger : chat.grammar_triggers) {
                if (trigger.type == COMMON_GRAMMAR_TRIGGER_TYPE_WORD) {
                    const auto ids = common_tokenize(vocab, trigger.value, false, true);
                    if (ids.size() == 1) {
                        sampling.grammar_triggers.push_back({COMMON_GRAMMAR_TRIGGER_TYPE_TOKEN, trigger.value, ids[0]});
                        sampling.preserved_tokens.insert(ids[0]);
                        continue;
                    }
                }
                sampling.grammar_triggers.push_back(trigger);
            }
        }
        std::unique_ptr<common_sampler, void (*)(common_sampler *)> sampler(common_sampler_init(e->model, sampling), common_sampler_free);
        if (!sampler) {
            throw_java(env, "java/lang/IllegalStateException", "Couldn't set up sampling for this model's tool format.");
            return nullptr;
        }

        common_chat_parser_params parser_params(chat);
        parser_params.reasoning_format = COMMON_REASONING_FORMAT_AUTO;
        if (!chat.parser.empty()) parser_params.parser.load(chat.parser);

        // Prefill only the part of the prompt that isn't cached yet.
        const size_t reused = prepare_cache(e, prompt);
        for (size_t i = reused; i < prompt.size(); i += (size_t) e->n_batch) {
            if (e->cancel) break;
            const int n = (int) std::min((size_t) e->n_batch, prompt.size() - i);
            std::vector<llama_token> chunk(prompt.begin() + (long) i, prompt.begin() + (long) i + n);
            if (llama_decode(e->ctx, llama_batch_get_one(chunk.data(), n)) != 0) {
                llama_memory_clear(llama_get_memory(e->ctx), true);
                e->cached.clear();
                throw_java(env, "java/lang/IllegalStateException", "The model failed while reading the prompt.");
                return nullptr;
            }
            e->cached.insert(e->cached.end(), chunk.begin(), chunk.end());
        }
        if (!e->cancel) save_checkpoint(e);

        jclass listener_class = env->GetObjectClass(listener);
        DeltaSink sink{env, listener, env->GetMethodID(listener_class, "onDelta", "(Ljava/lang/String;Ljava/lang/String;)V")};
        env->DeleteLocalRef(listener_class);

        std::string generated;
        std::string finish = "length";
        int n_generated = 0;
        const int budget = std::min(max_tokens, n_ctx - (int) e->cached.size() - 1);
        while (!e->cancel && n_generated < budget) {
            llama_token token = common_sampler_sample(sampler.get(), e->ctx, -1);
            common_sampler_accept(sampler.get(), token, true);
            if (llama_vocab_is_eog(vocab, token)) {
                finish = "stop";
                break;
            }
            generated += common_token_to_piece(e->ctx, token, true);
            if (llama_decode(e->ctx, llama_batch_get_one(&token, 1)) != 0) {
                finish = "error";
                break;
            }
            e->cached.push_back(token);
            n_generated++;

            bool stopped = false;
            for (const auto & stop : chat.additional_stops) {
                if (!stop.empty() && ends_with(generated, stop)) {
                    generated.erase(generated.size() - stop.size());
                    stopped = true;
                    break;
                }
            }
            if (stopped) {
                finish = "stop";
                break;
            }

            if (n_generated % 3 == 0) {
                try {
                    if (!sink.push(common_chat_parse(generated, true, parser_params))) {
                        e->cancel = true;
                    }
                } catch (const std::exception &) {
                    // Partial output that doesn't parse yet; the final parse below decides.
                }
            }
        }
        if (e->cancel) finish = "cancelled";
        if (env->ExceptionCheck()) return nullptr;

        common_chat_msg message;
        try {
            message = common_chat_parse(generated, false, parser_params);
        } catch (const std::exception & ex) {
            LOGE("final parse failed: %s", ex.what());
            message.content = generated;
        }
        sink.push(message);
        if (env->ExceptionCheck()) return nullptr;

        common_json calls = common_json::array();
        for (size_t i = 0; i < message.tool_calls.size(); i++) {
            const auto & call = message.tool_calls[i];
            calls.push_back({
                {"id", call.id.empty() ? "call_" + std::to_string(i) : call.id},
                {"name", call.name},
                {"arguments", call.arguments.empty() ? "{}" : call.arguments},
            });
        }
        common_json result = {
            {"content", message.content},
            {"reasoning_content", message.reasoning_content},
            {"tool_calls", calls},
            {"finish_reason", !message.tool_calls.empty() && finish != "cancelled" ? std::string("tool_calls") : finish},
            {"prompt_tokens", prompt.size()},
            {"reused_tokens", reused},
            {"generated_tokens", n_generated},
        };
        LOGI("turn: prompt=%zu reused=%zu generated=%d finish=%s", prompt.size(), reused, n_generated, finish.c_str());
        return to_jstring(env, result.dump());
    } catch (const std::exception & ex) {
        LOGE("generate failed: %s", ex.what());
        if (!env->ExceptionCheck()) throw_java(env, "java/lang/IllegalStateException", std::string("On-device model error: ") + ex.what());
        return nullptr;
    }
}

JNIEXPORT void JNICALL
Java_dev_pocketagent_llama_LlamaEngine_nativeCancel(JNIEnv *, jobject, jlong handle) {
    ((Engine *) handle)->cancel = true;
}

JNIEXPORT void JNICALL
Java_dev_pocketagent_llama_LlamaEngine_nativeResetCancel(JNIEnv *, jobject, jlong handle) {
    ((Engine *) handle)->cancel = false;
}

JNIEXPORT void JNICALL
Java_dev_pocketagent_llama_LlamaEngine_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto * e = (Engine *) handle;
    e->templates.reset();
    if (e->ctx != nullptr) llama_free(e->ctx);
    if (e->model != nullptr) llama_model_free(e->model);
    delete e;
}

} // extern "C"
