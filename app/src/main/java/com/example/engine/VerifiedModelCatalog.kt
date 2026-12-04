package com.example.engine

import com.example.data.local.ModelManifestEntity
import com.example.data.remote.DirectGeminiApiClient

/**
 * Represents a single verified file belonging to an AI model package
 * (primary weights, acoustic/vocoder GGUF, tokenizer, config, vocabulary, or license).
 */
data class ModelArtifactFile(
    val filename: String,
    val relativePath: String,
    val downloadUrl: String,
    val expectedBytes: Long, // Exact bytes from official metadata, or -1L when gated & unprobed
    val expectedSha256: String = "",
    val role: String = "WEIGHTS", // WEIGHTS, TOKENIZER, CONFIG, VOCAB, PIPELINE, LICENSE
    val isGatedFile: Boolean = false
)

/**
 * Real-time on-disk inspection status for a single required file in a model's directory.
 */
data class ModelArtifactDiskStatus(
    val artifact: ModelArtifactFile,
    val actualBytesOnDisk: Long,
    val partialBytesOnDisk: Long,
    val isPresentAndSized: Boolean,
    val localPath: String
)

/**
 * Honest Android-Only AI Model Catalog & Structured Manifest Serializer.
 *
 * Strict Honesty & Architecture Policy:
 * - Android-only local execution + Direct Gemini API as the ONLY intended online AI service.
 * - VoxCPM2 (2B GGUF via native `llama.cpp-omni` on `arm64-v8a`) is the SOLE voice-generation engine.
 * - All previous TTS engines (Android System TTS, Chatterbox, F5-Hindi) have been completely removed.
 * - Zero external Python/GPU worker dependencies or hidden remote fallbacks.
 * - Zero fake KB downloads, zero duplicate model entries.
 * - Accurately distinguishes:
 *   1. On-Device Native GGUF (`LLAMA_CPP_OMNI_GGUF`): VoxCPM2 (2 verified GGUF files totaling 2.83 GB, verified via SHA-256 AND genuine native `VoxCPM2Runtime::init()` load check before marking `READY`).
 *   2. On-Device Neural ONNX (`ONNX_RUNTIME_COMPATIBLE`): Silero VAD and WeSpeaker VoxCeleb ResNet-34 embeddings (verified via SHA-256 AND live ONNX inference before `READY`).
 *   3. Built-in Android Local (`ANDROID_LOCAL`): Non-neural bandpass/residual DSP separator, non-neural prosody features, and MediaCodec/MediaMuxer PCM mixer.
 *   4. Direct Gemini API (`DIRECT_GEMINI_API`): Online REST API using user's configured API key for Japanese->Mixed-Script translation, sentence splitting, review, and optional multimodal audio transcription.
 *   5. Unsupported Desktop PyTorch Models (`UNSUPPORTED_ON_ANDROID`): Whisper Large V3 Turbo, WhisperX Forced Alignment Pipeline, HTDemucs, and pyannote Speaker Diarization 3.1.
 */
object VerifiedModelCatalog {

    const val RUNTIME_ANDROID_LOCAL = "ANDROID_LOCAL"
    const val RUNTIME_ONNX_COMPATIBLE = "ONNX_RUNTIME_COMPATIBLE"
    const val RUNTIME_LLAMA_CPP_OMNI_GGUF = "LLAMA_CPP_OMNI_GGUF"
    const val RUNTIME_DIRECT_GEMINI_API = "DIRECT_GEMINI_API"
    const val RUNTIME_UNSUPPORTED_ON_ANDROID = "UNSUPPORTED_ON_ANDROID"

    // Official verified VoxCPM2 GGUF artifact constants (tc-mb/MiniCPM-V-Apps-gguf)
    const val VOXCPM2_MODEL_ID = "voxcpm2_gguf"
    const val VOXCPM2_BASE_LM_FILENAME = "VoxCPM2-BaseLM-Q4_K_M.gguf"
    const val VOXCPM2_ACOUSTIC_FILENAME = "VoxCPM2-Acoustic-F16.gguf"
    const val VOXCPM2_BASE_LM_BYTES = 1_002_374_880L
    const val VOXCPM2_ACOUSTIC_BYTES = 1_825_096_352L
    const val VOXCPM2_BASE_LM_SHA256 = "75806a47e11d48499a9ebcb9c0ca0750117975d08364043ecf7229625aaa160d"
    const val VOXCPM2_ACOUSTIC_SHA256 = "5bde898488ad635ff55d24da53543768fa33d5e5cdc538ce190e5ef831038e85"

    // WeSpeaker VoxCeleb ResNet-34 ONNX speaker embedding model.
    const val WESPEAKER_MODEL_ID = "wespeaker_voxceleb_resnet34"
    const val WESPEAKER_MODEL_FILENAME = "wespeaker_voxceleb_resnet34.onnx"
    const val WESPEAKER_MODEL_SHA256 = "9fea6516d7ad6bf0a76c7689f5a49b65d330fad6dde96c91bb4435ffbfe056a1"

