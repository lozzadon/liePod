#define _GNU_SOURCE
#include "fat_patch.h"
#include "qemu_backend_internal.h"

#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

/* ============================================================================
 * Minimal standalone QCOW2 v3 overlay creator & COW IO adapter
 *
 * Always used for ipod_core_reset_overlay() (valid only while stopped):
 *   - Before qemu_init(), qemu_aio_context is NULL and calling
 *     qemu_init_main_loop() causes qemu_init() to abort on repeat clock init.
 *   - After qemu_cleanup(), qemu_global_mutex remains locked and the block
 *     layer is permanently drained/torn down while qemu_get_aio_context()
 *     stays non-NULL, so QEMU block APIs would deadlock forever.
 * ============================================================================ */

#define QCOW2_MAGIC 0x514649fbu
#define QCOW2_VERSION 3u
#define QCOW2_HEADER_LEN 112u /* sizeof(QCowHeader) in block/qcow2.h */
#define QCOW2_CLUSTER_BITS 16u
#define QCOW2_CLUSTER_SIZE (1u << QCOW2_CLUSTER_BITS) /* 65536 */
#define QCOW2_REFCOUNT_ORDER 4u /* 16-bit refcounts */
#define QCOW2_REFB_ENTRIES (QCOW2_CLUSTER_SIZE / 2u) /* 32768 */
#define QCOW2_TABLE_ENTRIES (QCOW2_CLUSTER_SIZE / 8u) /* 8192 */
#define QCOW2_EXT_BACKING_FORMAT 0xe2792acau
#define QCOW2_OFLAG_COPIED (1ULL << 63)
#define QCOW2_OFFSET_MASK 0x00fffffffffffe00ULL

static void put_be16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v >> 8);
    p[1] = (uint8_t)v;
}

static void put_be32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);
    p[3] = (uint8_t)v;
}

static void put_be64(uint8_t *p, uint64_t v) {
    put_be32(p, (uint32_t)(v >> 32));
    put_be32(p + 4, (uint32_t)v);
}

static uint64_t get_be64(const uint8_t *p) {
    return ((uint64_t)p[0] << 56) |
           ((uint64_t)p[1] << 48) |
           ((uint64_t)p[2] << 40) |
           ((uint64_t)p[3] << 32) |
           ((uint64_t)p[4] << 24) |
           ((uint64_t)p[5] << 16) |
           ((uint64_t)p[6] << 8) |
           (uint64_t)p[7];
}

static int pread_exact_or_zero(int fd, uint64_t off, uint8_t *buf, size_t len, uint64_t file_size) {
    if (off >= file_size) {
        memset(buf, 0, len);
        return 0;
    }
    uint64_t avail = file_size - off;
    size_t want = (avail < len) ? (size_t)avail : len;
    size_t done = 0;
    while (done < want) {
        ssize_t n = pread(fd, buf + done, want - done, (off_t)(off + done));
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -errno;
        }
        if (n == 0) {
            break;
        }
        done += (size_t)n;
    }
    if (done < len) {
        memset(buf + done, 0, len - done);
    }
    return 0;
}

static int pread_all(int fd, uint64_t off, uint8_t *buf, size_t len) {
    size_t done = 0;
    while (done < len) {
        ssize_t n = pread(fd, buf + done, len - done, (off_t)(off + done));
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -errno;
        }
        if (n == 0) {
            return -EIO;
        }
        done += (size_t)n;
    }
    return 0;
}

static int pwrite_all(int fd, uint64_t off, const uint8_t *buf, size_t len) {
    size_t done = 0;
    while (done < len) {
        ssize_t n = pwrite(fd, buf + done, len - done, (off_t)(off + done));
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -errno;
        }
        if (n == 0) {
            return -EIO;
        }
        done += (size_t)n;
    }
    return 0;
}

typedef struct qcow2_local_ctx {
    int base_fd;
    int ovl_fd;
    uint64_t disk_size;
    uint64_t l1_offset;
    uint32_t l1_size;
    uint64_t reftable_offset;
    uint64_t next_cluster_off;
    uint8_t zero_cluster[QCOW2_CLUSTER_SIZE];
} qcow2_local_ctx_t;

