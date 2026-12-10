#include "astv_xr_session.h"

#include <android/log.h>
#include <jni.h>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#define LOG_TAG "AstvXrBridgeJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

using namespace astra::xrplayer;

struct ActiveXrHolder {
    std::unique_ptr<AstvXrSession> session;
    std::thread worker;
};

std::mutex g_mutex;
std::unique_ptr<ActiveXrHolder> g_holder;

class JniPlayerHostBridge : public XrPlayerHostBridge {
public:
    JniPlayerHostBridge(JavaVM* vm, jobject callbackRef)
        : vm_(vm), callbackRef_(callbackRef) {}

    bool resolve(JNIEnv* env) {
        jclass cls = env->GetObjectClass(callbackRef_);
        if (!cls) return false;
        mOnOesCreated_ = env->GetMethodID(cls, "onNativeOesTexturesCreated", "([I)V");
        mOnPrepare_ = env->GetMethodID(
            cls,
            "onNativePrepareFrame",
            "(FFFFZZZZFFIFFFFLjava/lang/String;[I[F[F)Z");
        mOnPullHud_ = env->GetMethodID(cls, "onNativePullHudRgba", "([B)Z");
        mOnFinished_ = env->GetMethodID(
            cls,
            "onNativeSessionFinished",
            "(ZLjava/lang/String;FFLjava/lang/String;)V");
        env->DeleteLocalRef(cls);
        return mOnOesCreated_ && mOnPrepare_ && mOnPullHud_ && mOnFinished_;
    }

    bool allocThreadScratch(JNIEnv* env) {
        jintArray li = env->NewIntArray(28);
        jfloatArray lf = env->NewFloatArray(88);
        jfloatArray lm = env->NewFloatArray(7 * 16);
        jbyteArray lh = env->NewByteArray(AstvXrSession::kHudWidth * AstvXrSession::kHudHeight * 4);
        if (!li || !lf || !lm || !lh) return false;
        gIntsArr_ = static_cast<jintArray>(env->NewGlobalRef(li));
        gFloatsArr_ = static_cast<jfloatArray>(env->NewGlobalRef(lf));
        gMatricesArr_ = static_cast<jfloatArray>(env->NewGlobalRef(lm));
        gHudBytesArr_ = static_cast<jbyteArray>(env->NewGlobalRef(lh));
        env->DeleteLocalRef(li);
        env->DeleteLocalRef(lf);
        env->DeleteLocalRef(lm);
        env->DeleteLocalRef(lh);
        return gIntsArr_ && gFloatsArr_ && gMatricesArr_ && gHudBytesArr_;
    }

    void releaseThreadScratch(JNIEnv* env) {
        if (gIntsArr_) { env->DeleteGlobalRef(gIntsArr_); gIntsArr_ = nullptr; }
        if (gFloatsArr_) { env->DeleteGlobalRef(gFloatsArr_); gFloatsArr_ = nullptr; }
        if (gMatricesArr_) { env->DeleteGlobalRef(gMatricesArr_); gMatricesArr_ = nullptr; }
        if (gHudBytesArr_) { env->DeleteGlobalRef(gHudBytesArr_); gHudBytesArr_ = nullptr; }
    }

    void onOesTexturesCreated(const int32_t* texIds, int count) override {
        JNIEnv* env = currentEnv();
        if (!env || !mOnOesCreated_) return;
        jintArray arr = env->NewIntArray(count);
        if (!arr) return;
        env->SetIntArrayRegion(arr, 0, count, reinterpret_cast<const jint*>(texIds));
        env->CallVoidMethod(callbackRef_, mOnOesCreated_, arr);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
        env->DeleteLocalRef(arr);
    }

