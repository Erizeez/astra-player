#pragma once

#include <EGL/egl.h>
#include <GLES3/gl32.h>
#include <array>
#include <cstdint>
#include <string>
#include <unordered_map>
#include <vector>

namespace astra::xrplayer {

static constexpr int kMaxTileSlots = 6;
static constexpr int kTotalOesTextures = 7; // 0 = Base, 1..6 = Active Tiles

struct AstvTileGpuState {
    int32_t valid = 0;
    int32_t cubeFace = -1;
    int32_t gridCode = 0;
    float lonMinRad = 0.0f;
    float lonSpanRad = 0.5f;
    float latMinRad = 0.0f;
    float latSpanRad = 0.5f;
    float midLonMinRad = 0.0f;
    float midLonSpanRad = 0.5f;
    float midLatMinRad = 0.0f;
    float midLatSpanRad = 0.5f;
    float featherL = 0.0f;
    float featherR = 0.0f;
    float featherT = 0.0f;
    float featherB = 0.0f;
    float fadeAlpha = 0.0f;
};

struct AstvRenderFrameData {
    int eyeIndex = 0;
    uint32_t swapchainTexture = 0;
    int32_t width = 0;
    int32_t height = 0;
    float tanLeft = -1.0f;
    float tanRight = 1.0f;
    float tanUp = 1.0f;
    float tanDown = -1.0f;
    // Column-major 3x3 view->dome matrix (incorporates head pose + user yaw recenter)
    std::array<float, 9> viewToDomeMat = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    // Normalized gaze & head directions in DOME space
    std::array<float, 3> gazeDirDome = {0.0f, 0.0f, -1.0f};
    std::array<float, 3> headDirDome = {0.0f, 0.0f, -1.0f};
    int32_t eyeTracked = 0;

    int32_t baseReady = 0;
    int32_t eyeSplitMode = 1; // 0=Mono, 1=SBS, 2=TB
    int32_t eyeSwap = 0;
    float baseHFovRad = 6.2831853f;
    int32_t laplacianMode = 0;   // 0=RGB, 1=v1, 2=v2(sqrt), 3=v3(abs luma)
    float residualGainHi = 0.65f;
    float residualGainMid = 0.24f;
    int32_t hdrMode = 0;         // 0=SDR, 3=HLG->wide gamut, 4=PQ->wide gamut
    int32_t displayGamut = 1;    // 0=Rec.709, 1=Display-P3, 2=BT.2020
    int32_t baseEac = 0;         // 0=ERP, 1=EAC 3x2
    float outputBits = 10.0f;
    int32_t debugTileGrid = 0;
    float timeSec = 0.0f;

    std::array<float, 2> baseTexelSize = {1.0f / 4096.0f, 1.0f / 1024.0f};
    std::array<float, 2> tileTexelSize = {1.0f / 1280.0f, 1.0f / 1280.0f};
    std::array<std::array<float, 16>, kTotalOesTextures> texMatrices{};
    std::array<AstvTileGpuState, kMaxTileSlots> tiles{};
};

struct ShaderProgramVariant {
    GLuint id = 0;
    GLint uFovTanLoc = -1;
    GLint uViewToDomeMatLoc = -1;
    GLint uGazeDirDomeLoc = -1;
    GLint uHeadDirDomeLoc = -1;
    GLint uFoveaCosLoc = -1;
    GLint uBaseReadyLoc = -1;
    GLint uEyeIndexLoc = -1;
    GLint uEyeSwapLoc = -1;
    GLint uBaseHFovRadLoc = -1;
    GLint uResidualGainsLoc = -1;
    GLint uOutputBitsLoc = -1;
    GLint uBaseTexelSizeLoc = -1;
    GLint uTileTexelSizeLoc = -1;
    GLint uTexAffinesLoc = -1;
    GLint uTileValidLoc = -1;
    GLint uTileCubeFaceLoc = -1;
    GLint uTileBasisULoc = -1;
    GLint uTileBasisVLoc = -1;
    GLint uTileBasisNLoc = -1;
    GLint uTileBoundsLoc = -1;
    GLint uTileMidBoundsLoc = -1;
    GLint uTileHiTanBoxLoc = -1;
    GLint uTileMidTanBoxLoc = -1;
    GLint uTileFeathersLoc = -1;
    GLint uTileFadeAlphaLoc = -1;
};

class AstvGlRenderer {
public:
    AstvGlRenderer() = default;
    ~AstvGlRenderer();

    AstvGlRenderer(const AstvGlRenderer&) = delete;
    AstvGlRenderer& operator=(const AstvGlRenderer&) = delete;

    bool init(std::string& errorOut);
    void shutdown();

    EGLDisplay eglDisplay() const { return display_; }
    EGLConfig eglConfig() const { return config_; }
    EGLContext eglContext() const { return context_; }
    const std::array<GLuint, kTotalOesTextures>& oesTextures() const { return oesTextures_; }

    void beginGpuFrameTimer();
    void endGpuFrameTimer();
    double pollCompletedGpuTimeMs();

    bool renderEye(const AstvRenderFrameData& data);
    bool uploadHudBitmap(uint32_t hudSwapchainTex, int32_t width, int32_t height, const uint8_t* rgbaBytes, size_t byteLen);

private:
    bool initEgl(std::string& errorOut);
    const ShaderProgramVariant* getOrBuildProgram(
        int lapMode, int hdrMode, int splitMode, bool debugGrid, bool hasEac, int displayGamut, bool baseEac, std::string& errorOut);
    void initOesTextures();
    void initTimerQueries();
    GLuint getOrCreateFbo(uint32_t textureId);

    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface pbuffer_ = EGL_NO_SURFACE;

    std::unordered_map<uint32_t, ShaderProgramVariant> programs_;
    GLuint vao_ = 0;
    std::array<GLuint, kTotalOesTextures> oesTextures_{};
    std::unordered_map<uint32_t, GLuint> fboCache_;

    // Timer queries
    using PfnGenQueriesEXT = void (*)(GLsizei, GLuint*);
    using PfnDeleteQueriesEXT = void (*)(GLsizei, const GLuint*);
    using PfnBeginQueryEXT = void (*)(GLenum, GLuint);
    using PfnEndQueryEXT = void (*)(GLenum);
    using PfnGetQueryObjectivEXT = void (*)(GLuint, GLenum, GLint*);
    using PfnGetQueryObjectui64vEXT = void (*)(GLuint, GLenum, GLuint64*);

    bool hasTimerQuery_ = false;
    PfnGenQueriesEXT pfnGenQueriesEXT_ = nullptr;
    PfnDeleteQueriesEXT pfnDeleteQueriesEXT_ = nullptr;
    PfnBeginQueryEXT pfnBeginQueryEXT_ = nullptr;
    PfnEndQueryEXT pfnEndQueryEXT_ = nullptr;
    PfnGetQueryObjectivEXT pfnGetQueryObjectivEXT_ = nullptr;
    PfnGetQueryObjectui64vEXT pfnGetQueryObjectui64vEXT_ = nullptr;

    static constexpr int kTimerRingSize = 4;
    std::array<GLuint, kTimerRingSize> timerQueries_{};
    std::array<bool, kTimerRingSize> timerInFlight_{};
    std::array<int, kTimerRingSize> timerAge_{};
    int timerCursor_ = 0;
    bool timerActiveThisFrame_ = false;
    std::vector<uint8_t> hudFlipBuf_;
};

} // namespace astra::xrplayer
