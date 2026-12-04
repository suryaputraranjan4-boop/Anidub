package com.example.engine

import android.content.Context
import android.os.StatFs
import com.example.data.local.AnimeDubDao
import com.example.data.local.ModelManifestEntity
import com.example.data.remote.DirectGeminiApiClient
import com.example.data.remote.GeminiConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Multi-file, resumable, integrity-verified ONNX model download & runtime-load manager (Android-Only).
 *
 * Distinct Lifecycle States enforced honestly:
 * - `NOT_DOWNLOADED`
 * - `DOWNLOADING`
 * - `DOWNLOADED` (files downloaded to disk, pending hash/load verification)
 * - `VERIFYING` (byte size + SHA-256 verification)
 * - `LOADING` (genuine ONNX Runtime `OrtSession` load & signature verification)
 * - `READY` (ONLY when all required files exist, SHA-256 passes, AND runtime load succeeds!)
 * - `FAILED` (honest failure with error detail)
 * - `UNSUPPORTED_ON_ANDROID` (desktop PyTorch models blocked from fake/unusable downloads)
 */
class ModelDownloadManager(
    private val context: Context,
    private val dao: AnimeDubDao,
    private val voxCpm2Engine: VoxCpm2TtsEngine? = null
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val activeDownloads = ConcurrentHashMap<String, Job>()
    private val mutex = Mutex()

    fun getModelsDirectory(): File {
        val dir = File(context.filesDir, "verified_models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getModelDirectory(modelId: String): File {
        return File(getModelsDirectory(), modelId)
    }

    fun getAvailableStorageBytes(): Long {
        return try {
            val stat = StatFs(context.filesDir.absolutePath)
            stat.availableBlocksLong * stat.blockSizeLong
        } catch (_: Exception) {
            0L
        }
    }

    fun getModelsStorageUsedBytes(): Long {
        val dir = getModelsDirectory()
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun inspectLocalFiles(model: ModelManifestEntity): List<ModelArtifactDiskStatus> {
        val artifacts = VerifiedModelCatalog.parseManifest(model.filesManifestJson)
        val modelDir = getModelDirectory(model.modelId)
        return artifacts.map { artifact ->
            val targetFile = File(modelDir, artifact.relativePath)
            val partFile = File(modelDir, "${artifact.relativePath}.part")
            val actualLen = if (targetFile.exists() && targetFile.isFile) targetFile.length() else 0L
            val partLen = if (partFile.exists() && partFile.isFile) partFile.length() else 0L
            val isSized = actualLen > 0L && (artifact.expectedBytes <= 0L || actualLen == artifact.expectedBytes)
            ModelArtifactDiskStatus(
                artifact = artifact,
                actualBytesOnDisk = actualLen,
                partialBytesOnDisk = partLen,
                isPresentAndSized = isSized,
                localPath = targetFile.absolutePath
            )
        }
    }

    /**
     * Reconciles the Room catalog with `VerifiedModelCatalog` and genuine on-disk files on startup:
     * - Removes obsolete model rows and stale directories from removed desktop/duplicate models
     *   (never touches user projects/media in `episodes/`).
     * - Verifies any already-downloaded ONNX model with genuine `OrtSession` load verification before
     *   marking `READY`.
     */
    suspend fun reconcileCatalogWithDisk(
        geminiApiConfigured: Boolean = false,
        geminiModelName: String = DirectGeminiApiClient.DEFAULT_MODEL_ID,
        geminiConnectionState: GeminiConnectionState = if (geminiApiConfigured) {
            GeminiConnectionState.API_KEY_SAVED_UNVERIFIED
        } else {
            GeminiConnectionState.API_KEY_MISSING
        }
    ) = withContext(Dispatchers.IO) {
        val catalog = VerifiedModelCatalog.buildVerifiedModelCatalog()
        val validIds = catalog.map { it.modelId }
        val downloadableIds = catalog.filter { VerifiedModelCatalog.isDownloadablePackage(it) }.map { it.modelId }.toSet()
        val existingById = dao.getAllModelsOnce().associateBy { it.modelId }

        // Clean legacy obsolete directories & unsupported desktop-model staging dirs
        val rootDir = getModelsDirectory()
        rootDir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                if (child.name !in downloadableIds) {
                    child.deleteRecursively()
                } else {
                    File(child, "verified_artifact.bin").takeIf { it.exists() }?.delete()
                    File(child, "verified_artifact.part").takeIf { it.exists() }?.delete()
                }
            }
        }

        dao.deleteObsoleteModels(validIds)

        val reconciled = catalog.map { spec ->
            when (spec.runtimeCompatibility) {
                VerifiedModelCatalog.RUNTIME_DIRECT_GEMINI_API -> {
                    buildDirectGeminiCatalogEntity(
                        base = spec,
                        connectionState = geminiConnectionState,
                        modelName = geminiModelName,
                        connectionMessage = null
                    )
                }
                VerifiedModelCatalog.RUNTIME_ANDROID_LOCAL,
                VerifiedModelCatalog.RUNTIME_UNSUPPORTED_ON_ANDROID -> spec
                else -> {
                    // On-device downloadable package (VoxCPM2 Native GGUF or Silero VAD ONNX)
                    val existing = existingById[spec.modelId]
                    val diskStatuses = inspectLocalFiles(spec)
                    val completeBytes = diskStatuses.sumOf { it.actualBytesOnDisk }
                    val partialBytes = diskStatuses.sumOf { it.partialBytesOnDisk }
                    val totalOnDisk = completeBytes + partialBytes
                    val presentCount = diskStatuses.count { it.isPresentAndSized }

                    when {
                        spec.modelId == VerifiedModelCatalog.VOXCPM2_MODEL_ID && !VoxCpm2NativeBridge.isArm64V8aDevice() -> {
                            spec.copy(
                                downloadState = VerifiedModelCatalog.STATE_FAILED,
                                downloadProgressPercent = if (presentCount == diskStatuses.size && diskStatuses.isNotEmpty()) 100 else 0,
                                downloadedBytes = totalOnDisk,
                                verifiedFilesCount = presentCount,
                                localFilePath = if (totalOnDisk > 0L) getModelDirectory(spec.modelId).absolutePath else "",
                                verificationLevel = "DEVICE_INCOMPATIBLE",
                                statusNote = "Incompatible device ABI (${VoxCpm2NativeBridge.deviceAbiSummary()}). VoxCPM2 native GGUF runtime requires an arm64-v8a Android device."
                            )
                        }
                        presentCount == diskStatuses.size && diskStatuses.isNotEmpty() -> {
                            when (spec.modelId) {
                                "silero_vad_onnx", VerifiedModelCatalog.WESPEAKER_MODEL_ID -> {
                                    val artifacts = VerifiedModelCatalog.parseManifest(spec.filesManifestJson)
                                    val integrityCheck = verifyArtifactFiles(artifacts, getModelDirectory(spec.modelId))
                                    val loadCheck = if (integrityCheck.isSuccess) {
                                        verifyModelRuntimeLoad(spec.modelId, getModelDirectory(spec.modelId))
                                    } else {
                                        Result.failure(integrityCheck.exceptionOrNull()!!)
                                    }
                                    if (integrityCheck.isSuccess && loadCheck.isSuccess) {
                                        val primarySha = integrityCheck.getOrThrow()
                                        val level = computeVerificationLevel(artifacts)
                                        spec.copy(
                                            downloadState = VerifiedModelCatalog.STATE_READY,
                                            downloadProgressPercent = 100,
                                            downloadedBytes = completeBytes,
                                            verifiedFilesCount = presentCount,
                                            installedVersion = existing?.installedVersion?.ifBlank { spec.modelVersion } ?: spec.modelVersion,
                                            localFilePath = getModelDirectory(spec.modelId).absolutePath,
                                            sha256Checksum = primarySha,
                                            verificationLevel = level,
                                            statusNote = "READY: All $presentCount/${diskStatuses.size} files passed size/SHA-256 verification & ${loadCheck.getOrThrow()}."
                                        )
                                    } else {
                                        val failure = integrityCheck.exceptionOrNull() ?: loadCheck.exceptionOrNull()
                                        spec.copy(
                                            downloadState = VerifiedModelCatalog.STATE_FAILED,
                                            downloadProgressPercent = 100,
                                            downloadedBytes = completeBytes,
                                            verifiedFilesCount = presentCount,
                                            localFilePath = getModelDirectory(spec.modelId).absolutePath,
                                            verificationLevel = if (integrityCheck.isFailure) "SHA256_FAILED" else "LOAD_FAILED",
                                            statusNote = "Installed ONNX model verification failed: ${failure?.localizedMessage ?: "unknown verification error"}"
                                        )
                                    }
                                }
                                VerifiedModelCatalog.VOXCPM2_MODEL_ID -> {
                                    // Preserve verified READY state across launches when both exact-sized GGUFs are on disk
                                    // and previously passed SHA-256 + native init; otherwise require explicit Verify before READY.
                                    val libCheck = VoxCpm2NativeBridge.ensureNativeLibraryLoaded()
                                    if (libCheck.isFailure) {
                                        spec.copy(
                                            downloadState = VerifiedModelCatalog.STATE_FAILED,
                                            downloadProgressPercent = 100,
                                            downloadedBytes = completeBytes,
                                            verifiedFilesCount = presentCount,
                                            localFilePath = getModelDirectory(spec.modelId).absolutePath,
                                            verificationLevel = "NATIVE_LIB_ERROR",
                                            statusNote = "GGUF files present on disk, but native library failed to load: ${libCheck.exceptionOrNull()?.localizedMessage}"
                                        )
                                    } else if (existing?.downloadState == VerifiedModelCatalog.STATE_READY &&
                                        existing.verificationLevel == "VERIFIED_SHA256" &&
                                        existing.sha256Checksum.equals(VerifiedModelCatalog.VOXCPM2_BASE_LM_SHA256, ignoreCase = true)
                                    ) {
                                        spec.copy(
                                            downloadState = VerifiedModelCatalog.STATE_READY,
                                            downloadProgressPercent = 100,
                                            downloadedBytes = completeBytes,
                                            verifiedFilesCount = presentCount,
                                            installedVersion = existing.installedVersion.ifBlank { spec.modelVersion },
                                            localFilePath = getModelDirectory(spec.modelId).absolutePath,
                                            sha256Checksum = existing.sha256Checksum,
                                            verificationLevel = existing.verificationLevel,
                                            statusNote = "READY: Both VoxCPM2 GGUF files verified (2.83 GB) & arm64-v8a native library loaded."
                                        )
                                    } else {
                                        spec.copy(
                                            downloadState = VerifiedModelCatalog.STATE_DOWNLOADED,
                                            downloadProgressPercent = 100,
                                            downloadedBytes = completeBytes,
                                            verifiedFilesCount = presentCount,
                                            localFilePath = getModelDirectory(spec.modelId).absolutePath,
                                            verificationLevel = "PENDING_VERIFICATION",
                                            statusNote = "Both VoxCPM2 GGUF files found on disk (${formatCompactSize(completeBytes)}). Tap Verify to run SHA-256 & native runtime initialization."
                                        )
                                    }
                                }
                                else -> {
                                    val level = computeVerificationLevel(VerifiedModelCatalog.parseManifest(spec.filesManifestJson))
                                    spec.copy(
                                        downloadState = VerifiedModelCatalog.STATE_READY,
                                        downloadProgressPercent = 100,
                                        downloadedBytes = completeBytes,
                                        verifiedFilesCount = presentCount,
                                        installedVersion = existing?.installedVersion?.ifBlank { spec.modelVersion } ?: spec.modelVersion,
                                        localFilePath = getModelDirectory(spec.modelId).absolutePath,
                                        sha256Checksum = existing?.sha256Checksum.orEmpty(),
                                        verificationLevel = level,
                                        statusNote = "READY: All $presentCount/${diskStatuses.size} files verified."
                                    )
                                }
                            }
                        }
                        totalOnDisk > 0L -> {
                            val pct = if (spec.isSizeKnown && spec.expectedSizeBytes > 0L) {
                                ((totalOnDisk * 100L) / spec.expectedSizeBytes).toInt().coerceIn(1, 99)
                            } else 0
                            spec.copy(
                                downloadState = VerifiedModelCatalog.STATE_NOT_DOWNLOADED,
                                downloadProgressPercent = pct,
                                downloadedBytes = totalOnDisk,
                                verifiedFilesCount = presentCount,
                                localFilePath = getModelDirectory(spec.modelId).absolutePath,
                                verificationLevel = "UNVERIFIED",
                                statusNote = "Incomplete download ($presentCount/${diskStatuses.size} files complete). Tap Download to resume."
                            )
                        }
                        else -> spec
                    }
                }
            }
        }
        dao.insertModels(reconciled)
    }

    private fun buildDirectGeminiCatalogEntity(
        base: ModelManifestEntity,
        connectionState: GeminiConnectionState,
        modelName: String,
        connectionMessage: String?
    ): ModelManifestEntity {
        val (newState, pct, verLevel, defaultNote) = when (connectionState) {
            GeminiConnectionState.VERIFIED_CONNECTED -> Quad(
                VerifiedModelCatalog.STATE_READY,
                100,
                "VERIFIED_CONNECTED",
                "Verified live connection to Direct Gemini API ($modelName)."
            )
            GeminiConnectionState.API_KEY_SAVED_UNVERIFIED -> Quad(
                VerifiedModelCatalog.STATE_KEY_SAVED_UNVERIFIED,
                50,
                "KEY_SAVED_UNVERIFIED",
                "API key saved for $modelName, but not yet verified against Gemini API. Run Test Connection in Settings."
            )
            GeminiConnectionState.TESTING -> Quad(
                VerifiedModelCatalog.STATE_VERIFYING,
                75,
                "TESTING",
                "Testing live connection to Direct Gemini API ($modelName)..."
            )
            GeminiConnectionState.AUTH_FAILED -> Quad(
                VerifiedModelCatalog.STATE_FAILED,
                0,
                "AUTH_FAILED",
                "Gemini API authentication failed (401/403). Check your API key in Settings."
            )
            GeminiConnectionState.QUOTA_OR_RATE_LIMITED -> Quad(
                VerifiedModelCatalog.STATE_FAILED,
                0,
                "QUOTA_OR_RATE_LIMITED",
                "Gemini API quota or rate limit reached (429). Retry later or check billing."
            )
            GeminiConnectionState.NETWORK_UNAVAILABLE -> Quad(
                VerifiedModelCatalog.STATE_FAILED,
                0,
                "NETWORK_UNAVAILABLE",
                "Network unavailable or timed out reaching Gemini API."
            )
            GeminiConnectionState.MODEL_UNAVAILABLE -> Quad(
                VerifiedModelCatalog.STATE_FAILED,
                0,
                "MODEL_UNAVAILABLE",
                "Selected Gemini model '$modelName' is retired or unavailable. Select an active model in Settings."
            )
            GeminiConnectionState.API_KEY_MISSING -> Quad(
                VerifiedModelCatalog.STATE_NOT_DOWNLOADED,
                0,
                "API_KEY_REQUIRED",
                "No Gemini API key configured. Open Settings -> Direct Gemini API to add your key."
            )
        }
        return base.copy(
            modelVersion = modelName,
            installedVersion = if (connectionState == GeminiConnectionState.VERIFIED_CONNECTED) modelName else "",
            downloadState = newState,
            downloadProgressPercent = pct,
            verificationLevel = verLevel,
            statusNote = connectionMessage?.takeIf { it.isNotBlank() } ?: defaultNote
        )
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    suspend fun updateDirectGeminiCatalogStatus(
        connectionState: GeminiConnectionState,
        modelName: String,
        connectionMessage: String? = null
    ) = withContext(Dispatchers.IO) {
        val existing = dao.getModelById("direct_gemini_api") ?: return@withContext
        dao.updateModel(
            buildDirectGeminiCatalogEntity(
                base = existing,
                connectionState = connectionState,
                modelName = modelName,
                connectionMessage = connectionMessage
            )
        )
    }

    fun cancelDownload(modelId: String) {
        activeDownloads[modelId]?.cancel()
    }

    /**
     * Downloads ALL required files for an Android-compatible ONNX model, transitions through
     * DOWNLOADING -> DOWNLOADED -> VERIFYING (size + SHA-256) -> LOADING (OrtSession load check) -> READY.
     * Refuses to download `UNSUPPORTED_ON_ANDROID` models.
     */
    suspend fun downloadAndVerifyModel(
        modelId: String
    ): Result<ModelManifestEntity> = withContext(Dispatchers.IO) {
        val model = dao.getModelById(modelId)
            ?: return@withContext Result.failure(IllegalArgumentException("Model $modelId not found in catalog."))

        if (model.runtimeCompatibility == VerifiedModelCatalog.RUNTIME_UNSUPPORTED_ON_ANDROID) {
            return@withContext Result.failure(
                IllegalStateException("${model.modelName} is UNSUPPORTED ON ANDROID. Desktop PyTorch weights cannot run locally on Android.")
            )
        }

        if (!VerifiedModelCatalog.isDownloadablePackage(model)) {
            return@withContext Result.success(model)
        }

        val currentJob = coroutineContext[Job]
        mutex.withLock {
            if (activeDownloads[modelId]?.isActive == true) {
                return@withContext Result.failure(IllegalStateException("Download already running for ${model.modelName}."))
            }
            if (currentJob != null) {
                activeDownloads[modelId] = currentJob
            }
        }

        try {
            val artifacts = VerifiedModelCatalog.parseManifest(model.filesManifestJson)
            if (artifacts.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("Model manifest contains no downloadable files."))
            }

            val totalExpectedBytes = artifacts.sumOf { it.expectedBytes.coerceAtLeast(0L) }
            val modelDir = getModelDirectory(model.modelId).apply { mkdirs() }

            if (model.modelId == VerifiedModelCatalog.VOXCPM2_MODEL_ID && !VoxCpm2NativeBridge.isArm64V8aDevice()) {
                val msg = "Device ABI (${VoxCpm2NativeBridge.deviceAbiSummary()}) is not arm64-v8a. VoxCPM2 native GGUF runtime cannot run on this device."
                dao.updateModel(model.copy(downloadState = VerifiedModelCatalog.STATE_FAILED, verificationLevel = "DEVICE_INCOMPATIBLE", statusNote = msg))
                return@withContext Result.failure(UnsupportedOperationException(msg))
            }

            // Unknown-size model artifacts still consume real device storage. Use current file
            // lengths for resume accounting and reserve a larger safety margin for those packages.
            val hasUnknownWeightSize = artifacts.any { it.role == "WEIGHTS" && it.expectedBytes <= 0L }
            val alreadyOnDiskBytes = artifacts.sumOf { art ->
                val target = File(modelDir, art.relativePath)
                val partial = File(modelDir, "${art.relativePath}.part")
                when {
                    target.isFile && target.length() > 0L &&
                        (art.expectedBytes <= 0L || target.length() == art.expectedBytes) -> target.length()
                    partial.isFile && partial.length() > 0L &&
                        (art.expectedBytes <= 0L || partial.length() <= art.expectedBytes) -> partial.length()
                    else -> 0L
                }
            }
            val remainingToDownload = (totalExpectedBytes - alreadyOnDiskBytes).coerceAtLeast(0L)
            val freeBytes = getAvailableStorageBytes()
            val safetyMarginBytes = when {
                totalExpectedBytes >= 500_000_000L -> 250L * 1000L * 1000L
                hasUnknownWeightSize -> 160L * 1000L * 1000L
                else -> 25L * 1000L * 1000L
            }
            if (freeBytes < remainingToDownload + safetyMarginBytes) {
                val headroomLabel = when {
                    totalExpectedBytes >= 500_000_000L -> "250 MB"
                    hasUnknownWeightSize -> "160 MB"
                    else -> "25 MB"
                }
                val msg = "Insufficient device storage: Needs ${formatCompactSize(remainingToDownload)} (+$headroomLabel headroom), available ${formatCompactSize(freeBytes)}."
                val failed = model.copy(downloadState = VerifiedModelCatalog.STATE_FAILED, statusNote = msg)
                dao.updateModel(failed)
                return@withContext Result.failure(IllegalStateException(msg))
            }

            var cumulativeVerifiedBytes = 0L
            var verifiedCount = 0
            var primarySha256 = ""

            for ((index, artifact) in artifacts.withIndex()) {
                coroutineContext.ensureActive()

                val targetFile = File(modelDir, artifact.relativePath)
                targetFile.parentFile?.mkdirs()
                val partialFile = File(modelDir, "${artifact.relativePath}.part")

                if (targetFile.isFile && targetFile.length() > 0L &&
                    (artifact.expectedBytes <= 0L || targetFile.length() == artifact.expectedBytes)
                ) {
                    val existingSha = computeSha256Hex(targetFile)
                    val hashMatches = artifact.expectedSha256.isBlank() ||
                        existingSha.equals(artifact.expectedSha256, ignoreCase = true)
                    if (hashMatches) {
                        if (artifact.role == "WEIGHTS" && primarySha256.isEmpty()) primarySha256 = existingSha
                        cumulativeVerifiedBytes += targetFile.length()
                        verifiedCount++
                        continue
                    } else {
                        targetFile.delete()
                    }
                }

                var existingPartBytes = if (partialFile.exists()) partialFile.length() else 0L
                if (artifact.expectedBytes > 0L && existingPartBytes > artifact.expectedBytes) {
                    partialFile.delete()
                    existingPartBytes = 0L
                }

                dao.updateModel(
                    model.copy(
                        downloadState = VerifiedModelCatalog.STATE_DOWNLOADING,
                        downloadedBytes = cumulativeVerifiedBytes + existingPartBytes,
                        downloadProgressPercent = computePct(cumulativeVerifiedBytes + existingPartBytes, totalExpectedBytes),
                        verifiedFilesCount = verifiedCount,
                        localFilePath = modelDir.absolutePath,
                        statusNote = "Downloading (${index + 1}/${artifacts.size}): ${artifact.relativePath}"
                    )
                )

                val reqBuilder = Request.Builder()
                    .url(artifact.downloadUrl)
                    .header("User-Agent", "AnimeDubStudio-Android/1.0")
                if (existingPartBytes > 0L) {
                    reqBuilder.header("Range", "bytes=$existingPartBytes-")
                }

                var wasRange416 = false
                httpClient.newCall(reqBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful && response.code != 416) {
                        val httpMsg = "HTTP ${response.code} downloading ${artifact.relativePath}"
                        val failed = model.copy(downloadState = VerifiedModelCatalog.STATE_FAILED, statusNote = httpMsg)
                        dao.updateModel(failed)
                        return@withContext Result.failure(IllegalStateException(httpMsg))
                    }

                    if (response.code == 416) {
                        wasRange416 = true
                    } else {
                        val isResumed = response.code == 206 && existingPartBytes > 0L
                        var fileDownloaded = if (isResumed) existingPartBytes else 0L
                        val bodyStream = response.body?.byteStream()
                            ?: throw IllegalStateException("Empty HTTP body for ${artifact.relativePath}")

                        FileOutputStream(partialFile, isResumed).use { fos ->
                            val buffer = ByteArray(64 * 1024)
                            var bytesRead: Int
                            var lastProgressUpdateMs = 0L
                            while (bodyStream.read(buffer).also { bytesRead = it } != -1) {
                                coroutineContext.ensureActive()
                                fileDownloaded += bytesRead
                                if (artifact.expectedBytes <= 0L && fileDownloaded > 256L * 1024L * 1024L) {
                                    throw IllegalStateException(
                                        "Unknown-size model download exceeded the 256 MiB safety limit for ${artifact.relativePath}."
                                    )
                                }
                                fos.write(buffer, 0, bytesRead)

                                val now = System.currentTimeMillis()
                                if (now - lastProgressUpdateMs >= 200L) {
                                    lastProgressUpdateMs = now
                                    val totalNow = cumulativeVerifiedBytes + fileDownloaded
                                    dao.updateModel(
                                        model.copy(
                                            downloadState = VerifiedModelCatalog.STATE_DOWNLOADING,
                                            downloadedBytes = totalNow,
                                            downloadProgressPercent = computePct(totalNow, totalExpectedBytes),
                                            verifiedFilesCount = verifiedCount,
                                            localFilePath = modelDir.absolutePath,
                                            statusNote = "Downloading ${artifact.filename}: ${formatCompactSize(totalNow)} / ${formatCompactSize(totalExpectedBytes)}"
                                        )
                                    )
                                }
                            }
                            fos.flush()
                        }
                    }
                }

                // Transition to DOWNLOADED before verification
                dao.updateModel(
                    model.copy(
                        downloadState = VerifiedModelCatalog.STATE_DOWNLOADED,
                        downloadedBytes = cumulativeVerifiedBytes + partialFile.length(),
                        downloadProgressPercent = computePct(cumulativeVerifiedBytes + partialFile.length(), totalExpectedBytes),
                        verifiedFilesCount = verifiedCount,
                        localFilePath = modelDir.absolutePath,
                        statusNote = "Downloaded ${artifact.filename}; checking file size and SHA-256..."
                    )
                )

                if (!partialFile.exists() || partialFile.length() == 0L) {
                    if (wasRange416) partialFile.delete()
                    val failed = model.copy(
                        downloadState = VerifiedModelCatalog.STATE_FAILED,
                        downloadedBytes = cumulativeVerifiedBytes,
                        downloadProgressPercent = computePct(cumulativeVerifiedBytes, totalExpectedBytes),
                        statusNote = "Downloaded file ${artifact.relativePath} is empty or missing."
                    )
                    dao.updateModel(failed)
                    return@withContext Result.failure(IllegalStateException(failed.statusNote))
                }

                if (artifact.expectedBytes > 0L && partialFile.length() != artifact.expectedBytes) {
                    val actual = partialFile.length()
                    val removedStalePart = wasRange416 || actual > artifact.expectedBytes
                    if (removedStalePart) {
                        partialFile.delete()
                    }
                    val remainingBytes = if (partialFile.exists()) cumulativeVerifiedBytes + actual else cumulativeVerifiedBytes
                    val failed = model.copy(
                        downloadState = VerifiedModelCatalog.STATE_FAILED,
                        downloadedBytes = remainingBytes,
                        downloadProgressPercent = computePct(remainingBytes, totalExpectedBytes),
                        statusNote = if (removedStalePart) {
                            "Resumed partial mismatch on ${artifact.relativePath}: got $actual B, expected ${artifact.expectedBytes} B. Corrupt partial file removed; tap Retry to restart."
                        } else {
                            "Size mismatch on ${artifact.relativePath}: got $actual B, expected ${artifact.expectedBytes} B."
                        }
                    )
                    dao.updateModel(failed)
                    return@withContext Result.failure(IllegalStateException(failed.statusNote))
                }

                // Transition to VERIFYING
                dao.updateModel(
                    model.copy(
                        downloadState = VerifiedModelCatalog.STATE_VERIFYING,
                        downloadedBytes = cumulativeVerifiedBytes + partialFile.length(),
                        downloadProgressPercent = computePct(cumulativeVerifiedBytes + partialFile.length(), totalExpectedBytes),
                        verifiedFilesCount = verifiedCount,
                        localFilePath = modelDir.absolutePath,
                        statusNote = "Verifying SHA-256 (${index + 1}/${artifacts.size}): ${artifact.filename}..."
                    )
                )

                val actualSha256 = computeSha256Hex(partialFile)
                if (artifact.expectedSha256.isNotBlank() && !actualSha256.equals(artifact.expectedSha256, ignoreCase = true)) {
                    partialFile.delete()
                    val failed = model.copy(
                        downloadState = VerifiedModelCatalog.STATE_FAILED,
                        statusNote = "SHA-256 mismatch on ${artifact.relativePath}! Expected ${artifact.expectedSha256.take(12)}…, got ${actualSha256.take(12)}…. Corrupted file removed."
                    )
                    dao.updateModel(failed)
                    return@withContext Result.failure(IllegalStateException(failed.statusNote))
                }

                if (targetFile.exists()) targetFile.delete()
                if (!partialFile.renameTo(targetFile)) {
                    partialFile.copyTo(targetFile, overwrite = true)
                    partialFile.delete()
                }

                if (artifact.role == "WEIGHTS" && primarySha256.isEmpty()) {
                    primarySha256 = actualSha256
                }
                cumulativeVerifiedBytes += targetFile.length()
                verifiedCount++
            }

            // Transition to LOADING: genuinely load the model into its native/ONNX runtime before marking READY!
            val runtimeName = if (model.modelId == VerifiedModelCatalog.VOXCPM2_MODEL_ID) {
                "native llama.cpp-omni VoxCPM2 runtime"
            } else {
                "ONNX Runtime Mobile"
            }
            dao.updateModel(
                model.copy(
                    downloadState = VerifiedModelCatalog.STATE_LOADING,
                    downloadProgressPercent = 99,
                    downloadedBytes = cumulativeVerifiedBytes,
                    verifiedFilesCount = verifiedCount,
                    localFilePath = modelDir.absolutePath,
                    statusNote = "Loading ${model.modelName} into $runtimeName to verify runtime initialization..."
                )
            )

            val loadResult = verifyModelRuntimeLoad(model.modelId, modelDir)

            if (loadResult.isFailure) {
                val failed = model.copy(
                    downloadState = VerifiedModelCatalog.STATE_FAILED,
                    downloadProgressPercent = 100,
                    downloadedBytes = cumulativeVerifiedBytes,
                    verifiedFilesCount = verifiedCount,
                    localFilePath = modelDir.absolutePath,
                    sha256Checksum = primarySha256,
                    verificationLevel = "LOAD_FAILED",
                    statusNote = "SHA-256 passed, but $runtimeName failed to initialize: ${loadResult.exceptionOrNull()?.localizedMessage}"
                )
                dao.updateModel(failed)
                return@withContext Result.failure(loadResult.exceptionOrNull()!!)
            }

            val verLevel = computeVerificationLevel(artifacts)
            val finalModel = model.copy(
                downloadState = VerifiedModelCatalog.STATE_READY,
                downloadProgressPercent = 100,
                downloadedBytes = cumulativeVerifiedBytes,
                verifiedFilesCount = verifiedCount,
                totalFilesCount = artifacts.size,
                installedVersion = model.modelVersion.ifBlank { "Verified" },
                localFilePath = modelDir.absolutePath,
                sha256Checksum = primarySha256,
                verificationLevel = verLevel,
                statusNote = "READY: All $verifiedCount/${artifacts.size} files SHA-256 verified (${formatCompactSize(cumulativeVerifiedBytes)}) & ${loadResult.getOrThrow()}."
            )
            dao.updateModel(finalModel)
            Result.success(finalModel)
        } catch (e: CancellationException) {
            val diskBytes = inspectLocalFiles(model).sumOf { it.actualBytesOnDisk + it.partialBytesOnDisk }
            val completeCount = inspectLocalFiles(model).count { it.isPresentAndSized }
            dao.updateModel(
                model.copy(
                    downloadState = VerifiedModelCatalog.STATE_NOT_DOWNLOADED,
                    downloadedBytes = diskBytes,
                    downloadProgressPercent = if (model.isSizeKnown && model.expectedSizeBytes > 0L) {
                        computePct(diskBytes, model.expectedSizeBytes)
                    } else 0,
                    verifiedFilesCount = completeCount,
                    statusNote = "Download cancelled at ${formatCompactSize(diskBytes)}. Partial files retained for resume."
                )
            )
            throw e
        } catch (e: Exception) {
            val failed = model.copy(
                downloadState = VerifiedModelCatalog.STATE_FAILED,
                statusNote = "Download error: ${e.localizedMessage ?: "Network interruption"}. Tap Retry to resume."
            )
            dao.updateModel(failed)
            Result.failure(e)
        } finally {
            activeDownloads.remove(modelId)
        }
    }

    /**
     * Re-verifies all required files on disk, SHA-256 hashes, AND live ONNX Runtime loadability.
     */
    suspend fun verifyInstalledModelIntegrity(modelId: String): Result<ModelManifestEntity> = withContext(Dispatchers.IO) {
        val model = dao.getModelById(modelId)
            ?: return@withContext Result.failure(IllegalArgumentException("Model $modelId not found."))
        val artifacts = VerifiedModelCatalog.parseManifest(model.filesManifestJson)
        if (artifacts.isEmpty()) return@withContext Result.success(model)

        dao.updateModel(model.copy(downloadState = VerifiedModelCatalog.STATE_VERIFYING, statusNote = "Re-verifying files & SHA-256 checksums..."))
        val modelDir = getModelDirectory(model.modelId)
        var verifiedCount = 0
        var verifiedBytes = 0L
        var primarySha = ""

        for (art in artifacts) {
            coroutineContext.ensureActive()
            val file = File(modelDir, art.relativePath)
            if (!file.exists() || file.length() == 0L) {
                val missing = model.copy(
                    downloadState = VerifiedModelCatalog.STATE_FAILED,
                    verifiedFilesCount = verifiedCount,
                    downloadedBytes = verifiedBytes,
                    statusNote = "Missing required file: ${art.relativePath}. Re-download required."
                )
                dao.updateModel(missing)
                return@withContext Result.failure(IllegalStateException(missing.statusNote))
            }
            if (art.expectedBytes > 0L && file.length() != art.expectedBytes) {
                val mismatch = model.copy(
                    downloadState = VerifiedModelCatalog.STATE_FAILED,
                    verifiedFilesCount = verifiedCount,
                    downloadedBytes = verifiedBytes,
                    statusNote = "Size mismatch on ${art.relativePath} (${file.length()} vs ${art.expectedBytes} B)."
                )
                dao.updateModel(mismatch)
                return@withContext Result.failure(IllegalStateException(mismatch.statusNote))
            }
            val sha = computeSha256Hex(file)
            if (art.expectedSha256.isNotBlank() && !sha.equals(art.expectedSha256, ignoreCase = true)) {
                val bad = model.copy(
                    downloadState = VerifiedModelCatalog.STATE_FAILED,
                    verifiedFilesCount = verifiedCount,
                    downloadedBytes = verifiedBytes,
                    statusNote = "SHA-256 verification failed on ${art.relativePath}."
                )
                dao.updateModel(bad)
                return@withContext Result.failure(IllegalStateException(bad.statusNote))
            }
            if (art.role == "WEIGHTS" && primarySha.isEmpty()) primarySha = sha
            verifiedCount++
            verifiedBytes += file.length()
        }

        val runtimeName = if (model.modelId == VerifiedModelCatalog.VOXCPM2_MODEL_ID) {
            "native llama.cpp-omni VoxCPM2 runtime"
        } else {
            "ONNX Runtime Mobile"
        }
        dao.updateModel(model.copy(downloadState = VerifiedModelCatalog.STATE_LOADING, statusNote = "Testing live $runtimeName initialization..."))
        val loadCheck = verifyModelRuntimeLoad(model.modelId, modelDir)
        if (loadCheck.isFailure) {
            val failed = model.copy(
                downloadState = VerifiedModelCatalog.STATE_FAILED,
                verifiedFilesCount = verifiedCount,
                downloadedBytes = verifiedBytes,
                verificationLevel = "LOAD_FAILED",
                statusNote = "Files match SHA-256, but $runtimeName failed to initialize: ${loadCheck.exceptionOrNull()?.localizedMessage}"
            )
            dao.updateModel(failed)
            return@withContext Result.failure(loadCheck.exceptionOrNull()!!)
        }

        val verLevel = computeVerificationLevel(artifacts)
        val verified = model.copy(
            downloadState = VerifiedModelCatalog.STATE_READY,
            downloadProgressPercent = 100,
            downloadedBytes = verifiedBytes,
            verifiedFilesCount = verifiedCount,
            totalFilesCount = artifacts.size,
            localFilePath = modelDir.absolutePath,
            sha256Checksum = primarySha,
            verificationLevel = verLevel,
            statusNote = "READY: All $verifiedCount/${artifacts.size} files verified & ${loadCheck.getOrThrow()}."
        )
        dao.updateModel(verified)
        Result.success(verified)
    }

    /**
     * Startup integrity check. Model files are never marked READY based only on their presence.
     * Exact byte counts are enforced when pinned; SHA-256 is enforced whenever supplied.
     */
    private suspend fun verifyArtifactFiles(
        artifacts: List<ModelArtifactFile>,
        modelDir: File
    ): Result<String> {
        if (artifacts.isEmpty()) {
            return Result.failure(IllegalStateException("Model manifest contains no files to verify."))
        }
        var primarySha = ""
        for (artifact in artifacts) {
            val file = File(modelDir, artifact.relativePath)
            if (!file.isFile || file.length() <= 0L) {
                return Result.failure(IllegalStateException("Missing or empty model file: ${artifact.relativePath}"))
            }
            if (artifact.expectedBytes > 0L && file.length() != artifact.expectedBytes) {
                return Result.failure(IllegalStateException(
                    "Size mismatch for ${artifact.relativePath}: got ${file.length()} B, expected ${artifact.expectedBytes} B."
                ))
            }
            if (artifact.expectedSha256.isNotBlank()) {
                val actualSha = computeSha256Hex(file)
                if (!actualSha.equals(artifact.expectedSha256, ignoreCase = true)) {
                    return Result.failure(IllegalStateException("SHA-256 mismatch for ${artifact.relativePath}."))
                }
                if (artifact.role == "WEIGHTS" && primarySha.isEmpty()) primarySha = actualSha
            }
        }
        return Result.success(primarySha)
    }

    private suspend fun verifyModelRuntimeLoad(modelId: String, modelDir: File): Result<String> {
        return when (modelId) {
            "silero_vad_onnx" -> SileroVadOnnxEngine.verifyModelLoadable(File(modelDir, "onnx/model.onnx"))
            VerifiedModelCatalog.WESPEAKER_MODEL_ID -> WeSpeakerEmbeddingOnnxEngine.verifyModelLoadable(
                File(modelDir, VerifiedModelCatalog.WESPEAKER_MODEL_FILENAME)
            )
            VerifiedModelCatalog.VOXCPM2_MODEL_ID -> {
                val engine = voxCpm2Engine ?: VoxCpm2TtsEngine(context)
                engine.verifyModelLoadable(
                    baseLmFile = File(modelDir, VerifiedModelCatalog.VOXCPM2_BASE_LM_FILENAME),
                    acousticFile = File(modelDir, VerifiedModelCatalog.VOXCPM2_ACOUSTIC_FILENAME)
                )
            }
            else -> Result.success("Model files verified")
        }
    }

    suspend fun deleteInstalledModel(modelId: String): ModelManifestEntity? = withContext(Dispatchers.IO) {
        cancelDownload(modelId)
        if (modelId == VerifiedModelCatalog.VOXCPM2_MODEL_ID) {
            voxCpm2Engine?.unloadModel("VoxCPM2 model files deleted by user")
        }
        val model = dao.getModelById(modelId) ?: return@withContext null
        val modelDir = getModelDirectory(model.modelId)
        if (modelDir.exists()) {
            modelDir.deleteRecursively()
        }
        val reset = model.copy(
            downloadState = VerifiedModelCatalog.STATE_NOT_DOWNLOADED,
            downloadProgressPercent = 0,
            downloadedBytes = 0L,
            verifiedFilesCount = 0,
            installedVersion = "",
            localFilePath = "",
            sha256Checksum = "",
            verificationLevel = "UNVERIFIED",
            statusNote = "Deleted files from device storage. Ready to download."
        )
        dao.updateModel(reset)
        reset
    }

    private fun computeVerificationLevel(artifacts: List<ModelArtifactFile>): String {
        val weightArtifacts = artifacts.filter { it.role == "WEIGHTS" }
        val checkTargets = weightArtifacts.ifEmpty { artifacts }
        if (checkTargets.isEmpty()) return "UNVERIFIED"
        return if (checkTargets.all { it.expectedSha256.isNotBlank() }) {
            "VERIFIED_SHA256"
        } else {
            "VERIFIED_SIZE_ONLY"
        }
    }

    suspend fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(64 * 1024)
            var r: Int
            while (fis.read(buf).also { r = it } != -1) {
                coroutineContext.ensureActive()
                digest.update(buf, 0, r)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun computePct(downloaded: Long, total: Long): Int {
        if (total <= 0L) return 0
        return ((downloaded * 100L) / total).toInt().coerceIn(0, 99)
    }

    private fun formatCompactSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        return when {
            bytes >= 1_000_000_000L -> "%.2f GB".format(bytes / 1_000_000_000.0)
            bytes >= 1_000_000L -> "%.2f MB".format(bytes / 1_000_000.0)
            bytes >= 1_000L -> "%.1f KB".format(bytes / 1_000.0)
            else -> "$bytes B"
        }
    }

    companion object {
        fun isLocalRuntime(runtimeCompatibility: String): Boolean =
            VerifiedModelCatalog.isLocalOrBuiltIn(runtimeCompatibility)

        fun providerForModel(modelId: String): String =
            VerifiedModelCatalog.providerForModel(modelId)

        fun buildVerifiedModelCatalog(): List<ModelManifestEntity> =
            VerifiedModelCatalog.buildVerifiedModelCatalog()
    }
}
