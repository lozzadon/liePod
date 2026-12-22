#include <android/native_window_jni.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "ipod_core.h"
#include "qemu_backend_internal.h"

#define IPOD_LOG_DRAIN_CAP (64u * 1024u)

static JavaVM *g_jvm = NULL;
static pthread_mutex_t g_jni_lock = PTHREAD_MUTEX_INITIALIZER;
static jobject g_decoder_obj = NULL;
static jmethodID g_probe_method = NULL;
static jmethodID g_decode_method = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

static JNIEnv *attach_thread_env(bool *out_attached) {
    *out_attached = false;
    if (!g_jvm) {
        return NULL;
    }
    JNIEnv *env = NULL;
    jint res = (*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_6);
    if (res == JNI_OK) {
        return env;
    }
    if (res == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) == JNI_OK) {
            *out_attached = true;
            return env;
        }
    }
    return NULL;
}

static void detach_thread_if_attached(bool attached) {
    if (attached && g_jvm) {
        (void)(*g_jvm)->DetachCurrentThread(g_jvm);
    }
}

static bool clear_if_exception(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return true;
    }
    return false;
}

/* Replace NUL or invalid UTF-8 / 4-byte astral sequences so NewStringUTF
 * never aborts under Android CheckJNI (expects Modified UTF-8). */
static void sanitize_for_modified_utf8(char *buf, size_t len) {
    size_t i = 0;
    while (i < len) {
        uint8_t c = (uint8_t)buf[i];
        if (c >= 0x01u && c <= 0x7fu) {
            i++;
        } else if ((c & 0xe0u) == 0xc0u && i + 1u < len &&
                   ((uint8_t)buf[i + 1u] & 0xc0u) == 0x80u &&
                   c >= 0xc2u) {
            i += 2u;
        } else if ((c & 0xf0u) == 0xe0u && i + 2u < len &&
                   ((uint8_t)buf[i + 1u] & 0xc0u) == 0x80u &&
                   ((uint8_t)buf[i + 2u] & 0xc0u) == 0x80u &&
                   !(c == 0xe0u && (uint8_t)buf[i + 1u] < 0xa0u) &&
                   !(c == 0xedu && (uint8_t)buf[i + 1u] >= 0xa0u)) {
            i += 3u;
        } else {
            buf[i] = '?';
            i++;
        }
    }
}

static bool jni_probe_tag(const char *path, const char *key,
                          char *out, size_t n, void *user) {
    (void)user;
    if (!path || !key || !out || n == 0) {
        return false;
    }
    out[0] = '\0';

    bool attached = false;
    JNIEnv *env = attach_thread_env(&attached);
    if (!env) {
        return false;
    }

    jobject local_decoder = NULL;
    jmethodID probe_mid = NULL;
    pthread_mutex_lock(&g_jni_lock);
    if (g_decoder_obj && g_probe_method) {
        local_decoder = (*env)->NewLocalRef(env, g_decoder_obj);
        probe_mid = g_probe_method;
    }
    pthread_mutex_unlock(&g_jni_lock);

    bool ok = false;
    jstring j_path = NULL;
    jstring j_key = NULL;
    jstring j_res = NULL;

    if (!local_decoder || !probe_mid) {
        goto out;
    }

    j_path = (*env)->NewStringUTF(env, path);
    if (!j_path || clear_if_exception(env)) {
        goto out;
    }
    j_key = (*env)->NewStringUTF(env, key);
    if (!j_key || clear_if_exception(env)) {
        goto out;
    }

    j_res = (jstring)(*env)->CallObjectMethod(env, local_decoder, probe_mid, j_path, j_key);
    if (clear_if_exception(env) || !j_res) {
        goto out;
    }

    const char *utf = (*env)->GetStringUTFChars(env, j_res, NULL);
    if (utf) {
        size_t len = strlen(utf);
        if (len >= n) {
            len = n - 1u;
        }
        memcpy(out, utf, len);
        out[len] = '\0';
        (*env)->ReleaseStringUTFChars(env, j_res, utf);
        ok = (len > 0);
    }

out:
    if (j_res) {
        (*env)->DeleteLocalRef(env, j_res);
    }
    if (j_key) {
        (*env)->DeleteLocalRef(env, j_key);
    }
    if (j_path) {
        (*env)->DeleteLocalRef(env, j_path);
    }
    if (local_decoder) {
        (*env)->DeleteLocalRef(env, local_decoder);
    }
    detach_thread_if_attached(attached);
    return ok;
}

