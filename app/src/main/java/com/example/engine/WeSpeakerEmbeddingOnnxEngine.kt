package com.example.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import java.io.File
import java.lang.reflect.Array as ReflectArray
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Real WeSpeaker VoxCeleb ResNet-34 ONNX speaker embedder.
 *
 * Input frontend: 16 kHz mono PCM -> 80-bin log Mel filterbank (25 ms frame,
 * 10 ms shift, Hamming window, Kaldi-style pre-emphasis) -> per-window CMN.
 * The ONNX model returns a 256-dimensional voice embedding.
 *
 * The model is VoxCeleb-trained; cross-language performance on Japanese anime dialogue
 * must be measured on real episodes. The caller must never label the handcrafted fallback
 * as a WeSpeaker embedding.
 */
class WeSpeakerEmbeddingOnnxEngine private constructor(
    private val session: OrtSession,
    private val inputName: String,
    private val outputName: String
) : AutoCloseable {

    fun extractEmbedding(audio: PcmAudioBuffer): Result<FloatArray> {
        return try {
            require(audio.samples.isNotEmpty()) { "Speaker audio clip is empty." }
            require(audio.sampleRateHz > 0) { "Speaker audio sample rate is invalid." }

            val mono16k = AudioDspEngine.resampleMono(audio, SAMPLE_RATE)
            require(mono16k.samples.size >= FRAME_LENGTH) {
                "Speaker clip must contain at least 25 ms of audio."
            }

            val features = computeLogMelFbank(mono16k.samples, SAMPLE_RATE)
            require(features.isNotEmpty()) { "Could not extract WeSpeaker filterbank features." }
            require(hasMinimumInferenceFrames(features.size)) {
                "WeSpeaker requires at least $FIXED_FRAMES feature frames (~2.02 seconds); " +
                    "this short dialogue must use the acoustic fallback instead of padded neural inference."
            }

            // Only feed complete windows to the fixed 200-frame speaker model. Repeating the final
            // frame of a short utterance creates artificial evidence and can corrupt speaker identity.
            val windowEmbeddings = mutableListOf<FloatArray>()
            val lastValidStart = features.size - FIXED_FRAMES
            val windowStarts = mutableListOf<Int>()
            var nextStart = 0
            while (nextStart <= lastValidStart) {
                windowStarts.add(nextStart)
                nextStart += WINDOW_HOP_FRAMES
            }
            if (windowStarts.last() != lastValidStart) windowStarts.add(lastValidStart)

            for (start in windowStarts) {
                val window = Array(FIXED_FRAMES) { frameIndex ->
                    features[start + frameIndex].copyOf()
                }
                applyCepstralMeanNormalization(window)

                val flat = FloatArray(FIXED_FRAMES * MEL_BINS)
                var offset = 0
                for (frame in window) {
                    System.arraycopy(frame, 0, flat, offset, MEL_BINS)
                    offset += MEL_BINS
                }

                val tensor = OnnxTensor.createTensor(
                    OrtEnvironment.getEnvironment(),
                    FloatBuffer.wrap(flat),
                    longArrayOf(1L, FIXED_FRAMES.toLong(), MEL_BINS.toLong())
                )
                try {
                    session.run(mapOf(inputName to tensor)).use { result ->
                        val raw = result.get(outputName).orElseThrow {
                            IllegalStateException("WeSpeaker ONNX output '$outputName' is missing.")
                        }.value
                        val vector = flattenToFloatArray(raw)
                        require(vector.size == EMBEDDING_DIM) {
                            "WeSpeaker returned ${vector.size} embedding values; expected $EMBEDDING_DIM."
                        }
                        val normalized = l2Normalize(vector)
                        require(normalized.any { it != 0f } && normalized.all { it.isFinite() }) {
                            "WeSpeaker returned a zero or non-finite speaker embedding."
                        }
                        windowEmbeddings.add(normalized)
                    }
                } finally {
                    tensor.close()
                }
            }

            // Overlapping 2-second windows are averaged and normalized to one stable speaker vector.
            val merged = FloatArray(EMBEDDING_DIM)
            for (embedding in windowEmbeddings) {
                for (i in merged.indices) merged[i] += embedding[i] / windowEmbeddings.size
            }
            Result.success(l2Normalize(merged))
        } catch (e: Exception) {
            Log.w(TAG, "WeSpeaker embedding extraction failed: ${e.localizedMessage}", e)
            Result.failure(IllegalStateException(
                "WeSpeaker ONNX inference failed: ${e.localizedMessage ?: e.javaClass.simpleName}", e
            ))
        }
    }

    override fun close() {
        try {
            session.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "WeSpeakerEmbedding"
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_LENGTH = 400
        private const val FRAME_SHIFT = 160
        private const val FFT_SIZE = 512
        private const val MEL_BINS = 80
        private const val FIXED_FRAMES = 200
        internal const val MINIMUM_AUDIO_DURATION_MS = 2_020L
        private const val WINDOW_HOP_FRAMES = 100
        private const val EMBEDDING_DIM = 256
        private const val PREEMPHASIS = 0.97
        private const val LOG_FLOOR = 1e-10

        internal fun hasMinimumInferenceFrames(frameCount: Int): Boolean = frameCount >= FIXED_FRAMES

        internal fun hasMinimumAudioDuration(durationMs: Long): Boolean =
            durationMs >= MINIMUM_AUDIO_DURATION_MS

        fun open(modelFile: File): Result<WeSpeakerEmbeddingOnnxEngine> {
            if (!modelFile.isFile || modelFile.length() < 1_000_000L) {
                return Result.failure(IllegalStateException(
                    "WeSpeaker ONNX model is missing or truncated: ${modelFile.absolutePath}"
                ))
            }
            var session: OrtSession? = null
            return try {
                val options = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(2)
                }
                session = OrtEnvironment.getEnvironment().createSession(modelFile.absolutePath, options)
                require(session.inputNames.size == 1 && session.outputNames.isNotEmpty()) {
                    "Unsupported WeSpeaker ONNX signature: inputs=${session.inputNames}, outputs=${session.outputNames}"
                }
                val input = session.inputNames.first()
                val output = session.outputNames.first()
                Result.success(WeSpeakerEmbeddingOnnxEngine(session, input, output)).also {
                    session = null
                }
            } catch (e: Exception) {
                Result.failure(IllegalStateException(
                    "WeSpeaker ONNX model failed to initialize: ${e.localizedMessage ?: e.javaClass.simpleName}", e
                ))
            } finally {
                try {
                    session?.close()
                } catch (_: Exception) {
                }
            }
        }

        fun verifyModelLoadable(modelFile: File): Result<String> {
            val engine = open(modelFile).getOrElse { return Result.failure(it) }
            return try {
                val testAudio = ShortArray(SAMPLE_RATE * 2) { index ->
                    (sin(2.0 * PI * 180.0 * index / SAMPLE_RATE) * 8000.0).toInt().toShort()
                }
                val output = engine.extractEmbedding(PcmAudioBuffer(testAudio, SAMPLE_RATE, 1))
                    .getOrElse { return Result.failure(it) }
                if (output.size != EMBEDDING_DIM) {
                    return Result.failure(IllegalStateException("WeSpeaker self-test returned ${output.size} values."))
                }
                Result.success("ONNX Runtime WeSpeaker ResNet-34 verified (256-D speaker embeddings, 16 kHz mono input).")
            } finally {
                engine.close()
            }
        }

        /**
         * Kaldi-style log Mel filterbanks. The frontend is kept in Kotlin so it runs locally
         * without another inference service or a Python preprocessing dependency.
         */
        internal fun computeLogMelFbank(samples: ShortArray, sampleRateHz: Int): Array<FloatArray> {
            require(sampleRateHz == SAMPLE_RATE) { "WeSpeaker frontend requires 16 kHz audio." }
            require(samples.size >= FRAME_LENGTH) { "Audio is shorter than one 25 ms feature frame." }

            val frameCount = 1 + (samples.size - FRAME_LENGTH) / FRAME_SHIFT
            val melFilters = buildMelFilters(sampleRateHz)
            val features = Array(frameCount) { FloatArray(MEL_BINS) }
            val real = DoubleArray(FFT_SIZE)
            val imaginary = DoubleArray(FFT_SIZE)
            val power = DoubleArray(FFT_SIZE / 2 + 1)
            val frame = DoubleArray(FRAME_LENGTH)

            for (frameIndex in 0 until frameCount) {
                val frameStart = frameIndex * FRAME_SHIFT
                var mean = 0.0
                for (i in 0 until FRAME_LENGTH) {
                    val sample = samples[frameStart + i].toDouble()
                    frame[i] = sample
                    mean += sample
                }
                mean /= FRAME_LENGTH
                for (i in 0 until FRAME_LENGTH) frame[i] -= mean

                real.fill(0.0)
                imaginary.fill(0.0)
                for (i in 0 until FRAME_LENGTH) {
                    val current = frame[i]
                    val previous = if (i == 0) frame[i] else frame[i - 1]
                    val emphasized = if (i == 0) current else current - PREEMPHASIS * previous
                    val hamming = 0.54 - 0.46 * cos(2.0 * PI * i / (FRAME_LENGTH - 1))
                    real[i] = emphasized * hamming
                }

                fft(real, imaginary)
                for (bin in power.indices) {
                    power[bin] = real[bin] * real[bin] + imaginary[bin] * imaginary[bin]
                }

                for (mel in 0 until MEL_BINS) {
                    var energy = 0.0
                    val weights = melFilters[mel]
                    for (bin in weights.indices) energy += power[bin] * weights[bin]
                    features[frameIndex][mel] = ln(max(energy, LOG_FLOOR)).toFloat()
                }
            }
            return features
        }

        private fun buildMelFilters(sampleRateHz: Int): Array<DoubleArray> {
            val nyquist = sampleRateHz / 2.0
            val lowMel = hzToMel(20.0)
            val highMel = hzToMel(nyquist)
            val points = DoubleArray(MEL_BINS + 2) { index ->
                melToHz(lowMel + (highMel - lowMel) * index / (MEL_BINS + 1))
            }
            return Array(MEL_BINS) { mel ->
                val weights = DoubleArray(FFT_SIZE / 2 + 1)
                val left = points[mel]
                val center = points[mel + 1]
                val right = points[mel + 2]
                for (bin in weights.indices) {
                    val frequency = bin * sampleRateHz.toDouble() / FFT_SIZE
                    weights[bin] = when {
                        frequency < left || frequency > right -> 0.0
                        frequency <= center -> (frequency - left) / (center - left).coerceAtLeast(1e-12)
                        else -> (right - frequency) / (right - center).coerceAtLeast(1e-12)
                    }.coerceAtLeast(0.0)
                }
                weights
            }
        }

        private fun hzToMel(hz: Double): Double = 1127.0 * ln(1.0 + hz / 700.0)
        private fun melToHz(mel: Double): Double = 700.0 * (exp(mel / 1127.0) - 1.0)

        private fun applyCepstralMeanNormalization(features: Array<FloatArray>) {
            if (features.isEmpty()) return
            val means = DoubleArray(MEL_BINS)
            for (frame in features) for (bin in 0 until MEL_BINS) means[bin] += frame[bin]
            for (bin in 0 until MEL_BINS) means[bin] /= features.size
            for (frame in features) for (bin in 0 until MEL_BINS) {
                frame[bin] = (frame[bin] - means[bin]).toFloat()
            }
        }

        private fun fft(real: DoubleArray, imaginary: DoubleArray) {
            val size = real.size
            var j = 0
            for (i in 1 until size) {
                var bit = size shr 1
                while ((j and bit) != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    val r = real[i]; real[i] = real[j]; real[j] = r
                    val im = imaginary[i]; imaginary[i] = imaginary[j]; imaginary[j] = im
                }
            }

            var length = 2
            while (length <= size) {
                val angle = -2.0 * PI / length
                val stepReal = cos(angle)
                val stepImaginary = sin(angle)
                var start = 0
                while (start < size) {
                    var wReal = 1.0
                    var wImaginary = 0.0
                    val half = length shr 1
                    for (offset in 0 until half) {
                        val evenIndex = start + offset
                        val oddIndex = evenIndex + half
                        val oddReal = real[oddIndex] * wReal - imaginary[oddIndex] * wImaginary
                        val oddImaginary = real[oddIndex] * wImaginary + imaginary[oddIndex] * wReal
                        val evenReal = real[evenIndex]
                        val evenImaginary = imaginary[evenIndex]
                        real[evenIndex] = evenReal + oddReal
                        imaginary[evenIndex] = evenImaginary + oddImaginary
                        real[oddIndex] = evenReal - oddReal
                        imaginary[oddIndex] = evenImaginary - oddImaginary
                        val nextReal = wReal * stepReal - wImaginary * stepImaginary
                        wImaginary = wReal * stepImaginary + wImaginary * stepReal
                        wReal = nextReal
                    }
                    start += length
                }
                length = length shl 1
            }
        }

        private fun l2Normalize(vector: FloatArray): FloatArray {
            val norm = sqrt(vector.sumOf { it.toDouble() * it.toDouble() }).toFloat()
                .coerceAtLeast(1e-8f)
            return FloatArray(vector.size) { vector[it] / norm }
        }

        private fun flattenToFloatArray(value: Any): FloatArray {
            val collected = ArrayList<Float>(EMBEDDING_DIM)
            fun visit(item: Any?) {
                when (item) {
                    null -> Unit
                    is FloatArray -> item.forEach(collected::add)
                    is Number -> collected.add(item.toFloat())
                    else -> {
                        if (item.javaClass.isArray) {
                            for (i in 0 until ReflectArray.getLength(item)) visit(ReflectArray.get(item, i))
                        } else {
                            throw IllegalStateException("Unsupported WeSpeaker output value: ${item.javaClass.name}")
                        }
                    }
                }
            }
            visit(value)
            return collected.toFloatArray()
        }
    }
}
