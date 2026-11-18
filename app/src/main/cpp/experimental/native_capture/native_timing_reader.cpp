#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <media/NdkImage.h>
#include <media/NdkImageReader.h>

#include <algorithm>
#include <cinttypes>
#include <cstdint>
#include <limits>
#include <mutex>

namespace {

constexpr char kLogTag[] = "ProtoCamNative";

struct ReaderState {
    AImageReader* reader = nullptr;
    int expected_fps = 100;
    int64_t previous_timestamp_ns = 0;
    int64_t sum_delta_ns = 0;
    int64_t min_delta_ns = std::numeric_limits<int64_t>::max();
    int64_t max_delta_ns = std::numeric_limits<int64_t>::min();
    int interval_count = 0;
    int64_t frame_count = 0;
    int64_t missing_count = 0;
    bool hardware_buffer_description_logged = false;
    std::mutex callback_mutex;
    std::mutex statistics_mutex;
};

std::mutex g_reader_mutex;
ReaderState* g_reader = nullptr;

void process_image(ReaderState* state, AImage* image) {
    // This reader intentionally measures the native PRIVATE transport boundary.
    // The production direct-encoder path is cleaner on the tested device; keep
    // this opt-in until a future EGL/Vulkan consumer passes the same gap tests.
    if (!state->hardware_buffer_description_logged) {
        state->hardware_buffer_description_logged = true;
        AHardwareBuffer* hardware_buffer = nullptr;
        const media_status_t buffer_status =
                AImage_getHardwareBuffer(image, &hardware_buffer);
        if (buffer_status == AMEDIA_OK && hardware_buffer != nullptr) {
            AHardwareBuffer_Desc description{};
            AHardwareBuffer_describe(hardware_buffer, &description);
            const bool gpu_sampled =
                    (description.usage & AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE) != 0;
            __android_log_print(
                    ANDROID_LOG_INFO,
                    kLogTag,
                    "Native AHardwareBuffer: %ux%u, layers=%u, format=%u, "
                    "stride=%u, usage=0x%" PRIx64 ", gpuSampled=%s",
                    description.width,
                    description.height,
                    description.layers,
                    description.format,
                    description.stride,
                    description.usage,
                    gpu_sampled ? "true" : "false");
        } else {
            __android_log_print(
                    ANDROID_LOG_ERROR,
                    kLogTag,
                    "AImage_getHardwareBuffer failed: %d",
                    buffer_status);
        }
    }

    int64_t timestamp_ns = 0;
    if (AImage_getTimestamp(image, &timestamp_ns) != AMEDIA_OK || timestamp_ns <= 0) {
        return;
    }

    std::lock_guard<std::mutex> lock(state->statistics_mutex);
    ++state->frame_count;
    if (state->previous_timestamp_ns != 0) {
        const int64_t delta_ns = timestamp_ns - state->previous_timestamp_ns;
        if (delta_ns > 0) {
            state->sum_delta_ns += delta_ns;
            ++state->interval_count;
            state->min_delta_ns = std::min(state->min_delta_ns, delta_ns);
            state->max_delta_ns = std::max(state->max_delta_ns, delta_ns);

            const int64_t expected_ns = 1'000'000'000LL / state->expected_fps;
            const int64_t elapsed_slots = (delta_ns + expected_ns / 2) / expected_ns;
            if (elapsed_slots > 1) {
                const int64_t missing = elapsed_slots - 1;
                state->missing_count += missing;
                __android_log_print(
                        ANDROID_LOG_WARN,
                        kLogTag,
                        "Native PRIVATE gap: frame=%" PRId64
                        ", delta=%" PRId64 " ns, inferredMissing=%" PRId64
                        ", totalMissing=%" PRId64,
                        state->frame_count,
                        delta_ns,
                        missing,
                        state->missing_count);
            }
        }
    } else {
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "Received first native PRIVATE frame");
    }
    state->previous_timestamp_ns = timestamp_ns;

    if (state->interval_count >= state->expected_fps) {
        const double observed_fps =
                state->interval_count * 1'000'000'000.0 / state->sum_delta_ns;
        __android_log_print(
                ANDROID_LOG_INFO,
                kLogTag,
                "Native PRIVATE FPS=%.3f, delta=[%" PRId64 ",%" PRId64
                "] ns, frames=%" PRId64 ", missing=%" PRId64,
                observed_fps,
                state->min_delta_ns,
                state->max_delta_ns,
                state->frame_count,
                state->missing_count);
        state->sum_delta_ns = 0;
        state->interval_count = 0;
        state->min_delta_ns = std::numeric_limits<int64_t>::max();
        state->max_delta_ns = std::numeric_limits<int64_t>::min();
    }
}