static int qcow2_set_refcount_one(qcow2_local_ctx_t *ctx, uint64_t cluster_off) {
    uint64_t cluster_idx = cluster_off >> QCOW2_CLUSTER_BITS;
    uint64_t rt_idx = cluster_idx / QCOW2_REFB_ENTRIES;
    uint64_t rb_ent = cluster_idx % QCOW2_REFB_ENTRIES;
    if (rt_idx >= QCOW2_TABLE_ENTRIES) {
        return -ENOSPC;
    }

    uint8_t entry_buf[8];
    int rc = pread_all(ctx->ovl_fd, ctx->reftable_offset + rt_idx * 8u, entry_buf, 8u);
    if (rc != 0) {
        return rc;
    }

    uint64_t rb_off = get_be64(entry_buf) & QCOW2_OFFSET_MASK;
    if (rb_off == 0) {
        uint64_t new_rb_off = ctx->next_cluster_off;
        ctx->next_cluster_off += QCOW2_CLUSTER_SIZE;
        rc = pwrite_all(ctx->ovl_fd, new_rb_off, ctx->zero_cluster, QCOW2_CLUSTER_SIZE);
        if (rc != 0) {
            return rc;
        }

        /* Mark the new refcount block's own cluster if it falls in this block. */
        uint64_t self_idx = new_rb_off >> QCOW2_CLUSTER_BITS;
        uint64_t self_rt = self_idx / QCOW2_REFB_ENTRIES;
        uint64_t self_ent = self_idx % QCOW2_REFB_ENTRIES;
        uint8_t one_be16[2];
        put_be16(one_be16, 1u);

        if (self_rt == rt_idx) {
            rc = pwrite_all(ctx->ovl_fd, new_rb_off + self_ent * 2u, one_be16, 2u);
            if (rc != 0) {
                return rc;
            }
        } else {
            return -ENOSPC;
        }

        put_be64(entry_buf, new_rb_off);
        rc = pwrite_all(ctx->ovl_fd, ctx->reftable_offset + rt_idx * 8u, entry_buf, 8u);
        if (rc != 0) {
            return rc;
        }
        rb_off = new_rb_off;
    }

    uint8_t one_be16[2];
    put_be16(one_be16, 1u);
    return pwrite_all(ctx->ovl_fd, rb_off + rb_ent * 2u, one_be16, 2u);
}

static int qcow2_alloc_cluster(qcow2_local_ctx_t *ctx, uint64_t *out_off) {
    uint64_t off = ctx->next_cluster_off;
    ctx->next_cluster_off += QCOW2_CLUSTER_SIZE;

    int rc = qcow2_set_refcount_one(ctx, off);
    if (rc != 0) {
        return rc;
    }
    *out_off = off;
    return 0;
}

