package com.example.engine

import android.app.ActivityManager
import android.content.Context
import com.example.data.local.DictionaryEntryEntity
import com.example.data.local.SpeakerProfileEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

enum class VoxCpm2RuntimeState {
    UNINITIALIZED,
    DEVICE_INCOMPATIBLE,
    MODEL_NOT_DOWNLOADED,
    LOADING_MODELS,
    READY,
    GENERATING,
    UNLOADING,
    ERROR
}

enum class VoxCpm2CloningMode(val label: String) {
    NONE("Standalone Voice (No Cloning)"),
    CONTROLLABLE_CLONE("Consented Controllable Voice Cloning"),
    CONTINUATION("Consented Continuation Voice Cloning")
}

data class VoxCpm2CloningDecision(
    val mode: VoxCpm2CloningMode,
    val referenceWavPath: String?,
    val referenceTranscript: String?,
    val reason: String
)

data class VoxCpm2RuntimeUiState(
    val state: VoxCpm2RuntimeState = VoxCpm2RuntimeState.UNINITIALIZED,
    val isNativeLoaded: Boolean = false,
    val isArm64Supported: Boolean = VoxCpm2NativeBridge.isArm64V8aDevice(),
    val deviceAbis: String = VoxCpm2NativeBridge.deviceAbiSummary(),
    val loadedModelDir: String = "",
    val activeNote: String = "VoxCPM2 runtime idle (loads on demand when generating).",
    val lastError: String? = null,
    val availableRamMb: Long = 0L,
    val totalRamMb: Long = 0L
)

/**
 * Single managed on-device VoxCPM2 native runtime (`tc-mb/llama.cpp-omni` via `libvoxcpm2_jni.so`).
 *
 * Enforces:
 * - Serialized single-thread native access (`limitedParallelism(1)` + `Mutex`) so init, inference,
 *   and release never race on the native `VoxCPM2Runtime` instance.
 * - Strict consent gating: reference WAV voice cloning is ONLY enabled when
 *   `speakerProfile.rightsConsentConfirmed == true` AND the reference WAV passes strict PCM validation.
 * - Zero fallback: if VoxCPM2 is missing, incompatible, low on RAM, or fails native inference,
 *   returns an explicit `Result.failure(...)` and NEVER falls back to Android System TTS.
 * - Honest audio post-processing: validates every 48 kHz generated WAV strictly, genuinely resamples
 *   when project master sample rate != 48000 Hz, and aligns timing via WSOLA without mutating headers.
 */
class VoxCpm2TtsEngine(private val context: Context) {

    @OptIn(ExperimentalCoroutinesApi::class)
    private val nativeDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val runtimeMutex = Mutex()

    @Volatile
    private var loadedBaseLmPath: String = ""

    @Volatile
    private var loadedAcousticPath: String = ""

    private val _uiState = MutableStateFlow(buildInitialUiState())
    val uiState: StateFlow<VoxCpm2RuntimeUiState> = _uiState.asStateFlow()

    private fun buildInitialUiState(): VoxCpm2RuntimeUiState {
        val (availMb, totalMb) = queryMemoryMb()
        val arm64 = VoxCpm2NativeBridge.isArm64V8aDevice()
        return if (!arm64) {
            VoxCpm2RuntimeUiState(
                state = VoxCpm2RuntimeState.DEVICE_INCOMPATIBLE,
                isNativeLoaded = false,
                isArm64Supported = false,
                activeNote = "Incompatible device ABI (${VoxCpm2NativeBridge.deviceAbiSummary()}). Requires arm64-v8a.",
                lastError = "VoxCPM2 native GGUF runtime requires an arm64-v8a Android device.",
                availableRamMb = availMb,
                totalRamMb = totalMb
            )
        } else {
            VoxCpm2RuntimeUiState(
                state = VoxCpm2RuntimeState.UNINITIALIZED,
                isNativeLoaded = false,
                isArm64Supported = true,
                activeNote = "VoxCPM2 ready to initialize once both verified GGUF files are downloaded.",
                availableRamMb = availMb,
                totalRamMb = totalMb
            )
        }
    }

    fun getDefaultModelDirectory(): File {
        return File(File(context.filesDir, "verified_models"), VerifiedModelCatalog.VOXCPM2_MODEL_ID)
    }