static uint8_t *jni_decode_pcm(const char *path, size_t *out_bytes, void *user) {
    (void)user;
    if (!path || !out_bytes) {
        return NULL;
    }
    *out_bytes = 0;

    bool attached = false;
    JNIEnv *env = attach_thread_env(&attached);
    if (!env) {
        return NULL;
    }

    jobject local_decoder = NULL;
    jmethodID decode_mid = NULL;
    pthread_mutex_lock(&g_jni_lock);
    if (g_decoder_obj && g_decode_method) {
        local_decoder = (*env)->NewLocalRef(env, g_decoder_obj);
        decode_mid = g_decode_method;
    }
    pthread_mutex_unlock(&g_jni_lock);

    uint8_t *pcm = NULL;
    jstring j_path = NULL;
    jbyteArray j_arr = NULL;

    if (!local_decoder || !decode_mid) {
        goto out;
    }

    j_path = (*env)->NewStringUTF(env, path);
    if (!j_path || clear_if_exception(env)) {
        goto out;
    }

    j_arr = (jbyteArray)(*env)->CallObjectMethod(env, local_decoder, decode_mid, j_path);
    if (clear_if_exception(env) || !j_arr) {
        goto out;
    }

    jsize len = (*env)->GetArrayLength(env, j_arr);
    if (len <= 0) {
        goto out;
    }

    pcm = (uint8_t *)malloc((size_t)len);
    if (!pcm) {
        goto out;
    }

    (*env)->GetByteArrayRegion(env, j_arr, 0, len, (jbyte *)pcm);
    if (clear_if_exception(env)) {
        free(pcm);
        pcm = NULL;
        goto out;
    }
    *out_bytes = (size_t)len;

out:
    if (j_arr) {
        (*env)->DeleteLocalRef(env, j_arr);
    }
    if (j_path) {
        (*env)->DeleteLocalRef(env, j_path);
    }
    if (local_decoder) {
        (*env)->DeleteLocalRef(env, local_decoder);
    }
    detach_thread_if_attached(attached);
    return pcm;
}

static void jni_free_pcm(uint8_t *ptr, void *user) {
    (void)user;
    free(ptr);
}

static void release_decoder_global_ref(JNIEnv *env) {
    pthread_mutex_lock(&g_jni_lock);
    jobject old = g_decoder_obj;
    g_decoder_obj = NULL;
    g_probe_method = NULL;
    g_decode_method = NULL;
    pthread_mutex_unlock(&g_jni_lock);

    if (old && env) {
        (*env)->DeleteGlobalRef(env, old);
    }
}

JNIEXPORT void JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeSetDecoderBridge(JNIEnv *env,
                                                          jclass clazz,
                                                          jobject decoder) {
    (void)clazz;

    if (!decoder) {
        ipod_core_set_audio_decoder(NULL);
        release_decoder_global_ref(env);
        return;
    }

    jclass cls = (*env)->GetObjectClass(env, decoder);
    if (!cls || clear_if_exception(env)) {
        return;
    }

    jmethodID probe_mid = (*env)->GetMethodID(
        env, cls, "probeTag",
        "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    if (clear_if_exception(env) || !probe_mid) {
        (*env)->DeleteLocalRef(env, cls);
        qemu_log_msg(6, "jni: decoder missing probeTag(String,String):String");
        return;
    }

    jmethodID decode_mid = (*env)->GetMethodID(
        env, cls, "decodeToPcm",
        "(Ljava/lang/String;)[B");
    if (clear_if_exception(env) || !decode_mid) {
        (*env)->DeleteLocalRef(env, cls);
        qemu_log_msg(6, "jni: decoder missing decodeToPcm(String):byte[]");
        return;
    }

    jobject new_ref = (*env)->NewGlobalRef(env, decoder);
    (*env)->DeleteLocalRef(env, cls);
    if (!new_ref) {
        qemu_log_msg(6, "jni: NewGlobalRef failed for decoder bridge");
        return;
    }

    pthread_mutex_lock(&g_jni_lock);
    jobject old_ref = g_decoder_obj;
    g_decoder_obj = new_ref;
    g_probe_method = probe_mid;
    g_decode_method = decode_mid;
    pthread_mutex_unlock(&g_jni_lock);

    if (old_ref) {
        (*env)->DeleteGlobalRef(env, old_ref);
    }

    ipod_audio_decoder_cbs_t cbs = {
        .probe_tag = jni_probe_tag,
        .decode_pcm = jni_decode_pcm,
        .free_pcm = jni_free_pcm,
        .user = NULL,
    };
    ipod_core_set_audio_decoder(&cbs);
}

