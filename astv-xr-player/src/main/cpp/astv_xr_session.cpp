#include "astv_xr_session.h"
#include "astv_gl_renderer.h"

#include <EGL/egl.h>
#include <GLES3/gl32.h>
#include <GLES2/gl2ext.h>

#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <android/log.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <thread>
#include <unordered_set>
#include <vector>

#define LOG_TAG "AstvXrPlayer"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGP(...) __android_log_print(ANDROID_LOG_INFO, "AstvPacing", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace astra::xrplayer {

namespace {

using Clock = std::chrono::steady_clock;

constexpr int64_t kGlRgb10A2 = 0x8059;
constexpr int64_t kGlRgba16F = 0x881A;
constexpr int64_t kGlSrgb8Alpha8 = 0x8C43;
constexpr int64_t kGlRgba8 = 0x8058;

// Button bitmask passed to Kotlin HUD & PlayerController
constexpr int kBtnPlayPause = 1 << 0;
constexpr int kBtnExit = 1 << 1;
constexpr int kBtnDebugToggle = 1 << 2;
constexpr int kBtnHudToggle = 1 << 3;
constexpr int kBtnRecenter = 1 << 4;
constexpr int kBtnPinchHeld = 1 << 5;
constexpr int kBtnPointerDown = 1 << 6;
constexpr int kBtnPointerUp = 1 << 7;
constexpr int kBtnPointerCancel = 1 << 8;
constexpr int kBtnEmptyTap = 1 << 9;

constexpr float kHudWidthMeters = 1.08f;
constexpr float kHudHeightMeters = 0.29f;
constexpr float kHudDistMeters = 1.65f;
constexpr float kHudOffsetY = -0.34f;

double nowSec(Clock::time_point start) {
    return std::chrono::duration<double>(Clock::now() - start).count();
}

std::array<float, 9> quatToMat3(const XrQuaternionf& q) {
    float x = q.x, y = q.y, z = q.z, w = q.w;
    float xx = x * x, yy = y * y, zz = z * z;
    float xy = x * y, xz = x * z, yz = y * z;
    float wx = w * x, wy = w * y, wz = w * z;
    return {
        1.0f - 2.0f * (yy + zz), 2.0f * (xy + wz),        2.0f * (xz - wy),
        2.0f * (xy - wz),        1.0f - 2.0f * (xx + zz), 2.0f * (yz + wx),
        2.0f * (xz + wy),        2.0f * (yz - wx),        1.0f - 2.0f * (xx + yy)
    };
}

std::array<float, 9> rotYMat3(float yawRad) {
    float c = std::cos(yawRad);
    float s = std::sin(yawRad);
    return {
         c, 0.0f, -s,
      0.0f, 1.0f, 0.0f,
         s, 0.0f,  c
    };
}

std::array<float, 9> mulMat3(const std::array<float, 9>& a, const std::array<float, 9>& b) {
    std::array<float, 9> out{};
    for (int col = 0; col < 3; ++col) {
        for (int row = 0; row < 3; ++row) {
            out[col * 3 + row] =
                a[0 * 3 + row] * b[col * 3 + 0] +
                a[1 * 3 + row] * b[col * 3 + 1] +
                a[2 * 3 + row] * b[col * 3 + 2];
        }
    }
    return out;
}

std::array<float, 3> mulMat3Vec(const std::array<float, 9>& m, const std::array<float, 3>& v) {
    return {
        m[0] * v[0] + m[3] * v[1] + m[6] * v[2],
        m[1] * v[0] + m[4] * v[1] + m[7] * v[2],
        m[2] * v[0] + m[5] * v[1] + m[8] * v[2]
    };
}

std::array<float, 3> rotateByQuat(const XrQuaternionf& q, const std::array<float, 3>& v) {
    float qx = q.x, qy = q.y, qz = q.z, qw = q.w;
    float tx = 2.0f * (qy * v[2] - qz * v[1]);
    float ty = 2.0f * (qz * v[0] - qx * v[2]);
    float tz = 2.0f * (qx * v[1] - qy * v[0]);
    return {
        v[0] + qw * tx + (qy * tz - qz * ty),
        v[1] + qw * ty + (qz * tx - qx * tz),
        v[2] + qw * tz + (qx * ty - qy * tx)
    };
}

XrQuaternionf mulQuat(const XrQuaternionf& a, const XrQuaternionf& b) {
    return {
        a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
        a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
        a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
        a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z
    };
}

XrQuaternionf midpointQuat(const XrQuaternionf& a, const XrQuaternionf& b) {
    float dot = a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w;
    float sign = (dot < 0.0f) ? -1.0f : 1.0f;
    float x = a.x + sign * b.x;
    float y = a.y + sign * b.y;
    float z = a.z + sign * b.z;
    float w = a.w + sign * b.w;
    float len = std::sqrt(x * x + y * y + z * z + w * w);
    if (len < 1e-6f) return a;
    return {x / len, y / len, z / len, w / len};
}

XrColorSpaceFB parseColorSpace(const std::string& name) {
    if (name == "REC2020") return XR_COLOR_SPACE_REC2020_FB;
    if (name == "REC709") return XR_COLOR_SPACE_REC709_FB;
    return XR_COLOR_SPACE_P3_FB;
}

const char* colorSpaceLabel(XrColorSpaceFB cs) {
    switch (cs) {
        case XR_COLOR_SPACE_REC2020_FB: return "REC2020";
        case XR_COLOR_SPACE_REC709_FB: return "REC709";
        case XR_COLOR_SPACE_P3_FB: return "P3";
        default: return "P3";
    }
}

void dirToYawPitchDeg(const std::array<float, 3>& dir, float& yawDeg, float& pitchDeg) {
    float snz = (std::fabs(dir[2]) < 1e-6f && std::fabs(dir[0]) < 1e-6f) ? 1e-6f : -dir[2];
    yawDeg = std::atan2(dir[0], snz) * 57.29578f;
    pitchDeg = std::asin(std::clamp(dir[1], -1.0f, 1.0f)) * 57.29578f;
}

struct XrPacingRing {
    std::vector<float> buf;
    std::vector<float> scratch;
    size_t cap = 0;
    size_t count = 0;
    size_t writeIdx = 0;
    float maxVal = 0.0f;

    explicit XrPacingRing(size_t capacity)
        : buf(capacity, 0.0f), scratch(capacity, 0.0f), cap(capacity) {}

    void add(float v) {
        if (!std::isfinite(v) || v < 0.0f || cap == 0) return;
        buf[writeIdx] = v;
        writeIdx = (writeIdx + 1) % cap;
        if (count < cap) count++;
        if (v > maxVal) maxVal = v;
    }

    void reset() {
        count = 0;
        writeIdx = 0;
        maxVal = 0.0f;
    }

    float percentile(float p) {
        if (count == 0) return 0.0f;
        std::copy(buf.begin(), buf.begin() + static_cast<ptrdiff_t>(count), scratch.begin());
        std::sort(scratch.begin(), scratch.begin() + static_cast<ptrdiff_t>(count));
        float idx = static_cast<float>(count - 1) * std::clamp(p, 0.0f, 100.0f) / 100.0f;
        size_t lo = static_cast<size_t>(idx);
        size_t hi = std::min(lo + 1, count - 1);
        float frac = idx - static_cast<float>(lo);
        return scratch[lo] * (1.0f - frac) + scratch[hi] * frac;
    }
};

} // namespace

void AstvXrSession::requestStop(const char* reason) {
    if (!stopRequested_.exchange(true)) {
        if (reason) stopReason_ = reason;
    }
}

void AstvXrSession::setDebugTileGrid(bool enabled) {
    debugTileGrid_.store(enabled, std::memory_order_relaxed);
}

void AstvXrSession::setHudVisible(bool visible) {
    hudVisible_.store(visible, std::memory_order_relaxed);
}

void AstvXrSession::setRequestedColorSpace(const std::string& csName) {
    std::lock_guard<std::mutex> lock(csMutex_);
    requestedColorSpace_ = csName;
    colorSpaceDirty_.store(true, std::memory_order_release);
}

void AstvXrSession::recenterView() {
    recenterRequested_.store(true, std::memory_order_relaxed);
}