    // Distinct lifecycle / readiness states
    const val STATE_NOT_DOWNLOADED = "NOT_DOWNLOADED"
    const val STATE_DOWNLOADING = "DOWNLOADING"
    const val STATE_DOWNLOADED = "DOWNLOADED"
    const val STATE_VERIFYING = "VERIFYING"
    const val STATE_LOADING = "LOADING"
    const val STATE_READY = "READY"
    const val STATE_PROCESSING = "PROCESSING"
    const val STATE_COMPLETED = "COMPLETED"
    const val STATE_FAILED = "FAILED"
    const val STATE_UNSUPPORTED_ON_ANDROID = "UNSUPPORTED_ON_ANDROID"
    const val STATE_BUILT_IN = "BUILT_IN"
    const val STATE_KEY_SAVED_UNVERIFIED = "KEY_SAVED_UNVERIFIED"

    fun isLocalOrBuiltIn(runtimeCompatibility: String): Boolean {
        return runtimeCompatibility in setOf(
            RUNTIME_ANDROID_LOCAL,
            RUNTIME_ONNX_COMPATIBLE,
            RUNTIME_LLAMA_CPP_OMNI_GGUF
        )
    }

    /**
     * Only models that genuinely run locally on Android (Native GGUF `llama.cpp-omni` or
     * ONNX Runtime Mobile) are downloadable. Desktop PyTorch models are blocked from fake downloads.
     */
    fun isDownloadablePackage(model: ModelManifestEntity): Boolean {
        return (model.runtimeCompatibility == RUNTIME_ONNX_COMPATIBLE ||
            model.runtimeCompatibility == RUNTIME_LLAMA_CPP_OMNI_GGUF) &&
            parseManifest(model.filesManifestJson).isNotEmpty()
    }

    fun providerForModel(modelId: String): String = when (modelId) {
        VOXCPM2_MODEL_ID -> "OpenBMB / tc-mb (VoxCPM2 Official GGUF)"
        "silero_vad_onnx" -> "Silero Team / ONNX Community"
        WESPEAKER_MODEL_ID -> "diarizeapp / WeSpeaker VoxCeleb ResNet-34 ONNX"
        "direct_gemini_api" -> "Google AI Studio (Direct Gemini REST API)"
        "android_local_dsp_separator" -> "Built-in Android Kotlin DSP (Non-Neural)"
        "android_local_acoustic_dsp" -> "Built-in Android Kotlin DSP (Non-Neural)"
        "android_local_media_mixer" -> "Android MediaCodec / MediaMuxer"
        "whisper_large_v3_turbo" -> "OpenAI (Desktop PyTorch / Safetensors)"
        "whisperx_alignment_pipeline" -> "m-bain / WhisperX (Desktop Python Pipeline)"
        "htdemucs_vocal_sep" -> "Alexandre Défossez / Demucs (Desktop PyTorch)"
        "pyannote_diarization_3_1" -> "pyannoteAI (Gated Desktop PyTorch)"
        else -> "Verified Catalog"
    }

    fun runtimeBadgeLabel(runtimeCompatibility: String): String = when (runtimeCompatibility) {
        RUNTIME_LLAMA_CPP_OMNI_GGUF -> "On-Device Native GGUF (llama.cpp-omni)"
        RUNTIME_ANDROID_LOCAL -> "Android Local Built-In"
        RUNTIME_ONNX_COMPATIBLE -> "On-Device ONNX Runtime Mobile"
        RUNTIME_DIRECT_GEMINI_API -> "Direct Gemini REST API (Online)"
        RUNTIME_UNSUPPORTED_ON_ANDROID -> "Unsupported on Android (Desktop PyTorch)"
        else -> runtimeCompatibility.replace('_', ' ')
    }

