#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef uint8_t* (*kortube_http_fetch_fn)(const char* url, const char* referer, size_t* out_len);
typedef void (*kortube_http_free_fn)(uint8_t* ptr, size_t len);

extern void kortube_register_http_cb(kortube_http_fetch_fn fetch_fn, kortube_http_free_fn free_fn);
extern int32_t kortube_start_server(const char* ws_dir, const char* listen_addr);
extern void kortube_stop_server(int32_t port);
extern int32_t kortube_verify_wal(const char* ws_dir, char* out_buf, size_t cap);
extern long long kt_next_pinch_mode(long long cur_fs, long long cur_zoom, long long scale_pct);
extern long long kt_clamp_pct(long long v);
extern long long kt_is_valid_yt_cookie(const char* cookie);

static JavaVM* g_vm = NULL;
static jclass g_bridge_cls = NULL;
static jmethodID g_http_get_mid = NULL;

static uint8_t* android_http_fetch(const char* url, const char* referer, size_t* out_len) {
    if (out_len) *out_len = 0;
    if (!g_vm || !g_bridge_cls || !g_http_get_mid || !url) return NULL;

    JNIEnv* env = NULL;
    int attached = 0;
    jint st = (*g_vm)->GetEnv(g_vm, (void**)&env, JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) {
            return NULL;
        }
        attached = 1;
    } else if (st != JNI_OK || !env) {
        return NULL;
    }

    uint8_t* result = NULL;
    jstring jurl = (*env)->NewStringUTF(env, url);
    jstring jref = (*env)->NewStringUTF(env, referer ? referer : "");
    jbyteArray arr = (jbyteArray)(*env)->CallStaticObjectMethod(env, g_bridge_cls, g_http_get_mid, jurl, jref);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        arr = NULL;
    }
    if (arr) {
        jsize len = (*env)->GetArrayLength(env, arr);
        if (len > 0) {
            result = (uint8_t*)malloc((size_t)len);
            if (result) {
                (*env)->GetByteArrayRegion(env, arr, 0, len, (jbyte*)result);
                if (out_len) *out_len = (size_t)len;
            }
        }
        (*env)->DeleteLocalRef(env, arr);
    }
    if (jurl) (*env)->DeleteLocalRef(env, jurl);
    if (jref) (*env)->DeleteLocalRef(env, jref);
    if (attached) {
        (*g_vm)->DetachCurrentThread(g_vm);
    }
    return result;
}

static void android_http_free(uint8_t* ptr, size_t len) {
    (void)len;
    if (ptr) free(ptr);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void)reserved;
    g_vm = vm;
    JNIEnv* env = NULL;
    if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = (*env)->FindClass(env, "dev/korus/kortube/NativeBridge");
    if (!cls) return JNI_ERR;
    g_bridge_cls = (jclass)(*env)->NewGlobalRef(env, cls);
    (*env)->DeleteLocalRef(env, cls);
    if (!g_bridge_cls) return JNI_ERR;

    g_http_get_mid = (*env)->GetStaticMethodID(
        env, g_bridge_cls, "httpGetBytes", "(Ljava/lang/String;Ljava/lang/String;)[B");
    if (!g_http_get_mid) return JNI_ERR;

    kortube_register_http_cb(android_http_fetch, android_http_free);
    return JNI_VERSION_1_6;
}

JNIEXPORT jint JNICALL
Java_dev_korus_kortube_NativeBridge_nativeStartServer(
    JNIEnv* env, jclass cls, jstring jws, jstring jlisten) {
    (void)cls;
    const char* ws = (*env)->GetStringUTFChars(env, jws, NULL);
    const char* listen = (*env)->GetStringUTFChars(env, jlisten, NULL);
    int32_t port = kortube_start_server(ws, listen);
    (*env)->ReleaseStringUTFChars(env, jws, ws);
    (*env)->ReleaseStringUTFChars(env, jlisten, listen);
    return (jint)port;
}

JNIEXPORT void JNICALL
Java_dev_korus_kortube_NativeBridge_nativeStopServer(
    JNIEnv* env, jclass cls, jint port) {
    (void)env;
    (void)cls;
    kortube_stop_server((int32_t)port);
}

JNIEXPORT jstring JNICALL
Java_dev_korus_kortube_NativeBridge_nativeVerifyWal(
    JNIEnv* env, jclass cls, jstring jws) {
    (void)cls;
    const char* ws = (*env)->GetStringUTFChars(env, jws, NULL);
    char buf[256];
    buf[0] = '\0';
    kortube_verify_wal(ws, buf, sizeof(buf));
    (*env)->ReleaseStringUTFChars(env, jws, ws);
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jint JNICALL
Java_dev_korus_kortube_NativeBridge_nativeKorNextPinchMode(
    JNIEnv* env, jclass cls, jint curFs, jint curZoom, jint scalePct) {
    (void)env;
    (void)cls;
    return (jint)kt_next_pinch_mode((long long)curFs, (long long)curZoom, (long long)scalePct);
}

JNIEXPORT jint JNICALL
Java_dev_korus_kortube_NativeBridge_nativeKorClampPct(
    JNIEnv* env, jclass cls, jint pct) {
    (void)env;
    (void)cls;
    return (jint)kt_clamp_pct((long long)pct);
}

JNIEXPORT jint JNICALL
Java_dev_korus_kortube_NativeBridge_nativeKorIsValidYtCookie(
    JNIEnv* env, jclass cls, jstring jcookie) {
    (void)cls;
    if (!jcookie) return 0;
    const char* c = (*env)->GetStringUTFChars(env, jcookie, NULL);
    long long ok = kt_is_valid_yt_cookie(c ? c : "");
    (*env)->ReleaseStringUTFChars(env, jcookie, c);
    return (jint)ok;
}