void on_image_available(void* context, AImageReader* reader) {
    auto* state = static_cast<ReaderState*>(context);
    // The platform may dispatch more than one listener invocation at once.
    // Serialize acquisition as well as accounting so timestamps cannot be
    // observed out of queue order by competing callbacks.
    std::lock_guard<std::mutex> callback_lock(state->callback_mutex);
    while (true) {
        AImage* image = nullptr;
        int acquire_fence_fd = -1;
        const media_status_t status =
                AImageReader_acquireNextImageAsync(reader, &image, &acquire_fence_fd);
        if (status == AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE) {
            return;
        }
        if (status != AMEDIA_OK || image == nullptr) {
            __android_log_print(
                    ANDROID_LOG_ERROR,
                    kLogTag,
                    "AImageReader_acquireNextImage failed: %d",
                    status);
            return;
        }
        process_image(state, image);
        // No pixel access occurs in this diagnostic. Passing the producer's
        // acquire fence straight back as the release fence avoids a synchronous
        // wait and returns the PRIVATE buffer as soon as production completes.
        AImage_deleteAsync(image, acquire_fence_fd);
    }
}

void release_reader_locked() {
    if (g_reader == nullptr) {
        return;
    }
    if (g_reader->reader != nullptr) {
        AImageReader_setImageListener(g_reader->reader, nullptr);
        AImageReader_delete(g_reader->reader);
        g_reader->reader = nullptr;
    }
    __android_log_print(
            ANDROID_LOG_INFO,
            kLogTag,
            "Released native PRIVATE reader: frames=%" PRId64 ", missing=%" PRId64,
            g_reader->frame_count,
            g_reader->missing_count);
    delete g_reader;
    g_reader = nullptr;
}

}  // namespace

extern "C" JNIEXPORT jobject JNICALL
Java_com_sam6fa50_protocam_experimental_nativecapture_NativeTimingReader_create(
        JNIEnv* env,
        jclass,
        jint width,
        jint height,
        jint max_images,
        jint expected_fps) {
    std::lock_guard<std::mutex> lock(g_reader_mutex);
    release_reader_locked();

    auto* state = new ReaderState();
    state->expected_fps = std::max(1, static_cast<int>(expected_fps));
    const uint64_t usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
            AHARDWAREBUFFER_USAGE_VIDEO_ENCODE;
    const media_status_t create_status = AImageReader_newWithUsage(
            width,
            height,
            AIMAGE_FORMAT_PRIVATE,
            usage,
            max_images,
            &state->reader);
    if (create_status != AMEDIA_OK || state->reader == nullptr) {
        __android_log_print(
                ANDROID_LOG_ERROR,
                kLogTag,
                "AImageReader_newWithUsage failed: %d",
                create_status);
        delete state;
        return nullptr;
    }

    AImageReader_ImageListener listener{
            .context = state,
            .onImageAvailable = on_image_available,
    };
    const media_status_t listener_status =
            AImageReader_setImageListener(state->reader, &listener);
    if (listener_status != AMEDIA_OK) {
        __android_log_print(
                ANDROID_LOG_ERROR,
                kLogTag,
                "AImageReader_setImageListener failed: %d",
                listener_status);
        AImageReader_delete(state->reader);
        delete state;
        return nullptr;
    }

    ANativeWindow* window = nullptr;
    const media_status_t window_status = AImageReader_getWindow(state->reader, &window);
    if (window_status != AMEDIA_OK || window == nullptr) {
        __android_log_print(
                ANDROID_LOG_ERROR,
                kLogTag,
                "AImageReader_getWindow failed: %d",
                window_status);
        AImageReader_delete(state->reader);
        delete state;
        return nullptr;
    }

    jobject surface = ANativeWindow_toSurface(env, window);
    if (surface == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "ANativeWindow_toSurface failed");
        AImageReader_delete(state->reader);
        delete state;
        return nullptr;
    }

    g_reader = state;
    __android_log_print(
            ANDROID_LOG_INFO,
            kLogTag,
            "Created native PRIVATE reader: %dx%d, maxImages=%d, expectedFps=%d",
            width,
            height,
            max_images,
            expected_fps);
    return surface;
}

extern "C" JNIEXPORT void JNICALL
Java_com_sam6fa50_protocam_experimental_nativecapture_NativeTimingReader_release(
        JNIEnv*,
        jclass) {
    std::lock_guard<std::mutex> lock(g_reader_mutex);
    release_reader_locked();
}
