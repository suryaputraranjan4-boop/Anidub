package com.example.engine

import com.example.data.local.DictionaryEntryEntity
import java.io.File

data class TtsEngineDescriptor(
    val engineId: String,
    val displayName: String,
    val modelVersion: String,
    val licenseName: String,
    val runtimeType: String,
    val isSupportedOnAndroid: Boolean,
    val isExperimentalArchived: Boolean,
    val supportsVoiceCloning: Boolean,
    val supportsReferenceAudio: Boolean,
    val supportsNeuralEmotionControl: Boolean,
    val supportedLanguages: String,
    val outputSampleRateHz: Int,
    val supportedEmotions: List<String>,
    val statusWarning: String? = null
) {
    val supportsCrossLanguageCloning: Boolean
        get() = supportsVoiceCloning
}

data class SynthesizedDialogueResult(
    val outputFile: File,
    val visibleRomanHinglish: String, // Canonical Mixed-Script Devanagari + English display text (never overwritten by TTS phonetic form)
    val internalNormalizedPhonetic: String, // Actual pronunciation string delivered to VoxCPM2
    val actualDurationMs: Long,
    val timeStretchRatio: Float,
    val peakDbfs: Float,
    val engineUsed: String,
    val modelVersion: String,
    val sampleRateHz: Int = HinglishTtsNormalizer.VOXCPM2_NATIVE_SAMPLE_RATE_HZ,
    val cloningUsed: Boolean = false,
    val emotionControlSupported: Boolean = false,
    val generationParamsSummary: String = "",
    val syncStatus: String = "ALIGNED"
)

/**
 * VoxCPM2 Pronunciation, Style Prefix & Sole TTS Engine Registry.
 *
 * Strictly separates:
 * - Canonical display & subtitle text (Permanent Mixed-Script: Devanagari Hindi + English)
 * - Internal pronunciation text delivered to VoxCPM2 (dictionary pronunciation guidance applied
 *   with deterministic Project > Anime > Global precedence and longest-phrase boundary matching,
 *   plus optional parenthesized natural-language style/emotion prefix supported natively by VoxCPM2).
 *
 * Sole TTS Architecture Policy:
 * - VoxCPM2 (2B GGUF via native `llama.cpp-omni` on `arm64-v8a`) is the ONLY voice-generation engine.
 * - Android System TextToSpeech, Chatterbox, and F5-Hindi have been completely removed with zero fallback.
 */
object HinglishTtsNormalizer {

    const val VOXCPM2_ENGINE_ID = "VoxCPM2"
    const val VOXCPM2_MODEL_ID = "voxcpm2_gguf"
    const val VOXCPM2_MODEL_VERSION = "OpenBMB/VoxCPM2 (BaseLM-Q4_K_M + Acoustic-F16 GGUF)"
    const val VOXCPM2_NATIVE_SAMPLE_RATE_HZ = 48000
    const val DEFAULT_CFG_VALUE = 2.0f
    const val DEFAULT_INFERENCE_STEPS = 10

    val AVAILABLE_TTS_ENGINES = listOf(
        TtsEngineDescriptor(
            engineId = VOXCPM2_ENGINE_ID,
            displayName = "VoxCPM2 (On-Device Neural TTS — 48 kHz GGUF)",
            modelVersion = VOXCPM2_MODEL_VERSION,
            licenseName = "Apache-2.0",
            runtimeType = VerifiedModelCatalog.RUNTIME_LLAMA_CPP_OMNI_GGUF,
            isSupportedOnAndroid = true,
            isExperimentalArchived = false,
            supportsVoiceCloning = true,
            supportsReferenceAudio = true,
            supportsNeuralEmotionControl = true,
            supportedLanguages = "30 languages incl. Hindi (hi), English (en), Japanese (ja) — Mixed-Script Hindi-English supported",
            outputSampleRateHz = VOXCPM2_NATIVE_SAMPLE_RATE_HZ,
            supportedEmotions = listOf(
                "NEUTRAL",
                "CALM",
                "EXCITED",
                "ANGRY",
                "SAD",
                "FEARFUL",
                "HAPPY",
                "SHOUTING",
                "WHISPERING"
            ),
            statusWarning = "Requires arm64-v8a Android device (~4 GB+ RAM headroom) and both verified VoxCPM2 GGUF files (2.83 GB total) downloaded in Model Library. Voice cloning runs ONLY when rights consent is explicitly confirmed on the speaker profile."
        )
    )