static int qcow2_init_file(qcow2_local_ctx_t *ctx, const char *base_path) {
    /* QCOW2 spec (docs/interop/qcow2.txt:32-33, block/qcow2.c:1721) caps backing_file_size at 1023. */
    const size_t qcow2_max_backing_len = 1023u;
    size_t backing_len = strlen(base_path);
    const size_t backing_off = QCOW2_HEADER_LEN + 16u + 8u; /* hdr + backing_fmt ext + end ext */
    if (backing_len > qcow2_max_backing_len || backing_off + backing_len > QCOW2_CLUSTER_SIZE) {
        return -ENAMETOOLONG;
    }

    uint64_t cluster_bytes_per_l1 = (uint64_t)QCOW2_TABLE_ENTRIES * QCOW2_CLUSTER_SIZE;
    uint64_t l1_entries_u64 = (ctx->disk_size + cluster_bytes_per_l1 - 1u) / cluster_bytes_per_l1;
    if (l1_entries_u64 == 0 || l1_entries_u64 > (uint64_t)UINT32_MAX) {
        return -EINVAL;
    }
    uint32_t l1_size = (uint32_t)l1_entries_u64;
    uint64_t l1_bytes = (uint64_t)l1_size * 8u;
    uint64_t l1_clusters = (l1_bytes + QCOW2_CLUSTER_SIZE - 1u) / QCOW2_CLUSTER_SIZE;

    /* Cluster 0: header + extensions + backing filename
     * Cluster 1: refcount table (1 cluster)
     * Cluster 2: refcount block 0 (1 cluster)
     * Cluster 3..3+l1_clusters-1: L1 table */
    uint64_t reftable_off = (uint64_t)QCOW2_CLUSTER_SIZE * 1u;
    uint64_t refblock_off = (uint64_t)QCOW2_CLUSTER_SIZE * 2u;
    uint64_t l1_off = (uint64_t)QCOW2_CLUSTER_SIZE * 3u;
    uint64_t total_meta_clusters = 3u + l1_clusters;
    if (total_meta_clusters > QCOW2_REFB_ENTRIES) {
        return -ENOSPC;
    }

    uint8_t *cluster = (uint8_t *)calloc(1u, QCOW2_CLUSTER_SIZE);
    if (!cluster) {
        return -ENOMEM;
    }

    /* Cluster 0: QCowHeader (112 bytes, big-endian) */
    put_be32(cluster + 0, QCOW2_MAGIC);
    put_be32(cluster + 4, QCOW2_VERSION);
    put_be64(cluster + 8, backing_off);
    put_be32(cluster + 16, (uint32_t)backing_len);
    put_be32(cluster + 20, QCOW2_CLUSTER_BITS);
    put_be64(cluster + 24, ctx->disk_size);
    put_be32(cluster + 32, 0u); /* crypt_method */
    put_be32(cluster + 36, l1_size);
    put_be64(cluster + 40, l1_off);
    put_be64(cluster + 48, reftable_off);
    put_be32(cluster + 56, 1u); /* refcount_table_clusters */
    put_be32(cluster + 60, 0u); /* nb_snapshots */
    put_be64(cluster + 64, 0u); /* snapshots_offset */
    put_be64(cluster + 72, 0u); /* incompatible_features */
    put_be64(cluster + 80, 0u); /* compatible_features */
    put_be64(cluster + 88, 0u); /* autoclear_features */
    put_be32(cluster + 96, QCOW2_REFCOUNT_ORDER);
    put_be32(cluster + 100, QCOW2_HEADER_LEN);
    cluster[104] = 0u; /* compression_type = zlib */

    /* Extension: backing format = "raw" (magic 4B + len 4B + data padded to 8B) */
    put_be32(cluster + QCOW2_HEADER_LEN, QCOW2_EXT_BACKING_FORMAT);
    put_be32(cluster + QCOW2_HEADER_LEN + 4u, 3u);
    memcpy(cluster + QCOW2_HEADER_LEN + 8u, "raw", 3u);
    /* End-of-extensions sentinel (already zeroed at offset 128..135) */
    memcpy(cluster + backing_off, base_path, backing_len);

    int rc = pwrite_all(ctx->ovl_fd, 0u, cluster, QCOW2_CLUSTER_SIZE);
    if (rc != 0) {
        goto out;
    }

    /* Cluster 1: refcount table */
    memset(cluster, 0, QCOW2_CLUSTER_SIZE);
    put_be64(cluster, refblock_off);
    rc = pwrite_all(ctx->ovl_fd, reftable_off, cluster, QCOW2_CLUSTER_SIZE);
    if (rc != 0) {
        goto out;
    }

    /* Cluster 2: refcount block 0 */
    memset(cluster, 0, QCOW2_CLUSTER_SIZE);
    for (uint64_t i = 0; i < total_meta_clusters; i++) {
        put_be16(cluster + i * 2u, 1u);
    }
    rc = pwrite_all(ctx->ovl_fd, refblock_off, cluster, QCOW2_CLUSTER_SIZE);
    if (rc != 0) {
        goto out;
    }

    /* Clusters 3..: zeroed L1 table */
    memset(cluster, 0, QCOW2_CLUSTER_SIZE);
    for (uint64_t i = 0; i < l1_clusters; i++) {
        rc = pwrite_all(ctx->ovl_fd, l1_off + i * QCOW2_CLUSTER_SIZE, cluster, QCOW2_CLUSTER_SIZE);
        if (rc != 0) {
            goto out;
        }
    }

    ctx->l1_offset = l1_off;
    ctx->l1_size = l1_size;
    ctx->reftable_offset = reftable_off;
    ctx->next_cluster_off = total_meta_clusters * QCOW2_CLUSTER_SIZE;

out:
    free(cluster);
    return rc;
}

