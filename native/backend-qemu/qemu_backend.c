#define _GNU_SOURCE
#include "qemu_backend_internal.h"

#include <errno.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef enum backend_state {
    STATE_IDLE = 0,
    STATE_CREATED = 1,
    STATE_STARTING = 2,
    STATE_RUNNING = 3,
    STATE_PAUSED = 4,
    STATE_STOPPING = 5,
    STATE_STOPPED = 6,
} backend_state_t;

typedef struct owned_config {
    char *machine_id;
    char *kernel_path;
    char *base_disk_path;
    char *disk_overlay_path;
    char *cache_dir;
    uint32_t iram_spill;
    bool sha1_off;
    bool sm1_irq;
    bool sm1_slots;
    bool sm1_decode;
    bool sm1_feed_off;
    bool disp_alpha;
    bool hle_audio_datapath;
    bool hle_audio_sustain;
    int sm1_nslots;
    ipod_pmu_charger_t pmu_charger;
    ipod_sm1_profile_t sm1;
    uint32_t trace_mask;
} owned_config_t;

typedef struct sync_bh_req {
    pthread_mutex_t lock;
    pthread_cond_t cond;
    void (*fn)(void *ctx);
    void *ctx;
    bool done;
    bool cancelled;
    int refcount;
    struct sync_bh_req *next;
} sync_bh_req_t;

static pthread_mutex_t g_state_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_state_cond = PTHREAD_COND_INITIALIZER;
static backend_state_t g_state = STATE_IDLE;
static owned_config_t g_cfg;
static pthread_t g_qemu_thread;
static bool g_qemu_thread_started = false;
static bool g_join_in_progress = false;
static bool g_teardown_done = true;
static bool g_stop_requested = false;
static bool g_qemu_ever_started = false;
static bool g_main_loop_active = false;
static sync_bh_req_t *g_sync_reqs = NULL;

static void free_owned_config(owned_config_t *cfg) {
    free(cfg->machine_id);
    free(cfg->kernel_path);
    free(cfg->base_disk_path);
    free(cfg->disk_overlay_path);
    free(cfg->cache_dir);
    memset(cfg, 0, sizeof(*cfg));
}

static char *dup_or_null(const char *s) {
    return (s && s[0]) ? strdup(s) : NULL;
}

static void set_env_flag(const char *name, bool on) {
    if (on) {
        setenv(name, "1", 1);
    } else {
        unsetenv(name);
    }
}

static void set_env_u32(const char *name, uint32_t val, bool hex) {
    if (val == 0) {
        unsetenv(name);
        return;
    }
    char buf[32];
    if (hex) {
        snprintf(buf, sizeof(buf), "0x%08x", val);
    } else {
        snprintf(buf, sizeof(buf), "%u", val);
    }
    setenv(name, buf, 1);
}

static void apply_env_config(const owned_config_t *cfg) {
    set_env_u32("IRAMSPILL", cfg->iram_spill, false);
    set_env_flag("SHA1_OFF", cfg->sha1_off);
    set_env_flag("SM1_IRQ", cfg->sm1_irq);
    set_env_flag("SM1_SLOTS", cfg->sm1_slots);
    if (cfg->sm1_nslots > 0) {
        char buf[32];
        snprintf(buf, sizeof(buf), "%d", cfg->sm1_nslots);
        setenv("SM1_NSLOTS", buf, 1);
    } else {
        unsetenv("SM1_NSLOTS");
    }
    set_env_flag("SM1_DECODE", cfg->sm1_decode);
    set_env_flag("SM1_FEED_OFF", cfg->sm1_feed_off);
    set_env_u32("SM1_SLOT_DESC", cfg->sm1.slot_desc, true);
    set_env_u32("SM1_SLOT_ARRAY", cfg->sm1.slot_array, true);
    set_env_u32("SM1_SLOT_PCM", cfg->sm1.slot_pcm, true);
    set_env_flag("DISP_ALPHA", cfg->disp_alpha);

    switch (cfg->pmu_charger) {
    case IPOD_PMU_ADAPTER:
        setenv("PMUCHARGER", "adapter", 1);
        break;
    case IPOD_PMU_USB:
        setenv("PMUCHARGER", "usb", 1);
        break;
    case IPOD_PMU_BATTERY:
    default:
        unsetenv("PMUCHARGER");
        break;
    }

    setenv("AUDIOLIVE", "1", 1);
    set_env_flag("HLE_AUDIO_DATAPATH", cfg->hle_audio_datapath);
    set_env_flag("HLE_AUDIO_SUSTAIN", cfg->hle_audio_sustain);
    if (cfg->base_disk_path && cfg->base_disk_path[0]) {
        setenv("HLE_AUDIO_DISK", cfg->base_disk_path, 1);
    } else {
        unsetenv("HLE_AUDIO_DISK");
    }
    if (cfg->cache_dir && cfg->cache_dir[0]) {
        setenv("TMPDIR", cfg->cache_dir, 1);
    }

    set_env_flag("DISPTRACE", (cfg->trace_mask & IPOD_TRACE_DISP) != 0);
    set_env_flag("WHEELTRACE", (cfg->trace_mask & IPOD_TRACE_WHEEL) != 0);
    set_env_flag("SM1TRACE", (cfg->trace_mask & IPOD_TRACE_SM1) != 0);
    set_env_flag("PMUTRACE", (cfg->trace_mask & IPOD_TRACE_PMU) != 0);
    set_env_flag("ATATRACE", (cfg->trace_mask & IPOD_TRACE_ATA) != 0);
    set_env_flag("LCDTRACE", (cfg->trace_mask & IPOD_TRACE_LCD) != 0);
    set_env_flag("I2SCOUNT", (cfg->trace_mask & IPOD_TRACE_I2SCOUNT) != 0);
    set_env_flag("DMATRACE", (cfg->trace_mask & IPOD_TRACE_DMA) != 0);
}