    bool onPrepareFrameAndPullState(
        float gazeYawDeg,
        float gazePitchDeg,
        float headYawDeg,
        float headPitchDeg,
        bool eyeTracked,
        bool hudVisible,
        bool hoverValid,
        float hoverU,
        float hoverV,
        bool triggerClicked,
        int buttonMask,
        float thumbX,
        float thumbY,
        float fpsNow,
        float gpuMsNow,
        const char* colorSpaceName,
        int32_t* outInts,
        float* outFloats,
        float* outTexMatrices) override {

        JNIEnv* env = currentEnv();
        if (!env || !mOnPrepare_ || !gIntsArr_ || !gFloatsArr_ || !gMatricesArr_) return false;

        jstring jCs = env->NewStringUTF(colorSpaceName ? colorSpaceName : "P3");
        jboolean ok = env->CallBooleanMethod(
            callbackRef_, mOnPrepare_,
            static_cast<jfloat>(gazeYawDeg), static_cast<jfloat>(gazePitchDeg),
            static_cast<jfloat>(headYawDeg), static_cast<jfloat>(headPitchDeg),
            eyeTracked ? JNI_TRUE : JNI_FALSE,
            hudVisible ? JNI_TRUE : JNI_FALSE,
            hoverValid ? JNI_TRUE : JNI_FALSE,
            triggerClicked ? JNI_TRUE : JNI_FALSE,
            static_cast<jfloat>(hoverU), static_cast<jfloat>(hoverV),
            static_cast<jint>(buttonMask),
            static_cast<jfloat>(thumbX), static_cast<jfloat>(thumbY),
            static_cast<jfloat>(fpsNow), static_cast<jfloat>(gpuMsNow),
            jCs, gIntsArr_, gFloatsArr_, gMatricesArr_);
        if (jCs) env->DeleteLocalRef(jCs);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            return false;
        }
        env->GetIntArrayRegion(gIntsArr_, 0, 28, reinterpret_cast<jint*>(outInts));
        env->GetFloatArrayRegion(gFloatsArr_, 0, 88, reinterpret_cast<jfloat*>(outFloats));
        env->GetFloatArrayRegion(gMatricesArr_, 0, 7 * 16, reinterpret_cast<jfloat*>(outTexMatrices));
        return ok == JNI_TRUE;
    }

    bool onPullHudBitmapIfDirty(uint8_t* dstRgba, int maxBytes) override {
        JNIEnv* env = currentEnv();
        if (!env || !mOnPullHud_ || !gHudBytesArr_) return false;
        jboolean dirty = env->CallBooleanMethod(callbackRef_, mOnPullHud_, gHudBytesArr_);
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            return false;
        }
        if (dirty != JNI_TRUE) return false;
        jsize len = env->GetArrayLength(gHudBytesArr_);
        jsize copyLen = (len < maxBytes) ? len : static_cast<jsize>(maxBytes);
        env->GetByteArrayRegion(gHudBytesArr_, 0, copyLen, reinterpret_cast<jbyte*>(dstRgba));
        return true;
    }

    void onSessionFinished(
        bool ok,
        const std::string& errorMsg,
        float avgFps,
        float avgGpuMs,
        const std::string& exitReason) override {
        JNIEnv* env = currentEnv();
        if (!env || !mOnFinished_) return;
        jstring jErr = env->NewStringUTF(errorMsg.c_str());
        jstring jReason = env->NewStringUTF(exitReason.c_str());
        env->CallVoidMethod(
            callbackRef_, mOnFinished_,
            ok ? JNI_TRUE : JNI_FALSE,
            jErr,
            static_cast<jfloat>(avgFps),
            static_cast<jfloat>(avgGpuMs),
            jReason);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
        if (jErr) env->DeleteLocalRef(jErr);
        if (jReason) env->DeleteLocalRef(jReason);
    }

private:
    JNIEnv* currentEnv() {
        JNIEnv* env = nullptr;
        if (vm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
        return nullptr;
    }

    JavaVM* vm_ = nullptr;
    jobject callbackRef_ = nullptr;
    jmethodID mOnOesCreated_ = nullptr;
    jmethodID mOnPrepare_ = nullptr;
    jmethodID mOnPullHud_ = nullptr;
    jmethodID mOnFinished_ = nullptr;

    jintArray gIntsArr_ = nullptr;
    jfloatArray gFloatsArr_ = nullptr;
    jfloatArray gMatricesArr_ = nullptr;
    jbyteArray gHudBytesArr_ = nullptr;
};

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return "";
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