static int qcow2_local_read(void *vctx, uint64_t offset, void *buf, size_t len) {
    qcow2_local_ctx_t *ctx = (qcow2_local_ctx_t *)vctx;
    if (offset > ctx->disk_size || len > ctx->disk_size - offset) {
        return -EINVAL;
    }

    uint8_t *dst = (uint8_t *)buf;
    size_t done = 0;
    while (done < len) {
        uint64_t cur = offset + done;
        uint64_t cluster_idx = cur >> QCOW2_CLUSTER_BITS;
        size_t in_cluster = (size_t)(cur & (QCOW2_CLUSTER_SIZE - 1u));
        size_t chunk = QCOW2_CLUSTER_SIZE - in_cluster;
        if (chunk > len - done) {
            chunk = len - done;
        }

        uint32_t l1_idx = (uint32_t)(cluster_idx / QCOW2_TABLE_ENTRIES);
        uint32_t l2_idx = (uint32_t)(cluster_idx % QCOW2_TABLE_ENTRIES);
        uint64_t data_off = 0;

        if (l1_idx < ctx->l1_size) {
            uint8_t e[8];
            int rc = pread_all(ctx->ovl_fd, ctx->l1_offset + (uint64_t)l1_idx * 8u, e, 8u);
            if (rc != 0) {
                return rc;
            }
            uint64_t l2_off = get_be64(e) & QCOW2_OFFSET_MASK;
            if (l2_off != 0) {
                rc = pread_all(ctx->ovl_fd, l2_off + (uint64_t)l2_idx * 8u, e, 8u);
                if (rc != 0) {
                    return rc;
                }
                data_off = get_be64(e) & QCOW2_OFFSET_MASK;
            }
        }

        int rc = (data_off != 0)
                     ? pread_all(ctx->ovl_fd, data_off + in_cluster, dst + done, chunk)
                     : pread_exact_or_zero(ctx->base_fd, cur, dst + done, chunk, ctx->disk_size);
        if (rc != 0) {
            return rc;
        }
        done += chunk;
    }
    return 0;
}

static int qcow2_local_write(void *vctx, uint64_t offset, const void *buf, size_t len) {
    qcow2_local_ctx_t *ctx = (qcow2_local_ctx_t *)vctx;
    if (offset > ctx->disk_size || len > ctx->disk_size - offset) {
        return -EINVAL;
    }

    const uint8_t *src = (const uint8_t *)buf;
    size_t done = 0;
    uint8_t *cow_buf = NULL;

    while (done < len) {
        uint64_t cur = offset + done;
        uint64_t cluster_idx = cur >> QCOW2_CLUSTER_BITS;
        size_t in_cluster = (size_t)(cur & (QCOW2_CLUSTER_SIZE - 1u));
        size_t chunk = QCOW2_CLUSTER_SIZE - in_cluster;
        if (chunk > len - done) {
            chunk = len - done;
        }

        uint32_t l1_idx = (uint32_t)(cluster_idx / QCOW2_TABLE_ENTRIES);
        uint32_t l2_idx = (uint32_t)(cluster_idx % QCOW2_TABLE_ENTRIES);
        if (l1_idx >= ctx->l1_size) {
            free(cow_buf);
            return -EINVAL;
        }

        uint8_t e[8];
        int rc = pread_all(ctx->ovl_fd, ctx->l1_offset + (uint64_t)l1_idx * 8u, e, 8u);
        if (rc != 0) {
            free(cow_buf);
            return rc;
        }
        uint64_t l2_off = get_be64(e) & QCOW2_OFFSET_MASK;
        if (l2_off == 0) {
            rc = qcow2_alloc_cluster(ctx, &l2_off);
            if (rc != 0) {
                free(cow_buf);
                return rc;
            }
            rc = pwrite_all(ctx->ovl_fd, l2_off, ctx->zero_cluster, QCOW2_CLUSTER_SIZE);
            if (rc != 0) {
                free(cow_buf);
                return rc;
            }
            put_be64(e, l2_off | QCOW2_OFLAG_COPIED);
            rc = pwrite_all(ctx->ovl_fd, ctx->l1_offset + (uint64_t)l1_idx * 8u, e, 8u);
            if (rc != 0) {
                free(cow_buf);
                return rc;
            }
        }

        rc = pread_all(ctx->ovl_fd, l2_off + (uint64_t)l2_idx * 8u, e, 8u);
        if (rc != 0) {
            free(cow_buf);
            return rc;
        }
        uint64_t data_off = get_be64(e) & QCOW2_OFFSET_MASK;
        if (data_off == 0) {
            if (!cow_buf) {
                cow_buf = (uint8_t *)malloc(QCOW2_CLUSTER_SIZE);
                if (!cow_buf) {
                    return -ENOMEM;
                }
            }
            uint64_t cluster_base = cluster_idx << QCOW2_CLUSTER_BITS;
            rc = pread_exact_or_zero(ctx->base_fd, cluster_base, cow_buf,
                                     QCOW2_CLUSTER_SIZE, ctx->disk_size);
            if (rc != 0) {
                free(cow_buf);
                return rc;
            }
            memcpy(cow_buf + in_cluster, src + done, chunk);

            rc = qcow2_alloc_cluster(ctx, &data_off);
            if (rc != 0) {
                free(cow_buf);
                return rc;
            }
            rc = pwrite_all(ctx->ovl_fd, data_off, cow_buf, QCOW2_CLUSTER_SIZE);
            if (rc != 0) {
                free(cow_buf);
                return rc;
            }
            put_be64(e, data_off | QCOW2_OFLAG_COPIED);
            rc = pwrite_all(ctx->ovl_fd, l2_off + (uint64_t)l2_idx * 8u, e, 8u);
            if (rc != 0) {
                free(cow_buf);
                return rc;
            }
        } else {
            rc = pwrite_all(ctx->ovl_fd, data_off + in_cluster, src + done, chunk);
            if (rc != 0) {
                free(cow_buf);
                return rc;
            }
        }

        done += chunk;
    }

    free(cow_buf);
    return 0;
}