static char *escape_drive_path(const char *path) {
    size_t len = strlen(path);
    size_t commas = 0;
    for (size_t i = 0; i < len; i++) {
        if (path[i] == ',') {
            commas++;
        }
    }
    char *out = (char *)malloc(len + commas + 1u);
    if (!out) {
        return NULL;
    }
    size_t j = 0;
    for (size_t i = 0; i < len; i++) {
        if (path[i] == ',') {
            out[j++] = ',';
        }
        out[j++] = path[i];
    }
    out[j] = '\0';
    return out;
}

static void sync_req_unref(sync_bh_req_t *req) {
    bool destroy = false;
    pthread_mutex_lock(&req->lock);
    req->refcount--;
    if (req->refcount == 0) {
        destroy = true;
    }
    pthread_mutex_unlock(&req->lock);
    if (destroy) {
        pthread_cond_destroy(&req->cond);
        pthread_mutex_destroy(&req->lock);
        free(req);
    }
}

static void sync_req_remove_locked(sync_bh_req_t *target) {
    sync_bh_req_t **pp = &g_sync_reqs;
    while (*pp) {
        if (*pp == target) {
            *pp = target->next;
            target->next = NULL;
            return;
        }
        pp = &(*pp)->next;
    }
}

static void sync_bh_cb(void *opaque) {
    sync_bh_req_t *req = (sync_bh_req_t *)opaque;

    pthread_mutex_lock(&g_state_lock);
    bool cancelled = req->cancelled;
    if (!cancelled) {
        sync_req_remove_locked(req);
    }
    pthread_mutex_unlock(&g_state_lock);

    if (!cancelled && req->fn) {
        req->fn(req->ctx);
    }

    pthread_mutex_lock(&req->lock);
    req->done = true;
    pthread_cond_signal(&req->cond);
    pthread_mutex_unlock(&req->lock);

    sync_req_unref(req);
}

static void cancel_pending_sync_reqs_locked(void) {
    while (g_sync_reqs) {
        sync_bh_req_t *req = g_sync_reqs;
        g_sync_reqs = req->next;
        req->next = NULL;
        req->cancelled = true;
        pthread_mutex_lock(&req->lock);
        req->done = true;
        pthread_cond_signal(&req->cond);
        pthread_mutex_unlock(&req->lock);
        sync_req_unref(req);
    }
}

bool qemu_backend_is_running(void) {
    pthread_mutex_lock(&g_state_lock);
    bool running = g_main_loop_active &&
                   (g_state == STATE_RUNNING || g_state == STATE_PAUSED);
    pthread_mutex_unlock(&g_state_lock);
    return running;
}

int qemu_backend_post_bh(QEMUBHFunc *cb, void *opaque, const char *name) {
    if (!cb) {
        return -EINVAL;
    }

    pthread_mutex_lock(&g_state_lock);
    AioContext *aio = (g_main_loop_active &&
                       (g_state == STATE_RUNNING || g_state == STATE_PAUSED))
                          ? qemu_get_aio_context()
                          : NULL;
    if (!aio) {
        pthread_mutex_unlock(&g_state_lock);
        return -ESHUTDOWN;
    }
    aio_bh_schedule_oneshot_full(aio, cb, opaque, name);
    pthread_mutex_unlock(&g_state_lock);
    return 0;
}