JNIEXPORT jint JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeCreate(JNIEnv *env,
                                                jclass clazz,
                                                jstring j_machine_id,
                                                jstring j_kernel_path,
                                                jstring j_base_disk_path,
                                                jstring j_disk_overlay_path,
                                                jstring j_cache_dir,
                                                jint iram_spill,
                                                jboolean sha1_off,
                                                jboolean sm1_irq,
                                                jboolean sm1_slots,
                                                jboolean sm1_decode,
                                                jboolean sm1_feed_off,
                                                jboolean disp_alpha,
                                                jboolean hle_audio_datapath,
                                                jboolean hle_audio_sustain,
                                                jint sm1_nslots,
                                                jint pmu_charger,
                                                jint sm1_slot_desc,
                                                jint sm1_slot_array,
                                                jint sm1_slot_pcm,
                                                jint trace_mask) {
    (void)clazz;

    const char *machine_id = j_machine_id ? (*env)->GetStringUTFChars(env, j_machine_id, NULL) : NULL;
    const char *kernel_path = j_kernel_path ? (*env)->GetStringUTFChars(env, j_kernel_path, NULL) : NULL;
    const char *base_disk_path = j_base_disk_path ? (*env)->GetStringUTFChars(env, j_base_disk_path, NULL) : NULL;
    const char *disk_overlay_path = j_disk_overlay_path ? (*env)->GetStringUTFChars(env, j_disk_overlay_path, NULL) : NULL;
    const char *cache_dir = j_cache_dir ? (*env)->GetStringUTFChars(env, j_cache_dir, NULL) : NULL;

    ipod_core_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.machine_id = machine_id;
    cfg.kernel_path = kernel_path;
    cfg.base_disk_path = base_disk_path;
    cfg.disk_overlay_path = disk_overlay_path;
    cfg.cache_dir = cache_dir;
    cfg.iram_spill = (uint32_t)iram_spill;
    cfg.sha1_off = (sha1_off == JNI_TRUE);
    cfg.sm1_irq = (sm1_irq == JNI_TRUE);
    cfg.sm1_slots = (sm1_slots == JNI_TRUE);
    cfg.sm1_decode = (sm1_decode == JNI_TRUE);
    cfg.sm1_feed_off = (sm1_feed_off == JNI_TRUE);
    cfg.disp_alpha = (disp_alpha == JNI_TRUE);
    cfg.hle_audio_datapath = (hle_audio_datapath == JNI_TRUE);
    cfg.hle_audio_sustain = (hle_audio_sustain == JNI_TRUE);
    cfg.sm1_nslots = (int)sm1_nslots;
    cfg.pmu_charger = (ipod_pmu_charger_t)pmu_charger;
    cfg.sm1.slot_desc = (uint32_t)sm1_slot_desc;
    cfg.sm1.slot_array = (uint32_t)sm1_slot_array;
    cfg.sm1.slot_pcm = (uint32_t)sm1_slot_pcm;
    cfg.trace_mask = (uint32_t)trace_mask;

    int rc = ipod_core_create(&cfg);

    if (cache_dir) {
        (*env)->ReleaseStringUTFChars(env, j_cache_dir, cache_dir);
    }
    if (disk_overlay_path) {
        (*env)->ReleaseStringUTFChars(env, j_disk_overlay_path, disk_overlay_path);
    }
    if (base_disk_path) {
        (*env)->ReleaseStringUTFChars(env, j_base_disk_path, base_disk_path);
    }
    if (kernel_path) {
        (*env)->ReleaseStringUTFChars(env, j_kernel_path, kernel_path);
    }
    if (machine_id) {
        (*env)->ReleaseStringUTFChars(env, j_machine_id, machine_id);
    }

    return (jint)rc;
}