static int reset_overlay_standalone(const char *base_path,
                                    const char *tmp_path,
                                    bool sha1_off,
                                    fat_patch_report_t *report) {
    int base_fd = open(base_path, O_RDONLY | O_CLOEXEC);
    if (base_fd < 0) {
        return -errno;
    }

    struct stat st;
    if (fstat(base_fd, &st) != 0) {
        int err = -errno;
        close(base_fd);
        return err;
    }
    if (!S_ISREG(st.st_mode) || st.st_size < 512) {
        close(base_fd);
        return -EINVAL;
    }

    int ovl_fd = open(tmp_path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (ovl_fd < 0) {
        int err = -errno;
        close(base_fd);
        return err;
    }

    qcow2_local_ctx_t *ctx = (qcow2_local_ctx_t *)calloc(1u, sizeof(*ctx));
    if (!ctx) {
        close(ovl_fd);
        close(base_fd);
        return -ENOMEM;
    }
    ctx->base_fd = base_fd;
    ctx->ovl_fd = ovl_fd;
    ctx->disk_size = (uint64_t)st.st_size;

    int rc = qcow2_init_file(ctx, base_path);
    if (rc == 0 && sha1_off) {
        rc = fat_patch_apply(qcow2_local_read, qcow2_local_write, ctx, ctx->disk_size, report);
    }
    if (rc == 0 && fsync(ovl_fd) != 0) {
        rc = -errno;
    }

    free(ctx);
    if (close(ovl_fd) != 0 && rc == 0) {
        rc = -errno;
    }
    close(base_fd);
    return rc;
}

static void write_report_ok(char *buf, size_t size, bool sha1_off, const fat_patch_report_t *r) {
    if (!buf || size == 0) {
        return;
    }
    snprintf(buf, size,
             "{\"ok\":true,\"sha1_off\":%s,\"patched_fat\":%d,"
             "\"patched_hash58\":%d,\"skipped_fake_mhbd\":%d,"
             "\"bytes_written\":%" PRIu64 "}",
             sha1_off ? "true" : "false",
             r->patched_fat,
             r->patched_hash58,
             r->skipped_fake_mhbd,
             r->bytes_written);
}

static void write_report_err(char *buf, size_t size, int rc) {
    if (!buf || size == 0) {
        return;
    }
    snprintf(buf, size, "{\"ok\":false,\"error\":%d}", rc);
}

int qemu_overlay_reset(const char *base_path,
                       const char *overlay_path,
                       bool sha1_off,
                       char *report_buf,
                       size_t report_buf_size) {
    if (report_buf && report_buf_size > 0) {
        report_buf[0] = '\0';
    }
    if (!base_path || !base_path[0] || !overlay_path || !overlay_path[0]) {
        write_report_err(report_buf, report_buf_size, -EINVAL);
        return -EINVAL;
    }
    if (strcmp(base_path, overlay_path) == 0) {
        write_report_err(report_buf, report_buf_size, -EINVAL);
        return -EINVAL;
    }

    size_t ovl_len = strlen(overlay_path);
    char *tmp_path = (char *)malloc(ovl_len + 5u);
    if (!tmp_path) {
        write_report_err(report_buf, report_buf_size, -ENOMEM);
        return -ENOMEM;
    }
    snprintf(tmp_path, ovl_len + 5u, "%s.tmp", overlay_path);
    (void)unlink(tmp_path);

    fat_patch_report_t report;
    memset(&report, 0, sizeof(report));

    int rc = reset_overlay_standalone(base_path, tmp_path, sha1_off, &report);

    if (rc == 0) {
        if (rename(tmp_path, overlay_path) != 0) {
            rc = -errno;
            (void)unlink(tmp_path);
        }
    } else {
        (void)unlink(tmp_path);
    }

    free(tmp_path);

    if (rc == 0) {
        write_report_ok(report_buf, report_buf_size, sha1_off, &report);
    } else {
        write_report_err(report_buf, report_buf_size, rc);
    }
    return rc;
}

/* ============================================================================
 * HLE audio block reader backed by QEMU's ide0-hd0 via main-loop BH
 * (falls back to read-only pread() on base_disk.img if ide0-hd0 is unavailable)
 * ============================================================================ */

typedef struct blk_read_req {
    pthread_mutex_t lock;
    pthread_cond_t cond;
    uint64_t off;
    uint32_t len;
    void *buf;
    int rc;
    bool done;
    bool cancelled;
    bool use_fallback;
    int refcount;
    struct blk_read_req *next;
} blk_read_req_t;

static pthread_mutex_t g_blk_lock = PTHREAD_MUTEX_INITIALIZER;
static bool g_vm_active = false;
static char *g_base_disk_path = NULL;
static int g_base_disk_fd = -1;
static blk_read_req_t *g_pending_reqs = NULL;

static void req_unref(blk_read_req_t *req) {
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

static void pending_remove_locked(blk_read_req_t *target) {
    blk_read_req_t **pp = &g_pending_reqs;
    while (*pp) {
        if (*pp == target) {
            *pp = target->next;
            target->next = NULL;
            return;
        }
        pp = &(*pp)->next;
    }
}

static void hle_blk_read_bh(void *opaque) {
    blk_read_req_t *req = (blk_read_req_t *)opaque;

    pthread_mutex_lock(&g_blk_lock);
    bool cancelled = req->cancelled;
    if (!cancelled) {
        pending_remove_locked(req);
    }
    pthread_mutex_unlock(&g_blk_lock);

    if (cancelled) {
        req_unref(req);
        return;
    }

    BlockBackend *blk = blk_by_name(IPOD_IDE_DRIVE_NAME);
    int rc = -ENODEV;
    bool fallback = false;
    if (blk && blk_bs(blk)) {
        rc = blk_pread(blk, (int64_t)req->off, (int64_t)req->len, req->buf, 0);
    } else {
        fallback = true;
    }

    pthread_mutex_lock(&req->lock);
    req->rc = rc;
    req->use_fallback = fallback;
    req->done = true;
    pthread_cond_signal(&req->cond);
    pthread_mutex_unlock(&req->lock);

    req_unref(req);
}

static int fallback_pread_base(uint64_t off, uint32_t len, void *buf) {
    int local_fd = -1;
    int open_err = -ENOENT;

    pthread_mutex_lock(&g_blk_lock);
    if (g_base_disk_fd < 0 && g_base_disk_path && g_base_disk_path[0]) {
        g_base_disk_fd = open(g_base_disk_path, O_RDONLY | O_CLOEXEC);
        if (g_base_disk_fd < 0) {
            open_err = -errno;
        }
    }
    if (g_base_disk_fd >= 0) {
        local_fd = fcntl(g_base_disk_fd, F_DUPFD_CLOEXEC, 0);
        if (local_fd < 0) {
            open_err = -errno;
        }
    }
    pthread_mutex_unlock(&g_blk_lock);

    if (local_fd < 0) {
        return open_err;
    }
    int rc = pread_all(local_fd, off, (uint8_t *)buf, (size_t)len);
    close(local_fd);
    return rc;
}

static int overlay_hle_read_cb(uint64_t off, uint32_t len, void *buf, void *opaque) {
    (void)opaque;

    if (len == 0) {
        return 0;
    }
    if (!buf || off > (uint64_t)INT64_MAX || (uint64_t)len > (uint64_t)INT64_MAX - off) {
        return -EINVAL;
    }

    pthread_mutex_lock(&g_blk_lock);
    AioContext *ctx = g_vm_active ? qemu_get_aio_context() : NULL;
    if (!ctx) {
        pthread_mutex_unlock(&g_blk_lock);
        return fallback_pread_base(off, len, buf);
    }

    blk_read_req_t *req = (blk_read_req_t *)calloc(1u, sizeof(*req));
    if (!req) {
        pthread_mutex_unlock(&g_blk_lock);
        return -ENOMEM;
    }
    pthread_mutex_init(&req->lock, NULL);
    pthread_cond_init(&req->cond, NULL);
    req->off = off;
    req->len = len;
    req->buf = buf;
    req->refcount = 2; /* waiter + BH/cancel */

    req->next = g_pending_reqs;
    g_pending_reqs = req;
    aio_bh_schedule_oneshot_full(ctx, hle_blk_read_bh, req, "liepod-hle-blk-read");
    pthread_mutex_unlock(&g_blk_lock);

    pthread_mutex_lock(&req->lock);
    while (!req->done) {
        pthread_cond_wait(&req->cond, &req->lock);
    }
    int rc = req->rc;
    bool use_fallback = req->use_fallback;
    pthread_mutex_unlock(&req->lock);

    req_unref(req);

    if (use_fallback) {
        return fallback_pread_base(off, len, buf);
    }
    return rc;
}

void qemu_overlay_register_blk_reader(const char *base_disk_path) {
    pthread_mutex_lock(&g_blk_lock);
    free(g_base_disk_path);
    g_base_disk_path = (base_disk_path && base_disk_path[0]) ? strdup(base_disk_path) : NULL;
    if (g_base_disk_fd >= 0) {
        close(g_base_disk_fd);
        g_base_disk_fd = -1;
    }
    pthread_mutex_unlock(&g_blk_lock);

    ipod_classic_hle_audio_set_blk_reader(overlay_hle_read_cb, NULL);
}

void qemu_overlay_unregister_blk_reader(void) {
    ipod_classic_hle_audio_set_blk_reader(NULL, NULL);

    pthread_mutex_lock(&g_blk_lock);
    g_vm_active = false;
    while (g_pending_reqs) {
        blk_read_req_t *req = g_pending_reqs;
        g_pending_reqs = req->next;
        req->next = NULL;
        req->cancelled = true;
        pthread_mutex_lock(&req->lock);
        req->rc = -ECANCELED;
        req->use_fallback = false;
        req->done = true;
        pthread_cond_signal(&req->cond);
        pthread_mutex_unlock(&req->lock);
        req_unref(req);
    }
    if (g_base_disk_fd >= 0) {
        close(g_base_disk_fd);
        g_base_disk_fd = -1;
    }
    free(g_base_disk_path);
    g_base_disk_path = NULL;
    pthread_mutex_unlock(&g_blk_lock);
}

void qemu_overlay_set_vm_active(bool active) {
    pthread_mutex_lock(&g_blk_lock);
    g_vm_active = active;
    if (!active) {
        while (g_pending_reqs) {
            blk_read_req_t *req = g_pending_reqs;
            g_pending_reqs = req->next;
            req->next = NULL;
            req->cancelled = true;
            pthread_mutex_lock(&req->lock);
            req->rc = -ECANCELED;
            req->use_fallback = false;
            req->done = true;
            pthread_cond_signal(&req->cond);
            pthread_mutex_unlock(&req->lock);
            req_unref(req);
        }
    }
    pthread_mutex_unlock(&g_blk_lock);
}