int qemu_backend_run_on_main_loop_sync(void (*fn)(void *ctx), void *ctx) {
    if (!fn) {
        return -EINVAL;
    }

    pthread_mutex_lock(&g_state_lock);
    AioContext *aio = g_main_loop_active ? qemu_get_aio_context() : NULL;
    if (!aio) {
        pthread_mutex_unlock(&g_state_lock);
        return -ESHUTDOWN;
    }

    sync_bh_req_t *req = (sync_bh_req_t *)calloc(1u, sizeof(*req));
    if (!req) {
        pthread_mutex_unlock(&g_state_lock);
        return -ENOMEM;
    }
    pthread_mutex_init(&req->lock, NULL);
    pthread_cond_init(&req->cond, NULL);
    req->fn = fn;
    req->ctx = ctx;
    req->refcount = 2;
    req->next = g_sync_reqs;
    g_sync_reqs = req;
    aio_bh_schedule_oneshot_full(aio, sync_bh_cb, req, "liepod-sync-op");
    pthread_mutex_unlock(&g_state_lock);

    pthread_mutex_lock(&req->lock);
    while (!req->done) {
        pthread_cond_wait(&req->cond, &req->lock);
    }
    bool cancelled = req->cancelled;
    pthread_mutex_unlock(&req->lock);

    sync_req_unref(req);
    return cancelled ? -ECANCELED : 0;
}

static void *qemu_thread_main(void *arg) {
    (void)arg;

    char *escaped_ovl = escape_drive_path(g_cfg.disk_overlay_path);
    if (!escaped_ovl) {
        qemu_log_msg(6, "backend: OOM escaping overlay path");
        pthread_mutex_lock(&g_state_lock);
        g_state = STATE_STOPPED;
        pthread_cond_broadcast(&g_state_cond);
        pthread_mutex_unlock(&g_state_lock);
        return NULL;
    }

    size_t drive_len = strlen("if=ide,format=qcow2,file=") + strlen(escaped_ovl) + 1u;
    char *drive_arg = (char *)malloc(drive_len);
    if (!drive_arg) {
        free(escaped_ovl);
        qemu_log_msg(6, "backend: OOM allocating -drive arg");
        pthread_mutex_lock(&g_state_lock);
        g_state = STATE_STOPPED;
        pthread_cond_broadcast(&g_state_cond);
        pthread_mutex_unlock(&g_state_lock);
        return NULL;
    }
    snprintf(drive_arg, drive_len, "if=ide,format=qcow2,file=%s", escaped_ovl);
    free(escaped_ovl);

    char *argv[] = {
        (char *)"qemu-ipod",
        (char *)"-M",
        g_cfg.machine_id ? g_cfg.machine_id : (char *)"iPod-Classic",
        (char *)"-kernel",
        g_cfg.kernel_path,
        (char *)"-serial",
        (char *)"null",
        (char *)"-drive",
        drive_arg,
        (char *)"-display",
        (char *)"none",
        NULL
    };
    int argc = (int)(sizeof(argv) / sizeof(argv[0])) - 1;

    qemu_log_msg(4, "backend: starting qemu_init()");
    qemu_init(argc, argv);
    free(drive_arg);

    pthread_mutex_lock(&g_state_lock);
    bool abort_early = g_stop_requested;
    pthread_mutex_unlock(&g_state_lock);

    int status = 0;
    if (!abort_early) {
        qemu_display_attach();
        qemu_overlay_set_vm_active(true);

        pthread_mutex_lock(&g_state_lock);
        if (g_stop_requested) {
            abort_early = true;
        } else {
            g_main_loop_active = true;
            g_state = STATE_RUNNING;
            pthread_cond_broadcast(&g_state_cond);
        }
        pthread_mutex_unlock(&g_state_lock);
    }

    if (!abort_early) {
        qemu_log_msg(4, "backend: entering qemu_main_loop()");
        status = qemu_main_loop();
    } else {
        qemu_log_msg(4, "backend: stop requested during startup; skipping qemu_main_loop()");
    }

    qemu_overlay_set_vm_active(false);

    pthread_mutex_lock(&g_state_lock);
    g_main_loop_active = false;
    cancel_pending_sync_reqs_locked();
    pthread_mutex_unlock(&g_state_lock);

    qemu_display_detach();
    qemu_log_msg(4, "backend: running qemu_cleanup()");
    qemu_cleanup(status);

    pthread_mutex_lock(&g_state_lock);
    g_state = STATE_STOPPED;
    pthread_cond_broadcast(&g_state_cond);
    pthread_mutex_unlock(&g_state_lock);
    return NULL;
}

