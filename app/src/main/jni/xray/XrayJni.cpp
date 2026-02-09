#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <string>

#define LOG_TAG "XrayNative"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef int (*xray_start_fn)(const char* config_path, const char* asset_dir);
typedef void (*xray_stop_fn)();
typedef const char* (*xray_version_fn)();

static void* gLibHandle = nullptr;
static xray_start_fn gStart = nullptr;
static xray_stop_fn gStop = nullptr;
static xray_version_fn gVersion = nullptr;

static void ensure_loaded() {
    if (gLibHandle) return;
    gLibHandle = dlopen("libxray.so", RTLD_NOW);
    if (!gLibHandle) {
        LOGE("dlopen libxray.so failed: %s", dlerror());
        return;
    }

    const char* start_symbols[] = {"RunXray", "xray_run", "XrayRun", "StartXray"};
    const char* stop_symbols[] = {"StopXray", "xray_stop", "XrayStop"};
    const char* version_symbols[] = {"XrayVersion", "xray_version", "VersionXray"};

    for (auto sym : start_symbols) {
        gStart = reinterpret_cast<xray_start_fn>(dlsym(gLibHandle, sym));
        if (gStart) {
            LOGD("Found start symbol: %s", sym);
            break;
        }
    }
    for (auto sym : stop_symbols) {
        gStop = reinterpret_cast<xray_stop_fn>(dlsym(gLibHandle, sym));
        if (gStop) {
            LOGD("Found stop symbol: %s", sym);
            break;
        }
    }
    for (auto sym : version_symbols) {
        gVersion = reinterpret_cast<xray_version_fn>(dlsym(gLibHandle, sym));
        if (gVersion) {
            LOGD("Found version symbol: %s", sym);
            break;
        }
    }
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_simplexray_an_service_XrayNative_nativeStart(
        JNIEnv* env, jobject /*thiz*/, jstring configPath, jstring assetDir) {
    ensure_loaded();
    if (!gStart) {
        LOGE("No start symbol found in libxray.so");
        return JNI_FALSE;
    }
    const char* cfg = env->GetStringUTFChars(configPath, nullptr);
    const char* assets = env->GetStringUTFChars(assetDir, nullptr);
    int result = gStart(cfg, assets);
    env->ReleaseStringUTFChars(configPath, cfg);
    env->ReleaseStringUTFChars(assetDir, assets);
    return result == 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_simplexray_an_service_XrayNative_nativeStop(
        JNIEnv* /*env*/, jobject /*thiz*/) {
    ensure_loaded();
    if (!gStop) {
        LOGE("No stop symbol found in libxray.so");
        return;
    }
    gStop();
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_simplexray_an_service_XrayNative_nativeVersion(
        JNIEnv* env, jobject /*thiz*/) {
    ensure_loaded();
    if (!gVersion) {
        LOGE("No version symbol found in libxray.so");
        return env->NewStringUTF("unknown");
    }
    const char* v = gVersion();
    if (!v) return env->NewStringUTF("unknown");
    return env->NewStringUTF(v);
}