JNIEXPORT jint JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeStart(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)ipod_core_start();
}

JNIEXPORT jint JNICALL
Java_dev_liepod_app_emu_NativeCore_nativePause(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)ipod_core_pause();
}

JNIEXPORT jint JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeResume(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)ipod_core_resume();
}

JNIEXPORT jint JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeStop(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)ipod_core_stop();
}

JNIEXPORT void JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeDestroy(JNIEnv *env, jclass clazz) {
    (void)clazz;
    ipod_core_destroy();
    release_decoder_global_ref(env);
}

JNIEXPORT void JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeSetSurface(JNIEnv *env,
                                                    jclass clazz,
                                                    jobject surface) {
    (void)clazz;
    if (!surface) {
        ipod_core_set_surface(NULL);
        return;
    }

    ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
    ipod_core_set_surface(win);
    if (win) {
        ANativeWindow_release(win);
    }
}

JNIEXPORT void JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeWheelScroll(JNIEnv *env,
                                                     jclass clazz,
                                                     jint delta_ticks) {
    (void)env;
    (void)clazz;
    ipod_core_wheel_scroll((int)delta_ticks);
}

JNIEXPORT void JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeButtonEvent(JNIEnv *env,
                                                     jclass clazz,
                                                     jint button_id,
                                                     jboolean pressed) {
    (void)env;
    (void)clazz;
    ipod_core_button((ipod_button_t)button_id, pressed == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeSetHold(JNIEnv *env,
                                                 jclass clazz,
                                                 jboolean locked) {
    (void)env;
    (void)clazz;
    ipod_core_set_hold(locked == JNI_TRUE);
}

JNIEXPORT jstring JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeResetOverlay(JNIEnv *env,
                                                      jclass clazz,
                                                      jstring j_base_path,
                                                      jstring j_overlay_path,
                                                      jboolean sha1_off) {
    (void)clazz;

    const char *base_path = j_base_path ? (*env)->GetStringUTFChars(env, j_base_path, NULL) : NULL;
    const char *overlay_path = j_overlay_path ? (*env)->GetStringUTFChars(env, j_overlay_path, NULL) : NULL;

    char report[512];
    report[0] = '\0';
    int rc = ipod_core_reset_overlay(base_path,
                                     overlay_path,
                                     sha1_off == JNI_TRUE,
                                     report,
                                     sizeof(report));
    if (rc != 0 && report[0] == '\0') {
        snprintf(report, sizeof(report), "{\"ok\":false,\"error\":%d}", rc);
    }

    if (overlay_path) {
        (*env)->ReleaseStringUTFChars(env, j_overlay_path, overlay_path);
    }
    if (base_path) {
        (*env)->ReleaseStringUTFChars(env, j_base_path, base_path);
    }

    return (*env)->NewStringUTF(env, report);
}

JNIEXPORT jstring JNICALL
Java_dev_liepod_app_emu_NativeCore_nativeDrainLogs(JNIEnv *env, jclass clazz) {
    (void)clazz;

    char *buf = (char *)malloc(IPOD_LOG_DRAIN_CAP);
    if (!buf) {
        return (*env)->NewStringUTF(env, "");
    }
    size_t n = qemu_log_drain(buf, IPOD_LOG_DRAIN_CAP);
    if (n > 0) {
        sanitize_for_modified_utf8(buf, n);
    }
    jstring out = (*env)->NewStringUTF(env, buf);
    free(buf);
    return out;
}