static void pause_bh(void *ctx) {
    int *rc = (int *)ctx;
    int r = vm_stop(RUN_STATE_PAUSED);
    int fr = bdrv_flush_all();
    *rc = (r < 0) ? r : fr;
}

static void resume_bh(void *ctx) {
    (void)ctx;
    vm_start();
}

static void shutdown_bh(void *ctx) {
    (void)ctx;
    (void)bdrv_flush_all();
    qemu_system_shutdown_request(SHUTDOWN_CAUSE_HOST_UI);
}

void ipod_core_set_audio_decoder(const ipod_audio_decoder_cbs_t *cbs) {
    qemu_hle_audio_bridge_set_cbs(cbs);
}

void ipod_core_set_log_cb(ipod_log_cb_t cb, void *user) {
    qemu_log_set_cb(cb, user);
}

void ipod_core_set_surface(void *native_window) {
    qemu_display_set_window(native_window);
}

int ipod_core_create(const ipod_core_config_t *cfg) {
    if (!cfg || !cfg->kernel_path || !cfg->kernel_path[0] ||
        !cfg->base_disk_path || !cfg->base_disk_path[0] ||
        !cfg->disk_overlay_path || !cfg->disk_overlay_path[0]) {
        return -EINVAL;
    }
    if (cfg->pmu_charger < IPOD_PMU_ADAPTER || cfg->pmu_charger > IPOD_PMU_BATTERY) {
        return -EINVAL;
    }

    pthread_mutex_lock(&g_state_lock);
    if (g_state != STATE_IDLE && g_state != STATE_CREATED) {
        pthread_mutex_unlock(&g_state_lock);
        return -EBUSY;
    }

    owned_config_t next;
    memset(&next, 0, sizeof(next));
    next.machine_id = dup_or_null(cfg->machine_id ? cfg->machine_id : "iPod-Classic");
    next.kernel_path = dup_or_null(cfg->kernel_path);
    next.base_disk_path = dup_or_null(cfg->base_disk_path);
    next.disk_overlay_path = dup_or_null(cfg->disk_overlay_path);
    next.cache_dir = dup_or_null(cfg->cache_dir);
    if (!next.machine_id || !next.kernel_path || !next.base_disk_path || !next.disk_overlay_path) {
        free_owned_config(&next);
        pthread_mutex_unlock(&g_state_lock);
        return -ENOMEM;
    }
    next.iram_spill = cfg->iram_spill;
    next.sha1_off = cfg->sha1_off;
    next.sm1_irq = cfg->sm1_irq;
    next.sm1_slots = cfg->sm1_slots;
    next.sm1_decode = cfg->sm1_decode;
    next.sm1_feed_off = cfg->sm1_feed_off;
    next.disp_alpha = cfg->disp_alpha;
    next.hle_audio_datapath = cfg->hle_audio_datapath;
    next.hle_audio_sustain = cfg->hle_audio_sustain;
    next.sm1_nslots = cfg->sm1_nslots;
    next.pmu_charger = cfg->pmu_charger;
    next.sm1 = cfg->sm1;
    next.trace_mask = cfg->trace_mask;

    free_owned_config(&g_cfg);
    g_cfg = next;
    g_state = STATE_CREATED;
    pthread_mutex_unlock(&g_state_lock);
    return 0;
}