void AstvXrSession::run(JavaVM* vm, jobject activityGlobalRef, const XrSessionConfig& cfg, XrPlayerHostBridge* bridge) {
    debugTileGrid_.store(cfg.debugTileGrid);
    hudVisible_.store(cfg.showHudOnStart);
    {
        std::lock_guard<std::mutex> lock(csMutex_);
        requestedColorSpace_ = cfg.colorSpacePref;
        colorSpaceDirty_.store(!cfg.colorSpacePref.empty());
    }

    const auto tStart = Clock::now();
    bool overallOk = false;
    std::string errorMsg;
    float finalAvgFps = 0.0f;
    float finalAvgGpuMs = -1.0f;

    XrInstance instance = XR_NULL_HANDLE;
    XrSystemId systemId = XR_NULL_SYSTEM_ID;
    XrSession session = XR_NULL_HANDLE;
    XrSpace localSpace = XR_NULL_HANDLE;
    XrSpace viewSpace = XR_NULL_HANDLE;
    XrSpace gazeSpace = XR_NULL_HANDLE;
    std::array<XrSpace, 2> handSpaces = {XR_NULL_HANDLE, XR_NULL_HANDLE};

    XrActionSet actionSet = XR_NULL_HANDLE;
    XrAction gazeAction = XR_NULL_HANDLE;
    XrAction aimAction = XR_NULL_HANDLE;
    XrAction triggerAction = XR_NULL_HANDLE;
    XrAction aAction = XR_NULL_HANDLE;
    XrAction bAction = XR_NULL_HANDLE;
    XrAction xAction = XR_NULL_HANDLE;
    XrAction yAction = XR_NULL_HANDLE;
    XrAction menuAction = XR_NULL_HANDLE;
    XrAction thumbAction = XR_NULL_HANDLE;
    XrAction handPinchAction = XR_NULL_HANDLE;
    XrAction handPinchReadyAction = XR_NULL_HANDLE;

    PFN_xrCreateHandTrackerEXT pfnCreateHandTracker = nullptr;
    PFN_xrDestroyHandTrackerEXT pfnDestroyHandTracker = nullptr;
    PFN_xrLocateHandJointsEXT pfnLocateHandJoints = nullptr;
    std::array<XrHandTrackerEXT, 2> handTrackers = {XR_NULL_HANDLE, XR_NULL_HANDLE};

    XrFoveationProfileFB foveationProfile = XR_NULL_HANDLE;
    PFN_xrCreateFoveationProfileFB pfnCreateFoveationProfile = nullptr;
    PFN_xrDestroyFoveationProfileFB pfnDestroyFoveationProfile = nullptr;
    PFN_xrUpdateSwapchainFB pfnUpdateSwapchain = nullptr;
    PFN_xrGetFoveationEyeTrackedStateMETA pfnGetFoveationEyeTrackedState = nullptr;
    std::array<bool, 2> eyeSwapchainFoveated = {false, false};
    bool foveationApplied = false;
    bool foveationEyeTrackedActive = false;

    std::array<XrSwapchain, 2> eyeSwapchains = {XR_NULL_HANDLE, XR_NULL_HANDLE};
    std::array<std::vector<XrSwapchainImageOpenGLESKHR>, 2> eyeImages;
    XrSwapchain hudSwapchain = XR_NULL_HANDLE;
    std::vector<XrSwapchainImageOpenGLESKHR> hudImages;

    AstvGlRenderer gl;
    bool sessionRunning = false;

    PFN_xrRequestDisplayRefreshRateFB pfnReqRefresh = nullptr;
    PFN_xrGetDisplayRefreshRateFB pfnGetRefresh = nullptr;
    PFN_xrSetColorSpaceFB pfnSetColorSpace = nullptr;
    bool hasEyeGaze = false;
    bool extHandInteractionEnabled = false;
    bool extHandTrackingEnabled = false;
    bool hasHandTracking = false;
    bool extFbFoveationEnabled = false;
    bool extFbFoveationConfigEnabled = false;
    bool extFbSwapchainUpdateEnabled = false;
    bool extMetaFoveationEyeTrackedEnabled = false;
    bool hasEyeTrackedFoveation = false;
    bool gazeActionBound = false;
    bool controllerBound = false;
    bool handInteractBound = false;
    bool handPinchReadyBound = false;
    int64_t chosenEyeFormat = kGlSrgb8Alpha8;
    float outputBits = 8.0f;
    uint32_t eyeRecW = 2592, eyeRecH = 2400;
    uint32_t eyeMaxW = 2592, eyeMaxH = 2400;
    uint32_t eyeW = 2592, eyeH = 2400;

    // 1. Initialize Khronos OpenXR Loader
    PFN_xrInitializeLoaderKHR pfnInitLoader = nullptr;
    XrResult res = xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR",
                                         reinterpret_cast<PFN_xrVoidFunction*>(&pfnInitLoader));
    if (XR_SUCCEEDED(res) && pfnInitLoader) {
        XrLoaderInitInfoAndroidKHR initInfo{XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
        initInfo.applicationVM = vm;
        initInfo.applicationContext = activityGlobalRef;
        res = pfnInitLoader(reinterpret_cast<const XrLoaderInitInfoBaseHeaderKHR*>(&initInfo));
        if (XR_FAILED(res)) {
            errorMsg = "xrInitializeLoaderKHR failed";
            goto cleanup;
        }
    }

    // 2. Enumerate Extensions & Create OpenXR 1.1 Instance
    {
        uint32_t extCount = 0;
        res = xrEnumerateInstanceExtensionProperties(nullptr, 0, &extCount, nullptr);
        if (XR_FAILED(res) || extCount == 0) {
            errorMsg = "xrEnumerateInstanceExtensionProperties failed";
            goto cleanup;
        }
        std::vector<XrExtensionProperties> exts(extCount, {XR_TYPE_EXTENSION_PROPERTIES});
        xrEnumerateInstanceExtensionProperties(nullptr, extCount, &extCount, exts.data());
        std::unordered_set<std::string> avail;
        for (const auto& e : exts) avail.insert(e.extensionName);

        const char* desired[] = {
            XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME,
            XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME,
            XR_EXT_EYE_GAZE_INTERACTION_EXTENSION_NAME,
            XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME,
            XR_FB_COLOR_SPACE_EXTENSION_NAME,
            XR_FB_FOVEATION_EXTENSION_NAME,
            XR_FB_FOVEATION_CONFIGURATION_EXTENSION_NAME,
            XR_FB_SWAPCHAIN_UPDATE_STATE_EXTENSION_NAME,
            XR_FB_SWAPCHAIN_UPDATE_STATE_OPENGL_ES_EXTENSION_NAME,
            XR_META_FOVEATION_EYE_TRACKED_EXTENSION_NAME,
            XR_EXT_PERFORMANCE_SETTINGS_EXTENSION_NAME,
            XR_BD_CONTROLLER_INTERACTION_EXTENSION_NAME,
            XR_EXT_HAND_INTERACTION_EXTENSION_NAME,
            XR_EXT_HAND_TRACKING_EXTENSION_NAME
        };
        extHandInteractionEnabled = (avail.count(XR_EXT_HAND_INTERACTION_EXTENSION_NAME) > 0);
        extHandTrackingEnabled = (avail.count(XR_EXT_HAND_TRACKING_EXTENSION_NAME) > 0);
        extFbFoveationEnabled = (avail.count(XR_FB_FOVEATION_EXTENSION_NAME) > 0);
        extFbFoveationConfigEnabled = (avail.count(XR_FB_FOVEATION_CONFIGURATION_EXTENSION_NAME) > 0);
        extFbSwapchainUpdateEnabled =
            (avail.count(XR_FB_SWAPCHAIN_UPDATE_STATE_EXTENSION_NAME) > 0) &&
            (avail.count(XR_FB_SWAPCHAIN_UPDATE_STATE_OPENGL_ES_EXTENSION_NAME) > 0);
        extMetaFoveationEyeTrackedEnabled = (avail.count(XR_META_FOVEATION_EYE_TRACKED_EXTENSION_NAME) > 0);
        std::vector<const char*> enabled;
        for (const char* name : desired) {
            if (avail.count(name)) enabled.push_back(name);
        }

        XrInstanceCreateInfoAndroidKHR andInfo{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
        andInfo.applicationVM = vm;
        andInfo.applicationActivity = activityGlobalRef;

        XrInstanceCreateInfo ci{XR_TYPE_INSTANCE_CREATE_INFO};
        ci.next = &andInfo;
        ci.enabledExtensionCount = static_cast<uint32_t>(enabled.size());
        ci.enabledExtensionNames = enabled.data();
        std::snprintf(ci.applicationInfo.applicationName, XR_MAX_APPLICATION_NAME_SIZE, "AstraXRPlayer");
        ci.applicationInfo.applicationVersion = 2;
        std::snprintf(ci.applicationInfo.engineName, XR_MAX_ENGINE_NAME_SIZE, "AstraOpenXRNative");
        ci.applicationInfo.engineVersion = 2;
        ci.applicationInfo.apiVersion = XR_API_VERSION_1_1;

        res = xrCreateInstance(&ci, &instance);
        if (XR_FAILED(res)) {
            ci.applicationInfo.apiVersion = XR_API_VERSION_1_0;
            res = xrCreateInstance(&ci, &instance);
            if (XR_FAILED(res)) {
                errorMsg = "xrCreateInstance failed (" + std::to_string(static_cast<int>(res)) + ")";
                goto cleanup;
            }
        }
    }

    // 3. System, Eye Gaze capability & Recommended Resolution
    {
        XrSystemGetInfo sgi{XR_TYPE_SYSTEM_GET_INFO};
        sgi.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
        res = xrGetSystem(instance, &sgi, &systemId);
        if (XR_FAILED(res)) {
            errorMsg = "xrGetSystem failed";
            goto cleanup;
        }
        XrSystemFoveationEyeTrackedPropertiesMETA etFovProps{XR_TYPE_SYSTEM_FOVEATION_EYE_TRACKED_PROPERTIES_META};
        XrSystemHandTrackingPropertiesEXT handProps{XR_TYPE_SYSTEM_HAND_TRACKING_PROPERTIES_EXT};
        handProps.next = extMetaFoveationEyeTrackedEnabled ? &etFovProps : nullptr;
        XrSystemEyeGazeInteractionPropertiesEXT eyeProps{XR_TYPE_SYSTEM_EYE_GAZE_INTERACTION_PROPERTIES_EXT};
        eyeProps.next = &handProps;
        XrSystemProperties sp{XR_TYPE_SYSTEM_PROPERTIES};
        sp.next = &eyeProps;
        if (XR_SUCCEEDED(xrGetSystemProperties(instance, systemId, &sp))) {
            hasEyeGaze = (eyeProps.supportsEyeGazeInteraction == XR_TRUE);
            hasHandTracking = extHandTrackingEnabled && (handProps.supportsHandTracking == XR_TRUE);
            hasEyeTrackedFoveation = extMetaFoveationEyeTrackedEnabled && (etFovProps.supportsFoveationEyeTracked == XR_TRUE);
        }

        uint32_t vc = 0;
        xrEnumerateViewConfigurationViews(instance, systemId, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 0, &vc, nullptr);
        if (vc >= 2) {
            std::vector<XrViewConfigurationView> views(vc, {XR_TYPE_VIEW_CONFIGURATION_VIEW});
            xrEnumerateViewConfigurationViews(instance, systemId, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, vc, &vc, views.data());
            eyeRecW = views[0].recommendedImageRectWidth;
            eyeRecH = views[0].recommendedImageRectHeight;
            eyeMaxW = views[0].maxImageRectWidth;
            eyeMaxH = views[0].maxImageRectHeight;
            auto align32 = [](uint32_t v) -> uint32_t { return (v + 16u) & ~31u; };
            eyeW = eyeRecW;
            eyeH = eyeRecH;
            if (hasEyeTrackedFoveation && extFbFoveationEnabled && extFbFoveationConfigEnabled && extFbSwapchainUpdateEnabled) {
                eyeW = std::clamp(align32(3840u), eyeRecW, std::max(eyeRecW, eyeMaxW));
                eyeH = std::clamp(align32(3552u), eyeRecH, std::max(eyeRecH, eyeMaxH));
            }
        }
    }

    // 4. GL Renderer + Mandatory OpenGLES Requirements + XrSession
    if (!gl.init(errorMsg)) {
        goto cleanup;
    }
    if (bridge) {
        std::array<int32_t, kTotalOesTextures> ids{};
        for (int i = 0; i < kTotalOesTextures; ++i) {
            ids[i] = static_cast<int32_t>(gl.oesTextures()[i]);
        }
        bridge->onOesTexturesCreated(ids.data(), kTotalOesTextures);
    }

    {
        PFN_xrGetOpenGLESGraphicsRequirementsKHR pfnGlesReq = nullptr;
        xrGetInstanceProcAddr(instance, "xrGetOpenGLESGraphicsRequirementsKHR",
                              reinterpret_cast<PFN_xrVoidFunction*>(&pfnGlesReq));
        if (!pfnGlesReq) {
            errorMsg = "xrGetOpenGLESGraphicsRequirementsKHR missing";
            goto cleanup;
        }
        XrGraphicsRequirementsOpenGLESKHR reqs{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
        res = pfnGlesReq(instance, systemId, &reqs);
        if (XR_FAILED(res)) {
            errorMsg = "xrGetOpenGLESGraphicsRequirementsKHR failed";
            goto cleanup;
        }

        XrGraphicsBindingOpenGLESAndroidKHR binding{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
        binding.display = gl.eglDisplay();
        binding.config = gl.eglConfig();
        binding.context = gl.eglContext();

        XrSessionCreateInfo sci{XR_TYPE_SESSION_CREATE_INFO};
        sci.next = &binding;
        sci.systemId = systemId;
        res = xrCreateSession(instance, &sci, &session);
        if (XR_FAILED(res)) {
            errorMsg = "xrCreateSession failed (" + std::to_string(static_cast<int>(res)) + ")";
            goto cleanup;
        }
    }

    // 5. Spaces (LOCAL + VIEW)
    {
        XrReferenceSpaceCreateInfo rci{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
        rci.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
        rci.poseInReferenceSpace = {{0, 0, 0, 1}, {0, 0, 0}};
        xrCreateReferenceSpace(session, &rci, &localSpace);
        rci.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
        xrCreateReferenceSpace(session, &rci, &viewSpace);
    }

    // 6. Swapchains: Eye (GL_SRGB8_ALPHA8 so PxrCompositor avoids double-gamma) + HUD Quad (GL_SRGB8_ALPHA8)
    {
        uint32_t fmtCount = 0;
        xrEnumerateSwapchainFormats(session, 0, &fmtCount, nullptr);
        std::vector<int64_t> fmts(fmtCount);
        if (fmtCount > 0) xrEnumerateSwapchainFormats(session, fmtCount, &fmtCount, fmts.data());
        std::unordered_set<int64_t> fmtSet(fmts.begin(), fmts.end());
        if (fmtSet.count(kGlSrgb8Alpha8)) {
            chosenEyeFormat = kGlSrgb8Alpha8;
            outputBits = 8.0f;
        } else if (fmtSet.count(kGlRgb10A2)) {
            chosenEyeFormat = kGlRgb10A2;
            outputBits = 10.0f;
        } else if (fmtSet.count(kGlRgba16F)) {
            chosenEyeFormat = kGlRgba16F;
            outputBits = 12.0f;
        } else {
            chosenEyeFormat = kGlRgba8;
            outputBits = 8.0f;
        }

        const bool wantFoveatedEyeSwapchains =
            extFbFoveationEnabled && extFbFoveationConfigEnabled && extFbSwapchainUpdateEnabled;
        for (int eye = 0; eye < 2; ++eye) {
            XrSwapchainCreateInfoFoveationFB fovSci{XR_TYPE_SWAPCHAIN_CREATE_INFO_FOVEATION_FB};
            fovSci.flags = XR_SWAPCHAIN_CREATE_FOVEATION_SCALED_BIN_BIT_FB;

            XrSwapchainCreateInfo sci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
            sci.next = wantFoveatedEyeSwapchains ? &fovSci : nullptr;
            sci.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
            sci.format = chosenEyeFormat;
            sci.sampleCount = 1;
            sci.width = eyeW;
            sci.height = eyeH;
            sci.faceCount = 1;
            sci.arraySize = 1;
            sci.mipCount = 1;
            res = xrCreateSwapchain(session, &sci, &eyeSwapchains[eye]);
            if (XR_FAILED(res) && sci.next != nullptr) {
                auto align32 = [](uint32_t v) -> uint32_t { return (v + 16u) & ~31u; };
                const uint32_t fbW = std::clamp(align32(3616u), eyeRecW, std::max(eyeRecW, eyeMaxW));
                const uint32_t fbH = std::clamp(align32(3328u), eyeRecH, std::max(eyeRecH, eyeMaxH));
                if (eye == 0 && (eyeW != fbW || eyeH != fbH)) {
                    LOGW("xrCreateSwapchain(eye=%d, foveation %ux%u) => %d, retrying foveated %ux%u",
                         eye, eyeW, eyeH, static_cast<int>(res), fbW, fbH);
                    eyeW = fbW;
                    eyeH = fbH;
                    sci.width = eyeW;
                    sci.height = eyeH;
                    res = xrCreateSwapchain(session, &sci, &eyeSwapchains[eye]);
                    if (XR_SUCCEEDED(res)) {
                        eyeSwapchainFoveated[eye] = true;
                    }
                }
                if (XR_FAILED(res)) {
                    LOGW("xrCreateSwapchain(eye=%d, foveation %ux%u) => %d, retrying %ux%u without foveation",
                         eye, eyeW, eyeH, static_cast<int>(res), eyeRecW, eyeRecH);
                    sci.next = nullptr;
                    if (eye == 0) {
                        eyeW = eyeRecW;
                        eyeH = eyeRecH;
                    }
                    sci.width = eyeW;
                    sci.height = eyeH;
                    res = xrCreateSwapchain(session, &sci, &eyeSwapchains[eye]);
                    eyeSwapchainFoveated[eye] = false;
                }
            } else if (XR_SUCCEEDED(res) && sci.next != nullptr) {
                eyeSwapchainFoveated[eye] = true;
            }
            if (XR_FAILED(res)) {
                errorMsg = "xrCreateSwapchain(eye) failed";
                goto cleanup;
            }
            uint32_t ic = 0;
            xrEnumerateSwapchainImages(eyeSwapchains[eye], 0, &ic, nullptr);
            eyeImages[eye].assign(ic, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
            xrEnumerateSwapchainImages(eyeSwapchains[eye], ic, &ic,
                                       reinterpret_cast<XrSwapchainImageBaseHeader*>(eyeImages[eye].data()));
        }

        // HUD Quad swapchain (GL_SRGB8_ALPHA8 so Android sRGB Canvas bitmap renders with 1.0x gamma)
        XrSwapchainCreateInfo hsci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
        hsci.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_TRANSFER_DST_BIT;
        hsci.format = fmtSet.count(kGlSrgb8Alpha8)
            ? kGlSrgb8Alpha8
            : (fmtSet.count(kGlRgba8) ? kGlRgba8 : chosenEyeFormat);
        hsci.sampleCount = 1;
        hsci.width = kHudWidth;
        hsci.height = kHudHeight;
        hsci.faceCount = 1;
        hsci.arraySize = 1;
        hsci.mipCount = 1;
        if (XR_SUCCEEDED(xrCreateSwapchain(session, &hsci, &hudSwapchain))) {
            uint32_t hc = 0;
            xrEnumerateSwapchainImages(hudSwapchain, 0, &hc, nullptr);
            hudImages.assign(hc, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
            xrEnumerateSwapchainImages(hudSwapchain, hc, &hc,
                                       reinterpret_cast<XrSwapchainImageBaseHeader*>(hudImages.data()));
        }
        LOGI("Eye Swapchain %ux%u (rec=%ux%u max=%ux%u) fmt=0x%llX (%.0f-bit) | HUD %dx%d",
             eyeW, eyeH, eyeRecW, eyeRecH, eyeMaxW, eyeMaxH,
             static_cast<unsigned long long>(chosenEyeFormat), outputBits, kHudWidth, kHudHeight);

        if (eyeSwapchainFoveated[0] && eyeSwapchainFoveated[1]) {
            xrGetInstanceProcAddr(instance, "xrCreateFoveationProfileFB",
                                  reinterpret_cast<PFN_xrVoidFunction*>(&pfnCreateFoveationProfile));
            xrGetInstanceProcAddr(instance, "xrDestroyFoveationProfileFB",
                                  reinterpret_cast<PFN_xrVoidFunction*>(&pfnDestroyFoveationProfile));
            xrGetInstanceProcAddr(instance, "xrUpdateSwapchainFB",
                                  reinterpret_cast<PFN_xrVoidFunction*>(&pfnUpdateSwapchain));
            if (hasEyeTrackedFoveation) {
                xrGetInstanceProcAddr(instance, "xrGetFoveationEyeTrackedStateMETA",
                                      reinterpret_cast<PFN_xrVoidFunction*>(&pfnGetFoveationEyeTrackedState));
            }
            if (pfnCreateFoveationProfile && pfnUpdateSwapchain) {
                XrFoveationEyeTrackedProfileCreateInfoMETA etProf{XR_TYPE_FOVEATION_EYE_TRACKED_PROFILE_CREATE_INFO_META};
                etProf.flags = 0;
                XrFoveationLevelProfileCreateInfoFB lvlProf{XR_TYPE_FOVEATION_LEVEL_PROFILE_CREATE_INFO_FB};
                lvlProf.next = hasEyeTrackedFoveation ? &etProf : nullptr;
                lvlProf.level = hasEyeTrackedFoveation ? XR_FOVEATION_LEVEL_HIGH_FB : XR_FOVEATION_LEVEL_LOW_FB;
                lvlProf.verticalOffset = 0.0f;
                lvlProf.dynamic = XR_FOVEATION_DYNAMIC_DISABLED_FB;
                XrFoveationProfileCreateInfoFB profInfo{XR_TYPE_FOVEATION_PROFILE_CREATE_INFO_FB};
                profInfo.next = &lvlProf;

                XrResult fpr = pfnCreateFoveationProfile(session, &profInfo, &foveationProfile);
                if (XR_FAILED(fpr) && hasEyeTrackedFoveation) {
                    LOGW("xrCreateFoveationProfileFB(eye-tracked) => %d, falling back to fixed LOW", static_cast<int>(fpr));
                    lvlProf.next = nullptr;
                    lvlProf.level = XR_FOVEATION_LEVEL_LOW_FB;
                    fpr = pfnCreateFoveationProfile(session, &profInfo, &foveationProfile);
                    foveationEyeTrackedActive = false;
                } else if (XR_SUCCEEDED(fpr)) {
                    foveationEyeTrackedActive = hasEyeTrackedFoveation;
                }

                if (XR_SUCCEEDED(fpr) && foveationProfile != XR_NULL_HANDLE) {
                    XrSwapchainStateFoveationFB fovState{XR_TYPE_SWAPCHAIN_STATE_FOVEATION_FB};
                    fovState.flags = 0;
                    fovState.profile = foveationProfile;
                    XrResult ur0 = pfnUpdateSwapchain(eyeSwapchains[0], reinterpret_cast<const XrSwapchainStateBaseHeaderFB*>(&fovState));
                    XrResult ur1 = pfnUpdateSwapchain(eyeSwapchains[1], reinterpret_cast<const XrSwapchainStateBaseHeaderFB*>(&fovState));
                    foveationApplied = XR_SUCCEEDED(ur0) && XR_SUCCEEDED(ur1);
                    LOGI("Foveation active: mode=%s level=%d ur=(%d,%d) eye0=%d eye1=%d",
                         foveationEyeTrackedActive ? "EYE_TRACKED" : "FIXED_FB",
                         static_cast<int>(lvlProf.level), static_cast<int>(ur0), static_cast<int>(ur1),
                         eyeSwapchainFoveated[0] ? 1 : 0, eyeSwapchainFoveated[1] ? 1 : 0);
                } else {
                    LOGW("xrCreateFoveationProfileFB failed => %d", static_cast<int>(fpr));
                }
            }
        }
    }

    // 7. Refresh Rate, Color Space & Sustained Perf Settings
    {
        xrGetInstanceProcAddr(instance, "xrRequestDisplayRefreshRateFB", reinterpret_cast<PFN_xrVoidFunction*>(&pfnReqRefresh));
        xrGetInstanceProcAddr(instance, "xrGetDisplayRefreshRateFB", reinterpret_cast<PFN_xrVoidFunction*>(&pfnGetRefresh));
        xrGetInstanceProcAddr(instance, "xrSetColorSpaceFB", reinterpret_cast<PFN_xrVoidFunction*>(&pfnSetColorSpace));

        PFN_xrPerfSettingsSetPerformanceLevelEXT pfnPerf = nullptr;
        xrGetInstanceProcAddr(instance, "xrPerfSettingsSetPerformanceLevelEXT", reinterpret_cast<PFN_xrVoidFunction*>(&pfnPerf));
        if (pfnPerf) {
            pfnPerf(session, XR_PERF_SETTINGS_DOMAIN_CPU_EXT, XR_PERF_SETTINGS_LEVEL_SUSTAINED_HIGH_EXT);
            pfnPerf(session, XR_PERF_SETTINGS_DOMAIN_GPU_EXT, XR_PERF_SETTINGS_LEVEL_SUSTAINED_HIGH_EXT);
        }

        if (hasHandTracking) {
            xrGetInstanceProcAddr(instance, "xrCreateHandTrackerEXT", reinterpret_cast<PFN_xrVoidFunction*>(&pfnCreateHandTracker));
            xrGetInstanceProcAddr(instance, "xrDestroyHandTrackerEXT", reinterpret_cast<PFN_xrVoidFunction*>(&pfnDestroyHandTracker));
            xrGetInstanceProcAddr(instance, "xrLocateHandJointsEXT", reinterpret_cast<PFN_xrVoidFunction*>(&pfnLocateHandJoints));
            if (pfnCreateHandTracker && pfnLocateHandJoints) {
                for (int h = 0; h < 2; ++h) {
                    XrHandTrackerCreateInfoEXT htci{XR_TYPE_HAND_TRACKER_CREATE_INFO_EXT};
                    htci.hand = (h == 0) ? XR_HAND_LEFT_EXT : XR_HAND_RIGHT_EXT;
                    htci.handJointSet = XR_HAND_JOINT_SET_DEFAULT_EXT;
                    XrResult htr = pfnCreateHandTracker(session, &htci, &handTrackers[h]);
                    if (XR_FAILED(htr)) {
                        handTrackers[h] = XR_NULL_HANDLE;
                        LOGW("xrCreateHandTrackerEXT(hand=%d) => %d", h, static_cast<int>(htr));
                    }
                }
            }
        }
    }

    // 8. Actions: Eye Gaze + Left/Right Controller Aim, Trigger, Buttons & Thumbsticks
    {
        XrActionSetCreateInfo asci{XR_TYPE_ACTION_SET_CREATE_INFO};
        std::snprintf(asci.actionSetName, XR_MAX_ACTION_SET_NAME_SIZE, "astra_xr_controls");
        std::snprintf(asci.localizedActionSetName, XR_MAX_LOCALIZED_ACTION_SET_NAME_SIZE, "Astra XR Controls");
        if (XR_SUCCEEDED(xrCreateActionSet(instance, &asci, &actionSet))) {
            XrPath subHands[2] = {XR_NULL_PATH, XR_NULL_PATH};
            xrStringToPath(instance, "/user/hand/left", &subHands[0]);
            xrStringToPath(instance, "/user/hand/right", &subHands[1]);

            auto makeAction = [&](const char* name, XrActionType type, uint32_t subCount, XrPath* subs, XrAction& out) {
                XrActionCreateInfo aci{XR_TYPE_ACTION_CREATE_INFO};
                aci.actionType = type;
                std::snprintf(aci.actionName, XR_MAX_ACTION_NAME_SIZE, "%s", name);
                std::snprintf(aci.localizedActionName, XR_MAX_LOCALIZED_ACTION_NAME_SIZE, "%s", name);
                aci.countSubactionPaths = subCount;
                aci.subactionPaths = subs;
                return XR_SUCCEEDED(xrCreateAction(actionSet, &aci, &out));
            };

            makeAction("gaze_pose", XR_ACTION_TYPE_POSE_INPUT, 0, nullptr, gazeAction);
            makeAction("aim_pose", XR_ACTION_TYPE_POSE_INPUT, 2, subHands, aimAction);
            makeAction("trigger_val", XR_ACTION_TYPE_FLOAT_INPUT, 2, subHands, triggerAction);
            makeAction("btn_a", XR_ACTION_TYPE_BOOLEAN_INPUT, 0, nullptr, aAction);
            makeAction("btn_b", XR_ACTION_TYPE_BOOLEAN_INPUT, 0, nullptr, bAction);
            makeAction("btn_x", XR_ACTION_TYPE_BOOLEAN_INPUT, 0, nullptr, xAction);
            makeAction("btn_y", XR_ACTION_TYPE_BOOLEAN_INPUT, 0, nullptr, yAction);
            makeAction("btn_menu", XR_ACTION_TYPE_BOOLEAN_INPUT, 0, nullptr, menuAction);
            makeAction("thumbstick", XR_ACTION_TYPE_VECTOR2F_INPUT, 2, subHands, thumbAction);
            makeAction("hand_pinch_val", XR_ACTION_TYPE_FLOAT_INPUT, 2, subHands, handPinchAction);
            makeAction("hand_pinch_ready", XR_ACTION_TYPE_BOOLEAN_INPUT, 2, subHands, handPinchReadyAction);

            auto p = [&](const char* s) -> XrPath {
                XrPath out = XR_NULL_PATH;
                xrStringToPath(instance, s, &out);
                return out;
            };

            if (hasEyeGaze && gazeAction != XR_NULL_HANDLE) {
                XrActionSuggestedBinding b{gazeAction, p("/user/eyes_ext/input/gaze_ext/pose")};
                XrInteractionProfileSuggestedBinding sb{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
                sb.interactionProfile = p("/interaction_profiles/ext/eye_gaze_interaction");
                sb.countSuggestedBindings = 1;
                sb.suggestedBindings = &b;
                if (XR_SUCCEEDED(xrSuggestInteractionProfileBindings(instance, &sb))) {
                    gazeActionBound = true;
                }
            }

            // Suggest PICO 4 controller + Neo3 + Khronos generic bindings cleanly
            auto suggestControllerProfile = [&](const char* profileStr, const char* primaryClickL, const char* secondaryClickL, const char* primaryClickR, const char* secondaryClickR, const char* menuClick) {
                std::vector<XrActionSuggestedBinding> bindings;
                bindings.push_back({aimAction, p("/user/hand/left/input/aim/pose")});
                bindings.push_back({aimAction, p("/user/hand/right/input/aim/pose")});
                bindings.push_back({triggerAction, p("/user/hand/left/input/trigger/value")});
                bindings.push_back({triggerAction, p("/user/hand/right/input/trigger/value")});
                bindings.push_back({thumbAction, p("/user/hand/left/input/thumbstick")});
                bindings.push_back({thumbAction, p("/user/hand/right/input/thumbstick")});
                if (primaryClickR) bindings.push_back({aAction, p(primaryClickR)});
                if (secondaryClickR) bindings.push_back({bAction, p(secondaryClickR)});
                if (primaryClickL) bindings.push_back({xAction, p(primaryClickL)});
                if (secondaryClickL) bindings.push_back({yAction, p(secondaryClickL)});
                if (menuClick) bindings.push_back({menuAction, p(menuClick)});

                XrInteractionProfileSuggestedBinding sb{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
                sb.interactionProfile = p(profileStr);
                sb.countSuggestedBindings = static_cast<uint32_t>(bindings.size());
                sb.suggestedBindings = bindings.data();
                return XR_SUCCEEDED(xrSuggestInteractionProfileBindings(instance, &sb));
            };

            bool okPico = suggestControllerProfile(
                "/interaction_profiles/bytedance/pico4_controller",
                "/user/hand/left/input/x/click", "/user/hand/left/input/y/click",
                "/user/hand/right/input/a/click", "/user/hand/right/input/b/click",
                "/user/hand/left/input/menu/click");
            if (!okPico) {
                okPico = suggestControllerProfile(
                    "/interaction_profiles/bytedance/pico_neo3_controller",
                    "/user/hand/left/input/x/click", "/user/hand/left/input/y/click",
                    "/user/hand/right/input/a/click", "/user/hand/right/input/b/click",
                    "/user/hand/left/input/menu/click");
            }
            if (!okPico) {
                // Fallback simple controller
                std::vector<XrActionSuggestedBinding> sbVec = {
                    {aimAction, p("/user/hand/left/input/aim/pose")},
                    {aimAction, p("/user/hand/right/input/aim/pose")},
                    {aAction, p("/user/hand/right/input/select/click")},
                    {menuAction, p("/user/hand/left/input/menu/click")},
                };
                XrInteractionProfileSuggestedBinding sb{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
                sb.interactionProfile = p("/interaction_profiles/khr/simple_controller");
                sb.countSuggestedBindings = static_cast<uint32_t>(sbVec.size());
                sb.suggestedBindings = sbVec.data();
                okPico = XR_SUCCEEDED(xrSuggestInteractionProfileBindings(instance, &sb));
            }
            controllerBound = okPico;

            if (extHandInteractionEnabled && aimAction != XR_NULL_HANDLE && handPinchAction != XR_NULL_HANDLE) {
                if (handPinchReadyAction != XR_NULL_HANDLE) {
                    std::vector<XrActionSuggestedBinding> handBindingsWithReady = {
                        {aimAction, p("/user/hand/left/input/aim/pose")},
                        {aimAction, p("/user/hand/right/input/aim/pose")},
                        {handPinchAction, p("/user/hand/left/input/pinch_ext/value")},
                        {handPinchAction, p("/user/hand/right/input/pinch_ext/value")},
                        {handPinchReadyAction, p("/user/hand/left/input/pinch_ext/ready_ext")},
                        {handPinchReadyAction, p("/user/hand/right/input/pinch_ext/ready_ext")},
                    };
                    XrInteractionProfileSuggestedBinding sbReady{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
                    sbReady.interactionProfile = p("/interaction_profiles/ext/hand_interaction_ext");
                    sbReady.countSuggestedBindings = static_cast<uint32_t>(handBindingsWithReady.size());
                    sbReady.suggestedBindings = handBindingsWithReady.data();
                    if (XR_SUCCEEDED(xrSuggestInteractionProfileBindings(instance, &sbReady))) {
                        handInteractBound = true;
                        handPinchReadyBound = true;
                    }
                }
                if (!handInteractBound) {
                    std::vector<XrActionSuggestedBinding> handBindings = {
                        {aimAction, p("/user/hand/left/input/aim/pose")},
                        {aimAction, p("/user/hand/right/input/aim/pose")},
                        {handPinchAction, p("/user/hand/left/input/pinch_ext/value")},
                        {handPinchAction, p("/user/hand/right/input/pinch_ext/value")},
                    };
                    XrInteractionProfileSuggestedBinding sb{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
                    sb.interactionProfile = p("/interaction_profiles/ext/hand_interaction_ext");
                    sb.countSuggestedBindings = static_cast<uint32_t>(handBindings.size());
                    sb.suggestedBindings = handBindings.data();
                    handInteractBound = XR_SUCCEEDED(xrSuggestInteractionProfileBindings(instance, &sb));
                    handPinchReadyBound = false;
                }
            }

            XrSessionActionSetsAttachInfo att{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
            att.countActionSets = 1;
            att.actionSets = &actionSet;
            if (XR_SUCCEEDED(xrAttachSessionActionSets(session, &att))) {
                if (gazeActionBound) {
                    XrActionSpaceCreateInfo gsi{XR_TYPE_ACTION_SPACE_CREATE_INFO};
                    gsi.action = gazeAction;
                    gsi.poseInActionSpace = {{0, 0, 0, 1}, {0, 0, 0}};
                    xrCreateActionSpace(session, &gsi, &gazeSpace);
                }
                for (int h = 0; h < 2; ++h) {
                    XrActionSpaceCreateInfo hsi{XR_TYPE_ACTION_SPACE_CREATE_INFO};
                    hsi.action = aimAction;
                    hsi.subactionPath = subHands[h];
                    hsi.poseInActionSpace = {{0, 0, 0, 1}, {0, 0, 0}};
                    xrCreateActionSpace(session, &hsi, &handSpaces[h]);
                }
            }
            LOGI("Actions bound: eyeGaze=%d controller=%d handInteract=%d handPinchReady=%d handTrack=%d",
                 gazeActionBound, controllerBound, handInteractBound, handPinchReadyBound,
                 (handTrackers[0] != XR_NULL_HANDLE || handTrackers[1] != XR_NULL_HANDLE) ? 1 : 0);
        }
    }

    // 9. Main OpenXR Frame Loop
    {
        XrSessionState curState = XR_SESSION_STATE_UNKNOWN;
        std::string activeCsName = cfg.colorSpacePref.empty() ? "P3" : cfg.colorSpacePref;
        float domeYawOffsetRad = 0.0f;
        float hudAnchorYawRad = 0.0f;
        float hudAnchorY = kHudOffsetY;
        bool prevHudVisible = cfg.showHudOnStart;

        enum class PinchState { IDLE, DEBOUNCING_DOWN, PRESSED, DEBOUNCING_UP };

        bool prevTrigDown = false;
        double trigPressStartSec = 0.0;
        bool trigLockedHudVisible = false;
        bool trigLockedHoverValid = false;
        float trigLockedHoverU = 0.5f;
        float trigLockedHoverV = 0.5f;
        std::array<PinchState, 2> pinchState = {PinchState::IDLE, PinchState::IDLE};
        std::array<int, 2> pinchDownFrames = {0, 0};
        std::array<int, 2> pinchUpFrames = {0, 0};
        std::array<double, 2> pinchPressStartSec = {0.0, 0.0};
        std::array<bool, 2> pinchLockedHudVisible = {false, false};
        std::array<bool, 2> pinchLockedHoverValid = {false, false};
        std::array<float, 2> pinchLockedHoverU = {0.5f, 0.5f};
        std::array<float, 2> pinchLockedHoverV = {0.5f, 0.5f};
        std::array<std::array<float, 3>, 2> pinchStartMidLocal = {{{0.0f, 0.0f, 0.0f}, {0.0f, 0.0f, 0.0f}}};
        std::array<bool, 2> pinchScrubbing = {false, false};
        int activePressHand = -1;
        std::array<double, 2> lastHandClickSec = {-10.0, -10.0};
        double lastPinchClickSec = -10.0;
        double lastControllerUseSec = -10.0;
        bool hasSmoothHover = false;
        float smoothHoverU = 0.5f, smoothHoverV = 0.5f;
        double lastHoverValidSec = -10.0;
        float graceHoverU = 0.5f, graceHoverV = 0.5f;
        bool lastHoverValidLog = false;
        bool lastAnyHandActive = false;
        bool prevA = false, prevB = false, prevX = false, prevY = false, prevMenu = false;
        int activePointerHand = 1; // right hand default
        int activeHandTrackIdx = 1;
        bool loggedViewCantDiag = false;
        bool loggedGazeDiag = false;
        bool loggedFovEtDiag = false;

        std::array<int32_t, 28> kInts{};
        std::array<float, 88> kFloats{};
        std::array<float, kTotalOesTextures * 16> kMatrices{};

        std::vector<uint8_t> hudRgbaBuf(static_cast<size_t>(kHudWidth) * kHudHeight * 4u, 0);
        bool hudHasValidImage = false;
        uint32_t latestHudImgIdx = 0;

        auto lastLogTime = Clock::now();
        auto lastPacingLogTime = Clock::now();
        Clock::time_point prevEndFrameTime{};
        bool hasPrevEndFrame = false;
        XrPacingRing sessIntRing(4096), sessGenRing(4096), sessGpuRing(4096);
        XrPacingRing winIntRing(512), winGenRing(512), winGpuRing(512);
        int64_t windowFrames = 0;
        int64_t totalRendered = 0;
        double gpuSumMs = 0.0;
        int64_t gpuSamples = 0;
        float lastInstFps = 0.0f;
        float lastGpuMs = -1.0f;
        auto renderStartTime = Clock::time_point{};

        while (!stopRequested_.load(std::memory_order_relaxed)) {
            if (cfg.autoExitSec > 0 && nowSec(tStart) >= static_cast<double>(cfg.autoExitSec)) {
                stopReason_ = "auto_exit_timeout";
                break;
            }

            XrEventDataBuffer ev{XR_TYPE_EVENT_DATA_BUFFER};
            while (xrPollEvent(instance, &ev) == XR_SUCCESS) {
                if (ev.type == XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED) {
                    const auto* sc = reinterpret_cast<const XrEventDataSessionStateChanged*>(&ev);
                    curState = sc->state;
                    LOGI("XrSessionState => %d @ %.3fs", static_cast<int>(curState), nowSec(tStart));
                    if (curState == XR_SESSION_STATE_READY && !sessionRunning) {
                        XrSessionBeginInfo bi{XR_TYPE_SESSION_BEGIN_INFO};
                        bi.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                        if (XR_SUCCEEDED(xrBeginSession(session, &bi))) {
                            sessionRunning = true;
                            renderStartTime = Clock::now();
                            if (pfnReqRefresh && cfg.targetHz > 0.0f) {
                                pfnReqRefresh(session, cfg.targetHz);
                            }
                        } else {
                            errorMsg = "xrBeginSession failed";
                            stopRequested_.store(true);
                            break;
                        }
                    } else if (curState == XR_SESSION_STATE_FOCUSED) {
                        if (pfnReqRefresh && cfg.targetHz > 0.0f) {
                            pfnReqRefresh(session, cfg.targetHz);
                        }
                    } else if (curState == XR_SESSION_STATE_STOPPING) {
                        if (sessionRunning) {
                            xrEndSession(session);
                            sessionRunning = false;
                        }
                    } else if (curState == XR_SESSION_STATE_EXITING ||
                               curState == XR_SESSION_STATE_LOSS_PENDING) {
                        stopReason_ = "xr_session_exiting";
                        stopRequested_.store(true);
                        break;
                    }
                }
                ev = {XR_TYPE_EVENT_DATA_BUFFER};
            }

            if (stopRequested_.load(std::memory_order_relaxed)) break;
            if (!sessionRunning) {
                std::this_thread::sleep_for(std::chrono::milliseconds(8));
                continue;
            }

            // Apply pending FB color space switches
            if (pfnSetColorSpace && colorSpaceDirty_.exchange(false, std::memory_order_acquire)) {
                std::string csCopy;
                {
                    std::lock_guard<std::mutex> lock(csMutex_);
                    csCopy = requestedColorSpace_;
                }
                XrColorSpaceFB targetCs = parseColorSpace(csCopy);
                XrResult csr = pfnSetColorSpace(session, targetCs);
                if (XR_SUCCEEDED(csr)) {
                    activeCsName = colorSpaceLabel(targetCs);
                }
                LOGI("xrSetColorSpaceFB(%s) => %d", csCopy.c_str(), static_cast<int>(csr));
            }

            XrFrameWaitInfo wi{XR_TYPE_FRAME_WAIT_INFO};
            XrFrameState fs{XR_TYPE_FRAME_STATE};
            if (XR_FAILED(xrWaitFrame(session, &wi, &fs))) break;
            const auto tAfterWait = Clock::now();

            XrFrameBeginInfo bi{XR_TYPE_FRAME_BEGIN_INFO};
            if (XR_FAILED(xrBeginFrame(session, &bi))) break;

            std::vector<const XrCompositionLayerBaseHeader*> layers;
            XrCompositionLayerProjection projLayer{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
            std::array<XrCompositionLayerProjectionView, 2> projViews{};
            XrCompositionLayerQuad hudLayer{XR_TYPE_COMPOSITION_LAYER_QUAD};

            if (fs.shouldRender == XR_TRUE) {
                totalRendered++;
                windowFrames++;

                // Locate stereo head views
                XrViewLocateInfo vli{XR_TYPE_VIEW_LOCATE_INFO};
                vli.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                vli.displayTime = fs.predictedDisplayTime;
                vli.space = localSpace;
                XrViewState vstate{XR_TYPE_VIEW_STATE};
                std::array<XrView, 2> views{{{XR_TYPE_VIEW}, {XR_TYPE_VIEW}}};
                uint32_t viewCountOut = 2;
                xrLocateViews(session, &vli, &vstate, 2, &viewCountOut, views.data());

                // Cyclopean head pose in local space (avoid canted per-eye views[0] orientation)
                XrSpaceLocation vloc{XR_TYPE_SPACE_LOCATION};
                const bool vlocOk = (viewSpace != XR_NULL_HANDLE) &&
                    XR_SUCCEEDED(xrLocateSpace(viewSpace, localSpace, fs.predictedDisplayTime, &vloc));
                const XrQuaternionf qHead =
                    (vlocOk && (vloc.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT))
                        ? vloc.pose.orientation
                        : midpointQuat(views[0].pose.orientation, views[1].pose.orientation);
                const std::array<float, 3> headPosLocal =
                    (vlocOk && (vloc.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT))
                        ? std::array<float, 3>{vloc.pose.position.x, vloc.pose.position.y, vloc.pose.position.z}
                        : std::array<float, 3>{
                              (views[0].pose.position.x + views[1].pose.position.x) * 0.5f,
                              (views[0].pose.position.y + views[1].pose.position.y) * 0.5f,
                              (views[0].pose.position.z + views[1].pose.position.z) * 0.5f,
                          };
                std::array<float, 3> headFwdLocal = rotateByQuat(qHead, {0.0f, 0.0f, -1.0f});
                float headYawLocalRad = std::atan2(headFwdLocal[0], -headFwdLocal[2]);

                if (!loggedViewCantDiag && viewCountOut >= 2 &&
                    (vstate.viewStateFlags & XR_VIEW_STATE_ORIENTATION_VALID_BIT) != 0) {
                    loggedViewCantDiag = true;
                    auto wrapDeg = [](float d) {
                        while (d > 180.0f) d -= 360.0f;
                        while (d < -180.0f) d += 360.0f;
                        return d;
                    };
                    float viewYaw = 0.0f, viewPitch = 0.0f;
                    float leftEyeYaw = 0.0f, leftEyePitch = 0.0f;
                    float rightEyeYaw = 0.0f, rightEyePitch = 0.0f;
                    dirToYawPitchDeg(headFwdLocal, viewYaw, viewPitch);
                    dirToYawPitchDeg(rotateByQuat(views[0].pose.orientation, {0.0f, 0.0f, -1.0f}), leftEyeYaw, leftEyePitch);
                    dirToYawPitchDeg(rotateByQuat(views[1].pose.orientation, {0.0f, 0.0f, -1.0f}), rightEyeYaw, rightEyePitch);
                    float leftCant = wrapDeg(leftEyeYaw - viewYaw);
                    float rightCant = wrapDeg(rightEyeYaw - viewYaw);
                    LOGI("ViewCantDiag vlocOk=%d viewYaw=%.2f leftEyeYaw=%.2f rightEyeYaw=%.2f leftCant=%.2f rightCant=%.2f",
                         vlocOk ? 1 : 0, viewYaw, leftEyeYaw, rightEyeYaw, leftCant, rightCant);
                }

                if (recenterRequested_.exchange(false, std::memory_order_relaxed)) {
                    domeYawOffsetRad = headYawLocalRad;
                    hudAnchorYawRad = headYawLocalRad;
                    hudAnchorY = headPosLocal[1] + kHudOffsetY;
                    LOGI("View recentered: yawOffset=%.2f deg", domeYawOffsetRad * 57.29578f);
                }

                // Local -> Dome rotation aligns forward with recentered viewer yaw
                std::array<float, 9> localToDome = rotYMat3(domeYawOffsetRad);
                std::array<float, 9> viewToDome = mulMat3(localToDome, quatToMat3(qHead));
                std::array<float, 3> headDirDome = mulMat3Vec(localToDome, headFwdLocal);
                float headYawDeg = 0.0f, headPitchDeg = 0.0f;
                dirToYawPitchDeg(headDirDome, headYawDeg, headPitchDeg);

                // Sync OpenXR Actions (Eye Gaze + Controllers)
                if (actionSet != XR_NULL_HANDLE) {
                    XrActiveActionSet aas{actionSet, XR_NULL_PATH};
                    XrActionsSyncInfo asi{XR_TYPE_ACTIONS_SYNC_INFO};
                    asi.countActiveActionSets = 1;
                    asi.activeActionSets = &aas;
                    xrSyncActions(session, &asi);
                }

                // Read Eye Gaze directly in localSpace (fallback to uncanted viewSpace * qHead)
                std::array<float, 3> gazeOriginLocal = headPosLocal;
                std::array<float, 3> gazeDirLocal = headFwdLocal;
                std::array<float, 3> gazeDirDome = headDirDome;
                bool eyeTrackedNow = false;
                if (gazeActionBound && gazeSpace != XR_NULL_HANDLE) {
                    XrSpaceLocation glocLocal{XR_TYPE_SPACE_LOCATION};
                    bool gotLocal = XR_SUCCEEDED(xrLocateSpace(gazeSpace, localSpace, fs.predictedDisplayTime, &glocLocal)) &&
                        (glocLocal.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT) != 0 &&
                        (glocLocal.locationFlags & XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT) != 0;
                    if (gotLocal) {
                        eyeTrackedNow = true;
                        gazeDirLocal = rotateByQuat(glocLocal.pose.orientation, {0.0f, 0.0f, -1.0f});
                        if (glocLocal.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) {
                            gazeOriginLocal = {glocLocal.pose.position.x, glocLocal.pose.position.y, glocLocal.pose.position.z};
                        }
                        gazeDirDome = mulMat3Vec(localToDome, gazeDirLocal);
                    } else {
                        XrSpaceLocation glocView{XR_TYPE_SPACE_LOCATION};
                        if (XR_SUCCEEDED(xrLocateSpace(gazeSpace, viewSpace, fs.predictedDisplayTime, &glocView)) &&
                            (glocView.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT) != 0 &&
                            (glocView.locationFlags & XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT) != 0) {
                            eyeTrackedNow = true;
                            std::array<float, 3> gView = rotateByQuat(glocView.pose.orientation, {0.0f, 0.0f, -1.0f});
                            gazeDirLocal = rotateByQuat(qHead, gView);
                            if (glocView.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) {
                                std::array<float, 3> gp = rotateByQuat(qHead, {
                                    glocView.pose.position.x, glocView.pose.position.y, glocView.pose.position.z
                                });
                                gazeOriginLocal = {headPosLocal[0] + gp[0], headPosLocal[1] + gp[1], headPosLocal[2] + gp[2]};
                            }
                            gazeDirDome = mulMat3Vec(localToDome, gazeDirLocal);
                        }
                    }
                    if (eyeTrackedNow && !loggedGazeDiag) {
                        loggedGazeDiag = true;
                        float gyL = 0.0f, gpL = 0.0f;
                        dirToYawPitchDeg(gazeDirLocal, gyL, gpL);
                        float gyV = 0.0f, gpV = 0.0f;
                        XrSpaceLocation glocCmp{XR_TYPE_SPACE_LOCATION};
                        if (XR_SUCCEEDED(xrLocateSpace(gazeSpace, viewSpace, fs.predictedDisplayTime, &glocCmp)) &&
                            (glocCmp.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT)) {
                            auto dCmp = rotateByQuat(qHead, rotateByQuat(glocCmp.pose.orientation, {0.0f, 0.0f, -1.0f}));
                            dirToYawPitchDeg(dCmp, gyV, gpV);
                        }
                        LOGI("GazeSpaceDiag mode=%s gazeLocal=(%.2f,%.2f) viaView=(%.2f,%.2f) originDeltaMm=(%.1f,%.1f,%.1f)",
                             gotLocal ? "LOCAL" : "VIEW_FALLBACK", gyL, gpL, gyV, gpV,
                             (gazeOriginLocal[0] - headPosLocal[0]) * 1000.0f,
                             (gazeOriginLocal[1] - headPosLocal[1]) * 1000.0f,
                             (gazeOriginLocal[2] - headPosLocal[2]) * 1000.0f);
                    }
                }
                float gazeYawDeg = headYawDeg, gazePitchDeg = headPitchDeg;
                dirToYawPitchDeg(gazeDirDome, gazeYawDeg, gazePitchDeg);

                if (!loggedFovEtDiag && eyeTrackedNow && foveationApplied && foveationEyeTrackedActive && pfnGetFoveationEyeTrackedState) {
                    loggedFovEtDiag = true;
                    XrFoveationEyeTrackedStateMETA etState{XR_TYPE_FOVEATION_EYE_TRACKED_STATE_META};
                    XrResult er = pfnGetFoveationEyeTrackedState(session, &etState);
                    LOGI("FoveationEyeTrackedState res=%d valid=%d center0=(%.3f,%.3f) center1=(%.3f,%.3f)",
                         static_cast<int>(er),
                         (etState.flags & XR_FOVEATION_EYE_TRACKED_STATE_VALID_BIT_META) ? 1 : 0,
                         etState.foveationCenter[0].x, etState.foveationCenter[0].y,
                         etState.foveationCenter[1].x, etState.foveationCenter[1].y);
                }

                // Read Controller Buttons & Trigger + OpenXR Native Bare-Hand Interaction / Tracking
                const double frameTimeSec = nowSec(tStart);
                XrPath subHands[2] = {XR_NULL_PATH, XR_NULL_PATH};
                xrStringToPath(instance, "/user/hand/left", &subHands[0]);
                xrStringToPath(instance, "/user/hand/right", &subHands[1]);

                bool trigDown = false;
                bool controllerActiveNow = false;
                bool controllerUsedNow = false;
                int buttonMask = 0;
                float thumbX = 0.0f, thumbY = 0.0f;
                if (controllerBound) {
                    for (int h = 0; h < 2; ++h) {
                        XrActionStateGetInfo tgi{XR_TYPE_ACTION_STATE_GET_INFO};
                        tgi.action = triggerAction;
                        tgi.subactionPath = subHands[h];
                        XrActionStateFloat tf{XR_TYPE_ACTION_STATE_FLOAT};
                        if (XR_SUCCEEDED(xrGetActionStateFloat(session, &tgi, &tf)) && tf.isActive) {
                            controllerActiveNow = true;
                            if (tf.currentState > 0.15f) {
                                controllerUsedNow = true;
                                activePointerHand = h;
                            }
                            if (tf.currentState > 0.72f) {
                                trigDown = true;
                            }
                        }

                        XrActionStateGetInfo sgi{XR_TYPE_ACTION_STATE_GET_INFO};
                        sgi.action = thumbAction;
                        sgi.subactionPath = subHands[h];
                        XrActionStateVector2f sv{XR_TYPE_ACTION_STATE_VECTOR2F};
                        if (XR_SUCCEEDED(xrGetActionStateVector2f(session, &sgi, &sv)) && sv.isActive) {
                            controllerActiveNow = true;
                            if (std::fabs(sv.currentState.x) > 0.20f || std::fabs(sv.currentState.y) > 0.20f) {
                                controllerUsedNow = true;
                            }
                            if (std::fabs(sv.currentState.x) > std::fabs(thumbX)) thumbX = sv.currentState.x;
                            if (std::fabs(sv.currentState.y) > std::fabs(thumbY)) thumbY = sv.currentState.y;
                        }
                    }

                    auto readBtnEdge = [&](XrAction act, bool& prev) -> bool {
                        if (act == XR_NULL_HANDLE) return false;
                        XrActionStateGetInfo bgi{XR_TYPE_ACTION_STATE_GET_INFO};
                        bgi.action = act;
                        XrActionStateBoolean bs{XR_TYPE_ACTION_STATE_BOOLEAN};
                        if (XR_SUCCEEDED(xrGetActionStateBoolean(session, &bgi, &bs)) && bs.isActive) {
                            bool edge = (bs.currentState == XR_TRUE) && !prev;
                            prev = (bs.currentState == XR_TRUE);
                            if (bs.currentState == XR_TRUE) controllerUsedNow = true;
                            return edge;
                        }
                        prev = false;
                        return false;
                    };

                    if (readBtnEdge(aAction, prevA)) buttonMask |= kBtnPlayPause;
                    if (readBtnEdge(bAction, prevB)) buttonMask |= kBtnExit;
                    if (readBtnEdge(menuAction, prevMenu)) buttonMask |= kBtnExit;
                    if (readBtnEdge(xAction, prevX)) buttonMask |= kBtnDebugToggle;
                    if (readBtnEdge(yAction, prevY)) buttonMask |= kBtnHudToggle;
                }
                if (controllerUsedNow) {
                    lastControllerUseSec = frameTimeSec;
                }
                // Hysteresis on analog trigger: engage >0.72, stay held until <0.45
                float maxTrigVal = 0.0f;
                if (controllerBound) {
                    for (int h = 0; h < 2; ++h) {
                        XrActionStateGetInfo tgi{XR_TYPE_ACTION_STATE_GET_INFO};
                        tgi.action = triggerAction;
                        tgi.subactionPath = subHands[h];
                        XrActionStateFloat tf{XR_TYPE_ACTION_STATE_FLOAT};
                        if (XR_SUCCEEDED(xrGetActionStateFloat(session, &tgi, &tf)) && tf.isActive) {
                            maxTrigVal = std::max(maxTrigVal, tf.currentState);
                        }
                    }
                }
                if (prevTrigDown) {
                    trigDown = (maxTrigVal >= 0.45f);
                } else {
                    trigDown = (maxTrigVal > 0.72f);
                }
                const bool trigEdgeDown = trigDown && !prevTrigDown;
                const bool trigEdgeUp = !trigDown && prevTrigDown;
                prevTrigDown = trigDown;

                // Poll XR_EXT_hand_interaction pinch analog value + ready_ext gate (per hand)
                bool handInteractActive = false;
                std::array<bool, 2> extPinchActive = {false, false};
                std::array<float, 2> extPinchVal = {0.0f, 0.0f};
                std::array<bool, 2> extPinchReadyActive = {false, false};
                std::array<bool, 2> extPinchReady = {false, false};
                if (handInteractBound && handPinchAction != XR_NULL_HANDLE) {
                    for (int h = 0; h < 2; ++h) {
                        XrActionStateGetInfo pgi{XR_TYPE_ACTION_STATE_GET_INFO};
                        pgi.action = handPinchAction;
                        pgi.subactionPath = subHands[h];
                        XrActionStateFloat pf{XR_TYPE_ACTION_STATE_FLOAT};
                        if (XR_SUCCEEDED(xrGetActionStateFloat(session, &pgi, &pf)) && pf.isActive) {
                            handInteractActive = true;
                            extPinchActive[h] = true;
                            extPinchVal[h] = pf.currentState;
                            if (pf.currentState > 0.85f) {
                                activePointerHand = h;
                            }
                        }
                        if (handPinchReadyBound && handPinchReadyAction != XR_NULL_HANDLE) {
                            XrActionStateGetInfo rgi{XR_TYPE_ACTION_STATE_GET_INFO};
                            rgi.action = handPinchReadyAction;
                            rgi.subactionPath = subHands[h];
                            XrActionStateBoolean rb{XR_TYPE_ACTION_STATE_BOOLEAN};
                            if (XR_SUCCEEDED(xrGetActionStateBoolean(session, &rgi, &rb)) && rb.isActive) {
                                extPinchReadyActive[h] = true;
                                extPinchReady[h] = (rb.currentState == XR_TRUE);
                            }
                        }
                    }
                }

                // Poll XR_EXT_hand_tracking skeletons independently per hand
                std::array<bool, 2> handSkeletonActive = {false, false};
                std::array<std::array<float, 3>, 2> handPinchMid = {{{0.0f, 0.0f, 0.0f}, {0.0f, 0.0f, 0.0f}}};
                std::array<float, 2> idxDist = {10.0f, 10.0f};
                if (pfnLocateHandJoints) {
                    for (int h = 0; h < 2; ++h) {
                        if (handTrackers[h] == XR_NULL_HANDLE) continue;
                        std::array<XrHandJointLocationEXT, XR_HAND_JOINT_COUNT_EXT> joints{};
                        XrHandJointsLocateInfoEXT hli{XR_TYPE_HAND_JOINTS_LOCATE_INFO_EXT};
                        hli.baseSpace = localSpace;
                        hli.time = fs.predictedDisplayTime;
                        XrHandJointLocationsEXT locs{XR_TYPE_HAND_JOINT_LOCATIONS_EXT};
                        locs.jointCount = XR_HAND_JOINT_COUNT_EXT;
                        locs.jointLocations = joints.data();
                        if (XR_SUCCEEDED(pfnLocateHandJoints(handTrackers[h], &hli, &locs)) && locs.isActive == XR_TRUE) {
                            const auto& thumb = joints[XR_HAND_JOINT_THUMB_TIP_EXT];
                            const auto& idxTip = joints[XR_HAND_JOINT_INDEX_TIP_EXT];
                            if ((thumb.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) &&
                                (idxTip.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT)) {
                                handSkeletonActive[h] = true;
                                activeHandTrackIdx = h;
                                handPinchMid[h] = {
                                    0.5f * (thumb.pose.position.x + idxTip.pose.position.x),
                                    0.5f * (thumb.pose.position.y + idxTip.pose.position.y),
                                    0.5f * (thumb.pose.position.z + idxTip.pose.position.z),
                                };
                                float dx = thumb.pose.position.x - idxTip.pose.position.x;
                                float dy = thumb.pose.position.y - idxTip.pose.position.y;
                                float dz = thumb.pose.position.z - idxTip.pose.position.z;
                                idxDist[h] = std::sqrt(dx * dx + dy * dy + dz * dz);
                            }
                        }
                    }
                }

                const bool anyHandSkeletonActive = handSkeletonActive[0] || handSkeletonActive[1];
                const bool anyHandActiveNow = handInteractActive || anyHandSkeletonActive;
                lastAnyHandActive = anyHandActiveNow;

                // Determine HUD Quad Pose & Ray Hover BEFORE evaluating the pinch state machine
                // so pinch-down can snapshot and lock the exact gazed HUD target.
                bool hudNow = hudVisible_.load(std::memory_order_relaxed);
                if (hudNow && !prevHudVisible) {
                    hudAnchorYawRad = headYawLocalRad;
                    hudAnchorY = headPosLocal[1] + kHudOffsetY;
                }
                prevHudVisible = hudNow;

                XrQuaternionf qQuadYaw{0.0f, -std::sin(hudAnchorYawRad * 0.5f), 0.0f, std::cos(hudAnchorYawRad * 0.5f)};
                {
                    float phi = -hudAnchorYawRad * 0.5f;
                    qQuadYaw = {0.0f, std::sin(phi), 0.0f, std::cos(phi)};
                }
                XrQuaternionf qQuadTilt{std::sin(-0.09f), 0.0f, 0.0f, std::cos(-0.09f)}; // slight upward tilt toward eye
                XrQuaternionf qQuad = mulQuat(qQuadYaw, qQuadTilt);
                XrVector3f quadPos = {
                    headPosLocal[0] + std::sin(hudAnchorYawRad) * kHudDistMeters,
                    hudAnchorY,
                    headPosLocal[2] - std::cos(hudAnchorYawRad) * kHudDistMeters,
                };

                const std::array<float, 3> hudXAxis = rotateByQuat(qQuad, {1.0f, 0.0f, 0.0f});
                bool hoverValid = false;
                float hoverU = 0.5f, hoverV = 0.5f;
                if (hudNow) {
                    const std::array<float, 3>& xAxis = hudXAxis;
                    const std::array<float, 3> yAxis = rotateByQuat(qQuad, {0.0f, 1.0f, 0.0f});
                    const std::array<float, 3> nAxis = rotateByQuat(qQuad, {0.0f, 0.0f, 1.0f});
                    auto intersectHudRay = [&](const std::array<float, 3>& o, const std::array<float, 3>& d, float& outU, float& outV) -> bool {
                        float denom = d[0] * nAxis[0] + d[1] * nAxis[1] + d[2] * nAxis[2];
                        if (std::fabs(denom) <= 1e-4f) return false;
                        float diffX = quadPos.x - o[0];
                        float diffY = quadPos.y - o[1];
                        float diffZ = quadPos.z - o[2];
                        float tHit = (diffX * nAxis[0] + diffY * nAxis[1] + diffZ * nAxis[2]) / denom;
                        if (tHit <= 0.25f || tHit >= 8.0f) return false;
                        float hx = o[0] + tHit * d[0] - quadPos.x;
                        float hy = o[1] + tHit * d[1] - quadPos.y;
                        float hz = o[2] + tHit * d[2] - quadPos.z;
                        float lx = (hx * xAxis[0] + hy * xAxis[1] + hz * xAxis[2]) / (kHudWidthMeters * 0.5f);
                        float ly = (hx * yAxis[0] + hy * yAxis[1] + hz * yAxis[2]) / (kHudHeightMeters * 0.5f);
                        float u = (lx + 1.0f) * 0.5f;
                        float v = (1.0f - ly) * 0.5f;
                        if (u >= 0.0f && u <= 1.0f && v >= 0.0f && v <= 1.0f) {
                            outU = u;
                            outV = v;
                            return true;
                        }
                        return false;
                    };

                    auto tryHandSpaceRay = [&](int hIdx, float& outU, float& outV) -> bool {
                        if (hIdx < 0 || hIdx > 1 || handSpaces[hIdx] == XR_NULL_HANDLE) return false;
                        XrSpaceLocation hloc{XR_TYPE_SPACE_LOCATION};
                        if (XR_SUCCEEDED(xrLocateSpace(handSpaces[hIdx], localSpace, fs.predictedDisplayTime, &hloc)) &&
                            (hloc.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) &&
                            (hloc.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT)) {
                            std::array<float, 3> o = {hloc.pose.position.x, hloc.pose.position.y, hloc.pose.position.z};
                            std::array<float, 3> d = rotateByQuat(hloc.pose.orientation, {0.0f, 0.0f, -1.0f});
                            return intersectHudRay(o, d, outU, outV);
                        }
                        return false;
                    };

                    const bool preferControllerRay =
                        controllerActiveNow &&
                        ((frameTimeSec - lastControllerUseSec) < 4.0) &&
                        !handInteractActive &&
                        !anyHandSkeletonActive;

                    bool rawHit = false;
                    float rawU = 0.5f, rawV = 0.5f;
                    if (preferControllerRay) {
                        rawHit = tryHandSpaceRay(activePointerHand, rawU, rawV);
                        if (!rawHit && eyeTrackedNow) {
                            rawHit = intersectHudRay(gazeOriginLocal, gazeDirLocal, rawU, rawV);
                        }
                    } else {
                        // Native PICO OS 6 / VisionOS Look + Pinch: prioritize eye gaze whenever HUD is open
                        if (eyeTrackedNow) {
                            rawHit = intersectHudRay(gazeOriginLocal, gazeDirLocal, rawU, rawV);
                        }
                        if (!rawHit && handInteractBound) {
                            rawHit = tryHandSpaceRay(activePointerHand, rawU, rawV);
                        }
                        if (!rawHit && anyHandSkeletonActive) {
                            int hIdx = handSkeletonActive[activeHandTrackIdx] ? activeHandTrackIdx : (handSkeletonActive[1] ? 1 : 0);
                            std::array<float, 3> shoulderOrigin = {headPosLocal[0], headPosLocal[1] - 0.20f, headPosLocal[2]};
                            std::array<float, 3> ray = {
                                handPinchMid[hIdx][0] - shoulderOrigin[0],
                                handPinchMid[hIdx][1] - shoulderOrigin[1],
                                handPinchMid[hIdx][2] - shoulderOrigin[2],
                            };
                            float len = std::sqrt(ray[0] * ray[0] + ray[1] * ray[1] + ray[2] * ray[2]);
                            if (len > 0.05f) {
                                ray[0] /= len;
                                ray[1] /= len;
                                ray[2] /= len;
                                rawHit = intersectHudRay(shoulderOrigin, ray, rawU, rawV);
                            }
                        }
                        if (!rawHit && !eyeTrackedNow && controllerActiveNow) {
                            rawHit = tryHandSpaceRay(activePointerHand, rawU, rawV);
                        }
                        if (!rawHit && !eyeTrackedNow) {
                            rawHit = intersectHudRay(headPosLocal, headFwdLocal, rawU, rawV);
                        }
                    }

                    if (rawHit) {
                        const float du = rawU - smoothHoverU;
                        const float dv = rawV - smoothHoverV;
                        if (!hasSmoothHover || (du * du + dv * dv) > (0.25f * 0.25f)) {
                            smoothHoverU = rawU;
                            smoothHoverV = rawV;
                            hasSmoothHover = true;
                        } else {
                            smoothHoverU += 0.38f * du;
                            smoothHoverV += 0.38f * dv;
                        }
                        hoverValid = true;
                        hoverU = smoothHoverU;
                        hoverV = smoothHoverV;
                        lastHoverValidSec = frameTimeSec;
                        graceHoverU = smoothHoverU;
                        graceHoverV = smoothHoverV;
                    } else if ((frameTimeSec - lastHoverValidSec) <= 0.22) {
                        hoverValid = true;
                        hoverU = graceHoverU;
                        hoverV = graceHoverV;
                    } else {
                        hasSmoothHover = false;
                    }
                } else {
                    hasSmoothHover = false;
                }

                // 4-state symmetric-debounce single-owner Pinch State Machine (PICO official XR_EXT_hand_interaction + skeleton dual verification)
                bool anyPinchHeld = false;
                const bool handAllowed = (frameTimeSec - lastControllerUseSec) > 0.6;
                for (int h = 0; h < 2; ++h) {
                    const bool tracked = extPinchActive[h] || handSkeletonActive[h];
                    const bool readyOk = (!extPinchReadyActive[h]) || extPinchReady[h];
                    bool rawEngage = false;
                    if (extPinchActive[h] && handSkeletonActive[h]) {
                        rawEngage = readyOk && (
                            (extPinchVal[h] >= 0.88f && idxDist[h] <= 0.019f) ||
                            (extPinchVal[h] >= 0.80f && idxDist[h] <= 0.014f)
                        );
                    } else if (extPinchActive[h]) {
                        rawEngage = readyOk && (extPinchVal[h] >= 0.90f);
                    } else if (handSkeletonActive[h]) {
                        rawEngage = (idxDist[h] <= 0.014f);
                    }

                    bool rawRelease = false;
                    if (!tracked || (extPinchReadyActive[h] && !extPinchReady[h])) {
                        rawRelease = true;
                    } else if (extPinchActive[h] && handSkeletonActive[h]) {
                        rawRelease = (extPinchVal[h] < 0.72f && idxDist[h] > 0.024f) ||
                                     (extPinchVal[h] < 0.55f) ||
                                     (idxDist[h] > 0.032f);
                    } else if (extPinchActive[h]) {
                        rawRelease = (extPinchVal[h] < 0.68f);
                    } else {
                        rawRelease = (idxDist[h] > 0.028f);
                    }

                    switch (pinchState[h]) {
                        case PinchState::IDLE: {
                            if (handAllowed && activePressHand == -1 && rawEngage) {
                                pinchState[h] = PinchState::DEBOUNCING_DOWN;
                                pinchDownFrames[h] = 1;
                                pinchUpFrames[h] = 0;
                            }
                            break;
                        }
                        case PinchState::DEBOUNCING_DOWN: {
                            if (!handAllowed || activePressHand != -1 || !rawEngage) {
                                pinchState[h] = PinchState::IDLE;
                                pinchDownFrames[h] = 0;
                            } else if (++pinchDownFrames[h] >= 3) {
                                pinchState[h] = PinchState::PRESSED;
                                pinchUpFrames[h] = 0;
                                activePressHand = h;
                                pinchPressStartSec[h] = frameTimeSec;
                                pinchLockedHudVisible[h] = hudNow;
                                pinchLockedHoverValid[h] = hoverValid;
                                pinchLockedHoverU[h] = hoverU;
                                pinchLockedHoverV[h] = hoverV;
                                pinchStartMidLocal[h] = handPinchMid[h];
                                pinchScrubbing[h] = false;
                                activePointerHand = h;
                                activeHandTrackIdx = h;
                                anyPinchHeld = true;
                                if (hudNow && hoverValid) {
                                    buttonMask |= kBtnPointerDown;
                                }
                                LOGI("Pinch press hand=%d ready=%d ext=%.2f idxMm=%.1f hud=%d hover=%d (%.2f,%.2f)",
                                     h, readyOk ? 1 : 0, extPinchVal[h], idxDist[h] * 1000.0f,
                                     hudNow ? 1 : 0, hoverValid ? 1 : 0, hoverU, hoverV);
                            }
                            break;
                        }
                        case PinchState::PRESSED: {
                            if (!tracked) {
                                pinchState[h] = PinchState::IDLE;
                                pinchDownFrames[h] = 0;
                                pinchUpFrames[h] = 0;
                                if (activePressHand == h) activePressHand = -1;
                                if (pinchLockedHudVisible[h] && pinchLockedHoverValid[h] && hudNow) {
                                    buttonMask |= kBtnPointerCancel;
                                }
                                LOGI("Pinch cancel(lost) hand=%d hud=%d", h, hudNow ? 1 : 0);
                            } else {
                                anyPinchHeld = true;
                                if (pinchLockedHudVisible[h] && pinchLockedHoverValid[h] && hudNow) {
                                    float dx = (handPinchMid[h][0] - pinchStartMidLocal[h][0]) * hudXAxis[0] +
                                               (handPinchMid[h][1] - pinchStartMidLocal[h][1]) * hudXAxis[1] +
                                               (handPinchMid[h][2] - pinchStartMidLocal[h][2]) * hudXAxis[2];
                                    if (handSkeletonActive[h] && (pinchScrubbing[h] || std::fabs(dx) > 0.018f)) {
                                        pinchScrubbing[h] = true;
                                        hoverValid = true;
                                        hoverU = std::clamp(pinchLockedHoverU[h] + dx * 1.45f, 0.0f, 1.0f);
                                        hoverV = pinchLockedHoverV[h];
                                    } else {
                                        hoverValid = true;
                                        hoverU = pinchLockedHoverU[h];
                                        hoverV = pinchLockedHoverV[h];
                                    }
                                }
                                if (rawRelease) {
                                    pinchState[h] = PinchState::DEBOUNCING_UP;
                                    pinchUpFrames[h] = 1;
                                }
                            }
                            break;
                        }
                        case PinchState::DEBOUNCING_UP: {
                            if (!tracked) {
                                pinchState[h] = PinchState::IDLE;
                                pinchDownFrames[h] = 0;
                                pinchUpFrames[h] = 0;
                                if (activePressHand == h) activePressHand = -1;
                                if (pinchLockedHudVisible[h] && pinchLockedHoverValid[h] && hudNow) {
                                    buttonMask |= kBtnPointerCancel;
                                }
                                LOGI("Pinch cancel(up_lost) hand=%d", h);
                            } else if (!rawRelease) {
                                pinchState[h] = PinchState::PRESSED;
                                pinchUpFrames[h] = 0;
                                anyPinchHeld = true;
                                if (pinchLockedHudVisible[h] && pinchLockedHoverValid[h] && hudNow) {
                                    hoverValid = true;
                                    hoverU = pinchLockedHoverU[h];
                                    hoverV = pinchLockedHoverV[h];
                                }
                            } else if (++pinchUpFrames[h] >= 2) {
                                const double holdSec = frameTimeSec - pinchPressStartSec[h];
                                pinchState[h] = PinchState::IDLE;
                                pinchDownFrames[h] = 0;
                                pinchUpFrames[h] = 0;
                                if (activePressHand == h) activePressHand = -1;

                                if (pinchLockedHudVisible[h] && pinchLockedHoverValid[h] && hudNow) {
                                    if (!pinchScrubbing[h]) {
                                        hoverValid = true;
                                        hoverU = pinchLockedHoverU[h];
                                        hoverV = pinchLockedHoverV[h];
                                    } else if (handSkeletonActive[h]) {
                                        float dx = (handPinchMid[h][0] - pinchStartMidLocal[h][0]) * hudXAxis[0] +
                                                   (handPinchMid[h][1] - pinchStartMidLocal[h][1]) * hudXAxis[1] +
                                                   (handPinchMid[h][2] - pinchStartMidLocal[h][2]) * hudXAxis[2];
                                        hoverValid = true;
                                        hoverU = std::clamp(pinchLockedHoverU[h] + dx * 1.45f, 0.0f, 1.0f);
                                        hoverV = pinchLockedHoverV[h];
                                    }
                                    buttonMask |= kBtnPointerUp;
                                    LOGI("Pinch up(hud) hand=%d holdMs=%.0f scrub=%d ext=%.2f idxMm=%.1f uv=(%.2f,%.2f)",
                                         h, holdSec * 1000.0, pinchScrubbing[h] ? 1 : 0,
                                         extPinchVal[h], idxDist[h] * 1000.0f, hoverU, hoverV);
                                } else {
                                    if (handAllowed && tracked && holdSec >= 0.04 && holdSec <= 0.55 &&
                                        (frameTimeSec - lastHandClickSec[h]) > 0.35 &&
                                        (frameTimeSec - lastPinchClickSec) > 0.30) {
                                        buttonMask |= kBtnEmptyTap;
                                        lastHandClickSec[h] = frameTimeSec;
                                        lastPinchClickSec = frameTimeSec;
                                        LOGI("Pinch tap(empty) hand=%d holdMs=%.0f ready=%d ext=%.2f idxMm=%.1f hud=%d",
                                             h, holdSec * 1000.0, readyOk ? 1 : 0, extPinchVal[h], idxDist[h] * 1000.0f, hudNow ? 1 : 0);
                                    } else {
                                        LOGI("Pinch ignore(empty) hand=%d holdMs=%.0f tracked=%d",
                                             h, holdSec * 1000.0, tracked ? 1 : 0);
                                    }
                                }
                            } else {
                                anyPinchHeld = true;
                                if (pinchLockedHudVisible[h] && pinchLockedHoverValid[h] && hudNow) {
                                    hoverValid = true;
                                    hoverU = pinchLockedHoverU[h];
                                    hoverV = pinchLockedHoverV[h];
                                }
                            }
                            break;
                        }
                    }
                }

                // Controller trigger press/drag/release state
                if (trigEdgeDown) {
                    trigPressStartSec = frameTimeSec;
                    trigLockedHudVisible = hudNow;
                    trigLockedHoverValid = hoverValid;
                    trigLockedHoverU = hoverU;
                    trigLockedHoverV = hoverV;
                    if (hudNow && hoverValid) {
                        buttonMask |= kBtnPointerDown;
                    }
                }
                if (trigDown) {
                    anyPinchHeld = true;
                    if (trigLockedHudVisible && trigLockedHoverValid && hudNow && !hoverValid) {
                        hoverValid = true;
                        hoverU = trigLockedHoverU;
                        hoverV = trigLockedHoverV;
                    }
                }
                if (trigEdgeUp) {
                    const double trigHold = frameTimeSec - trigPressStartSec;
                    if (trigLockedHudVisible && trigLockedHoverValid && hudNow) {
                        if (!hoverValid) {
                            hoverValid = true;
                            hoverU = trigLockedHoverU;
                            hoverV = trigLockedHoverV;
                        }
                        buttonMask |= kBtnPointerUp;
                    } else if (trigHold <= 0.65) {
                        buttonMask |= kBtnEmptyTap;
                    }
                }

                if (anyPinchHeld) {
                    buttonMask |= kBtnPinchHeld;
                }
                const bool effectiveClick = ((buttonMask & kBtnEmptyTap) != 0);
                lastHoverValidLog = hoverValid;

                // Pull fresh SurfaceTexture matrices, OES updates & active tile states on GL thread
                if (bridge) {
                    bridge->onPrepareFrameAndPullState(
                        gazeYawDeg, gazePitchDeg, headYawDeg, headPitchDeg, eyeTrackedNow,
                        hudNow, hoverValid, hoverU, hoverV, effectiveClick, buttonMask, thumbX, thumbY,
                        lastInstFps, lastGpuMs, activeCsName.c_str(),
                        kInts.data(), kFloats.data(), kMatrices.data());
                }

                double doneGpuMs = gl.pollCompletedGpuTimeMs();
                if (doneGpuMs > 0.0) {
                    lastGpuMs = static_cast<float>(doneGpuMs);
                    gpuSumMs += doneGpuMs;
                    gpuSamples++;
                    sessGpuRing.add(lastGpuMs);
                    winGpuRing.add(lastGpuMs);
                }

                AstvRenderFrameData fd;
                fd.viewToDomeMat = viewToDome;
                fd.gazeDirDome = gazeDirDome;
                fd.headDirDome = headDirDome;
                fd.eyeTracked = eyeTrackedNow ? 1 : 0;
                fd.baseReady = kInts[0];
                fd.eyeSplitMode = (cfg.stereoLayout == 0) ? 0 : ((cfg.stereoLayout <= 2) ? 1 : 2);
                fd.eyeSwap = (cfg.stereoLayout == 2 || cfg.stereoLayout == 4) ? 1 : 0;
                fd.baseHFovRad = cfg.baseHFovRad;
                fd.laplacianMode = cfg.laplacianMode & 0x0F;
                fd.baseEac = ((cfg.laplacianMode & 0x10) != 0) ? 1 : 0;
                fd.residualGainHi = cfg.residualGainHi;
                fd.residualGainMid = cfg.residualGainMid;
                fd.hdrMode = cfg.hdrMode;
                fd.displayGamut = (activeCsName == "REC2020") ? 2 : ((activeCsName == "REC709") ? 0 : 1);
                fd.outputBits = outputBits;
                fd.debugTileGrid = debugTileGrid_.load(std::memory_order_relaxed) ? 1 : 0;
                fd.timeSec = static_cast<float>(nowSec(tStart));
                fd.baseTexelSize = {
                    1.0f / static_cast<float>(std::max(1, cfg.baseWidth)),
                    1.0f / static_cast<float>(std::max(1, cfg.baseHeight))
                };
                fd.tileTexelSize = {
                    1.0f / static_cast<float>(std::max(1, cfg.tileWidth)),
                    1.0f / static_cast<float>(std::max(1, cfg.tileHeight))
                };
                for (int t = 0; t < kTotalOesTextures; ++t) {
                    std::memcpy(fd.texMatrices[t].data(), &kMatrices[t * 16], 16 * sizeof(float));
                }
                for (int s = 0; s < kMaxTileSlots; ++s) {
                    int ib = 4 + s * 4;
                    int fb = 4 + s * 14;
                    fd.tiles[s].valid = kInts[ib];
                    fd.tiles[s].cubeFace = kInts[ib + 1];
                    fd.tiles[s].gridCode = kInts[ib + 2];
                    fd.tiles[s].lonMinRad = kFloats[fb + 0];
                    fd.tiles[s].lonSpanRad = kFloats[fb + 1];
                    fd.tiles[s].latMinRad = kFloats[fb + 2];
                    fd.tiles[s].latSpanRad = kFloats[fb + 3];
                    fd.tiles[s].midLonMinRad = kFloats[fb + 4];
                    fd.tiles[s].midLonSpanRad = kFloats[fb + 5];
                    fd.tiles[s].midLatMinRad = kFloats[fb + 6];
                    fd.tiles[s].midLatSpanRad = kFloats[fb + 7];
                    fd.tiles[s].featherL = kFloats[fb + 8];
                    fd.tiles[s].featherR = kFloats[fb + 9];
                    fd.tiles[s].featherT = kFloats[fb + 10];
                    fd.tiles[s].featherB = kFloats[fb + 11];
                    fd.tiles[s].fadeAlpha = kFloats[fb + 12];
                }

                // Draw stereo eyes into 10-bit GL_RGB10_A2 swapchains in ONE pass!
                gl.beginGpuFrameTimer();
                for (int eye = 0; eye < 2; ++eye) {
                    uint32_t imgIdx = 0;
                    XrSwapchainImageAcquireInfo ai{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
                    xrAcquireSwapchainImage(eyeSwapchains[eye], &ai, &imgIdx);
                    XrSwapchainImageWaitInfo wi2{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
                    wi2.timeout = XR_INFINITE_DURATION;
                    xrWaitSwapchainImage(eyeSwapchains[eye], &wi2);

                    fd.eyeIndex = eye;
                    fd.swapchainTexture = eyeImages[eye][imgIdx].image;
                    fd.width = static_cast<int32_t>(eyeW);
                    fd.height = static_cast<int32_t>(eyeH);
                    fd.tanLeft = std::tan(views[eye].fov.angleLeft);
                    fd.tanRight = std::tan(views[eye].fov.angleRight);
                    fd.tanUp = std::tan(views[eye].fov.angleUp);
                    fd.tanDown = std::tan(views[eye].fov.angleDown);
                    // Update per-eye viewToDome matrix cleanly (shares head orientation)
                    fd.viewToDomeMat = mulMat3(localToDome, quatToMat3(views[eye].pose.orientation));
                    gl.renderEye(fd);

                    XrSwapchainImageReleaseInfo ri{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
                    xrReleaseSwapchainImage(eyeSwapchains[eye], &ri);

                    projViews[eye] = {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW};
                    projViews[eye].pose = views[eye].pose;
                    projViews[eye].fov = views[eye].fov;
                    projViews[eye].subImage.swapchain = eyeSwapchains[eye];
                    projViews[eye].subImage.imageRect = {{0, 0}, {static_cast<int32_t>(eyeW), static_cast<int32_t>(eyeH)}};
                }
                gl.endGpuFrameTimer();

                projLayer.space = localSpace;
                projLayer.viewCount = 2;
                projLayer.views = projViews.data();
                layers.push_back(reinterpret_cast<const XrCompositionLayerBaseHeader*>(&projLayer));

                // Optional HUD Quad Compositor Layer (zero GPU shader cost when hidden!)
                if (hudVisible_.load(std::memory_order_relaxed) && hudSwapchain != XR_NULL_HANDLE && bridge) {
                    if (bridge->onPullHudBitmapIfDirty(hudRgbaBuf.data(), static_cast<int>(hudRgbaBuf.size()))) {
                        uint32_t hIdx = 0;
                        XrSwapchainImageAcquireInfo hai{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
                        if (XR_SUCCEEDED(xrAcquireSwapchainImage(hudSwapchain, &hai, &hIdx))) {
                            XrSwapchainImageWaitInfo hwi{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
                            hwi.timeout = XR_INFINITE_DURATION;
                            xrWaitSwapchainImage(hudSwapchain, &hwi);
                            gl.uploadHudBitmap(hudImages[hIdx].image, kHudWidth, kHudHeight, hudRgbaBuf.data(), hudRgbaBuf.size());
                            XrSwapchainImageReleaseInfo hri{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
                            xrReleaseSwapchainImage(hudSwapchain, &hri);
                            latestHudImgIdx = hIdx;
                            hudHasValidImage = true;
                        }
                    }
                    if (hudHasValidImage) {
                        hudLayer.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
                        hudLayer.space = localSpace;
                        hudLayer.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
                        hudLayer.subImage.swapchain = hudSwapchain;
                        hudLayer.subImage.imageRect = {{0, 0}, {kHudWidth, kHudHeight}};
                        hudLayer.subImage.imageArrayIndex = 0;
                        hudLayer.pose.orientation = qQuad;
                        hudLayer.pose.position = quadPos;
                        hudLayer.size = {kHudWidthMeters, kHudHeightMeters};
                        layers.push_back(reinterpret_cast<const XrCompositionLayerBaseHeader*>(&hudLayer));
                    }
                }
            }

            XrFrameEndInfo ei{XR_TYPE_FRAME_END_INFO};
            ei.displayTime = fs.predictedDisplayTime;
            ei.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
            ei.layerCount = static_cast<uint32_t>(layers.size());
            ei.layers = layers.empty() ? nullptr : layers.data();
            if (XR_FAILED(xrEndFrame(session, &ei))) break;
            const auto tAfterEnd = Clock::now();

            if (fs.shouldRender == XR_TRUE) {
                float genMs = std::chrono::duration<float, std::milli>(tAfterEnd - tAfterWait).count();
                if (genMs >= 0.0f && genMs < 500.0f) {
                    sessGenRing.add(genMs);
                    winGenRing.add(genMs);
                }
                if (hasPrevEndFrame) {
                    float intMs = std::chrono::duration<float, std::milli>(tAfterEnd - prevEndFrameTime).count();
                    if (intMs >= 0.0f && intMs < 500.0f) {
                        sessIntRing.add(intMs);
                        winIntRing.add(intMs);
                    }
                }
                prevEndFrameTime = tAfterEnd;
                hasPrevEndFrame = true;
            }

            double sincePacingLog = std::chrono::duration<double>(tAfterEnd - lastPacingLogTime).count();
            if (sincePacingLog >= 5.0 && winGenRing.count > 0) {
                LOGP("ASTV_XR_GEN_TICK n=%zu intP50=%.2f intP95=%.2f intP99=%.2f intMax=%.2f genP50=%.2f genP95=%.2f genP99=%.2f genMax=%.2f gpuN=%zu gpuP50=%.2f gpuP95=%.2f gpuP99=%.2f gpuMax=%.2f",
                     winGenRing.count,
                     winIntRing.percentile(50.0f), winIntRing.percentile(95.0f),
                     winIntRing.percentile(99.0f), winIntRing.maxVal,
                     winGenRing.percentile(50.0f), winGenRing.percentile(95.0f),
                     winGenRing.percentile(99.0f), winGenRing.maxVal,
                     winGpuRing.count,
                     winGpuRing.percentile(50.0f), winGpuRing.percentile(95.0f),
                     winGpuRing.percentile(99.0f), winGpuRing.maxVal);
                winIntRing.reset();
                winGenRing.reset();
                winGpuRing.reset();
                lastPacingLogTime = tAfterEnd;
            }

            double sinceLog = std::chrono::duration<double>(Clock::now() - lastLogTime).count();
            if (sinceLog >= 1.0) {
                lastInstFps = static_cast<float>(windowFrames / sinceLog);
                int activeTileCnt = 0;
                for (int s = 0; s < kMaxTileSlots; ++s) {
                    if (kInts[4 + s * 4] != 0) activeTileCnt++;
                }
                LOGI("ASTV_XR fps=%.1f gpuMs=%.2f cs=%s bits=%.0f eyeTracked=%d hand=%d hover=%d activeTiles=%d layers=%zu dbg=%d",
                     lastInstFps, lastGpuMs, activeCsName.c_str(), outputBits,
                     kInts[2], lastAnyHandActive ? 1 : 0, lastHoverValidLog ? 1 : 0, activeTileCnt, layers.size(), debugTileGrid_.load() ? 1 : 0);
                windowFrames = 0;
                lastLogTime = Clock::now();
            }
        }

        if (errorMsg.empty()) overallOk = true;
        if (renderStartTime != Clock::time_point{}) {
            double dur = std::chrono::duration<double>(Clock::now() - renderStartTime).count();
            if (dur > 0.05) finalAvgFps = static_cast<float>(totalRendered / dur);
        }
        if (gpuSamples > 0) finalAvgGpuMs = static_cast<float>(gpuSumMs / static_cast<double>(gpuSamples));
        if (sessGenRing.count > 0) {
            LOGP("ASTV_XR_GEN_SUMMARY n=%zu intP50=%.2f intP95=%.2f intP99=%.2f intMax=%.2f genP50=%.2f genP95=%.2f genP99=%.2f genMax=%.2f gpuN=%zu gpuP50=%.2f gpuP95=%.2f gpuP99=%.2f gpuMax=%.2f",
                 sessGenRing.count,
                 sessIntRing.percentile(50.0f), sessIntRing.percentile(95.0f),
                 sessIntRing.percentile(99.0f), sessIntRing.maxVal,
                 sessGenRing.percentile(50.0f), sessGenRing.percentile(95.0f),
                 sessGenRing.percentile(99.0f), sessGenRing.maxVal,
                 sessGpuRing.count,
                 sessGpuRing.percentile(50.0f), sessGpuRing.percentile(95.0f),
                 sessGpuRing.percentile(99.0f), sessGpuRing.maxVal);
        }
    }

cleanup:
    if (sessionRunning && session != XR_NULL_HANDLE) {
        xrEndSession(session);
        sessionRunning = false;
    }
    if (hudSwapchain != XR_NULL_HANDLE) xrDestroySwapchain(hudSwapchain);
    for (int e = 0; e < 2; ++e) {
        if (eyeSwapchains[e] != XR_NULL_HANDLE) xrDestroySwapchain(eyeSwapchains[e]);
        if (handSpaces[e] != XR_NULL_HANDLE) xrDestroySpace(handSpaces[e]);
        if (handTrackers[e] != XR_NULL_HANDLE && pfnDestroyHandTracker) {
            pfnDestroyHandTracker(handTrackers[e]);
            handTrackers[e] = XR_NULL_HANDLE;
        }
    }
    if (foveationProfile != XR_NULL_HANDLE && pfnDestroyFoveationProfile) {
        pfnDestroyFoveationProfile(foveationProfile);
        foveationProfile = XR_NULL_HANDLE;
    }
    if (gazeSpace != XR_NULL_HANDLE) xrDestroySpace(gazeSpace);
    if (gazeAction != XR_NULL_HANDLE) xrDestroyAction(gazeAction);
    if (aimAction != XR_NULL_HANDLE) xrDestroyAction(aimAction);
    if (triggerAction != XR_NULL_HANDLE) xrDestroyAction(triggerAction);
    if (handPinchAction != XR_NULL_HANDLE) xrDestroyAction(handPinchAction);
    if (handPinchReadyAction != XR_NULL_HANDLE) xrDestroyAction(handPinchReadyAction);
    if (aAction != XR_NULL_HANDLE) xrDestroyAction(aAction);
    if (bAction != XR_NULL_HANDLE) xrDestroyAction(bAction);
    if (xAction != XR_NULL_HANDLE) xrDestroyAction(xAction);
    if (yAction != XR_NULL_HANDLE) xrDestroyAction(yAction);
    if (menuAction != XR_NULL_HANDLE) xrDestroyAction(menuAction);
    if (thumbAction != XR_NULL_HANDLE) xrDestroyAction(thumbAction);
    if (actionSet != XR_NULL_HANDLE) xrDestroyActionSet(actionSet);
    if (viewSpace != XR_NULL_HANDLE) xrDestroySpace(viewSpace);
    if (localSpace != XR_NULL_HANDLE) xrDestroySpace(localSpace);
    if (session != XR_NULL_HANDLE) xrDestroySession(session);
    if (instance != XR_NULL_HANDLE) xrDestroyInstance(instance);
    gl.shutdown();

    if (bridge) {
        bridge->onSessionFinished(overallOk, errorMsg, finalAvgFps, finalAvgGpuMs, stopReason_);
    }
}

} // namespace astra::xrplayer
