package com.example.engine

import android.os.Build

/**
 * Thin JNI bridge to `libvoxcpm2_jni.so` built from pinned `tc-mb/llama.cpp-omni`
 * (commit `eefebf4e399a3cc99119cb097d6f4c9e8f329365`).
 *
 * Strictly arm64-v8a native C++ runtime — zero fallback to Android System TTS or any other engine.
 */
object VoxCpm2NativeBridge {

    private const val NATIVE_LIB_NAME = "voxcpm2_jni"

    @Volatile
    private var loadAttempted: Boolean = false

    @Volatile
    private var nativeLibraryLoaded: Boolean = false

    @Volatile
    private var nativeLoadError: String? = null

    fun isArm64V8aDevice(): Boolean {
        return try {
            val abis = Build.SUPPORTED_ABIS ?: emptyArray()
            abis.any { it.equals("arm64-v8a", ignoreCase = true) }
        } catch (_: Throwable) {
            false
        }
    }

    fun deviceAbiSummary(): String {
        return try {
            val abis = Build.SUPPORTED_ABIS ?: emptyArray()
            if (abis.isEmpty()) "unknown" else abis.joinToString(", ")
        } catch (_: Throwable) {
            "jvm-test"
        }
    }

    @Synchronized
    fun ensureNativeLibraryLoaded(): Result<Unit> {
        if (nativeLibraryLoaded) return Result.success(Unit)
        if (!isArm64V8aDevice()) {
            val msg = "Device ABI (${deviceAbiSummary()}) is not arm64-v8a. VoxCPM2 native GGUF runtime requires an arm64-v8a Android device."
            nativeLoadError = msg
            return Result.failure(UnsupportedOperationException(msg))
        }
        if (loadAttempted && !nativeLibraryLoaded) {
            return Result.failure(UnsatisfiedLinkError(nativeLoadError ?: "Failed to load lib$NATIVE_LIB_NAME.so"))
        }
        loadAttempted = true
        return try {
            System.loadLibrary(NATIVE_LIB_NAME)
            nativeLibraryLoaded = true
            nativeLoadError = null
            Result.success(Unit)
        } catch (t: Throwable) {
            nativeLibraryLoaded = false
            nativeLoadError = "Failed to load native library lib$NATIVE_LIB_NAME.so: ${t.message ?: t.javaClass.simpleName}"
            Result.failure(t)
        }
    }

    fun isNativeLibraryLoaded(): Boolean = nativeLibraryLoaded

    fun getLastLoadError(): String? = nativeLoadError

    external fun nativeInit(
        baseLmPath: String,
        acousticPath: String,
        nThreads: Int
    ): Boolean

    external fun nativeGenerate(
        text: String,
        cfgValue: Float,
        inferenceSteps: Int,
        maxSteps: Int,
        refWavPath: String?,
        refTranscript: String?,
        outputWavPath: String
    ): Boolean

    external fun nativeRequestCancel()

    external fun nativeGetSampleRate(): Int

    external fun nativeIsLoaded(): Boolean

    external fun nativeGetLastError(): String

    external fun nativeFree()
}
