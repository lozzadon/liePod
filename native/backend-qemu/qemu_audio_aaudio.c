#include "qemu_backend_internal.h"
#include "spsc_ring.h"

#include <aaudio/AAudio.h>
#include <errno.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define IPOD_AUDIO_SAMPLE_RATE 44100
#define IPOD_AUDIO_CHANNELS 2
#define IPOD_AUDIO_FRAME_BYTES (IPOD_AUDIO_CHANNELS * sizeof(int16_t))
#define IPOD_AUDIO_RING_BYTES (1u << 20) /* 1 MiB */
/* 300 ms priming cushion matching ipod_classic_i2s.c:326 (44100 * 4 * 0.300) */
#define IPOD_AUDIO_PRIME_BYTES 52920u

static pthread_mutex_t g_audio_lock = PTHREAD_MUTEX_INITIALIZER;
static AAudioStream *g_stream = NULL;
static spsc_ring_t g_ring;
static bool g_ring_ready = false;

static atomic_bool g_paused = true;
static atomic_bool g_primed = false;
static atomic_bool g_needs_restart = false;
static atomic_bool g_rate_warned = false;

static aaudio_data_callback_result_t aaudio_data_cb(AAudioStream *stream,
                                                    void *user_data,
                                                    void *audio_data,
                                                    int32_t num_frames) {
    (void)stream;
    (void)user_data;

    if (!audio_data || num_frames <= 0) {
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    size_t bytes_wanted = (size_t)num_frames * IPOD_AUDIO_FRAME_BYTES;
    if (atomic_load_explicit(&g_paused, memory_order_acquire)) {
        memset(audio_data, 0, bytes_wanted);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    if (!atomic_load_explicit(&g_primed, memory_order_acquire)) {
        if (spsc_ring_available(&g_ring) < IPOD_AUDIO_PRIME_BYTES) {
            memset(audio_data, 0, bytes_wanted);
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }
        atomic_store_explicit(&g_primed, true, memory_order_release);
    }

    size_t got = spsc_ring_read(&g_ring, (uint8_t *)audio_data, bytes_wanted);
    if (got < bytes_wanted) {
        memset((uint8_t *)audio_data + got, 0, bytes_wanted - got);
        atomic_store_explicit(&g_primed, false, memory_order_release);
    }

    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void aaudio_error_cb(AAudioStream *stream,
                            void *user_data,
                            aaudio_result_t error) {
    (void)stream;
    (void)user_data;
    if (error == AAUDIO_ERROR_DISCONNECTED) {
        atomic_store_explicit(&g_needs_restart, true, memory_order_release);
    }
}

static aaudio_result_t open_stream_with_mode(aaudio_performance_mode_t mode,
                                             AAudioStream **out_stream) {
    AAudioStreamBuilder *builder = NULL;
    aaudio_result_t res = AAudio_createStreamBuilder(&builder);
    if (res != AAUDIO_OK || !builder) {
        return (res != AAUDIO_OK) ? res : AAUDIO_ERROR_INTERNAL;
    }

    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSampleRate(builder, IPOD_AUDIO_SAMPLE_RATE);
    AAudioStreamBuilder_setChannelCount(builder, IPOD_AUDIO_CHANNELS);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setPerformanceMode(builder, mode);
    AAudioStreamBuilder_setDataCallback(builder, aaudio_data_cb, NULL);
    AAudioStreamBuilder_setErrorCallback(builder, aaudio_error_cb, NULL);

    AAudioStream *stream = NULL;
    res = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);

    if (res == AAUDIO_OK && stream) {
        *out_stream = stream;
    }
    return res;
}

static int open_stream_locked(void) {
    if (g_stream) {
        AAudioStream_requestStop(g_stream);
        AAudioStream_close(g_stream);
        g_stream = NULL;
    }

    AAudioStream *stream = NULL;
    aaudio_result_t res = open_stream_with_mode(AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, &stream);
    if (res != AAUDIO_OK) {
        qemu_log_msg(5, "aaudio: LOW_LATENCY stream open failed, retrying default mode");
        res = open_stream_with_mode(AAUDIO_PERFORMANCE_MODE_NONE, &stream);
    }
    if (res != AAUDIO_OK || !stream) {
        char msg[128];
        snprintf(msg, sizeof(msg), "aaudio: openStream failed (%d)", (int)res);
        qemu_log_msg(6, msg);
        return -EIO;
    }

    g_stream = stream;
    atomic_store_explicit(&g_needs_restart, false, memory_order_release);
    return 0;
}

int qemu_audio_init(void) {
    pthread_mutex_lock(&g_audio_lock);
    if (!g_ring_ready) {
        if (!spsc_ring_init(&g_ring, IPOD_AUDIO_RING_BYTES)) {
            pthread_mutex_unlock(&g_audio_lock);
            return -ENOMEM;
        }
        g_ring_ready = true;
    } else {
        spsc_ring_clear(&g_ring);
    }

    atomic_store_explicit(&g_primed, false, memory_order_release);
    atomic_store_explicit(&g_rate_warned, false, memory_order_release);
    atomic_store_explicit(&g_paused, true, memory_order_release);

    int rc = open_stream_locked();
    if (rc == 0 && g_stream) {
        aaudio_result_t start_res = AAudioStream_requestStart(g_stream);
        if (start_res == AAUDIO_OK) {
            atomic_store_explicit(&g_paused, false, memory_order_release);
        } else {
            char msg[128];
            snprintf(msg, sizeof(msg), "aaudio: initial requestStart failed (%d)", (int)start_res);
            qemu_log_msg(5, msg);
        }
    }
    pthread_mutex_unlock(&g_audio_lock);

    /* Returning 0 even when AAudio device open fails keeps emulation usable silently. */
    return 0;
}

void qemu_audio_pcm_sink(const int16_t *pcm, size_t frames,
                         uint32_t rate, void *opaque) {
    (void)opaque;

    if (!pcm || frames == 0 || frames > SIZE_MAX / IPOD_AUDIO_FRAME_BYTES) {
        return;
    }
    if (!g_ring_ready) {
        return;
    }

    if (rate != IPOD_AUDIO_SAMPLE_RATE &&
        !atomic_exchange_explicit(&g_rate_warned, true, memory_order_acq_rel)) {
        char msg[128];
        snprintf(msg, sizeof(msg),
                 "aaudio: guest I2S rate %u Hz differs from output %d Hz",
                 rate, IPOD_AUDIO_SAMPLE_RATE);
        qemu_log_msg(5, msg);
    }

    if (atomic_load_explicit(&g_needs_restart, memory_order_acquire) &&
        !atomic_load_explicit(&g_paused, memory_order_acquire)) {
        if (pthread_mutex_trylock(&g_audio_lock) == 0) {
            if (atomic_load_explicit(&g_needs_restart, memory_order_acquire)) {
                if (open_stream_locked() == 0 && g_stream) {
                    (void)AAudioStream_requestStart(g_stream);
                }
            }
            pthread_mutex_unlock(&g_audio_lock);
        }
    }

    if (atomic_load_explicit(&g_paused, memory_order_acquire)) {
        return;
    }

    (void)spsc_ring_write(&g_ring, (const uint8_t *)pcm, frames * IPOD_AUDIO_FRAME_BYTES);
}

void qemu_audio_pause(void) {
    atomic_store_explicit(&g_paused, true, memory_order_release);
    pthread_mutex_lock(&g_audio_lock);
    if (g_stream) {
        (void)AAudioStream_requestPause(g_stream);
    }
    pthread_mutex_unlock(&g_audio_lock);
}

void qemu_audio_resume(void) {
    pthread_mutex_lock(&g_audio_lock);
    if (!g_stream || atomic_load_explicit(&g_needs_restart, memory_order_acquire)) {
        (void)open_stream_locked();
    }
    if (g_stream) {
        (void)AAudioStream_requestStart(g_stream);
    }
    atomic_store_explicit(&g_paused, false, memory_order_release);
    pthread_mutex_unlock(&g_audio_lock);
}

void qemu_audio_destroy(void) {
    atomic_store_explicit(&g_paused, true, memory_order_release);
    atomic_store_explicit(&g_primed, false, memory_order_release);
    atomic_store_explicit(&g_needs_restart, false, memory_order_release);

    pthread_mutex_lock(&g_audio_lock);
    if (g_stream) {
        (void)AAudioStream_requestStop(g_stream);
        (void)AAudioStream_close(g_stream);
        g_stream = NULL;
    }
    if (g_ring_ready) {
        spsc_ring_free(&g_ring);
        g_ring_ready = false;
    }
    pthread_mutex_unlock(&g_audio_lock);
}
