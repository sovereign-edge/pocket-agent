package dev.pocketagent.free

/** License families, so users can ask for plain open-source licenses only. */
enum class LicenseKind(val label: String, val osiApproved: Boolean) {
    APACHE_2("Apache-2.0", true),
    MIT("MIT", true),
    CONDITIONAL("Open weights with conditions", false),
}

/** How big a machine the model needs when self-hosted at 4-bit. */
enum class SizeClass { PHONE, LAPTOP, WORKSTATION, SERVER, DATACENTER }

/** A GGUF file on Hugging Face, pinned by size and SHA-256 (the file's LFS object id). */
data class GgufFile(val repo: String, val file: String, val sizeBytes: Long, val sha256: String) {
    val url: String get() = "https://huggingface.co/$repo/resolve/main/$file"
    fun toModelFile() = ModelFile(url, file, sizeBytes, sha256)
}

/** The model maker's recommended sampling for agent use. */
data class SamplingDefaults(
    val temperature: Float,
    val topP: Float,
    val topK: Int,
    val minP: Float = 0f,
    val presencePenalty: Float = 0f,
    /** Whether to let the model think before answering on-device. Off where it's slow or breaks tool calls. */
    val thinking: Boolean = false,
)

/**
 * A free, open-weight model Pocket Agent can use.
 *
 * [toolScore] and [speedScore] are 0–100 ranking heuristics, not benchmark results. They come from published agentic
 * scores where they exist (tau2-bench, BFCL, Terminal-Bench, Toolathlon; see [benchmarkNote]) and from active
 * parameter counts for speed. They are only used to order recommendations.
 */
data class CatalogModel(
    val key: String,
    val displayName: String,
    val maker: String,
    val params: String,
    val license: LicenseKind,
    val licenseName: String,
    val sizeClass: SizeClass,
    val toolScore: Int,
    val speedScore: Int,
    /** Memory needed to self-host at Q4 with a working context, in GB. */
    val serverMemoryGb: Int,
    /** Phone RAM needed to run on-device, or null if it can't run on a phone. */
    val phoneRamGb: Int? = null,
    /** The file the on-device engine downloads, or null if not offered on-device. */
    val phoneGguf: GgufFile? = null,
    val sampling: SamplingDefaults? = null,
    /** `ollama pull` tag for running it on your own server, if Ollama has it. */
    val ollamaTag: String? = null,
    /** Hugging Face GGUF repo for LM Studio or llama-server when Ollama doesn't carry it locally. */
    val serverGgufRepo: String? = null,
    /** Model ID on the free Gemini API (OpenAI-compatible endpoint), if served there. */
    val geminiModelId: String? = null,
    /** Model ID on DeepSeek's paid API, if served there. */
    val deepSeekModelId: String? = null,
    val benchmarkNote: String,
    val note: String? = null,
) {
    val phoneDownloadGb: Double? get() = phoneGguf?.let { it.sizeBytes / 1_000_000_000.0 }

    /** How to run this model on a server the user controls. */
    val serverSetupHint: String
        get() = when {
            ollamaTag != null -> "Install with: ollama pull $ollamaTag"
            serverGgufRepo != null -> "Not available in Ollama locally; load $serverGgufRepo in LM Studio or llama.cpp's llama-server."
            else -> "Needs a multi-GPU inference server such as vLLM or SGLang."
        }
}

object ModelCatalog {
    private val QWEN_SAMPLING = SamplingDefaults(temperature = 0.7f, topP = 0.8f, topK = 20, presencePenalty = 1.5f)
    private val GEMMA_SAMPLING = SamplingDefaults(temperature = 1.0f, topP = 0.95f, topK = 64)

