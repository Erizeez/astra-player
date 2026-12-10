#pragma once

#include <jni.h>
#include <array>
#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>

namespace astra::xrplayer {

struct XrSessionConfig {
    int stereoLayout = 1;       // 0=Mono, 1=SBS_LR, 2=SBS_RL, 3=TB_LR, 4=TB_RL
    float baseHFovRad = 6.2831853f;
    int baseWidth = 4096;
    int baseHeight = 1024;
    int tileWidth = 1280;
    int tileHeight = 1280;
    int laplacianMode = 0;      // 0=RGB, 1=v1, 2=v2, 3=v3
    float residualGainHi = 0.65f;
    float residualGainMid = 0.24f;
    int hdrMode = 0;            // 0=SDR, 3=HLG, 4=PQ
    bool debugTileGrid = false;
    bool showHudOnStart = false;
    float targetHz = 90.0f;
    std::string colorSpacePref = "P3";
    int autoExitSec = 0;
};

class XrPlayerHostBridge {
public:
    virtual ~XrPlayerHostBridge() = default;
    virtual void onOesTexturesCreated(const int32_t* texIds, int count) = 0;
    virtual bool onPrepareFrameAndPullState(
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
        float* outTexMatrices) = 0;
    virtual bool onPullHudBitmapIfDirty(uint8_t* dstRgba, int maxBytes) = 0;
    virtual void onSessionFinished(bool ok, const std::string& errorMsg, float avgFps, float avgGpuMs, const std::string& exitReason) = 0;
};

class AstvXrSession {
public:
    static constexpr int kHudWidth = 1280;
    static constexpr int kHudHeight = 344;

    AstvXrSession() = default;
    ~AstvXrSession() = default;

    AstvXrSession(const AstvXrSession&) = delete;
    AstvXrSession& operator=(const AstvXrSession&) = delete;

    void requestStop(const char* reason);
    void setDebugTileGrid(bool enabled);
    void setHudVisible(bool visible);
    void setRequestedColorSpace(const std::string& csName);
    void recenterView();

    void run(JavaVM* vm, jobject activityGlobalRef, const XrSessionConfig& cfg, XrPlayerHostBridge* bridge);

private:
    std::atomic<bool> stopRequested_{false};
    std::atomic<bool> debugTileGrid_{false};
    std::atomic<bool> hudVisible_{false};
    std::atomic<bool> recenterRequested_{false};
    std::atomic<bool> colorSpaceDirty_{false};
    std::mutex csMutex_;
    std::string requestedColorSpace_ = "P3";
    std::string stopReason_ = "user_exit";
};

} // namespace astra::xrplayer
