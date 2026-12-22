#define _GNU_SOURCE
#include "qemu_backend_internal.h"
#include "spsc_ring.h"

#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#define IPOD_LOG_TAG "liePodQEMU"
#define IPOD_LOG_RING_BYTES (256u * 1024u) /* 256 KiB */
#define IPOD_LOG_LINE_MAX 4096u

static pthread_mutex_t g_log_cb_lock = PTHREAD_MUTEX_INITIALIZER;
static ipod_log_cb_t g_log_cb = NULL;
static void *g_log_cb_user = NULL;

static pthread_mutex_t g_log_state_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_log_drain_lock = PTHREAD_MUTEX_INITIALIZER;
static spsc_ring_t g_log_ring;
static bool g_log_ring_ready = false;
static bool g_log_running = false;
static int g_orig_stderr = -1;
static pthread_t g_reader_thread;

void qemu_log_set_cb(ipod_log_cb_t cb, void *user) {
    pthread_mutex_lock(&g_log_cb_lock);
    g_log_cb = cb;
    g_log_cb_user = user;
    pthread_mutex_unlock(&g_log_cb_lock);
}

void qemu_log_msg(int level, const char *msg) {
    if (!msg) {
        return;
    }

    __android_log_write(level, IPOD_LOG_TAG, msg);

    pthread_mutex_lock(&g_log_cb_lock);
    ipod_log_cb_t cb = g_log_cb;
    void *user = g_log_cb_user;
    pthread_mutex_unlock(&g_log_cb_lock);

    if (cb) {
        cb(level, msg, user);
    }
}

static void emit_line(const char *line, size_t len) {
    if (len == 0) {
        return;
    }
    char buf[IPOD_LOG_LINE_MAX + 1u];
    if (len > IPOD_LOG_LINE_MAX) {
        len = IPOD_LOG_LINE_MAX;
    }
    memcpy(buf, line, len);
    buf[len] = '\0';
    qemu_log_msg(ANDROID_LOG_INFO, buf);
}

static void *log_reader_main(void *arg) {
    int rd = (int)(intptr_t)arg;

    uint8_t chunk[2048];
    char line[IPOD_LOG_LINE_MAX];
    size_t line_len = 0;

    for (;;) {
        ssize_t n = read(rd, chunk, sizeof(chunk));
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            break;
        }
        if (n == 0) {
            break;
        }

        (void)spsc_ring_write(&g_log_ring, chunk, (size_t)n);

        for (ssize_t i = 0; i < n; i++) {
            char c = (char)chunk[i];
            if (c == '\n') {
                emit_line(line, line_len);
                line_len = 0;
            } else if (c != '\r') {
                if (c == '\0') {
                    c = ' ';
                }
                if (line_len < IPOD_LOG_LINE_MAX) {
                    line[line_len++] = c;
                }
                if (line_len == IPOD_LOG_LINE_MAX) {
                    emit_line(line, line_len);
                    line_len = 0;
                }
            }
        }
    }

    if (line_len > 0) {
        emit_line(line, line_len);
    }
    if (rd >= 0) {
        close(rd);
    }
    return NULL;
}

int qemu_log_start(void) {
    pthread_mutex_lock(&g_log_state_lock);
    if (g_log_running) {
        pthread_mutex_unlock(&g_log_state_lock);
        return 0;
    }

    /* Lock order: g_log_state_lock -> g_log_drain_lock (never reversed). */
    pthread_mutex_lock(&g_log_drain_lock);
    if (!g_log_ring_ready) {
        if (!spsc_ring_init(&g_log_ring, IPOD_LOG_RING_BYTES)) {
            pthread_mutex_unlock(&g_log_drain_lock);
            pthread_mutex_unlock(&g_log_state_lock);
            return -ENOMEM;
        }
        g_log_ring_ready = true;
    } else {
        spsc_ring_clear(&g_log_ring);
    }
    pthread_mutex_unlock(&g_log_drain_lock);

    int fds[2] = {-1, -1};
    if (pipe2(fds, O_CLOEXEC) != 0) {
        int err = -errno;
        pthread_mutex_unlock(&g_log_state_lock);
        return err;
    }

    int saved_stderr = fcntl(STDERR_FILENO, F_DUPFD_CLOEXEC, 0);
    if (saved_stderr < 0) {
        int err = -errno;
        close(fds[0]);
        close(fds[1]);
        pthread_mutex_unlock(&g_log_state_lock);
        return err;
    }

    if (dup2(fds[1], STDERR_FILENO) < 0) {
        int err = -errno;
        close(saved_stderr);
        close(fds[0]);
        close(fds[1]);
        pthread_mutex_unlock(&g_log_state_lock);
        return err;
    }
    close(fds[1]);

    g_orig_stderr = saved_stderr;
    g_log_running = true;

    int rc = pthread_create(&g_reader_thread, NULL, log_reader_main,
                            (void *)(intptr_t)fds[0]);
    if (rc != 0) {
        (void)dup2(g_orig_stderr, STDERR_FILENO);
        close(g_orig_stderr);
        close(fds[0]);
        g_orig_stderr = -1;
        g_log_running = false;
        pthread_mutex_unlock(&g_log_state_lock);
        return -rc;
    }

    pthread_mutex_unlock(&g_log_state_lock);
    return 0;
}

void qemu_log_stop(void) {
    pthread_mutex_lock(&g_log_state_lock);
    if (!g_log_running) {
        pthread_mutex_unlock(&g_log_state_lock);
        return;
    }

    fflush(stderr);
    int orig = g_orig_stderr;
    pthread_t th = g_reader_thread;
    g_orig_stderr = -1;
    g_log_running = false;

    /* Restoring STDERR closes the final write end so the reader drains to EOF and closes its fd. */
    if (orig >= 0) {
        (void)dup2(orig, STDERR_FILENO);
        close(orig);
    }
    pthread_mutex_unlock(&g_log_state_lock);

    (void)pthread_join(th, NULL);
}

size_t qemu_log_drain(char *out, size_t max_bytes) {
    if (!out || max_bytes == 0) {
        return 0;
    }

    pthread_mutex_lock(&g_log_drain_lock);
    if (!g_log_ring_ready) {
        out[0] = '\0';
        pthread_mutex_unlock(&g_log_drain_lock);
        return 0;
    }

    size_t n = spsc_ring_read(&g_log_ring, (uint8_t *)out, max_bytes - 1u);
    out[n] = '\0';
    pthread_mutex_unlock(&g_log_drain_lock);
    return n;
}
