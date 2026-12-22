#include "qemu_backend_internal.h"

#include <pthread.h>
#include <stdlib.h>
#include <string.h>

typedef struct alloc_node {
    uint8_t *ptr;
    void (*free_pcm)(uint8_t *ptr, void *user);
    void *user;
    struct alloc_node *next;
} alloc_node_t;

static pthread_mutex_t g_bridge_lock = PTHREAD_MUTEX_INITIALIZER;
static ipod_audio_decoder_cbs_t g_cbs;
static alloc_node_t *g_allocs = NULL;

void qemu_hle_audio_bridge_set_cbs(const ipod_audio_decoder_cbs_t *cbs) {
    pthread_mutex_lock(&g_bridge_lock);
    if (cbs) {
        g_cbs = *cbs;
    } else {
        memset(&g_cbs, 0, sizeof(g_cbs));
    }
    pthread_mutex_unlock(&g_bridge_lock);
}

static bool bridge_probe_tag(const char *path, const char *key,
                             char *out, size_t n, void *opaque) {
    (void)opaque;

    if (!path || !key || !out || n == 0) {
        return false;
    }

    pthread_mutex_lock(&g_bridge_lock);
    ipod_audio_decoder_cbs_t snap = g_cbs;
    pthread_mutex_unlock(&g_bridge_lock);

    if (!snap.probe_tag) {
        return false;
    }
    return snap.probe_tag(path, key, out, n, snap.user);
}

static uint8_t *bridge_decode_pcm(const char *path, size_t *out_bytes, void *opaque) {
    (void)opaque;

    if (!path || !out_bytes) {
        return NULL;
    }
    *out_bytes = 0;

    pthread_mutex_lock(&g_bridge_lock);
    ipod_audio_decoder_cbs_t snap = g_cbs;
    pthread_mutex_unlock(&g_bridge_lock);

    if (!snap.decode_pcm) {
        return NULL;
    }

    uint8_t *buf = snap.decode_pcm(path, out_bytes, snap.user);
    if (!buf) {
        return NULL;
    }

    if (snap.free_pcm) {
        alloc_node_t *node = (alloc_node_t *)malloc(sizeof(*node));
        if (!node) {
            snap.free_pcm(buf, snap.user);
            *out_bytes = 0;
            return NULL;
        }
        node->ptr = buf;
        node->free_pcm = snap.free_pcm;
        node->user = snap.user;

        pthread_mutex_lock(&g_bridge_lock);
        node->next = g_allocs;
        g_allocs = node;
        pthread_mutex_unlock(&g_bridge_lock);
    }

    return buf;
}

static void bridge_free_pcm(uint8_t *ptr, void *opaque) {
    (void)opaque;

    if (!ptr) {
        return;
    }

    void (*free_fn)(uint8_t *, void *) = NULL;
    void *user = NULL;
    alloc_node_t *found = NULL;

    pthread_mutex_lock(&g_bridge_lock);
    alloc_node_t **pp = &g_allocs;
    while (*pp) {
        if ((*pp)->ptr == ptr) {
            found = *pp;
            *pp = found->next;
            free_fn = found->free_pcm;
            user = found->user;
            break;
        }
        pp = &(*pp)->next;
    }
    pthread_mutex_unlock(&g_bridge_lock);

    if (found) {
        free(found);
        if (free_fn) {
            free_fn(ptr, user);
        }
        return;
    }

    pthread_mutex_lock(&g_bridge_lock);
    free_fn = g_cbs.free_pcm;
    user = g_cbs.user;
    pthread_mutex_unlock(&g_bridge_lock);

    if (free_fn) {
        free_fn(ptr, user);
    }
}

void qemu_hle_audio_bridge_register(void) {
    ipod_classic_hle_audio_set_decoder_cbs(bridge_probe_tag,
                                           bridge_decode_pcm,
                                           bridge_free_pcm,
                                           NULL);
}

void qemu_hle_audio_bridge_unregister(void) {
    ipod_classic_hle_audio_set_decoder_cbs(NULL, NULL, NULL, NULL);
}