int ipod_core_start(void) {
    pthread_mutex_lock(&g_state_lock);
    if (g_state == STATE_IDLE) {
        pthread_mutex_unlock(&g_state_lock);
        return -EINVAL;
    }
    if (g_state == STATE_RUNNING || g_state == STATE_PAUSED ||
        g_state == STATE_STARTING || g_state == STATE_STOPPING) {
        pthread_mutex_unlock(&g_state_lock);
        return -EBUSY;
    }
    if (g_qemu_ever_started) {
        /* Upstream QEMU 8.2.0 holds irreversible process-global static state
         * (e.g., main_loop_tlg clocks). Restarting requires a fresh :emu process. */
        pthread_mutex_unlock(&g_state_lock);
        return -EALREADY;
    }
    g_state = STATE_STARTING;
    g_stop_requested = false;
    g_join_in_progress = false;
    g_teardown_done = false;
    pthread_mutex_unlock(&g_state_lock);

    /* Ensure overlay exists before qemu_init() opens it via -drive. */
    if (access(g_cfg.disk_overlay_path, F_OK) != 0) {
        int orc = qemu_overlay_reset(g_cfg.base_disk_path,
                                     g_cfg.disk_overlay_path,
                                     g_cfg.sha1_off,
                                     NULL, 0);
        if (orc != 0) {
            pthread_mutex_lock(&g_state_lock);
            g_state = STATE_CREATED;
            g_stop_requested = false;
            g_teardown_done = true;
            pthread_cond_broadcast(&g_state_cond);
            pthread_mutex_unlock(&g_state_lock);
            return orc;
        }
    }

    pthread_mutex_lock(&g_state_lock);
    if (g_stop_requested) {
        g_state = STATE_CREATED;
        g_stop_requested = false;
        g_teardown_done = true;
        pthread_cond_broadcast(&g_state_cond);
        pthread_mutex_unlock(&g_state_lock);
        return -ECANCELED;
    }
    pthread_mutex_unlock(&g_state_lock);

    int lrc = qemu_log_start();
    if (lrc != 0) {
        /* Continue without stderr capture if pipe creation fails. */
        lrc = 0;
    }

    (void)qemu_audio_init();

    /* Register PCM sink BEFORE qemu_init() so upstream skips AUD_open_out. */
    ipod_classic_i2s_set_pcm_sink(qemu_audio_pcm_sink, NULL);

    /* Register HLE audio bridge, cache dir, and block reader BEFORE qemu_init(). */
    qemu_hle_audio_bridge_register();
    ipod_classic_hle_audio_set_cache_dir(g_cfg.cache_dir ? g_cfg.cache_dir : "");
    qemu_overlay_register_blk_reader(g_cfg.base_disk_path);

    apply_env_config(&g_cfg);

    /* Hold g_state_lock across pthread_create() so neither qemu_thread_main()
     * nor ipod_core_stop() can observe a post-STARTING state with
     * g_qemu_thread_started == false. */
    pthread_mutex_lock(&g_state_lock);
    int rc = pthread_create(&g_qemu_thread, NULL, qemu_thread_main, NULL);
    if (rc == 0) {
        g_qemu_thread_started = true;
        g_qemu_ever_started = true;
        pthread_cond_broadcast(&g_state_cond);
        while (g_state == STATE_STARTING) {
            pthread_cond_wait(&g_state_cond, &g_state_lock);
        }
        backend_state_t st = g_state;
        bool stopped = g_stop_requested;
        pthread_mutex_unlock(&g_state_lock);

        if (st == STATE_RUNNING && !stopped) {
            return 0;
        }
        return stopped ? -ECANCELED : -EIO;
    }
    pthread_mutex_unlock(&g_state_lock);

    ipod_classic_i2s_set_pcm_sink(NULL, NULL);
    qemu_hle_audio_bridge_unregister();
    qemu_overlay_unregister_blk_reader();
    qemu_audio_destroy();
    qemu_log_stop();

    pthread_mutex_lock(&g_state_lock);
    g_state = STATE_CREATED;
    g_stop_requested = false;
    g_teardown_done = true;
    pthread_cond_broadcast(&g_state_cond);
    pthread_mutex_unlock(&g_state_lock);
    return -rc;
}

int ipod_core_pause(void) {
    pthread_mutex_lock(&g_state_lock);
    if (g_state == STATE_PAUSED) {
        pthread_mutex_unlock(&g_state_lock);
        return 0;
    }
    if (g_state != STATE_RUNNING) {
        pthread_mutex_unlock(&g_state_lock);
        return -EINVAL;
    }
    pthread_mutex_unlock(&g_state_lock);

    int bh_rc = 0;
    int rc = qemu_backend_run_on_main_loop_sync(pause_bh, &bh_rc);
    qemu_audio_pause();

    if (rc != 0) {
        return rc;
    }
    pthread_mutex_lock(&g_state_lock);
    if (g_state == STATE_RUNNING) {
        g_state = STATE_PAUSED;
    }
    pthread_mutex_unlock(&g_state_lock);
    return (bh_rc < 0) ? bh_rc : 0;
}

