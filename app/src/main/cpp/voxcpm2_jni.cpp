#include <jni.h>
#include <android/log.h>

#include "voxcpm2_runtime.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "VoxCPM2JNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex g_runtime_mutex;
std::mutex g_error_mutex;
std::unique_ptr<VoxCPM2Runtime> g_runtime;
std::atomic<bool> g_cancel_requested{false};
std::string g_last_error;

void set_last_error(const std::string & msg) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error = msg;
    if (!msg.empty()) {
        LOGE("%s", msg.c_str());
    }
}

std::string get_last_error() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return g_last_error;
}

std::string jstring_to_std(JNIEnv * env, jstring jstr) {
    if (jstr == nullptr) return {};
    const char * chars = env->GetStringUTFChars(jstr, nullptr);
    if (chars == nullptr) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

uint16_t read_u16_le(const uint8_t * p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

uint32_t read_u32_le(const uint8_t * p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

void write_u16_le(std::ofstream & ofs, uint16_t v) {
    uint8_t b[2] = {
        static_cast<uint8_t>(v & 0xFFu),
        static_cast<uint8_t>((v >> 8) & 0xFFu)
    };
    ofs.write(reinterpret_cast<const char *>(b), 2);
}

void write_u32_le(std::ofstream & ofs, uint32_t v) {
    uint8_t b[4] = {
        static_cast<uint8_t>(v & 0xFFu),
        static_cast<uint8_t>((v >> 8) & 0xFFu),
        static_cast<uint8_t>((v >> 16) & 0xFFu),
        static_cast<uint8_t>((v >> 24) & 0xFFu)
    };
    ofs.write(reinterpret_cast<const char *>(b), 4);
}

// Strict RIFF/WAVE chunk-scanning mono float reader (PCM16, PCM32, IEEE Float32)
bool read_wav_mono_float(const std::string & path,
                         std::vector<float> & out_pcm,
                         int & out_sample_rate,
                         std::string & err) {
    out_pcm.clear();
    out_sample_rate = 0;

    std::ifstream ifs(path, std::ios::binary | std::ios::ate);
    if (!ifs.is_open()) {
        err = "Failed to open reference WAV file: " + path;
        return false;
    }
    const std::streamsize file_size = ifs.tellg();
    if (file_size < 44) {
        err = "Reference WAV file is too small (< 44 bytes).";
        return false;
    }
    // Kotlin also enforces a 30-second reference window. Keep the native parser bounded
    // independently because it duplicates the file into memory before decoding PCM.
    constexpr std::streamsize MAX_REFERENCE_WAV_BYTES = 32 * 1024 * 1024;
    if (file_size > MAX_REFERENCE_WAV_BYTES) {
        err = "Reference WAV exceeds the 32 MiB safety limit (maximum supported reference duration is 30 seconds).";
        return false;
    }
    ifs.seekg(0, std::ios::beg);
    std::vector<uint8_t> bytes(static_cast<size_t>(file_size));
    if (!ifs.read(reinterpret_cast<char *>(bytes.data()), file_size)) {
        err = "Failed to read reference WAV bytes.";
        return false;
    }

    if (std::memcmp(bytes.data(), "RIFF", 4) != 0 || std::memcmp(bytes.data() + 8, "WAVE", 4) != 0) {
        err = "Reference file is not a valid RIFF/WAVE container.";
        return false;
    }

    bool found_fmt = false;
    bool found_data = false;
    uint16_t audio_format = 0;
    uint16_t num_channels = 0;
    uint32_t sample_rate = 0;
    uint16_t bits_per_sample = 0;
    size_t data_offset = 0;
    size_t data_size = 0;

    size_t pos = 12;
    while (pos + 8 <= bytes.size()) {
        const char * chunk_id = reinterpret_cast<const char *>(bytes.data() + pos);
        const uint32_t chunk_sz = read_u32_le(bytes.data() + pos + 4);
        pos += 8;
        if (pos + chunk_sz > bytes.size()) {
            // Clamp truncated trailing data chunk safely if fmt was found
            if (std::memcmp(chunk_id, "data", 4) == 0 && pos < bytes.size()) {
                found_data = true;
                data_offset = pos;
                data_size = bytes.size() - pos;
            }
            break;
        }
        if (std::memcmp(chunk_id, "fmt ", 4) == 0 && chunk_sz >= 16) {
            audio_format = read_u16_le(bytes.data() + pos);
            num_channels = read_u16_le(bytes.data() + pos + 2);
            sample_rate = read_u32_le(bytes.data() + pos + 4);
            bits_per_sample = read_u16_le(bytes.data() + pos + 14);
            found_fmt = true;
        } else if (std::memcmp(chunk_id, "data", 4) == 0) {
            found_data = true;
            data_offset = pos;
            data_size = chunk_sz;
        }
        pos += chunk_sz + (chunk_sz & 1u);
    }

    if (!found_fmt || !found_data || num_channels == 0 || sample_rate == 0 || data_size == 0) {
        err = "Reference WAV missing valid fmt or data chunk.";
        return false;
    }

    const size_t bytes_per_sample = bits_per_sample / 8;
    const size_t frame_bytes = bytes_per_sample * num_channels;
    if (frame_bytes == 0 || data_size < frame_bytes) {
        err = "Reference WAV has invalid sample width or 0 frames.";
        return false;
    }

    const size_t num_frames = data_size / frame_bytes;
    if (num_frames > static_cast<size_t>(sample_rate) * 30u) {
        err = "Reference WAV exceeds the 30-second maximum supported duration.";
        return false;
    }
    out_pcm.resize(num_frames);

    const uint8_t * ptr = bytes.data() + data_offset;
    for (size_t i = 0; i < num_frames; ++i) {
        double acc = 0.0;
        for (uint16_t c = 0; c < num_channels; ++c) {
            const uint8_t * sp = ptr + i * frame_bytes + c * bytes_per_sample;
            double v = 0.0;
            if (audio_format == 1 && bits_per_sample == 16) {
                int16_t s = static_cast<int16_t>(read_u16_le(sp));
                v = static_cast<double>(s) / 32768.0;
            } else if (audio_format == 1 && bits_per_sample == 32) {
                int32_t s = static_cast<int32_t>(read_u32_le(sp));
                v = static_cast<double>(s) / 2147483648.0;
            } else if (audio_format == 3 && bits_per_sample == 32) {
                float f = 0.0f;
                std::memcpy(&f, sp, sizeof(float));
                v = static_cast<double>(f);
            } else {
                err = "Unsupported reference WAV format (expected PCM 16/32-bit or IEEE Float32).";
                out_pcm.clear();
                return false;
            }
            acc += v;
        }
        float mono = static_cast<float>(acc / static_cast<double>(num_channels));
        if (!std::isfinite(mono)) mono = 0.0f;
        out_pcm[i] = std::max(-1.0f, std::min(1.0f, mono));
    }

    out_sample_rate = static_cast<int>(sample_rate);
    return !out_pcm.empty();
}

// Writes canonical 16-bit mono PCM RIFF/WAVE file
bool write_wav_pcm16_mono(const std::string & path,
                          const std::vector<float> & pcm,
                          int sample_rate,
                          std::string & err) {
    if (pcm.empty() || sample_rate <= 0) {
        err = "Cannot write empty PCM buffer or invalid sample rate to WAV.";
        return false;
    }

    std::ofstream ofs(path, std::ios::binary | std::ios::trunc);
    if (!ofs.is_open()) {
        err = "Failed to open output WAV path for writing: " + path;
        return false;
    }

    const uint16_t channels = 1;
    const uint16_t bits_per_sample = 16;
    const uint32_t byte_rate = static_cast<uint32_t>(sample_rate) * channels * (bits_per_sample / 8);
    const uint16_t block_align = channels * (bits_per_sample / 8);
    const uint32_t data_bytes = static_cast<uint32_t>(pcm.size() * sizeof(int16_t));
    const uint32_t riff_size = 36u + data_bytes;

    ofs.write("RIFF", 4);
    write_u32_le(ofs, riff_size);
    ofs.write("WAVE", 4);
    ofs.write("fmt ", 4);
    write_u32_le(ofs, 16u);
    write_u16_le(ofs, 1u); // PCM
    write_u16_le(ofs, channels);
    write_u32_le(ofs, static_cast<uint32_t>(sample_rate));
    write_u32_le(ofs, byte_rate);
    write_u16_le(ofs, block_align);
    write_u16_le(ofs, bits_per_sample);
    ofs.write("data", 4);
    write_u32_le(ofs, data_bytes);

    std::vector<int16_t> int16_buf(pcm.size());
    for (size_t i = 0; i < pcm.size(); ++i) {
        float x = pcm[i];
        if (!std::isfinite(x)) x = 0.0f;
        x = std::max(-1.0f, std::min(1.0f, x));
        long scaled = std::lround(static_cast<double>(x) * 32767.0);
        if (scaled > 32767L) scaled = 32767L;
        if (scaled < -32768L) scaled = -32768L;
        int16_buf[i] = static_cast<int16_t>(scaled);
    }

    ofs.write(reinterpret_cast<const char *>(int16_buf.data()), static_cast<std::streamsize>(data_bytes));
    ofs.flush();
    if (!ofs.good()) {
        err = "I/O error while writing WAV audio data to: " + path;
        return false;
    }
    return true;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_example_engine_VoxCpm2NativeBridge_nativeInit(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jBaseLmPath,
    jstring jAcousticPath,
    jint nThreads
) {
    const std::string base_lm_path = jstring_to_std(env, jBaseLmPath);
    const std::string acoustic_path = jstring_to_std(env, jAcousticPath);

    std::lock_guard<std::mutex> lock(g_runtime_mutex);
    g_cancel_requested.store(false);
    set_last_error("");

    if (base_lm_path.empty() || acoustic_path.empty()) {
        set_last_error("VoxCPM2 base LM or acoustic GGUF path is empty.");
        return JNI_FALSE;
    }

    if (g_runtime) {
        g_runtime->free();
        g_runtime.reset();
    }

    auto rt = std::make_unique<VoxCPM2Runtime>();
    LOGI("Initializing VoxCPM2Runtime (threads=%d)", static_cast<int>(nThreads));

    // CPU backend on Android arm64-v8a (n_gpu_layers = 0, use_gpu_backend = false)
    if (!rt->init(base_lm_path, acoustic_path, /*n_gpu_layers=*/0, /*use_gpu_backend=*/false)) {
        const std::string err = rt->last_error().empty()
            ? "VoxCPM2Runtime::init returned false."
            : rt->last_error();
        set_last_error(err);
        rt->free();
        return JNI_FALSE;
    }

    if (nThreads > 0) {
        rt->set_n_threads(static_cast<int>(nThreads));
    }

    const int sr = rt->sample_rate();
    LOGI("VoxCPM2Runtime initialized successfully (sample_rate=%d Hz)", sr);
    g_runtime = std::move(rt);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_example_engine_VoxCpm2NativeBridge_nativeGenerate(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jText,
    jfloat cfgValue,
    jint inferenceSteps,
    jint maxSteps,
    jstring jRefWavPath,
    jstring jRefTranscript,
    jstring jOutputWavPath
) {
    const std::string text = jstring_to_std(env, jText);
    const std::string ref_wav_path = jstring_to_std(env, jRefWavPath);
    const std::string ref_transcript = jstring_to_std(env, jRefTranscript);
    const std::string output_wav_path = jstring_to_std(env, jOutputWavPath);

    std::lock_guard<std::mutex> lock(g_runtime_mutex);
    g_cancel_requested.store(false);
    set_last_error("");

    if (!g_runtime || !g_runtime->initialized()) {
        set_last_error("VoxCPM2 native runtime is not initialized.");
        return JNI_FALSE;
    }
    if (text.empty()) {
        set_last_error("Synthesis text is empty.");
        return JNI_FALSE;
    }
    if (output_wav_path.empty()) {
        set_last_error("Output WAV path is empty.");
        return JNI_FALSE;
    }

    VoxCPM2GenerateParams params;
    params.cfg_value = std::max(1.0f, std::min(4.0f, static_cast<float>(cfgValue)));
    params.inference_timesteps = std::max(4, std::min(20, static_cast<int>(inferenceSteps)));
    params.max_steps = std::max(20, std::min(400, static_cast<int>(maxSteps)));
    params.min_steps = 2;
    params.target_sr = g_runtime->sample_rate();
    params.stop_on_predictor = true;

    std::vector<float> ref_pcm;
    int ref_sr = 0;
    const bool has_ref = !ref_wav_path.empty();
    if (has_ref) {
        std::string wav_err;
        if (!read_wav_mono_float(ref_wav_path, ref_pcm, ref_sr, wav_err)) {
            set_last_error(wav_err);
            return JNI_FALSE;
        }
        params.reference_sample_rate = ref_sr;
    }

    std::vector<float> all_pcm;
    all_pcm.reserve(static_cast<size_t>(params.target_sr) * 6);
    bool was_cancelled = false;

    VoxCPM2AudioChunkCallback chunk_cb = [&](const std::vector<float> & chunk, bool /*is_final*/) -> bool {
        if (g_cancel_requested.load()) {
            was_cancelled = true;
            return false;
        }
        if (!chunk.empty()) {
            all_pcm.insert(all_pcm.end(), chunk.begin(), chunk.end());
        }
        return !g_cancel_requested.load();
    };

    bool ok = false;
    if (has_ref && !ref_transcript.empty()) {
        LOGI("VoxCPM2 generate_with_continuation_streaming (cfg=%.2f, steps=%d, ref_sr=%d)",
             params.cfg_value, params.inference_timesteps, ref_sr);
        ok = g_runtime->generate_with_continuation_streaming(text, ref_transcript, ref_pcm, chunk_cb, params);
    } else if (has_ref) {
        LOGI("VoxCPM2 generate_with_clone_streaming (cfg=%.2f, steps=%d, ref_sr=%d)",
             params.cfg_value, params.inference_timesteps, ref_sr);
        ok = g_runtime->generate_with_clone_streaming(text, ref_pcm, chunk_cb, params);
    } else {
        LOGI("VoxCPM2 generate_streaming (cfg=%.2f, steps=%d)",
             params.cfg_value, params.inference_timesteps);
        ok = g_runtime->generate_streaming(text, chunk_cb, params);
    }

    g_runtime->reset_state();

    if (was_cancelled || g_cancel_requested.load()) {
        set_last_error("VoxCPM2 synthesis cancelled by user.");
        return JNI_FALSE;
    }
    if (!ok) {
        const std::string err = g_runtime->last_error().empty()
            ? "VoxCPM2 streaming generation failed."
            : g_runtime->last_error();
        set_last_error(err);
        return JNI_FALSE;
    }
    if (all_pcm.empty()) {
        set_last_error("VoxCPM2 produced 0 audio samples.");
        return JNI_FALSE;
    }

    std::string write_err;
    if (!write_wav_pcm16_mono(output_wav_path, all_pcm, g_runtime->sample_rate(), write_err)) {
        set_last_error(write_err);
        return JNI_FALSE;
    }

    LOGI("VoxCPM2 wrote %zu samples (%d Hz) to %s",
         all_pcm.size(), g_runtime->sample_rate(), output_wav_path.c_str());
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_example_engine_VoxCpm2NativeBridge_nativeRequestCancel(
    JNIEnv * /* env */,
    jobject /* thiz */
) {
    g_cancel_requested.store(true);
}

JNIEXPORT jint JNICALL
Java_com_example_engine_VoxCpm2NativeBridge_nativeGetSampleRate(
    JNIEnv * /* env */,
    jobject /* thiz */
) {
    std::lock_guard<std::mutex> lock(g_runtime_mutex);
    if (!g_runtime || !g_runtime->initialized()) return 0;
    return static_cast<jint>(g_runtime->sample_rate());
}

JNIEXPORT jboolean JNICALL
Java_com_example_engine_VoxCpm2NativeBridge_nativeIsLoaded(
    JNIEnv * /* env */,
    jobject /* thiz */
) {
    std::lock_guard<std::mutex> lock(g_runtime_mutex);
    return (g_runtime && g_runtime->initialized()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_example_engine_VoxCpm2NativeBridge_nativeGetLastError(
    JNIEnv * env,
    jobject /* thiz */
) {
    const std::string err = get_last_error();
    return env->NewStringUTF(err.c_str());
}

JNIEXPORT void JNICALL
Java_com_example_engine_VoxCpm2NativeBridge_nativeFree(
    JNIEnv * /* env */,
    jobject /* thiz */
) {
    g_cancel_requested.store(true);
    std::lock_guard<std::mutex> lock(g_runtime_mutex);
    if (g_runtime) {
        LOGI("Freeing VoxCPM2Runtime native resources.");
        g_runtime->free();
        g_runtime.reset();
    }
    g_cancel_requested.store(false);
}

} // extern "C"