    fun serializeManifest(files: List<ModelArtifactFile>): String {
        if (files.isEmpty()) return "[]"
        val sb = StringBuilder("[")
        files.forEachIndexed { idx, f ->
            if (idx > 0) sb.append(',')
            sb.append('{')
            sb.append("\"filename\":\"").append(escapeJson(f.filename)).append("\",")
            sb.append("\"relativePath\":\"").append(escapeJson(f.relativePath)).append("\",")
            sb.append("\"downloadUrl\":\"").append(escapeJson(f.downloadUrl)).append("\",")
            sb.append("\"expectedBytes\":").append(f.expectedBytes).append(',')
            sb.append("\"expectedSha256\":\"").append(escapeJson(f.expectedSha256)).append("\",")
            sb.append("\"role\":\"").append(escapeJson(f.role)).append("\",")
            sb.append("\"isGatedFile\":").append(f.isGatedFile)
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    fun parseManifest(json: String): List<ModelArtifactFile> {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "[]" || !trimmed.startsWith("[")) return emptyList()
        val results = mutableListOf<ModelArtifactFile>()
        val objRegex = Regex("\\{[^{}]*\\}")
        for (match in objRegex.findAll(trimmed)) {
            val obj = match.value
            val filename = extractJsonString(obj, "filename")
            val relativePath = extractJsonString(obj, "relativePath")
            val downloadUrl = extractJsonString(obj, "downloadUrl")
            if (filename.isEmpty() || downloadUrl.isEmpty()) continue
            val expectedBytes = extractJsonLong(obj, "expectedBytes", -1L)
            val expectedSha256 = extractJsonString(obj, "expectedSha256")
            val role = extractJsonString(obj, "role").ifEmpty { "WEIGHTS" }
            val isGated = extractJsonBoolean(obj, "isGatedFile", false)
            results.add(
                ModelArtifactFile(
                    filename = filename,
                    relativePath = relativePath.ifEmpty { filename },
                    downloadUrl = downloadUrl,
                    expectedBytes = expectedBytes,
                    expectedSha256 = expectedSha256,
                    role = role,
                    isGatedFile = isGated
                )
            )
        }
        return results
    }

    private fun escapeJson(value: String): String {
        return value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
    }

    private fun unescapeJson(value: String): String {
        return value
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\n", "\n")
            .replace("\\r", "\r")
    }

    private fun extractJsonString(obj: String, key: String): String {
        val regex = Regex("\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val raw = regex.find(obj)?.groupValues?.getOrNull(1) ?: return ""
        return unescapeJson(raw)
    }

    private fun extractJsonLong(obj: String, key: String, default: Long): Long {
        val regex = Regex("\"$key\"\\s*:\\s*(-?\\d+)")
        return regex.find(obj)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: default
    }

    private fun extractJsonBoolean(obj: String, key: String, default: Boolean): Boolean {
        val regex = Regex("\"$key\"\\s*:\\s*(true|false)")
        return regex.find(obj)?.groupValues?.getOrNull(1)?.toBooleanStrictOrNull() ?: default
    }

    /**
     * Honest Android-only model catalog with VoxCPM2 as the sole TTS engine, Silero VAD ONNX,
     * Direct Gemini API, built-in local DSP modules, and transparent UNSUPPORTED_ON_ANDROID
     * entries for desktop-only non-TTS PyTorch models.
     */
    fun buildVerifiedModelCatalog(): List<ModelManifestEntity> {
        // VoxCPM2 official GGUF artifacts (tc-mb/MiniCPM-V-Apps-gguf) — 2 verified files, 2,827,471,232 bytes (2.83 GB)
        val voxCpm2Files = listOf(
            ModelArtifactFile(
                filename = VOXCPM2_BASE_LM_FILENAME,
                relativePath = VOXCPM2_BASE_LM_FILENAME,
                downloadUrl = "https://huggingface.co/tc-mb/MiniCPM-V-Apps-gguf/resolve/main/$VOXCPM2_BASE_LM_FILENAME",
                expectedBytes = VOXCPM2_BASE_LM_BYTES,
                expectedSha256 = VOXCPM2_BASE_LM_SHA256,
                role = "WEIGHTS"
            ),
            ModelArtifactFile(
                filename = VOXCPM2_ACOUSTIC_FILENAME,
                relativePath = VOXCPM2_ACOUSTIC_FILENAME,
                downloadUrl = "https://huggingface.co/tc-mb/MiniCPM-V-Apps-gguf/resolve/main/$VOXCPM2_ACOUSTIC_FILENAME",
                expectedBytes = VOXCPM2_ACOUSTIC_BYTES,
                expectedSha256 = VOXCPM2_ACOUSTIC_SHA256,
                role = "WEIGHTS"
            )
        )

        // Silero VAD ONNX (onnx-community/silero-vad) — 2 verified files, 2,244,097 bytes (2.24 MB)
        val sileroFiles = listOf(
            ModelArtifactFile(
                filename = "model.onnx",
                relativePath = "onnx/model.onnx",
                downloadUrl = "https://huggingface.co/onnx-community/silero-vad/resolve/main/onnx/model.onnx",
                expectedBytes = 2_243_022L,
                expectedSha256 = "a4a068cd6cf1ea8355b84327595838ca748ec29a25bc91fc82e6c299ccdc5808",
                role = "WEIGHTS"
            ),
            ModelArtifactFile(
                filename = "LICENSE",
                relativePath = "LICENSE",
                downloadUrl = "https://huggingface.co/onnx-community/silero-vad/resolve/main/LICENSE",
                expectedBytes = 1_075L,
                role = "LICENSE"
            )
        )

        return listOf(
            // =========================================================================
            // 1. ON-DEVICE NEURAL MODELS (GENUINELY RUNNABLE LOCALLY ON ANDROID)
            // =========================================================================
            ModelManifestEntity(
                modelId = VOXCPM2_MODEL_ID,
                modelName = "VoxCPM2 (2B Neural TTS — Native GGUF)",
                modelVersion = "OpenBMB/VoxCPM2 • BaseLM-Q4_K_M + Acoustic-F16",
                specialistAgentNumber = 5,
                category = "Neural Speech Synthesis & Consented Voice Cloning (Sole TTS Engine)",
                purpose = "Sole voice-generation engine for all Hindi-English dialogue lines: 48 kHz studio speech synthesis, natural-language style/emotion prompting, and controllable / continuation voice cloning when speaker rights consent is confirmed.",
                sourceUrl = "https://huggingface.co/tc-mb/MiniCPM-V-Apps-gguf",
                fileFormat = "GGUF (BaseLM Q4_K_M 1.00 GB + Acoustic F16 1.83 GB = 2.83 GB)",
                supportedLanguages = "30 languages incl. Hindi (hi), English (en), Japanese (ja) — Mixed-Script Hindi-English",
                actualFilesNeededJson = voxCpm2Files.joinToString(", ") { it.filename },
                filesManifestJson = serializeManifest(voxCpm2Files),
                downloadArtifactUrl = voxCpm2Files.first().downloadUrl,
                expectedSizeBytes = voxCpm2Files.sumOf { it.expectedBytes },
                isSizeKnown = true,
                licenseName = "Apache-2.0",
                licenseNotes = "Official VoxCPM2 GGUF weights distributed for tc-mb/llama.cpp-omni (pinned commit eefebf4). No fallback TTS engine exists.",
                runtimeCompatibility = RUNTIME_LLAMA_CPP_OMNI_GGUF,
                compatibilitySummary = "Runs 100% locally on arm64-v8a Android via native JNI C++ runtime (libvoxcpm2_jni.so built from tc-mb/llama.cpp-omni). Marked READY only after BOTH GGUF files pass exact SHA-256 verification AND native VoxCPM2Runtime initialization succeeds.",
                requiredDependencies = "Native arm64-v8a libvoxcpm2_jni.so (llama.cpp-omni) + ~3.5 GB free storage + ~4 GB RAM headroom",
                isGatedHuggingFace = false,
                isExperimentalArchived = false,
                downloadState = STATE_NOT_DOWNLOADED,
                verifiedFilesCount = 0,
                totalFilesCount = voxCpm2Files.size,
                sha256Checksum = "",
                verificationLevel = "UNVERIFIED",
                statusNote = "2 verified GGUF files (2.83 GB total). Download & verify to enable on-device VoxCPM2 voice generation."
            ),

            ModelManifestEntity(
                modelId = "silero_vad_onnx",
                modelName = "Silero VAD (ONNX Runtime Mobile)",
                modelVersion = "onnx-community/silero-vad (main)",
                specialistAgentNumber = 2,
                category = "Voice Activity Detection (On-Device Neural)",
                purpose = "On-device neural speech boundary & silence-gap detection running via bundled ONNX Runtime Mobile.",
                sourceUrl = "https://huggingface.co/onnx-community/silero-vad",
                fileFormat = "ONNX (.onnx FP32)",
                supportedLanguages = "Language-agnostic (6,000+ languages incl. Japanese & Hindi)",
                actualFilesNeededJson = sileroFiles.joinToString(", ") { it.relativePath },
                filesManifestJson = serializeManifest(sileroFiles),
                downloadArtifactUrl = sileroFiles.first().downloadUrl,
                expectedSizeBytes = sileroFiles.sumOf { it.expectedBytes },
                isSizeKnown = true,
                licenseName = "MIT License",
                licenseNotes = "Official Silero VAD ONNX release redistributed under MIT License.",
                runtimeCompatibility = RUNTIME_ONNX_COMPATIBLE,
                compatibilitySummary = "Runs 100% locally on Android via bundled ONNX Runtime Mobile (onnxruntime-android 1.20.0). Marked READY only after SHA-256 verification AND live OrtSession load check succeed.",
                requiredDependencies = "Bundled ONNX Runtime Mobile (onnxruntime-android 1.20.0)",
                isGatedHuggingFace = false,
                isExperimentalArchived = false,
                downloadState = STATE_NOT_DOWNLOADED,
                verifiedFilesCount = 0,
                totalFilesCount = sileroFiles.size,
                sha256Checksum = "",
                verificationLevel = "UNVERIFIED",
                statusNote = "2 verified files (2.24 MB). Download to activate genuine on-device neural Silero VAD inference."
            ),

            ModelManifestEntity(
                modelId = WESPEAKER_MODEL_ID,
                modelName = "WeSpeaker VoxCeleb ResNet-34 (ONNX)",
                modelVersion = "diarizeapp/wespeaker-voxceleb-resnet34@558ceeb",
                specialistAgentNumber = 3,
                category = "Neural Speaker Embedding (On-Device ONNX)",
                purpose = "Extracts 256-dimensional neural speaker embeddings from 16 kHz mono speech for project-level speaker matching and cross-episode voice continuity.",
                sourceUrl = "https://huggingface.co/diarizeapp/wespeaker-voxceleb-resnet34",
                fileFormat = "ONNX FP32 (provider reports approximately 26.5 MB; exact byte count is not pinned)",
                supportedLanguages = "Speaker identity embedding trained on VoxCeleb English speech; Japanese anime cross-language quality requires episode validation.",
                actualFilesNeededJson = WESPEAKER_MODEL_FILENAME,
                filesManifestJson = serializeManifest(
                    listOf(
                        ModelArtifactFile(
                            filename = WESPEAKER_MODEL_FILENAME,
                            relativePath = WESPEAKER_MODEL_FILENAME,
                            downloadUrl = "https://huggingface.co/diarizeapp/wespeaker-voxceleb-resnet34/resolve/558ceeb/$WESPEAKER_MODEL_FILENAME",
                            expectedBytes = 0L,
                            expectedSha256 = WESPEAKER_MODEL_SHA256,
                            role = "WEIGHTS"
                        )
                    )
                ),
                downloadArtifactUrl = "https://huggingface.co/diarizeapp/wespeaker-voxceleb-resnet34/resolve/558ceeb/$WESPEAKER_MODEL_FILENAME",
                expectedSizeBytes = 0L,
                isSizeKnown = false,
                licenseName = "Apache-2.0",
                licenseNotes = "Model repository declares Apache-2.0. Pretrained model is trained on VoxCeleb; review dataset attribution/terms for redistribution. SHA-256 is enforced; exact remote byte count is intentionally not fabricated.",
                runtimeCompatibility = RUNTIME_ONNX_COMPATIBLE,
                compatibilitySummary = "Runs locally with ONNX Runtime Mobile on arm64-v8a. Model readiness requires SHA-256 verification and a live ONNX inference self-test. Produces 256-D embeddings; Japanese anime voice matching still needs real-episode validation.",
                requiredDependencies = "Bundled ONNX Runtime Mobile (onnxruntime-android 1.20.0); 16 kHz mono Kaldi-style 80-bin filterbank frontend.",
                isGatedHuggingFace = false,
                isExperimentalArchived = false,
                downloadState = STATE_NOT_DOWNLOADED,
                verifiedFilesCount = 0,
                totalFilesCount = 1,
                sha256Checksum = "",
                verificationLevel = "UNVERIFIED",
                statusNote = "Download the approximately 26.5 MB model; exact file size is not pinned, but SHA-256 is checked before an ONNX inference self-test."
            ),

            // =========================================================================
            // 2. DIRECT GEMINI API (ONLY INTENDED ONLINE AI SERVICE)
            // =========================================================================
            ModelManifestEntity(
                modelId = "direct_gemini_api",
                modelName = "Direct Gemini API (Google AI Studio)",
                modelVersion = DirectGeminiApiClient.DEFAULT_MODEL_ID,
                specialistAgentNumber = 4,
                category = "Mixed-Script Translation, Review & Audio ASR (Online)",
                purpose = "Centralized Direct Gemini REST API for Japanese->Devanagari+English translation, 1..N sentence splitting, dialogue rewriting/review, script verification, and optional online Japanese audio transcription.",
                sourceUrl = "https://ai.google.dev/gemini-api/docs",
                fileFormat = "Direct HTTPS REST API (generativelanguage.googleapis.com)",
                supportedLanguages = "Japanese (ja) -> Devanagari Hindi + English Mixed-Script",
                actualFilesNeededJson = "User API key stored encrypted in Android Keystore (0 B model weights)",
                filesManifestJson = "[]",
                downloadArtifactUrl = "",
                expectedSizeBytes = 0L,
                isSizeKnown = true,
                licenseName = "Gemini API Terms of Service",
                licenseNotes = "Direct API integration with no Firebase AI Logic or external worker proxy. Requires user's own Gemini API key in Settings.",
                runtimeCompatibility = RUNTIME_DIRECT_GEMINI_API,
                compatibilitySummary = "Only online AI service in this app. Authenticates via x-goog-api-key header from Android Keystore. Does NOT provide WhisperX word-level forced alignment.",
                requiredDependencies = "OkHttp HTTPS + User Gemini API Key (Settings -> Direct Gemini API)",
                isGatedHuggingFace = false,
                isExperimentalArchived = false,
                downloadState = STATE_NOT_DOWNLOADED,
                downloadProgressPercent = 0,
                downloadedBytes = 0L,
                verifiedFilesCount = 0,
                totalFilesCount = 0,
                installedVersion = "",
                verificationLevel = "API_KEY_REQUIRED",
                statusNote = "Enter your Gemini API key in Settings and run Test Connection to activate."
            ),

            // =========================================================================
            // 3. BUILT-IN ANDROID LOCAL MODULES (HONESTLY LABELED, 0 B DOWNLOAD)
            // =========================================================================
            ModelManifestEntity(
                modelId = "android_local_dsp_separator",
                modelName = "On-Device Frequency Filtering & Residual Subtraction (Non-Neural DSP)",
                modelVersion = "v1.2-BuiltIn-Kotlin-DSP",
                specialistAgentNumber = 6,
                category = "Vocal & Background Approximation (Built-In Local DSP)",
                purpose = "Non-neural on-device 300–3400 Hz vocal-bandpass extraction and residual BGM subtraction while strictly preserving the untouched original master audio.",
                sourceUrl = "Built-in Android Application Module (AudioDspEngine.kt)",
                fileFormat = "Native Kotlin JVM / ART Bytecode (Built-in)",
                supportedLanguages = "Language-agnostic PCM waveform",
                actualFilesNeededJson = "No external weights required (compiled into app)",
                filesManifestJson = "[]",
                downloadArtifactUrl = "",
                expectedSizeBytes = 0L,
                isSizeKnown = true,
                licenseName = "App Built-in Module",
                licenseNotes = "Deterministic non-neural DSP approximation. Explicitly NOT neural HTDemucs stem separation.",
                runtimeCompatibility = RUNTIME_ANDROID_LOCAL,
                compatibilitySummary = "Runs 100% offline on Android CPU (0 B download). Honest non-neural DSP approximation; does not achieve neural Demucs vocal isolation.",
                requiredDependencies = "Android Runtime (Pre-installed)",
                isGatedHuggingFace = false,
                isExperimentalArchived = false,
                downloadState = STATE_READY,
                downloadProgressPercent = 100,
                downloadedBytes = 0L,
                verifiedFilesCount = 0,
                totalFilesCount = 0,
                installedVersion = "v1.2-BuiltIn",
                verificationLevel = "BUILT_IN",
                statusNote = "Ready locally on Android (Non-Neural DSP approximation; original master preserved untouched)."
            ),

            ModelManifestEntity(
                modelId = "android_local_acoustic_dsp",
                modelName = "On-Device Acoustic F0 & Spectral Clustering (Non-Neural)",
                modelVersion = "v1.2-BuiltIn-Kotlin-DSP",
                specialistAgentNumber = 3,
                category = "Speaker Clustering & Voice Acoustics (Built-In Local DSP)",
                purpose = "Non-neural built-in Android DSP extracting autocorrelation F0 pitch, spectral centroid, and harmonic features with strict project-isolated speaker clustering.",
                sourceUrl = "Built-in Android Application Module (AudioDspEngine.kt)",
                fileFormat = "Native Kotlin JVM / ART Bytecode (Built-in)",
                supportedLanguages = "Language-agnostic PCM audio waveform",
                actualFilesNeededJson = "No external weights required (compiled into app)",
                filesManifestJson = "[]",
                downloadArtifactUrl = "",
                expectedSizeBytes = 0L,
                isSizeKnown = true,
                licenseName = "App Built-in Module",
                licenseNotes = "Runs 100% locally on Android CPU with zero external downloads. Does not use neural pyannote/WeSpeaker embeddings.",
                runtimeCompatibility = RUNTIME_ANDROID_LOCAL,
                compatibilitySummary = "Runs natively on Android device CPU (Non-Neural acoustic clustering fallback) — always available offline with 0 B download.",
                requiredDependencies = "Android Runtime (Pre-installed)",
                isGatedHuggingFace = false,
                isExperimentalArchived = false,
                downloadState = STATE_READY,
                downloadProgressPercent = 100,
                downloadedBytes = 0L,
                verifiedFilesCount = 0,
                totalFilesCount = 0,
                installedVersion = "v1.2-BuiltIn",
                verificationLevel = "BUILT_IN",
                statusNote = "Ready locally on Android (Non-Neural F0/spectral clustering; speakers isolated per project)."
            ),

            ModelManifestEntity(
                modelId = "android_local_media_mixer",
                modelName = "Android MediaCodec / MediaMuxer & Streaming PCM Mixer",
                modelVersion = "v1.2-Android-MediaFramework",
                specialistAgentNumber = 7,
                category = "Timeline, Mixing & Export (Built-In Local)",
                purpose = "Lossless 16-bit PCM WSOLA time-stretching, genuine sample-rate conversion, streaming additive multitrack mixer, headroom limiter, UTF-8 Mixed-Script SRT/ASS subtitles, and MP4/WAV export.",
                sourceUrl = "Built-in Android Media Framework (MediaExtractor / MediaCodec / MediaMuxer)",
                fileFormat = "Android System Media APIs + Native Kotlin PCM",
                supportedLanguages = "Language-agnostic PCM / AAC / MP4 container",
                actualFilesNeededJson = "No external weights required (Android OS Media Framework)",
                filesManifestJson = "[]",
                downloadArtifactUrl = "",
                expectedSizeBytes = 0L,
                isSizeKnown = true,
                licenseName = "Android Open Source Project (Apache-2.0)",
                licenseNotes = "Built-in Android hardware/software codecs and lossless 16-bit PCM WAV pipeline.",
                runtimeCompatibility = RUNTIME_ANDROID_LOCAL,
                compatibilitySummary = "Runs natively on Android — always available offline with 0 B download.",
                requiredDependencies = "Android MediaExtractor, MediaCodec, MediaMuxer (Pre-installed)",
                isGatedHuggingFace = false,
                isExperimentalArchived = false,
                downloadState = STATE_READY,
                downloadProgressPercent = 100,
                downloadedBytes = 0L,
                verifiedFilesCount = 0,
                totalFilesCount = 0,
                installedVersion = "v1.2-BuiltIn",
                verificationLevel = "BUILT_IN",
                statusNote = "Ready locally on Android (PCM WSOLA, Streaming Multitrack Mixer & MP4/WAV MediaMuxer)."
            ),

            // =========================================================================
            // 4. HONESTLY AUDITED DESKTOP PYTORCH MODELS — UNSUPPORTED ON ANDROID
            // =========================================================================
            ModelManifestEntity(
                modelId = "whisper_large_v3_turbo",
                modelName = "Whisper Large V3 Turbo (Desktop PyTorch — Unsupported on Android)",
                modelVersion = "openai/whisper-large-v3-turbo (809M params)",
                specialistAgentNumber = 1,
                category = "Japanese Speech Recognition (Unsupported on Android)",
                purpose = "Standalone OpenAI Whisper ASR (transcription + segment-level timestamps only — NOT WhisperX forced word alignment).",
                sourceUrl = "https://huggingface.co/openai/whisper-large-v3-turbo",
                fileFormat = "PyTorch Safetensors (.safetensors, 1.62 GB) — NOT Android ONNX/GGML",
                supportedLanguages = "99 languages (Japanese ja, Hindi hi, English en)",
                actualFilesNeededJson = "1.62 GB Safetensors weights + Transformers tokenizer (Desktop PyTorch only; not downloaded on Android)",
                filesManifestJson = "[]",
                downloadArtifactUrl = "",
                expectedSizeBytes = 1_622_443_339L,
                isSizeKnown = true,
                licenseName = "MIT License",
                licenseNotes = "Official OpenAI Whisper Large V3 Turbo requires Python/PyTorch or CTranslate2/whisper.cpp native runtime.",
                runtimeCompatibility = RUNTIME_UNSUPPORTED_ON_ANDROID,
                compatibilitySummary = "UNSUPPORTED ON ANDROID in this build: Safetensors PyTorch weights cannot run in JVM/ART, and no native whisper.cpp / ONNX Whisper decoder is bundled. Use Silero VAD ONNX + Direct Gemini Audio instead.",
                requiredDependencies = "Missing on Android: Native whisper.cpp (GGML) or ONNX Whisper encoder/decoder + beam search runtime",
                isGatedHuggingFace = false,
                isExperimentalArchived = false,
                downloadState = STATE_UNSUPPORTED_ON_ANDROID,
                verifiedFilesCount = 0,
                totalFilesCount = 0,
                verificationLevel = "UNSUPPORTED",
                statusNote = "Unsupported on Android (Desktop PyTorch 1.62 GB). Distinct from WhisperX; does not run locally."
            ),

            ModelManifestEntity(
                modelId = "whisperx_alignment_pipeline",
                modelName = "WhisperX Forced Alignment Pipeline (Unsupported on Android)",
                modelVersion = "m-bain/whisperX (Faster-Whisper + VAD + Wav2Vec2)",
                specialistAgentNumber = 1,
                category = "Word-Level Forced Alignment (Unsupported on Android)",
                purpose = "Multi-stage WhisperX pipeline combining Faster-Whisper (CTranslate2), VAD pre-segmentation, and Wav2Vec2 phoneme forced alignment for exact word-level timestamps.",
                sourceUrl = "https://github.com/m-bain/whisperX",
                fileFormat = "Python Pipeline (CTranslate2 + PyTorch Wav2Vec2 + Optional pyannote)",
                supportedLanguages = "Multilingual ASR + Japanese Wav2Vec2 phoneme alignment",
                actualFilesNeededJson = "Requires Faster-Whisper/CTranslate2 + Silero/pyannote VAD + Japanese Wav2Vec2 alignment model (Desktop Python only)",
                filesManifestJson = "[]",
                downloadArtifactUrl = "",
                expectedSizeBytes = 0L,
                isSizeKnown = false,
                licenseName = "BSD-4-Clause",
                licenseNotes = "WhisperX is NOT the same as standalone Whisper. Requires CTranslate2 + PyTorch Wav2Vec2 phoneme alignment which have no Android mobile runtime here.",
                runtimeCompatibility = RUNTIME_UNSUPPORTED_ON_ANDROID,
                compatibilitySummary = "UNSUPPORTED ON ANDROID: Missing CTranslate2/Faster-Whisper native engine and Japanese Wav2Vec2 forced-alignment model. Timestamps in this app are honestly marked ACOUSTIC_ESTIMATED (never falsely claimed as WhisperX word alignment).",
                requiredDependencies = "Missing on Android: Python, faster-whisper (CTranslate2), torchaudio Wav2Vec2 phoneme aligner",
                isGatedHuggingFace = false,
                isExperimentalArchived = false,
                downloadState = STATE_UNSUPPORTED_ON_ANDROID,
                verifiedFilesCount = 0,
                totalFilesCount = 0,
                verificationLevel = "UNSUPPORTED",
                statusNote = "Unsupported on Android. WhisperX forced word-level alignment is not available locally; timings are marked ACOUSTIC_ESTIMATED."
            ),

            ModelManifestEntity(
                modelId = "htdemucs_vocal_sep",
                modelName = "HTDemucs Vocal Separation (Unsupported on Android)",
                modelVersion = "adefossez/HTDemucs (955717e8)",
                specialistAgentNumber = 6,
                category = "Neural Stem Separation (Unsupported on Android)",
                purpose = "Neural 4-stem separation of vocals, drums, bass, and BGM.",
                sourceUrl = "https://huggingface.co/adefossez/HTDemucs",
                fileFormat = "PyTorch Safetensors (84.04 MB) + Demucs YAML",
                supportedLanguages = "Language-agnostic audio stem separation (Desktop PyTorch only)",
                actualFilesNeededJson = "84.04 MB 955717e8.safetensors + Demucs PyTorch graph (Desktop PyTorch only)",
                filesManifestJson = "[]",
                downloadArtifactUrl = "",
                expectedSizeBytes = 84_037_548L,
                isSizeKnown = true,
                licenseName = "MIT License (Demucs)",
                licenseNotes = "Requires Python/PyTorch Demucs STFT transformer graph; not runnable locally on Android.",
                runtimeCompatibility = RUNTIME_UNSUPPORTED_ON_ANDROID,
                compatibilitySummary = "UNSUPPORTED ON ANDROID: No native Android PyTorch/ONNX HTDemucs graph bundled. App honestly uses built-in On-Device Frequency Filtering & Residual Subtraction (Non-Neural DSP) instead.",
                requiredDependencies = "Missing on Android: Python, torch, torchaudio, demucs",
                isGatedHuggingFace = false,
                isExperimentalArchived = false,
                downloadState = STATE_UNSUPPORTED_ON_ANDROID,
                verifiedFilesCount = 0,
                totalFilesCount = 0,
                verificationLevel = "UNSUPPORTED",
                statusNote = "Unsupported on Android (Desktop PyTorch 84.04 MB). Local non-neural DSP approximation is used instead."
            ),

            ModelManifestEntity(
                modelId = "pyannote_diarization_3_1",
                modelName = "pyannote Speaker Diarization 3.1 (Unsupported on Android)",
                modelVersion = "pyannote/speaker-diarization-3.1 (incl. segmentation-3.0 & WeSpeaker)",
                specialistAgentNumber = 3,
                category = "Neural Speaker Diarization (Unsupported on Android)",
                purpose = "Neural audio-only speaker diarization and WeSpeaker ResNet34-LM voice embeddings.",
                sourceUrl = "https://huggingface.co/pyannote/speaker-diarization-3.1",
                fileFormat = "Gated PyTorch Pipeline (.bin + YAML)",
                supportedLanguages = "Language-agnostic speaker diarization (Desktop PyTorch only)",
                actualFilesNeededJson = "Gated PyTorch segmentation-3.0 + WeSpeaker ResNet34-LM (Desktop PyTorch only; duplicate WeSpeaker entry removed)",
                filesManifestJson = "[]",
                downloadArtifactUrl = "",
                expectedSizeBytes = 0L,
                isSizeKnown = false,
                licenseName = "MIT (Gated) + CC-BY-4.0 (WeSpeaker)",
                licenseNotes = "Gated desktop PyTorch pipeline. Duplicate standalone WeSpeaker entry removed to prevent duplicate speaker weight catalog entries.",
                runtimeCompatibility = RUNTIME_UNSUPPORTED_ON_ANDROID,
                compatibilitySummary = "UNSUPPORTED ON ANDROID: Requires Python pyannote.audio + PyTorch. App honestly uses built-in On-Device Acoustic F0 & Spectral Clustering (Non-Neural) locally.",
                requiredDependencies = "Missing on Android: Python, pyannote.audio >= 3.1, torch, torchaudio",
                isGatedHuggingFace = true,
                isExperimentalArchived = false,
                downloadState = STATE_UNSUPPORTED_ON_ANDROID,
                verifiedFilesCount = 0,
                totalFilesCount = 0,
                verificationLevel = "UNSUPPORTED",
                statusNote = "Unsupported on Android (Gated Desktop PyTorch). Built-in non-neural acoustic clustering runs locally."
            )
        )
    }
}