int ipod_core_resume(void) {
    pthread_mutex_lock(&g_state_lock);
    if (g_state == STATE_RUNNING) {
        pthread_mutex_unlock(&g_state_lock);
        return 0;
    }
    if (g_state != STATE_PAUSED) {
        pthread_mutex_unlock(&g_state_lock);
        return -EINVAL;
    }
    pthread_mutex_unlock(&g_state_lock);

    qemu_audio_resume();
    int rc = qemu_backend_run_on_main_loop_sync(resume_bh, NULL);
    if (rc != 0) {
        qemu_audio_pause();
        return rc;
    }

    pthread_mutex_lock(&g_state_lock);
    if (g_state == STATE_PAUSED) {
        g_state = STATE_RUNNING;
    }
    pthread_mutex_unlock(&g_state_lock);
    return 0;
}

int ipod_core_stop(void) {
    pthread_mutex_lock(&g_state_lock);
    if (g_state == STATE_IDLE || g_state == STATE_CREATED) {
        pthread_mutex_unlock(&g_state_lock);
        return 0;
    }

    g_stop_requested = true;

    /* Wait until startup exits STATE_STARTING so stop() never races pthread_create()
     * or frees g_cfg while start() reads it; qemu_thread_main() aborts before
     * entering qemu_main_loop() once it observes g_stop_requested. */
    while (g_state == STATE_STARTING) {
        pthread_cond_wait(&g_state_cond, &g_state_lock);
    }

    if (g_state == STATE_IDLE || g_state == STATE_CREATED) {
        pthread_mutex_unlock(&g_state_lock);
        return 0;
    }

    /* Serialize concurrent stop()/destroy() callers so exactly one caller joins. */
    if (g_join_in_progress) {
        while (g_join_in_progress) {
            pthread_cond_wait(&g_state_cond, &g_state_lock);
        }
        pthread_mutex_unlock(&g_state_lock);
        return 0;
    }

    bool need_join = g_qemu_thread_started;
    bool need_teardown = need_join || !g_teardown_done;
    pthread_t th = g_qemu_thread;
    bool send_shutdown = g_main_loop_active &&
                         (g_state == STATE_RUNNING || g_state == STATE_PAUSED);

    if (!need_join && !need_teardown) {
        pthread_mutex_unlock(&g_state_lock);
        return 0;
    }

    if (g_state == STATE_RUNNING || g_state == STATE_PAUSED) {
        g_state = STATE_STOPPING;
    }
    g_join_in_progress = true;
    pthread_mutex_unlock(&g_state_lock);

    qemu_audio_pause();
    if (send_shutdown) {
        (void)qemu_backend_run_on_main_loop_sync(shutdown_bh, NULL);
    }

    if (need_join) {
        (void)pthread_join(th, NULL);
    }

    ipod_classic_i2s_set_pcm_sink(NULL, NULL);
    qemu_hle_audio_bridge_unregister();
    qemu_overlay_unregister_blk_reader();
    qemu_audio_destroy();
    qemu_log_stop();

    pthread_mutex_lock(&g_state_lock);
    g_qemu_thread_started = false;
    g_join_in_progress = false;
    g_teardown_done = true;
    g_state = STATE_STOPPED;
    pthread_cond_broadcast(&g_state_cond);
    pthread_mutex_unlock(&g_state_lock);
    return 0;
}

void ipod_core_destroy(void) {
    (void)ipod_core_stop();
    qemu_hle_audio_bridge_set_cbs(NULL);
    qemu_log_set_cb(NULL, NULL);
    qemu_display_destroy();

    pthread_mutex_lock(&g_state_lock);
    free_owned_config(&g_cfg);
    if (g_state == STATE_CREATED || g_state == STATE_STOPPED) {
        g_state = STATE_IDLE;
    }
    pthread_mutex_unlock(&g_state_lock);
}

int ipod_core_reset_overlay(const char *base_path,
                            const char *overlay_path,
                            bool sha1_off,
                            char *report_buf,
                            size_t report_buf_size) {
    pthread_mutex_lock(&g_state_lock);
    bool busy = (g_state == STATE_STARTING ||
                 g_state == STATE_RUNNING ||
                 g_state == STATE_PAUSED ||
                 g_state == STATE_STOPPING);
    pthread_mutex_unlock(&g_state_lock);

    if (busy) {
        if (report_buf && report_buf_size > 0) {
            snprintf(report_buf, report_buf_size, "{\"ok\":false,\"error\":%d}", -EBUSY);
        }
        return -EBUSY;
    }
    return qemu_overlay_reset(base_path, overlay_path, sha1_off, report_buf, report_buf_size);
}
