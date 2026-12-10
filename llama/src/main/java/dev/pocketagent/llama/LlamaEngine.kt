package dev.pocketagent.llama

import android.content.Context
import org.json.JSONObject

/**
 * A llama.cpp model loaded on the phone's CPU. Prompts are rendered with the model's own chat template (including
 * OpenAI-style tools), output is constrained with the template's tool-call grammar, and replies come back parsed into
 * content, reasoning and tool calls.
 *
 * One engine holds one model and one conversation cache. [generate] blocks, so call it from a dedicated thread;
 * [cancel] may be called from any thread to stop a generation early.
 */
class LlamaEngine private constructor(private var handle: Long) : AutoCloseable {

    fun interface Listener {
        /** Called from the generating thread as the parsed reply grows. Either string may be empty. */
        fun onDelta(contentDelta: String, reasoningDelta: String)
    }

    data class LoadOptions(
        val contextTokens: Int = 8192,
        val threads: Int = defaultThreads(),
        val batchTokens: Int = 512,
    )

    data class GenerateOptions(
        val maxTokens: Int,
        val enableThinking: Boolean,
        val temperature: Float,
        val topP: Float,
        val topK: Int,
        val minP: Float,
        val presencePenalty: Float,
    ) {
        internal fun toJson(): String = JSONObject()
            .put("max_tokens", maxTokens)
            .put("enable_thinking", enableThinking)
            .put("temperature", temperature.toDouble())
            .put("top_p", topP.toDouble())
            .put("top_k", topK)
            .put("min_p", minP.toDouble())
            .put("presence_penalty", presencePenalty.toDouble())
            .toString()
    }

    private val lifecycleLock = Any()

    // Both, and handle, are guarded by lifecycleLock.
    private var generatingThread: Thread? = null
    private var closing = false

    /**
     * Runs one model turn. [messagesJson] and [toolsJson] use the OpenAI Chat Completions shape. Returns JSON:
     * `{"content", "reasoning_content", "tool_calls": [{"id","name","arguments"}], "finish_reason",
     * "prompt_tokens", "reused_tokens", "generated_tokens"}`.
     */
    @Synchronized
    fun generate(messagesJson: String, toolsJson: String, options: GenerateOptions, listener: Listener): String {
        val active = synchronized(lifecycleLock) {
            check(handle != 0L && !closing) { "The model was unloaded." }
            // A new turn starts uncancelled. Cleared here, under the lock cancel() and close() take, so a
            // request that arrives once the turn is active is never wiped out.
            nativeResetCancel(handle)
            generatingThread = Thread.currentThread()
            handle
        }
        try {
            return nativeGenerate(active, messagesJson, toolsJson, options.toJson(), listener)
        } finally {
            synchronized(lifecycleLock) {
                generatingThread = null
                if (closing) free()
            }
        }
    }

    fun cancel() = synchronized(lifecycleLock) {
        if (handle != 0L) nativeCancel(handle)
    }

    /**
     * Frees the model and its cache, stopping any generation in progress first. From another thread it returns once
     * the generation has ended; from a [Listener] callback it returns at once and the model is freed when that
     * generation returns, since native code is still using it.
     */
    override fun close() {
        synchronized(lifecycleLock) {
            if (handle == 0L) return
            closing = true
            nativeCancel(handle)
            if (generatingThread === Thread.currentThread()) return
        }
        synchronized(this) {
            synchronized(lifecycleLock) { free() }
        }
    }

    private fun free() {
        if (handle != 0L) {
            nativeFree(handle)
            handle = 0L
        }
    }

    private external fun nativeGenerate(handle: Long, messagesJson: String, toolsJson: String, optionsJson: String, listener: Listener): String
    private external fun nativeCancel(handle: Long)
    private external fun nativeResetCancel(handle: Long)
    private external fun nativeFree(handle: Long)

    companion object {
        @Volatile
        private var backendsLoaded = false

        /** Loads [modelPath] (a GGUF file in app storage). Slow: call off the main thread. */
        fun load(context: Context, modelPath: String, options: LoadOptions = LoadOptions()): LlamaEngine {
            System.loadLibrary("pocketllama")
            synchronized(this) {
                if (!backendsLoaded) {
                    // ggml picks the best CPU variant (e.g. Armv9 with SVE2) from the extracted native libraries.
                    nativeInitBackends(context.applicationInfo.nativeLibraryDir)
                    backendsLoaded = true
                }
            }
            val handle = nativeLoad(modelPath, options.contextTokens, options.threads, options.batchTokens)
            check(handle != 0L) { "Could not load the model at $modelPath. It may be damaged or too large for this phone." }
            return LlamaEngine(handle)
        }

        /** Leaves the two smallest efficiency cores free on big.LITTLE phones like the Pixel 10. */
        fun defaultThreads(): Int = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)

        @JvmStatic
        private external fun nativeInitBackends(nativeLibraryDir: String)

        @JvmStatic
        private external fun nativeLoad(modelPath: String, contextTokens: Int, threads: Int, batchTokens: Int): Long
    }
}