void stopAndJoinLocked() {
    if (g_holder) {
        if (g_holder->session) g_holder->session->requestStop("replaced");
        if (g_holder->worker.joinable()) g_holder->worker.join();
        g_holder.reset();
    }
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_astra_xrplayer_NativeAstvXrBridge_nativeStartSession(
    JNIEnv* env,
    jobject /* thiz */,
    jobject activity,
    jint stereoLayout,
    jfloat baseHFovRad,
    jint baseWidth,
    jint baseHeight,
    jint tileWidth,
    jint tileHeight,
    jint laplacianMode,
    jfloat residualGainHi,
    jfloat residualGainMid,
    jint hdrMode,
    jboolean debugTileGrid,
    jboolean showHudOnStart,
    jfloat targetHz,
    jstring colorSpacePref,
    jint autoExitSec,
    jobject callbackObj) {

    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || !vm) return;

    XrSessionConfig cfg;
    cfg.stereoLayout = static_cast<int>(stereoLayout);
    cfg.baseHFovRad = static_cast<float>(baseHFovRad);
    cfg.baseWidth = static_cast<int>(baseWidth);
    cfg.baseHeight = static_cast<int>(baseHeight);
    cfg.tileWidth = static_cast<int>(tileWidth);
    cfg.tileHeight = static_cast<int>(tileHeight);
    cfg.laplacianMode = static_cast<int>(laplacianMode);
    cfg.residualGainHi = static_cast<float>(residualGainHi);
    cfg.residualGainMid = static_cast<float>(residualGainMid);
    cfg.hdrMode = static_cast<int>(hdrMode);
    cfg.debugTileGrid = (debugTileGrid == JNI_TRUE);
    cfg.showHudOnStart = (showHudOnStart == JNI_TRUE);
    cfg.targetHz = static_cast<float>(targetHz);
    cfg.colorSpacePref = jstr(env, colorSpacePref);
    cfg.autoExitSec = static_cast<int>(autoExitSec);

    jobject actGlobal = env->NewGlobalRef(activity);
    jobject cbGlobal = env->NewGlobalRef(callbackObj);
    auto bridge = std::make_unique<JniPlayerHostBridge>(vm, cbGlobal);
    if (!bridge->resolve(env)) {
        LOGE("Failed to resolve NativeCallbacks methods");
        env->DeleteGlobalRef(actGlobal);
        env->DeleteGlobalRef(cbGlobal);
        return;
    }

    std::lock_guard<std::mutex> lock(g_mutex);
    stopAndJoinLocked();

    auto holder = std::make_unique<ActiveXrHolder>();
    holder->session = std::make_unique<AstvXrSession>();
    AstvXrSession* rawSession = holder->session.get();

    holder->worker = std::thread([vm, actGlobal, cbGlobal, cfg, rawSession, bridge = std::move(bridge)]() mutable {
        JNIEnv* tenv = nullptr;
        bool attached = false;
        if (vm->GetEnv(reinterpret_cast<void**>(&tenv), JNI_VERSION_1_6) == JNI_EDETACHED) {
            if (vm->AttachCurrentThread(&tenv, nullptr) == JNI_OK) attached = true;
        }
        if (tenv && bridge->allocThreadScratch(tenv)) {
            rawSession->run(vm, actGlobal, cfg, bridge.get());
            bridge->releaseThreadScratch(tenv);
            tenv->DeleteGlobalRef(actGlobal);
            tenv->DeleteGlobalRef(cbGlobal);
        }
        if (attached) vm->DetachCurrentThread();
    });

    g_holder = std::move(holder);
}

extern "C" JNIEXPORT void JNICALL
Java_com_astra_xrplayer_NativeAstvXrBridge_nativeSetDebugTileGrid(JNIEnv*, jobject, jboolean enabled) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_holder && g_holder->session) g_holder->session->setDebugTileGrid(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_astra_xrplayer_NativeAstvXrBridge_nativeSetHudVisible(JNIEnv*, jobject, jboolean visible) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_holder && g_holder->session) g_holder->session->setHudVisible(visible == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_astra_xrplayer_NativeAstvXrBridge_nativeSetColorSpace(JNIEnv* env, jobject, jstring csName) {
    std::string cs = jstr(env, csName);
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_holder && g_holder->session) g_holder->session->setRequestedColorSpace(cs);
}

extern "C" JNIEXPORT void JNICALL
Java_com_astra_xrplayer_NativeAstvXrBridge_nativeRecenter(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_holder && g_holder->session) g_holder->session->recenterView();
}

extern "C" JNIEXPORT void JNICALL
Java_com_astra_xrplayer_NativeAstvXrBridge_nativeStopSession(JNIEnv* env, jobject, jboolean waitJoin, jstring reason) {
    std::string r = jstr(env, reason);
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_holder) return;
    if (g_holder->session) {
        g_holder->session->requestStop(r.empty() ? "user_exit" : r.c_str());
    }
    if (waitJoin == JNI_TRUE && g_holder->worker.joinable()) {
        g_holder->worker.join();
        g_holder.reset();
    }
}