    fun descriptorFor(engineId: String): TtsEngineDescriptor {
        return AVAILABLE_TTS_ENGINES.firstOrNull { it.engineId.equals(engineId, ignoreCase = true) }
            ?: AVAILABLE_TTS_ENGINES.first()
    }

    /**
     * Generates the internal TTS pronunciation representation while keeping the canonical
     * Mixed-Script Hindi-English display text completely untouched.
     */
    fun normalizeForTtsPronunciation(
        displayMixedScriptText: String,
        dictionaries: List<DictionaryEntryEntity>,
        projectId: Long? = null,
        animeSeriesName: String? = null
    ): String {
        if (displayMixedScriptText.isBlank()) return ""
        val resolved = if (projectId != null || !animeSeriesName.isNullOrBlank()) {
            MixedScriptLanguageEngine.resolveScopedDictionaries(dictionaries, projectId, animeSeriesName)
        } else {
            dictionaries
        }
        return MixedScriptLanguageEngine.buildTtsPronunciationText(displayMixedScriptText, resolved)
    }

    /**
     * Produces the clean speakable pronunciation string sent to VoxCPM2.
     * Applies dictionary pronunciation overrides with longest-phrase boundary matching
     * without mutating the canonical Devanagari + English display/subtitle text.
     */
    fun prepareSpeakableText(
        displayMixedScriptText: String,
        dictionaries: List<DictionaryEntryEntity>,
        projectId: Long? = null,
        animeSeriesName: String? = null
    ): String {
        return normalizeForTtsPronunciation(
            displayMixedScriptText = displayMixedScriptText,
            dictionaries = dictionaries,
            projectId = projectId,
            animeSeriesName = animeSeriesName
        )
    }

    /**
     * Builds the native VoxCPM2 parenthesized natural-language style/emotion prefix
     * (verified in upstream `OpenBMB/VoxCPM` and `llama.cpp-omni` `voxcpm2_cli.cpp`).
     *
     * Used in standalone `generate()` and controllable voice cloning `generate_with_clone()`.
     * Never applied to visible display/subtitle text, and never used in continuation cloning
     * where delivery style comes directly from the prompt reference clip.
     *
     * Returns empty string when emotion is NEUTRAL and speakingStyle has no explicit cue.
     */
    fun buildVoxCpm2EmotionControlPrefix(
        emotion: String,
        speakingStyle: String = ""
    ): String {
        val emotionCue = when (emotion.trim().uppercase()) {
            "ANGRY" -> "angry, intense, sharp tone"
            "SAD" -> "sad, soft, melancholic tone"
            "HAPPY" -> "happy, warm, upbeat tone"
            "EXCITED" -> "excited, energetic, fast-paced tone"
            "FEARFUL" -> "fearful, tense, trembling tone"
            "CALM" -> "calm, steady, composed tone"
            "SHOUTING" -> "shouting, loud, forceful intense voice"
            "WHISPERING" -> "whispering, quiet, breathy intimate voice"
            else -> ""
        }

        val cleanStyle = speakingStyle.trim()
            .takeIf {
                it.isNotBlank() &&
                    !it.equals("Natural", ignoreCase = true) &&
                    !it.equals("Neutral", ignoreCase = true) &&
                    !it.equals("Conversational", ignoreCase = true)
            }
            ?.replace("(", "")
            ?.replace(")", "")
            ?.take(48)
            .orEmpty()

        val parts = listOf(emotionCue, cleanStyle).filter { it.isNotBlank() }
        if (parts.isEmpty()) return ""
        return "(${parts.joinToString(", ")})"
    }

    /**
     * Composes the final internal text passed to VoxCPM2's tokenizer/LM while keeping the
     * visible Mixed-Script display text completely separate.
     */
    fun composeVoxCpm2InputText(
        pronunciationText: String,
        emotion: String,
        speakingStyle: String,
        applyStylePrefix: Boolean
    ): Pair<String, Boolean> {
        val cleanText = pronunciationText.trim()
        if (cleanText.isEmpty() || !applyStylePrefix) return cleanText to false
        val prefix = buildVoxCpm2EmotionControlPrefix(emotion, speakingStyle)
        if (prefix.isEmpty()) return cleanText to false
        return "$prefix$cleanText" to true
    }
}