    val all: List<CatalogModel> = listOf(
        // ---- Fits on a 16 GB phone -------------------------------------------------------------------------------
        CatalogModel(
            key = "qwen3.5-4b", displayName = "Qwen3.5 4B", maker = "Alibaba Qwen", params = "4B",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.PHONE,
            toolScore = 48, speedScore = 60, serverMemoryGb = 6, phoneRamGb = 6,
            phoneGguf = GgufFile("unsloth/Qwen3.5-4B-GGUF", "Qwen3.5-4B-Q4_0.gguf", 2_583_221_408, "298fcb5fe7a77ccc79745ae24751560c5ac56874caff4bb39b1f2055bd72b8bb"),
            sampling = QWEN_SAMPLING, ollamaTag = "qwen3.5:4b",
            benchmarkNote = "tau2-bench 79.9, BFCL-V4 50.3 (Qwen model card)",
        ),
        CatalogModel(
            key = "qwen3.5-9b", displayName = "Qwen3.5 9B", maker = "Alibaba Qwen", params = "9B",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.PHONE,
            toolScore = 58, speedScore = 30, serverMemoryGb = 10, phoneRamGb = 12,
            phoneGguf = GgufFile("unsloth/Qwen3.5-9B-GGUF", "Qwen3.5-9B-Q4_0.gguf", 5_379_417_312, "17670346b4260ddcb0173965145155885024f3c9a4a24389a3370751edbcde24"),
            // Thinking stays off: with it on, the 9B sometimes writes tool calls inside its reasoning (llama.cpp #20837).
            sampling = QWEN_SAMPLING, ollamaTag = "qwen3.5:9b",
            benchmarkNote = "tau2-bench 79.1, BFCL-V4 66.1 (Qwen model card)",
            note = "The strongest tool caller that fits on a phone.",
        ),
        CatalogModel(
            key = "gemma-4-e2b", displayName = "Gemma 4 E2B", maker = "Google", params = "~2B effective",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.PHONE,
            toolScore = 25, speedScore = 90, serverMemoryGb = 4, phoneRamGb = 6,
            phoneGguf = GgufFile("google/gemma-4-E2B-it-qat-q4_0-gguf", "gemma-4-E2B_q4_0-it.gguf", 3_349_516_256, "fa401b55b07ee70a54c6dae3903c783a6e65064312529ea57175cb5f8dec6634"),
            sampling = GEMMA_SAMPLING, ollamaTag = "gemma4:e2b",
            benchmarkNote = "No agentic benchmark published; native function-call tokens",
            note = "Fastest option; best for short, simple commands.",
        ),
        CatalogModel(
            key = "gemma-4-e4b", displayName = "Gemma 4 E4B", maker = "Google", params = "~4B effective",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.PHONE,
            toolScore = 35, speedScore = 70, serverMemoryGb = 8, phoneRamGb = 8,
            phoneGguf = GgufFile("google/gemma-4-E4B-it-qat-q4_0-gguf", "gemma-4-E4B_q4_0-it.gguf", 5_154_941_280, "676c35070db6dbe52f93e9c864ee0fba4eddea94b9c875d9cb10daff453fbaee"),
            sampling = GEMMA_SAMPLING, ollamaTag = "gemma4:e4b",
            benchmarkNote = "tau2-bench 42.2 (Gemma 4 model card)",
        ),
        CatalogModel(
            key = "gemma-4-12b", displayName = "Gemma 4 12B", maker = "Google", params = "12B",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.PHONE,
            toolScore = 52, speedScore = 25, serverMemoryGb = 12, phoneRamGb = 14,
            phoneGguf = GgufFile("google/gemma-4-12B-it-qat-q4_0-gguf", "gemma-4-12b-it-qat-q4_0.gguf", 6_975_879_296, "93567e57a8fe10b23569b9d9ec38cd005deedf71e29477c421a4b83f418a538b"),
            sampling = GEMMA_SAMPLING, ollamaTag = "gemma4:12b",
            benchmarkNote = "tau2-bench 69.0 (Gemma 4 model card)",
            note = "Only just fits a 16 GB phone; close other apps first.",
        ),

        // ---- Laptop / desktop (16–64 GB) ---------------------------------------------------------------------------
        CatalogModel(
            key = "phi-4-mini", displayName = "Phi-4 mini", maker = "Microsoft", params = "3.8B",
            license = LicenseKind.MIT, licenseName = "MIT", sizeClass = SizeClass.LAPTOP,
            toolScore = 38, speedScore = 65, serverMemoryGb = 5, ollamaTag = "phi4-mini:3.8b",
            benchmarkNote = "Tool-calling results not independently verified",
            note = "Server only: its chat template's tool calling doesn't work in the on-device engine.",
        ),
        CatalogModel(
            key = "gpt-oss-20b", displayName = "gpt-oss 20B", maker = "OpenAI", params = "21B total / 3.6B active",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.LAPTOP,
            toolScore = 50, speedScore = 85, serverMemoryGb = 16, ollamaTag = "gpt-oss:20b",
            benchmarkNote = "Native tool calling; agentic scores not re-checked for 2026",
        ),
        CatalogModel(
            key = "gemma-4-26b-a4b", displayName = "Gemma 4 26B A4B", maker = "Google", params = "26B total / 4B active",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.LAPTOP,
            toolScore = 64, speedScore = 80, serverMemoryGb = 24, ollamaTag = "gemma4:26b", geminiModelId = "gemma-4-26b-a4b-it",
            benchmarkNote = "tau2-bench 68.2 (Gemma 4 model card)",
        ),
        CatalogModel(
            key = "qwen3.8-27b", displayName = "Qwen3.8 27B", maker = "Alibaba Qwen", params = "27B",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.LAPTOP,
            toolScore = 72, speedScore = 45, serverMemoryGb = 24, ollamaTag = "qwen3.8:27b",
            benchmarkNote = "Terminal-Bench 2.1 73.0 (Qwen model card)",
            note = "Best all-round pick for a 32 GB machine.",
        ),
        CatalogModel(
            key = "gemma-4-31b", displayName = "Gemma 4 31B", maker = "Google", params = "31B",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.LAPTOP,
            toolScore = 70, speedScore = 45, serverMemoryGb = 28, ollamaTag = "gemma4:31b", geminiModelId = "gemma-4-31b-it",
            benchmarkNote = "tau2-bench 76.9 (Gemma 4 model card)",
        ),
        CatalogModel(
            key = "qwen3.6-35b-a3b", displayName = "Qwen3.6 35B A3B", maker = "Alibaba Qwen", params = "35B total / 3B active",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.LAPTOP,
            toolScore = 68, speedScore = 85, serverMemoryGb = 28, ollamaTag = "qwen3.6:35b-a3b",
            benchmarkNote = "SWE-bench Verified 73.4 (Qwen model card)",
        ),

        // ---- Workstation (96–256 GB) -------------------------------------------------------------------------------
        CatalogModel(
            key = "gpt-oss-120b", displayName = "gpt-oss 120B", maker = "OpenAI", params = "117B total / 5.1B active",
            license = LicenseKind.APACHE_2, licenseName = "Apache-2.0", sizeClass = SizeClass.WORKSTATION,
            toolScore = 65, speedScore = 60, serverMemoryGb = 72, ollamaTag = "gpt-oss:120b",
            benchmarkNote = "Native tool calling; agentic scores not re-checked for 2026",
        ),
        CatalogModel(
            key = "deepseek-v4-flash", displayName = "DeepSeek V4 Flash", maker = "DeepSeek", params = "284B total / 13B active",
            license = LicenseKind.MIT, licenseName = "MIT", sizeClass = SizeClass.WORKSTATION,
            toolScore = 80, speedScore = 55, serverMemoryGb = 180, serverGgufRepo = "unsloth/DeepSeek-V4-Flash-GGUF",
            benchmarkNote = "SWE-bench Verified 79.0, MCPAtlas 69.0 (DeepSeek model card)",
        ),
        CatalogModel(
            key = "glm-5.3-flash", displayName = "GLM-5.3 Flash", maker = "Z.ai", params = "320B total / 18B active",
            license = LicenseKind.MIT, licenseName = "MIT", sizeClass = SizeClass.WORKSTATION,
            toolScore = 84, speedScore = 50, serverMemoryGb = 192, serverGgufRepo = "unsloth/GLM-5.3-Flash-GGUF",
            benchmarkNote = "Terminal-Bench 2.1 84.3 (Z.ai model card)",
            note = "Closest to Claude that fits on a single large Mac Studio.",
        ),

        // ---- Multi-GPU server / datacenter -------------------------------------------------------------------------
        CatalogModel(
            key = "minimax-m3", displayName = "MiniMax M3", maker = "MiniMax", params = "428B total / 23B active",
            license = LicenseKind.CONDITIONAL, licenseName = "MiniMax Community License", sizeClass = SizeClass.SERVER,
            toolScore = 78, speedScore = 50, serverMemoryGb = 256, serverGgufRepo = "unsloth/MiniMax-M3-GGUF",
            benchmarkNote = "SWE-bench Verified 80.5 (MiniMax model card)",
            note = "Its GGUF needs a recent llama.cpp build.",
        ),
        CatalogModel(
            key = "glm-5.3", displayName = "GLM-5.3", maker = "Z.ai", params = "753B total",
            license = LicenseKind.CONDITIONAL, licenseName = "GLM-5.3 License", sizeClass = SizeClass.DATACENTER,
            toolScore = 88, speedScore = 40, serverMemoryGb = 448,
            benchmarkNote = "Terminal-Bench 2.1 88.2, Toolathlon Verified 73.0 (Z.ai)",
            note = "Among the closest open-weight models to Claude for tool use.",
        ),
        CatalogModel(
            key = "deepseek-v4.1-flash", displayName = "DeepSeek V4.1 Flash", maker = "DeepSeek", params = "552B, multimodal",
            license = LicenseKind.MIT, licenseName = "MIT", sizeClass = SizeClass.DATACENTER,
            toolScore = 84, speedScore = 55, serverMemoryGb = 560, deepSeekModelId = "deepseek-flash",
            benchmarkNote = "Released 2026-09-10; DeepSeek says it beats V4 Pro, independent scores not yet published",
        ),
        CatalogModel(
            key = "deepseek-v4-pro", displayName = "DeepSeek V4 Pro", maker = "DeepSeek", params = "1.6T total / 49B active",
            license = LicenseKind.MIT, licenseName = "MIT", sizeClass = SizeClass.DATACENTER,
            toolScore = 85, speedScore = 40, serverMemoryGb = 900, deepSeekModelId = "deepseek-v4-pro",
            benchmarkNote = "SWE-bench Verified 80.6, MCPAtlas 73.6 (DeepSeek model card)",
        ),
        CatalogModel(
            key = "kimi-k3", displayName = "Kimi K3", maker = "Moonshot AI", params = "2.8T total / 104B active",
            license = LicenseKind.CONDITIONAL, licenseName = "Kimi K3 License", sizeClass = SizeClass.DATACENTER,
            toolScore = 88, speedScore = 30, serverMemoryGb = 1600,
            benchmarkNote = "Terminal-Bench 2.1 85.2–88.3, SWE-bench Verified 84.8 (Moonshot)",
        ),
    )

    fun byKey(key: String): CatalogModel? = all.firstOrNull { it.key == key }
}