    fun resolveModelFiles(modelDir: File = getDefaultModelDirectory()): Pair<File, File> {
        return File(modelDir, VerifiedModelCatalog.VOXCPM2_BASE_LM_FILENAME) to
            File(modelDir, VerifiedModelCatalog.VOXCPM2_ACOUSTIC_FILENAME)
    }

    fun areModelFilesPresentAndSized(modelDir: File = getDefaultModelDirectory()): Boolean {
        val (baseLm, acoustic) = resolveModelFiles(modelDir)
        return baseLm.exists() && baseLm.length() == VerifiedModelCatalog.VOXCPM2_BASE_LM_BYTES &&
            acoustic.exists() && acoustic.length() == VerifiedModelCatalog.VOXCPM2_ACOUSTIC_BYTES
    }

    private fun queryMemoryMb(): Pair<Long, Long> {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                (info.availMem / (1024L * 1024L)) to (info.totalMem / (1024L * 1024L))
            } else {
                0L to 0L
            }
        } catch (_: Exception) {
            0L to 0L
        }
    }

    private fun checkMemoryHeadroom(): Result<Unit> {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return Result.failure(IllegalStateException("Android memory information is unavailable; refusing to load the multi-gigabyte VoxCPM2 model without a RAM check."))
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            val availMb = info.availMem / (1024L * 1024L)
            val totalMb = info.totalMem / (1024L * 1024L)
            if (info.lowMemory || info.availMem < MIN_AVAILABLE_RAM_BYTES) {
                return Result.failure(
                    IllegalStateException(
                        "Insufficient free RAM to load VoxCPM2 (~2.83 GB GGUF weights): " +
                            "$availMb MB available of $totalMb MB total (minimum ${MIN_AVAILABLE_RAM_BYTES / (1024L * 1024L)} MB free required). " +
                            "Close background apps and retry."
                    )
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(IllegalStateException(
                "Unable to verify free RAM before loading VoxCPM2: ${e.localizedMessage ?: e.javaClass.simpleName}"
            ))
        }
    }

    private fun computeOptimalThreadCount(): Int {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        // Reserve 1-2 cores for UI/OS stability while using performance cores for GGUF inference
        return (cores - 2).coerceIn(2, 6)
    }

    /**
     * Loads and verifies both GGUF artifacts inside the native `VoxCPM2Runtime`, validates native
     * 48 kHz sample rate reporting, and then cleanly releases native RAM so Model Library verification
     * does not hold ~2.8 GB resident while idle.
     */
    suspend fun verifyModelLoadable(
        baseLmFile: File,
        acousticFile: File
    ): Result<String> = withContext(nativeDispatcher) {
        runtimeMutex.withLock {
            val libRes = VoxCpm2NativeBridge.ensureNativeLibraryLoaded()
            if (libRes.isFailure) {
                val err = libRes.exceptionOrNull()?.localizedMessage ?: "Native library unavailable."
                updateState(
                    state = if (!VoxCpm2NativeBridge.isArm64V8aDevice()) {
                        VoxCpm2RuntimeState.DEVICE_INCOMPATIBLE
                    } else {
                        VoxCpm2RuntimeState.ERROR
                    },
                    isNativeLoaded = false,
                    note = err,
                    error = err
                )
                return@withLock Result.failure(libRes.exceptionOrNull()!!)
            }

            if (!baseLmFile.exists() || baseLmFile.length() != VerifiedModelCatalog.VOXCPM2_BASE_LM_BYTES) {
                val msg = "Missing or incomplete ${VerifiedModelCatalog.VOXCPM2_BASE_LM_FILENAME} (${baseLmFile.length()} B vs ${VerifiedModelCatalog.VOXCPM2_BASE_LM_BYTES} B)."
                updateState(VoxCpm2RuntimeState.MODEL_NOT_DOWNLOADED, false, msg, msg)
                return@withLock Result.failure(IllegalStateException(msg))
            }
            if (!acousticFile.exists() || acousticFile.length() != VerifiedModelCatalog.VOXCPM2_ACOUSTIC_BYTES) {
                val msg = "Missing or incomplete ${VerifiedModelCatalog.VOXCPM2_ACOUSTIC_FILENAME} (${acousticFile.length()} B vs ${VerifiedModelCatalog.VOXCPM2_ACOUSTIC_BYTES} B)."
                updateState(VoxCpm2RuntimeState.MODEL_NOT_DOWNLOADED, false, msg, msg)
                return@withLock Result.failure(IllegalStateException(msg))
            }

            // If already loaded with the exact same verified files, confirm live native state
            if (VoxCpm2NativeBridge.nativeIsLoaded() &&
                loadedBaseLmPath == baseLmFile.absolutePath &&
                loadedAcousticPath == acousticFile.absolutePath
            ) {
                val sr = VoxCpm2NativeBridge.nativeGetSampleRate()
                if (sr == HinglishTtsNormalizer.VOXCPM2_NATIVE_SAMPLE_RATE_HZ) {
                    updateState(
                        state = VoxCpm2RuntimeState.READY,
                        isNativeLoaded = true,
                        note = "VoxCPM2 native runtime active (${sr} Hz, arm64-v8a).",
                        error = null,
                        loadedDir = baseLmFile.parentFile?.absolutePath.orEmpty()
                    )
                    return@withLock Result.success("Native VoxCPM2 runtime active (${sr} Hz)")
                }
            }

            val memRes = checkMemoryHeadroom()
            if (memRes.isFailure) {
                val msg = memRes.exceptionOrNull()?.localizedMessage ?: "Low memory"
                updateState(VoxCpm2RuntimeState.ERROR, false, msg, msg)
                return@withLock Result.failure(memRes.exceptionOrNull()!!)
            }

            if (VoxCpm2NativeBridge.nativeIsLoaded()) {
                VoxCpm2NativeBridge.nativeFree()
                loadedBaseLmPath = ""
                loadedAcousticPath = ""
            }

            updateState(
                state = VoxCpm2RuntimeState.LOADING_MODELS,
                isNativeLoaded = false,
                note = "Initializing native VoxCPM2 GGUF runtime (BaseLM Q4_K_M + Acoustic F16)...",
                error = null
            )

            val threads = computeOptimalThreadCount()
            val ok = VoxCpm2NativeBridge.nativeInit(
                baseLmPath = baseLmFile.absolutePath,
                acousticPath = acousticFile.absolutePath,
                nThreads = threads
            )
            if (!ok) {
                val nativeErr = VoxCpm2NativeBridge.nativeGetLastError().ifBlank { "Native VoxCPM2Runtime::init returned false." }
                VoxCpm2NativeBridge.nativeFree()
                updateState(VoxCpm2RuntimeState.ERROR, false, "Initialization failed: $nativeErr", nativeErr)
                return@withLock Result.failure(IllegalStateException("VoxCPM2 native init failed: $nativeErr"))
            }

            val sampleRate = VoxCpm2NativeBridge.nativeGetSampleRate()
            // Release after verification so idle Model Library doesn't keep 2.83 GB locked in RAM
            VoxCpm2NativeBridge.nativeFree()
            loadedBaseLmPath = ""
            loadedAcousticPath = ""

            if (sampleRate != HinglishTtsNormalizer.VOXCPM2_NATIVE_SAMPLE_RATE_HZ) {
                val msg = "Unexpected VoxCPM2 native sample rate: $sampleRate Hz (expected 48000 Hz)."
                updateState(VoxCpm2RuntimeState.ERROR, false, msg, msg)
                return@withLock Result.failure(IllegalStateException(msg))
            }

            updateState(
                state = VoxCpm2RuntimeState.UNINITIALIZED,
                isNativeLoaded = false,
                note = "VoxCPM2 verified (${sampleRate} Hz, $threads threads). Ready to load on demand.",
                error = null,
                loadedDir = baseLmFile.parentFile?.absolutePath.orEmpty()
            )
            Result.success("Native VoxCPM2 runtime verified (${sampleRate} Hz, arm64-v8a)")
        }
    }

    /**
     * Lazily ensures the native runtime is loaded with verified GGUF weights.
     * Must only be called while holding `runtimeMutex` on `nativeDispatcher`.
     */
    private fun ensureLoadedLocked(modelDir: File): Result<Unit> {
        val libRes = VoxCpm2NativeBridge.ensureNativeLibraryLoaded()
        if (libRes.isFailure) {
            val err = libRes.exceptionOrNull()?.localizedMessage ?: "VoxCPM2 native library unavailable."
            updateState(
                state = if (!VoxCpm2NativeBridge.isArm64V8aDevice()) {
                    VoxCpm2RuntimeState.DEVICE_INCOMPATIBLE
                } else {
                    VoxCpm2RuntimeState.ERROR
                },
                isNativeLoaded = false,
                note = err,
                error = err
            )
            return Result.failure(libRes.exceptionOrNull()!!)
        }

        val (baseLm, acoustic) = resolveModelFiles(modelDir)
        if (!baseLm.exists() || baseLm.length() != VerifiedModelCatalog.VOXCPM2_BASE_LM_BYTES ||
            !acoustic.exists() || acoustic.length() != VerifiedModelCatalog.VOXCPM2_ACOUSTIC_BYTES
        ) {
            val msg = "VoxCPM2 model files are missing or incomplete. Open Model Library and download & verify VoxCPM2 (2.83 GB) before generating voices."
            updateState(VoxCpm2RuntimeState.MODEL_NOT_DOWNLOADED, false, msg, msg)
            return Result.failure(IllegalStateException(msg))
        }

        if (VoxCpm2NativeBridge.nativeIsLoaded() &&
            loadedBaseLmPath == baseLm.absolutePath &&
            loadedAcousticPath == acoustic.absolutePath
        ) {
            return Result.success(Unit)
        }

        val memRes = checkMemoryHeadroom()
        if (memRes.isFailure) {
            val msg = memRes.exceptionOrNull()?.localizedMessage ?: "Low device memory."
            updateState(VoxCpm2RuntimeState.ERROR, false, msg, msg)
            return Result.failure(memRes.exceptionOrNull()!!)
        }

        if (VoxCpm2NativeBridge.nativeIsLoaded()) {
            VoxCpm2NativeBridge.nativeFree()
            loadedBaseLmPath = ""
            loadedAcousticPath = ""
        }

        updateState(
            state = VoxCpm2RuntimeState.LOADING_MODELS,
            isNativeLoaded = false,
            note = "Loading VoxCPM2 weights into native memory (BaseLM Q4_K_M + Acoustic F16)...",
            error = null
        )

        val threads = computeOptimalThreadCount()
        val ok = VoxCpm2NativeBridge.nativeInit(
            baseLmPath = baseLm.absolutePath,
            acousticPath = acoustic.absolutePath,
            nThreads = threads
        )
        if (!ok) {
            val err = VoxCpm2NativeBridge.nativeGetLastError().ifBlank { "VoxCPM2Runtime::init failed." }
            VoxCpm2NativeBridge.nativeFree()
            updateState(VoxCpm2RuntimeState.ERROR, false, "VoxCPM2 load failed: $err", err)
            return Result.failure(IllegalStateException("VoxCPM2 failed to initialize: $err"))
        }

        loadedBaseLmPath = baseLm.absolutePath
        loadedAcousticPath = acoustic.absolutePath
        updateState(
            state = VoxCpm2RuntimeState.READY,
            isNativeLoaded = true,
            note = "VoxCPM2 loaded & ready (48 kHz, $threads threads).",
            error = null,
            loadedDir = modelDir.absolutePath
        )
        return Result.success(Unit)
    }

    /**
     * Synthesizes a single Hindi-English dialogue line using ONLY on-device VoxCPM2.
     *
     * - Applies dictionary pronunciation guidance without altering `displayMixedScriptText`.
     * - Enables reference WAV voice cloning ONLY when `speakerProfile.rightsConsentConfirmed == true`
     *   and the reference WAV passes strict PCM validation.
     * - Applies VoxCPM2 parenthesized natural-language style/emotion prefix in standalone and
     *   controllable-cloning modes.
     * - Validates generated 48 kHz WAV strictly, genuinely resamples if `targetSampleRateHz != 48000`,
     *   and aligns duration via WSOLA without mutating WAV headers.
     */
    suspend fun synthesizeDialogueToWav(
        dialogueId: String,
        displayMixedScriptText: String,
        dictionaries: List<DictionaryEntryEntity>,
        projectId: Long?,
        animeSeriesName: String?,
        speakerProfile: SpeakerProfileEntity,
        emotion: String,
        speakingStyle: String,
        targetDurationMs: Long,
        targetSampleRateHz: Int,
        outputFile: File,
        cfgValue: Float = HinglishTtsNormalizer.DEFAULT_CFG_VALUE,
        inferenceSteps: Int = HinglishTtsNormalizer.DEFAULT_INFERENCE_STEPS,
        modelDir: File = getDefaultModelDirectory()
    ): Result<SynthesizedDialogueResult> = withContext(nativeDispatcher) {
        if (displayMixedScriptText.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Cannot synthesize blank dialogue text for $dialogueId."))
        }

        val effectiveCfg = cfgValue.coerceIn(1.0f, 4.0f)
        val effectiveSteps = inferenceSteps.coerceIn(4, 20)
        val safeTargetRate = targetSampleRateHz.takeIf { it in 8000..96000 }
            ?: HinglishTtsNormalizer.VOXCPM2_NATIVE_SAMPLE_RATE_HZ

        // Keep canonical display text separate from internal VoxCPM2 pronunciation string
        val pronunciationText = HinglishTtsNormalizer.prepareSpeakableText(
            displayMixedScriptText = displayMixedScriptText,
            dictionaries = dictionaries,
            projectId = projectId,
            animeSeriesName = animeSeriesName
        ).ifBlank { displayMixedScriptText.trim() }

        val cloningDecision = resolveCloningDecision(speakerProfile)
        val applyStylePrefix = cloningDecision.mode != VoxCpm2CloningMode.CONTINUATION
        val (voxInputText, stylePrefixApplied) = HinglishTtsNormalizer.composeVoxCpm2InputText(
            pronunciationText = pronunciationText,
            emotion = emotion,
            speakingStyle = speakingStyle.ifBlank { speakerProfile.speakingStyle },
            applyStylePrefix = applyStylePrefix
        )

        val estMaxSteps = computeMaxDecodeSteps(
            targetDurationMs = targetDurationMs,
            textLength = pronunciationText.length
        )

        outputFile.parentFile?.mkdirs()
        val rawTempWav = File(
            outputFile.parentFile,
            "${outputFile.nameWithoutExtension}_voxcpm2_raw_${System.nanoTime()}.wav"
        )

        try {
            val nativeOk = runtimeMutex.withLock {
                val loadRes = ensureLoadedLocked(modelDir)
                if (loadRes.isFailure) {
                    return@withLock Result.failure<Unit>(loadRes.exceptionOrNull()!!)
                }

                updateState(
                    state = VoxCpm2RuntimeState.GENERATING,
                    isNativeLoaded = true,
                    note = "Synthesizing $dialogueId (${speakerProfile.characterName}) • ${cloningDecision.mode.label}...",
                    error = null,
                    loadedDir = modelDir.absolutePath
                )

                val ok = VoxCpm2NativeBridge.nativeGenerate(
                    text = voxInputText,
                    cfgValue = effectiveCfg,
                    inferenceSteps = effectiveSteps,
                    maxSteps = estMaxSteps,
                    refWavPath = cloningDecision.referenceWavPath,
                    refTranscript = cloningDecision.referenceTranscript,
                    outputWavPath = rawTempWav.absolutePath
                )
                if (!ok) {
                    val nativeErr = VoxCpm2NativeBridge.nativeGetLastError()
                        .ifBlank { "Native VoxCPM2 generation returned false." }
                    val isCancelled = nativeErr.contains("cancel", ignoreCase = true)
                    updateState(
                        state = if (VoxCpm2NativeBridge.nativeIsLoaded()) VoxCpm2RuntimeState.READY else VoxCpm2RuntimeState.ERROR,
                        isNativeLoaded = VoxCpm2NativeBridge.nativeIsLoaded(),
                        note = if (isCancelled) "Generation cancelled." else "Generation failed on $dialogueId: $nativeErr",
                        error = if (isCancelled) null else nativeErr,
                        loadedDir = modelDir.absolutePath
                    )
                    if (isCancelled) {
                        return@withLock Result.failure<Unit>(CancellationException("VoxCPM2 generation cancelled."))
                    }
                    return@withLock Result.failure<Unit>(IllegalStateException("VoxCPM2 synthesis failed for $dialogueId: $nativeErr"))
                }

                updateState(
                    state = VoxCpm2RuntimeState.READY,
                    isNativeLoaded = true,
                    note = "VoxCPM2 loaded & ready (48 kHz).",
                    error = null,
                    loadedDir = modelDir.absolutePath
                )
                Result.success(Unit)
            }

            if (nativeOk.isFailure) {
                rawTempWav.delete()
                val err = nativeOk.exceptionOrNull()!!
                if (err is CancellationException) throw err
                return@withContext Result.failure(err)
            }

            // Strictly validate the raw 48 kHz WAV emitted by VoxCPM2
            val rawValidation = AudioDspEngine.validateAudioFileStrict(rawTempWav)
            if (rawValidation.isFailure) {
                rawTempWav.delete()
                return@withContext Result.failure(
                    IllegalStateException(
                        "VoxCPM2 emitted invalid WAV for $dialogueId: ${rawValidation.exceptionOrNull()?.localizedMessage}"
                    )
                )
            }
            val rawMetrics = rawValidation.getOrThrow()
            if (rawMetrics.sampleCount <= 0L || rawMetrics.durationMs <= 0L) {
                rawTempWav.delete()
                return@withContext Result.failure(
                    IllegalStateException("VoxCPM2 produced 0 ms / empty PCM audio for $dialogueId.")
                )
            }
            if (rawMetrics.peakDbfs <= -65.0f) {
                rawTempWav.delete()
                return@withContext Result.failure(
                    IllegalStateException("VoxCPM2 produced near-silent audio (${rawMetrics.peakDbfs} dBFS) for $dialogueId.")
                )
            }

            // Read PCM, normalize to mono, genuinely resample only when target rate != native 48 kHz,
            // and apply WSOLA timing sync if needed (never rewrite WAV header rate without resampling!)
            val rawBuffer = AudioDspEngine.readWavFileStrict(rawTempWav).getOrElse { err ->
                rawTempWav.delete()
                return@withContext Result.failure(err)
            }
            val monoRaw = if (rawBuffer.channels != 1) AudioDspEngine.toMono(rawBuffer) else rawBuffer
            val rateMatched = if (monoRaw.sampleRateHz != safeTargetRate) {
                AudioDspEngine.resampleMono(monoRaw, safeTargetRate)
            } else {
                monoRaw
            }

            val rawDurationMs = rateMatched.durationMs
            val deviationMs = abs(rawDurationMs - targetDurationMs)
            val (finalBuffer, stretchRatio, syncStatus) = if (targetDurationMs >= 250L && deviationMs > 80L && rawDurationMs > 0L) {
                val naturalRatio = targetDurationMs.toFloat() / rawDurationMs.toFloat()
                val clampedTargetMs = when {
                    naturalRatio < 0.78f -> (rawDurationMs * 0.78f).toLong().coerceAtLeast(200L)
                    naturalRatio > 1.28f -> (rawDurationMs * 1.28f).toLong()
                    else -> targetDurationMs
                }
                val (stretched, appliedRatio) = AudioDspEngine.timeStretchPcm(rateMatched, clampedTargetMs)
                val status = if (naturalRatio < 0.78f || naturalRatio > 1.28f) {
                    "NEEDS_ADAPTATION"
                } else {
                    "TIME_STRETCHED"
                }
                Triple(stretched, appliedRatio, status)
            } else {
                Triple(rateMatched, 1.0f, "ALIGNED")
            }

            AudioDspEngine.writeWavFile(outputFile, finalBuffer)
            rawTempWav.delete()

            val finalValidation = AudioDspEngine.validateAudioFileStrict(outputFile)
            if (finalValidation.isFailure) {
                return@withContext Result.failure(
                    IllegalStateException(
                        "Post-processed WAV validation failed for $dialogueId: ${finalValidation.exceptionOrNull()?.localizedMessage}"
                    )
                )
            }
            val finalMetrics = finalValidation.getOrThrow()
            val verifiedSyncStatus = when {
                targetDurationMs < 250L -> syncStatus
                !FinalVerificationAgent.isDialogueDurationWithinTolerance(
                    actualDurationMs = finalMetrics.durationMs,
                    targetDurationMs = targetDurationMs
                ) -> {
                    outputFile.delete()
                    return@withContext Result.failure(
                        IllegalStateException(
                            "VoxCPM2 could not synchronize $dialogueId within " +
                                "${FinalVerificationAgent.DIALOGUE_SYNC_TOLERANCE_MS} ms " +
                                "(actual ${finalMetrics.durationMs} ms; target ${targetDurationMs} ms). " +
                                "The line was not marked as successfully generated."
                        )
                    )
                }
                syncStatus == "NEEDS_ADAPTATION" -> "WITHIN_TOLERANCE_LIMITED_STRETCH"
                else -> syncStatus
            }

            val paramsSummary = buildString {
                append("mode=").append(cloningDecision.mode.name)
                append(", cfg=").append("%.2f".format(effectiveCfg))
                append(", steps=").append(effectiveSteps)
                append(", maxSteps=").append(estMaxSteps)
                append(", nativeSr=").append(rawMetrics.sampleRateHz).append("Hz")
                if (finalMetrics.sampleRateHz != rawMetrics.sampleRateHz) {
                    append("->resampled=").append(finalMetrics.sampleRateHz).append("Hz")
                }
                append(", finalSync=").append(verifiedSyncStatus)
                append(", stylePrefix=").append(if (stylePrefixApplied) "YES" else "NO")
            }

            Result.success(
                SynthesizedDialogueResult(
                    outputFile = outputFile,
                    visibleRomanHinglish = displayMixedScriptText,
                    internalNormalizedPhonetic = voxInputText,
                    actualDurationMs = finalMetrics.durationMs,
                    timeStretchRatio = stretchRatio,
                    peakDbfs = finalMetrics.peakDbfs,
                    engineUsed = HinglishTtsNormalizer.VOXCPM2_ENGINE_ID,
                    modelVersion = HinglishTtsNormalizer.VOXCPM2_MODEL_VERSION,
                    sampleRateHz = finalMetrics.sampleRateHz,
                    cloningUsed = cloningDecision.mode != VoxCpm2CloningMode.NONE,
                    emotionControlSupported = stylePrefixApplied,
                    generationParamsSummary = paramsSummary,
                    syncStatus = verifiedSyncStatus
                )
            )
        } catch (ce: CancellationException) {
            rawTempWav.delete()
            throw ce
        } catch (e: Exception) {
            rawTempWav.delete()
            Result.failure(e)
        }
    }

    /**
     * Thread-safe cooperative cancellation of any in-flight native VoxCPM2 synthesis.
     */
    fun cancelActiveGeneration() {
        if (VoxCpm2NativeBridge.isNativeLibraryLoaded()) {
            try {
                VoxCpm2NativeBridge.nativeRequestCancel()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Safely cancels active inference and frees native VoxCPM2 weights (~2.83 GB RAM).
     */
    suspend fun unloadModel(reason: String = "Manual unload") = withContext(nativeDispatcher) {
        cancelActiveGeneration()
        runtimeMutex.withLock {
            if (!VoxCpm2NativeBridge.isNativeLibraryLoaded()) {
                loadedBaseLmPath = ""
                loadedAcousticPath = ""
                return@withLock
            }
            if (VoxCpm2NativeBridge.nativeIsLoaded()) {
                updateState(
                    state = VoxCpm2RuntimeState.UNLOADING,
                    isNativeLoaded = true,
                    note = "Releasing VoxCPM2 native memory ($reason)...",
                    error = null
                )
                try {
                    VoxCpm2NativeBridge.nativeFree()
                } catch (_: Throwable) {
                }
            }
            loadedBaseLmPath = ""
            loadedAcousticPath = ""
            updateState(
                state = if (VoxCpm2NativeBridge.isArm64V8aDevice()) {
                    VoxCpm2RuntimeState.UNINITIALIZED
                } else {
                    VoxCpm2RuntimeState.DEVICE_INCOMPATIBLE
                },
                isNativeLoaded = false,
                note = "VoxCPM2 unloaded ($reason). Memory released.",
                error = null
            )
        }
    }

    /**
     * Best-effort non-blocking release hook for Activity `onTrimMemory` / `onLowMemory` / `onCleared`.
     */
    fun requestEmergencyUnloadSync(reason: String) {
        cancelActiveGeneration()
        if (runtimeMutex.tryLock()) {
            try {
                if (VoxCpm2NativeBridge.isNativeLibraryLoaded() && VoxCpm2NativeBridge.nativeIsLoaded()) {
                    VoxCpm2NativeBridge.nativeFree()
                }
                loadedBaseLmPath = ""
                loadedAcousticPath = ""
                updateState(
                    state = VoxCpm2RuntimeState.UNINITIALIZED,
                    isNativeLoaded = false,
                    note = "VoxCPM2 unloaded ($reason).",
                    error = null
                )
            } catch (_: Throwable) {
            } finally {
                runtimeMutex.unlock()
            }
        }
    }

    private fun updateState(
        state: VoxCpm2RuntimeState,
        isNativeLoaded: Boolean,
        note: String,
        error: String?,
        loadedDir: String = _uiState.value.loadedModelDir
    ) {
        val (availMb, totalMb) = queryMemoryMb()
        _uiState.value = VoxCpm2RuntimeUiState(
            state = state,
            isNativeLoaded = isNativeLoaded,
            isArm64Supported = VoxCpm2NativeBridge.isArm64V8aDevice(),
            deviceAbis = VoxCpm2NativeBridge.deviceAbiSummary(),
            loadedModelDir = loadedDir,
            activeNote = note,
            lastError = error,
            availableRamMb = availMb,
            totalRamMb = totalMb
        )
    }

    companion object {
        // Reserve enough free RAM for the ~2.83 GiB weights, bounded 4k KV cache and runtime
        // scratch buffers. A smaller threshold risks process death/OOM on an 8 GB phone.
        private const val MIN_AVAILABLE_RAM_BYTES = 3_500L * 1024L * 1024L

        /**
         * Strict consent-gated voice cloning decision.
         *
         * Auto-extracted anime dialogue clips default to `rightsConsentConfirmed = false` and are
         * NEVER treated as legal voice-cloning consent. Cloning activates ONLY when the user has
         * explicitly confirmed rights consent on the speaker profile AND the reference WAV exists
         * and passes strict PCM WAV validation.
         */
        fun resolveCloningDecision(speakerProfile: SpeakerProfileEntity): VoxCpm2CloningDecision {
            if (!speakerProfile.rightsConsentConfirmed) {
                return VoxCpm2CloningDecision(
                    mode = VoxCpm2CloningMode.NONE,
                    referenceWavPath = null,
                    referenceTranscript = null,
                    reason = "Voice cloning disabled: explicit rights consent not confirmed for ${speakerProfile.characterName}."
                )
            }
            val refPath = speakerProfile.voiceReferencePath.trim()
            if (refPath.isEmpty()) {
                return VoxCpm2CloningDecision(
                    mode = VoxCpm2CloningMode.NONE,
                    referenceWavPath = null,
                    referenceTranscript = null,
                    reason = "Voice cloning skipped: no reference WAV path configured."
                )
            }
            val refFile = File(refPath)
            val validation = AudioDspEngine.validateAudioFileStrict(refFile)
            val referenceDurationMs = validation.getOrNull()?.durationMs
            if (validation.isFailure || referenceDurationMs == null || referenceDurationMs !in 200L..30_000L) {
                val reasonDetail = validation.exceptionOrNull()?.localizedMessage
                    ?: "duration ${referenceDurationMs ?: 0L} ms is outside 200 ms–30 s"
                return VoxCpm2CloningDecision(
                    mode = VoxCpm2CloningMode.NONE,
                    referenceWavPath = null,
                    referenceTranscript = null,
                    reason = "Voice cloning skipped: reference WAV is invalid or outside the supported 200 ms–30 s window ($reasonDetail)."
                )
            }
            val transcript = speakerProfile.referenceTranscript.trim()
            return if (transcript.isNotEmpty()) {
                VoxCpm2CloningDecision(
                    mode = VoxCpm2CloningMode.CONTINUATION,
                    referenceWavPath = refFile.absolutePath,
                    referenceTranscript = transcript,
                    reason = "Consented continuation cloning active (${refFile.name}, ${validation.getOrThrow().durationMs} ms + reference transcript)."
                )
            } else {
                VoxCpm2CloningDecision(
                    mode = VoxCpm2CloningMode.CONTROLLABLE_CLONE,
                    referenceWavPath = refFile.absolutePath,
                    referenceTranscript = null,
                    reason = "Consented controllable voice cloning active (${refFile.name}, ${validation.getOrThrow().durationMs} ms)."
                )
            }
        }

        internal fun computeMaxDecodeSteps(targetDurationMs: Long, textLength: Int): Int {
            // VoxCPM2's nominal LM rate is 6.25 Hz (~160 ms per latent patch).
            // The 18 steps/sec budget is deliberately more generous than nominal to allow
            // for text conditioning, pacing variance, and generation headroom.
            val fromDuration = ((targetDurationMs.coerceAtLeast(800L) / 1000.0) * 18.0 + 40.0).toInt()
            val fromText = (textLength * 1.4 + 35.0).toInt()
            return maxOf(fromDuration, fromText).coerceIn(45, 320)
        }
    }
}
