#include "astv_gl_renderer.h"

#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <unordered_set>

#define LOG_TAG "AstvXrGL"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace astra::xrplayer {

namespace {

constexpr GLenum kTimeElapsedExt = 0x88BF;
constexpr GLenum kGpuDisjointExt = 0x8FBB;
constexpr GLenum kQueryResultAvailable = 0x8867;
constexpr GLenum kQueryResult = 0x8866;
constexpr GLenum kTextureExternalOes = 0x8D65;

const char* kVertexShaderSrc = R"(#version 320 es
uniform vec4 uFovTan;
uniform mat3 uViewToDomeMat;
out vec3 vRayDome;
out vec2 vUv;
void main() {
    float x = -1.0 + float((gl_VertexID & 1) << 2);
    float y = -1.0 + float((gl_VertexID & 2) << 1);
    gl_Position = vec4(x, y, 0.0, 1.0);
    vUv = vec2((x + 1.0) * 0.5, (y + 1.0) * 0.5);
    vec3 rayView = vec3(
        mix(uFovTan.x, uFovTan.y, vUv.x),
        mix(uFovTan.w, uFovTan.z, vUv.y),
        -1.0
    );
    vRayDome = uViewToDomeMat * rayView;
}
)";

// Body injected after #version + #extension + SPEC_* compile-time specialization defines
const char* kFragmentShaderBody = R"(
precision highp float;

in vec3 vRayDome;
in vec2 vUv;
out vec4 fragColor;

uniform int uEyeIndex;
uniform vec3 uGazeDirDome;
uniform vec3 uHeadDirDome;
uniform vec4 uFoveaCos;          // eyeOuterCos, eyeInnerCos, midOuterCos, midInnerCos

uniform int uBaseReady;
uniform int uEyeSwap;
uniform float uBaseHFovRad;
uniform vec2 uResidualGains;      // x=Hi, y=Mid
uniform float uOutputBits;

uniform vec2 uBaseTexelSize;
uniform vec2 uTileTexelSize;
uniform vec4 uTexAffines[14];    // 2 rows x 7 textures: row0=(m0,m4,m12,0), row1=(m1,m5,m13,0)

uniform int uTileValid[6];
uniform int uTileCubeFace[6];
uniform vec3 uTileBasisU[6];
uniform vec3 uTileBasisV[6];
uniform vec3 uTileBasisN[6];
uniform vec4 uTileBounds[6];      // lonMinRad, lonSpanRad, latMinRad, latSpanRad
uniform vec4 uTileMidBounds[6];   // midLonMinRad, midLonSpanRad, midLatMinRad, midLatSpanRad
uniform vec4 uTileHiTanBox[6];    // tanMinU, tanMaxU, tanMinV, tanMaxV
uniform vec4 uTileMidTanBox[6];   // tanMinU, tanMaxU, tanMinV, tanMaxV
uniform vec4 uTileFeathers[6];    // L, R, T, B normalized [0..0.45]
uniform float uTileFadeAlpha[6];

uniform samplerExternalOES uBaseTex;
uniform samplerExternalOES uTileTex0;
uniform samplerExternalOES uTileTex1;
uniform samplerExternalOES uTileTex2;
uniform samplerExternalOES uTileTex3;
uniform samplerExternalOES uTileTex4;
uniform samplerExternalOES uTileTex5;

const float PI = 3.14159265359;
const float TWO_PI = 6.28318530718;

// Fast minimax atan(t) on |t| <= ~1.05 (< 0.00001 rad error, avoids SFU stalls)
float fastAtanUnit(float t) {
    float x = clamp(t, -1.06, 1.06);
    float x2 = x * x;
    return x * (0.9998660 + x2 * (-0.3302995 + x2 * (0.1801410 + x2 * (-0.0851330 + x2 * 0.0208351))));
}

float fastAtan(float t) {
    float at = abs(t);
    if (at <= 1.0) return fastAtanUnit(t);
    float res = 1.57079632 - fastAtanUnit(1.0 / at);
    return (t < 0.0) ? -res : res;
}

float fastAtan2(float y, float x) {
    float ax = abs(x);
    float ay = abs(y);
    float mx = max(ax, ay);
    float mn = min(ax, ay);
    float a = fastAtanUnit(mn / max(mx, 1e-6));
    float r = (ay > ax) ? (1.57079632 - a) : a;
    if (x < 0.0) r = 3.14159265 - r;
    return (y < 0.0) ? -r : r;
}

// Abramowitz & Stegun 4.4.45 fast asin (< 2e-5 rad error, 1 sqrt vs SFU asin)
float fastAsin(float y) {
    float a = min(abs(y), 1.0);
    float p = 1.5707288 + a * (-0.2121144 + a * (0.0742610 - 0.0187293 * a));
    float res = 1.57079632 - sqrt(max(1.0 - a, 0.0)) * p;
    return (y < 0.0) ? -res : res;
}

mediump vec3 sampleTileOes(int idx, highp vec2 tc) {
    if (idx == 0) return texture(uTileTex0, tc).rgb;
    if (idx == 1) return texture(uTileTex1, tc).rgb;
    if (idx == 2) return texture(uTileTex2, tc).rgb;
    if (idx == 3) return texture(uTileTex3, tc).rgb;
    if (idx == 4) return texture(uTileTex4, tc).rgb;
    return texture(uTileTex5, tc).rgb;
}

mediump vec3 compensatePicoVideoColor(mediump vec3 c) {
    mediump float y = dot(c, vec3(0.212600, 0.715200, 0.072200));
    mediump float mx = max(c.r, max(c.g, c.b));
    mediump float mn = min(c.r, min(c.g, c.b));
    mediump float sat = (mx > 0.001) ? ((mx - mn) / mx) : 0.0;
    mediump float shadowGate = smoothstep(0.04, 0.20, y);
#if SPEC_DISPLAY_GAMUT == 1
    mediump float boost = mix(1.0, mix(1.08, 1.03, sat), shadowGate);
#elif SPEC_DISPLAY_GAMUT == 2
    mediump float boost = mix(1.0, mix(1.04, 1.00, sat), shadowGate);
#else
    mediump float boost = mix(1.0, mix(1.24, 1.14, sat), shadowGate);
#endif
    return clamp(mix(vec3(y), c, boost), 0.0, 1.0);
}

mediump float ignDither(highp vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

#if SPEC_HDR_MODE == 4
mediump vec3 pqToLinearApprox(mediump vec3 n) {
    const float m1 = 0.1593017578125;
    const float m2 = 78.84375;
    const float c1 = 0.8359375;
    const float c2 = 18.8515625;
    const float c3 = 18.6875;
    vec3 p = pow(clamp(vec3(n), 0.0, 1.0), vec3(1.0 / m2));
    vec3 num = max(p - vec3(c1), vec3(0.0));
    vec3 den = max(vec3(c2) - c3 * p, vec3(1e-5));
    return mediump vec3(pow(num / den, vec3(1.0 / m1)));
}
#endif

mediump vec3 hlgInverseOetfFast(mediump vec3 e) {
    mediump vec3 c = clamp(e, 0.0, 1.0);
    mediump vec3 lo = (c * c) * 0.3333333;
    mediump vec3 t = (c - 0.5) * 2.0;
    mediump vec3 hi = ((((0.678726 * t - 0.358105) * t + 0.455881) * t + 0.140165) * t) + 0.083333;
    return mix(lo, hi, step(vec3(0.5), c));
}

mediump vec3 bt2020ToRec709Linear(mediump vec3 c) {
    return max(vec3(
         1.6604910 * c.r - 0.5876411 * c.g - 0.0728499 * c.b,
        -0.1245505 * c.r + 1.1328999 * c.g - 0.0083494 * c.b,
        -0.0181508 * c.r - 0.1005789 * c.g + 1.1187297 * c.b
    ), vec3(0.0));
}

mediump vec3 bt2020ToDisplayP3Linear(mediump vec3 c) {
    return max(vec3(
         1.3435783 * c.r - 0.2821797 * c.g - 0.0613986 * c.b,
        -0.0652975 * c.r + 1.0757879 * c.g - 0.0104905 * c.b,
         0.0028218 * c.r - 0.0195985 * c.g + 1.0167767 * c.b
    ), vec3(0.0));
}

mediump vec3 bt2020ToTargetGamutLinear(mediump vec3 c) {
#if SPEC_DISPLAY_GAMUT == 1
    return bt2020ToDisplayP3Linear(c);
#elif SPEC_DISPLAY_GAMUT == 2
    return max(c, vec3(0.0));
#else
    return bt2020ToRec709Linear(c);
#endif
}

mediump vec3 srgbToLinearFast(mediump vec3 s) {
    mediump vec3 c = clamp(s, 0.0, 1.0);
    mediump vec3 lo = c * 0.07739938;
    mediump vec3 hi = c * (c * (c * 0.305306011 + 0.682171111) + 0.012522878);
    return mix(lo, hi, step(vec3(0.04045), c));
}

mediump vec3 finalizePicoOutputColor(mediump vec3 c, float outputBits, highp vec2 fragCoord) {
    mediump vec3 res = c;
#if SPEC_HDR_MODE == 0
    res = compensatePicoVideoColor(c);
#elif SPEC_HDR_MODE == 3
    mediump vec3 scene2020 = hlgInverseOetfFast(c);
    mediump float ys = max(dot(scene2020, vec3(0.2627, 0.6780, 0.0593)), 1e-4);
    mediump float q = sqrt(sqrt(ys));
    mediump float ootf = q * (1.259507 - 0.259507 * q);
    mediump vec3 disp2020 = scene2020 * ootf;
    mediump vec3 linTarget = bt2020ToTargetGamutLinear(disp2020);
    mediump vec3 x = linTarget * 4.35;
    mediump float mx = max(x.r, max(x.g, x.b));
    if (mx > 0.76) {
        mediump float t = mx - 0.76;
        mediump float comp = 0.76 + (0.24 * t) / (0.24 + t * 0.90);
        x *= (comp / mx);
        mediump float desat = clamp((mx - 1.35) * 0.10, 0.0, 0.22);
        x = mix(x, vec3(comp), desat);
    }
    mediump vec3 sv = sqrt(clamp(x, 0.0, 1.0));
    mediump vec3 srgb = clamp(sv * (1.126615 - 0.126615 * sv), 0.0, 1.0);
    res = compensatePicoVideoColor(srgb);
#else
    vec3 lin = vec3(bt2020ToTargetGamutLinear(pqToLinearApprox(c))) * 18.0;
    vec3 mapped = lin / (vec3(1.0) + lin * 0.85);
    mediump vec3 srgb = mediump vec3(pow(clamp(mapped, 0.0, 1.0), vec3(1.0 / 2.2)));
    res = compensatePicoVideoColor(srgb);
#endif
    mediump float denom = (outputBits >= 9.5) ? 1023.0 : 255.0;
    mediump float d = (ignDither(fragCoord) - 0.5) / denom;
    res = clamp(res + vec3(d), 0.0, 1.0);
    // Return linear light so GL_SRGB8_ALPHA8 ROP hardware and PxrCompositor perform exact 1.0x gamma
    return srgbToLinearFast(res);
}

mediump vec3 rgbToYCbCrAuto(mediump vec3 c) {
#if SPEC_HDR_MODE > 0
    mediump float y  =  0.262700 * c.r + 0.678000 * c.g + 0.059300 * c.b;
    mediump float cb = -0.139630 * c.r - 0.360370 * c.g + 0.500000 * c.b;
    mediump float cr =  0.500000 * c.r - 0.459786 * c.g - 0.040214 * c.b;
    return vec3(y, cb, cr);
#else
    mediump float y  =  0.212600 * c.r + 0.715200 * c.g + 0.072200 * c.b;
    mediump float cb = -0.114572 * c.r - 0.385428 * c.g + 0.500000 * c.b;
    mediump float cr =  0.500000 * c.r - 0.454153 * c.g - 0.045847 * c.b;
    return vec3(y, cb, cr);
#endif
}

#if SPEC_LAP_MODE == 1 || SPEC_LAP_MODE == 2
mediump float decodeResidual(mediump float encVal, mediump float param) {
#if SPEC_LAP_MODE == 2
    return encVal * abs(encVal) * param;
#else
    return encVal / param;
#endif
}
#endif

highp vec2 toPackedEyeUv(highp float uEyeVal, highp float vEyeVal, int effEye, vec2 texelSize, int texIdx) {
#if SPEC_SPLIT_MODE == 1
    float minU = (effEye == 0) ? 0.0 : 0.5;
    float maxU = minU + 0.5;
    float minV = 0.0, maxV = 1.0;
#elif SPEC_SPLIT_MODE == 2
    float minU = 0.0, maxU = 1.0;
    float minV = (effEye == 0) ? 0.0 : 0.5;
    float maxV = minV + 0.5;
#else
    float minU = 0.0, maxU = 1.0, minV = 0.0, maxV = 1.0;
#endif
    float rawU = minU + uEyeVal * (maxU - minU);
    float rawV = minV + vEyeVal * (maxV - minV);
    float insetX = texelSize.x * 1.5;
    float insetY = texelSize.y * 1.5;
    vec3 safeUv1 = vec3(
        clamp(rawU, minU + insetX, maxU - insetX),
        clamp(rawV, minV + insetY, maxV - insetY),
        1.0
    );
    vec4 r0 = uTexAffines[texIdx * 2];
    vec4 r1 = uTexAffines[texIdx * 2 + 1];
    return vec2(dot(r0.xyz, safeUv1), dot(r1.xyz, safeUv1));
}

mediump float computeBorderAlpha(highp float uEye, highp float vEye, mediump vec4 feather, vec2 texelSize) {
#if SPEC_SPLIT_MODE == 1
    mediump float eyeTexelX = texelSize.x * 2.0;
    mediump float eyeTexelY = texelSize.y;
#elif SPEC_SPLIT_MODE == 2
    mediump float eyeTexelX = texelSize.x;
    mediump float eyeTexelY = texelSize.y * 2.0;
#else
    mediump float eyeTexelX = texelSize.x;
    mediump float eyeTexelY = texelSize.y;
#endif
    mediump float deadX = eyeTexelX * 2.0;
    mediump float deadY = eyeTexelY * 2.0;
    mediump float u = float(uEye);
    mediump float v = float(vEye);
    mediump float a = 1.0;
    if (feather.x > 0.001) a *= smoothstep(deadX, max(deadX + 0.001, feather.x), u);
    if (feather.y > 0.001) a *= smoothstep(deadX, max(deadX + 0.001, feather.y), 1.0 - u);
    if (feather.z > 0.001) a *= smoothstep(deadY, max(deadY + 0.001, feather.z), v);
    if (feather.w > 0.001) a *= smoothstep(deadY, max(deadY + 0.001, feather.w), 1.0 - v);
    return a;
}

#if SPEC_DEBUG_GRID != 0
mediump vec3 debugSlotColor(int slotIdx) {
    if (slotIdx == 0) return vec3(1.0, 0.25, 0.25);
    if (slotIdx == 1) return vec3(0.20, 1.0, 0.35);
    if (slotIdx == 2) return vec3(0.25, 0.72, 1.0);
    if (slotIdx == 3) return vec3(1.0, 0.88, 0.15);
    if (slotIdx == 4) return vec3(1.0, 0.32, 0.92);
    return vec3(1.0, 0.58, 0.15);
}
#endif

void main() {
    if (uBaseReady == 0) {
        fragColor = vec4(0.015, 0.02, 0.03, 1.0);
        return;
    }

    vec3 pDir = normalize(vRayDome);
    float safeNegZ = (abs(pDir.z) < 1e-6 && abs(pDir.x) < 1e-6) ? 1e-6 : -pDir.z;
    float lon = fastAtan2(pDir.x, safeNegZ);
    float lat = fastAsin(pDir.y);

    int effEye = (uEyeSwap != 0) ? (1 - uEyeIndex) : uEyeIndex;

    // 1. Sample Base dome texture once per pixel (EAC 3x2 or legacy ERP)
#if SPEC_BASE_EAC != 0
    vec3 ap = abs(pDir);
    int bFace;
    float bDu, bDv, bDn;
    if (ap.z >= ap.x && ap.z >= ap.y) {
        if (pDir.z <= 0.0) {
            bFace = 0; bDu = pDir.x; bDv = pDir.y; bDn = -pDir.z;
        } else {
            bFace = 2; bDu = -pDir.x; bDv = pDir.y; bDn = pDir.z;
        }
    } else if (ap.x >= ap.y) {
        if (pDir.x >= 0.0) {
            bFace = 1; bDu = pDir.z; bDv = pDir.y; bDn = pDir.x;
        } else {
            bFace = 3; bDu = -pDir.z; bDv = pDir.y; bDn = -pDir.x;
        }
    } else {
        if (pDir.y >= 0.0) {
            bFace = 4; bDu = pDir.x; bDv = pDir.z; bDn = pDir.y;
        } else {
            bFace = 5; bDu = pDir.x; bDv = -pDir.z; bDn = -pDir.y;
        }
    }
    float bInvDn = 1.0 / max(bDn, 1e-5);
    float bUFace = 0.5 + fastAtan(bDu * bInvDn) * 0.63661977;
    float bVFace = 0.5 + fastAtan(bDv * bInvDn) * 0.63661977;
    int bCol = bFace % 3;
    int bRow = bFace / 3;
#if SPEC_SPLIT_MODE == 1
    float bFacePadU = uBaseTexelSize.x * 6.0 * 1.5;
    float bFacePadV = uBaseTexelSize.y * 2.0 * 1.5;
#elif SPEC_SPLIT_MODE == 2
    float bFacePadU = uBaseTexelSize.x * 3.0 * 1.5;
    float bFacePadV = uBaseTexelSize.y * 4.0 * 1.5;
#else
    float bFacePadU = uBaseTexelSize.x * 3.0 * 1.5;
    float bFacePadV = uBaseTexelSize.y * 2.0 * 1.5;
#endif
    float baseUEye = (float(bCol) + clamp(bUFace, bFacePadU, 1.0 - bFacePadU)) / 3.0;
    float baseVEye = (float(1 - bRow) + clamp(bVFace, bFacePadV, 1.0 - bFacePadV)) * 0.5;
#else
    float baseUEye;
    bool inBaseFov = true;
    if (uBaseHFovRad > 4.0) {
        baseUEye = fract((lon + PI) / TWO_PI);
    } else {
        baseUEye = clamp((lon + 0.5 * PI) / PI, 0.0, 1.0);
        inBaseFov = (abs(lon) <= 0.5 * PI + 0.02);
    }
    if (!inBaseFov) {
        fragColor = vec4(0.01, 0.01, 0.015, 1.0);
        return;
    }
    float baseVEye = clamp((lat + 0.5 * PI) / PI, 0.0, 1.0);
#endif
    vec2 baseTc = toPackedEyeUv(baseUEye, baseVEye, effEye, uBaseTexelSize, 0);
    mediump vec3 baseRgb = texture(uBaseTex, baseTc).rgb;

    mediump float cosGaze = dot(pDir, uGazeDirDome);
    mediump float cosHead = dot(pDir, uHeadDirDome);

    mediump float hiRadialAlpha = smoothstep(uFoveaCos.x, uFoveaCos.y, cosGaze);
    mediump float midRadialAlpha = 0.0;
#if SPEC_LAP_MODE > 0
    midRadialAlpha = smoothstep(uFoveaCos.z, uFoveaCos.w, cosHead) * (1.0 - smoothstep(0.8988, 0.9455, cosGaze));
#endif

#if SPEC_HDR_MODE > 0
    const mediump vec3 lumaWeights = vec3(0.262700, 0.678000, 0.059300);
#else
    const mediump vec3 lumaWeights = vec3(0.212600, 0.715200, 0.072200);
#endif
    mediump float baseLuma = dot(baseRgb, lumaWeights);

#if SPEC_LAP_MODE == 0
    mediump vec3 rgbAccum = vec3(0.0);
    mediump float rgbWeightSum = 0.0;
#else
    mediump float deltaYAccum = 0.0;
    mediump float deltaYWeightSum = 0.0;
#endif
#if SPEC_DEBUG_GRID != 0
    mediump vec4 dbgAccum = vec4(0.0);
#endif

    // Early gate: skip 100% of tile loops on ~70% of pixels outside fovea/mid cone
#if SPEC_DEBUG_GRID == 0
    if (hiRadialAlpha > 0.002 || midRadialAlpha > 0.002) {
#endif
    for (int i = 0; i < 6; ++i) {
        if (uTileValid[i] == 0) continue;

        float alphaCoord, betaCoord;
        bool wantHi = (SPEC_DEBUG_GRID != 0) || (hiRadialAlpha > 0.002);
        bool wantMid = (SPEC_LAP_MODE > 0) && (midRadialAlpha > 0.002);
        bool hitHi = false;
        bool hitMid = false;

#if SPEC_EAC_ONLY == 0
        int cface = uTileCubeFace[i];
        if (cface >= 0) {
#else
        int cface = uTileCubeFace[i];
#endif
            float dn = dot(pDir, uTileBasisN[i]);
            if (dn <= 0.05) continue;
            float du = dot(pDir, uTileBasisU[i]);
            float dv = dot(pDir, uTileBasisV[i]);

            if (wantHi) {
                vec4 ht = uTileHiTanBox[i];
                hitHi = (du > dn * ht.x && du < dn * ht.y && dv > dn * ht.z && dv < dn * ht.w);
            }
            if (wantMid) {
                vec4 mt = uTileMidTanBox[i];
                hitMid = (du > dn * mt.x && du < dn * mt.y && dv > dn * mt.z && dv < dn * mt.w);
            }
            if (!hitHi && !hitMid) continue;

            float invDn = 1.0 / dn;
            alphaCoord = fastAtan(du * invDn);
            betaCoord = fastAtan(dv * invDn);
#if SPEC_EAC_ONLY == 0
        } else {
            alphaCoord = lon;
            betaCoord = lat;
            hitHi = wantHi;
            hitMid = wantMid;
        }
#endif

        if (hitHi) {
            vec4 b = uTileBounds[i];
#if SPEC_EAC_ONLY == 0
            float uEye;
            if (cface < 0 && uBaseHFovRad > 4.0) {
                float cLon = b.x + 0.5 * b.y;
                float dLon = mod(alphaCoord - cLon + PI, TWO_PI) - PI;
                uEye = 0.5 + dLon / b.y;
            } else {
                uEye = (alphaCoord - b.x) / b.y;
            }
#else
            float uEye = (alphaCoord - b.x) / b.y;
#endif
            float vEye = (betaCoord - b.z) / b.w;

            if (uEye > 0.001 && uEye < 0.999 && vEye > 0.001 && vEye < 0.999) {
#if SPEC_DEBUG_GRID != 0
                float edgeDist = min(min(uEye, 1.0 - uEye), min(vEye, 1.0 - vEye));
                if (edgeDist < 0.012) {
                    mediump float dash = step(0.45, fract((uEye + vEye) * 18.0));
                    dbgAccum = mix(dbgAccum, vec4(debugSlotColor(i), 0.95), dash);
                }
#endif
                if (hiRadialAlpha > 0.002) {
                    mediump float borderA = computeBorderAlpha(uEye, vEye, uTileFeathers[i], uTileTexelSize);
                    mediump float w = borderA * hiRadialAlpha * uTileFadeAlpha[i];
                    if (w > 0.002) {
                        vec2 tileTc = toPackedEyeUv(uEye, vEye, effEye, uTileTexelSize, i + 1);
                        mediump vec3 tileSample = sampleTileOes(i, tileTc);
#if SPEC_LAP_MODE == 0
                        rgbAccum += tileSample * w;
                        rgbWeightSum += w;
#elif SPEC_LAP_MODE == 3
                        mediump vec3 yccHi = rgbToYCbCrAuto(tileSample);
                        mediump float targetY = clamp((yccHi.x - 0.5) / uResidualGains.x + 0.5, 0.0, 1.0);
                        deltaYAccum += (targetY - baseLuma) * w;
                        deltaYWeightSum += w;
#else
                        mediump vec3 yccHi = rgbToYCbCrAuto(tileSample);
                        mediump float dHi = decodeResidual(yccHi.x - 0.5, uResidualGains.x);
                        vec2 midTc = toPackedEyeUv(
                            (uEye < 0.5) ? (0.5 + uEye) : (uEye - 0.5),
                            vEye, effEye, uTileTexelSize, i + 1
                        );
                        mediump vec3 yccMid = rgbToYCbCrAuto(sampleTileOes(i, midTc));
                        dHi += decodeResidual((uEye < 0.5) ? yccMid.y : yccMid.z, uResidualGains.y);
                        deltaYAccum += dHi * w;
                        deltaYWeightSum += w;
#endif
                    }
                }
            }
        }

#if SPEC_LAP_MODE > 0
        if (hitMid) {
            vec4 mb = uTileMidBounds[i];
#if SPEC_EAC_ONLY == 0
            float uMid;
            if (cface < 0 && uBaseHFovRad > 4.0) {
                float cLon = mb.x + 0.5 * mb.y;
                float dLon = mod(alphaCoord - cLon + PI, TWO_PI) - PI;
                uMid = 0.5 + dLon / mb.y;
            } else {
                uMid = (alphaCoord - mb.x) / mb.y;
            }
#else
            float uMid = (alphaCoord - mb.x) / mb.y;
#endif
            float vMid = (betaCoord - mb.z) / mb.w;
            if (uMid > 0.001 && uMid < 0.999 && vMid > 0.001 && vMid < 0.999) {
                mediump float mBorder = computeBorderAlpha(uMid, vMid, vec4(0.10, 0.10, 0.08, 0.08), uTileTexelSize);
                mediump float mw = mBorder * midRadialAlpha * uTileFadeAlpha[i];
                if (mw > 0.002) {
                    float packedU = (uMid < 0.5) ? (uMid * 2.0) : ((uMid - 0.5) * 2.0);
                    vec2 midTc = toPackedEyeUv(packedU, vMid, effEye, uTileTexelSize, i + 1);
                    mediump vec3 ycc = rgbToYCbCrAuto(sampleTileOes(i, midTc));
                    mediump float chromaVal = (uMid < 0.5) ? ycc.y : ycc.z;
#if SPEC_LAP_MODE == 3
                    mediump float targetY = clamp(chromaVal / uResidualGains.y + 0.5, 0.0, 1.0);
                    mediump float dMid = targetY - baseLuma;
#else
                    mediump float dMid = decodeResidual(chromaVal, uResidualGains.y);
#endif
                    deltaYAccum += dMid * mw;
                    deltaYWeightSum += mw;
                }
            }
        }
#endif
    }
#if SPEC_DEBUG_GRID == 0
    }
#endif

    mediump vec3 combinedRgb = baseRgb;
#if SPEC_LAP_MODE == 0
    if (rgbWeightSum > 0.001) {
        mediump float blend = clamp(rgbWeightSum, 0.0, 1.0);
        combinedRgb = mix(baseRgb, rgbAccum / rgbWeightSum, blend);
    }
#else
    if (deltaYWeightSum > 0.001) {
        mediump float deltaY = deltaYAccum / max(deltaYWeightSum, 1.0);
        mediump float targetLuma = clamp(baseLuma + deltaY, 0.0, 1.0);
        mediump float ratioWeight = smoothstep(0.08, 0.24, baseLuma);
        mediump float lumaJump = smoothstep(0.08, 0.26, targetLuma - baseLuma);
        ratioWeight *= (1.0 - 0.65 * lumaJump);
        mediump vec3 scaledRgb = baseRgb * clamp(targetLuma / max(baseLuma, 0.08), 0.25, 1.65);
        mediump vec3 addRgb = baseRgb + vec3(deltaY);
        combinedRgb = clamp(mix(addRgb, scaledRgb, ratioWeight), 0.0, 1.0);
    }
#endif

    mediump vec3 outRgb = finalizePicoOutputColor(combinedRgb, uOutputBits, gl_FragCoord.xy);

#if SPEC_DEBUG_GRID != 0
    float gazeAngDeg = degrees(acos(clamp(float(cosGaze), -1.0, 1.0)));
    if (abs(gazeAngDeg - 20.0) < 0.32) {
        mediump float dash = step(0.45, fract((lon + lat) * 16.0));
        outRgb = mix(outRgb, vec3(0.15, 0.96, 0.90), dash * 0.85);
    }
    if (gazeAngDeg < 0.45) {
        outRgb = mix(outRgb, vec3(0.2, 1.0, 0.85), 0.85);
    }
    if (dbgAccum.a > 0.01) {
        outRgb = mix(outRgb, dbgAccum.rgb, dbgAccum.a);
    }
#endif

    fragColor = vec4(outRgb, 1.0);
}
)";

void getEacBasisCpu(int faceId, float* u, float* v, float* n) {
    static constexpr float kBasis[6][9] = {
        { 1, 0,  0,  0, 1,  0,  0,  0, -1},
        { 0, 0,  1,  0, 1,  0,  1,  0,  0},
        {-1, 0,  0,  0, 1,  0,  0,  0,  1},
        { 0, 0, -1,  0, 1,  0, -1,  0,  0},
        { 1, 0,  0,  0, 0,  1,  0,  1,  0},
        { 1, 0,  0,  0, 0, -1,  0, -1,  0},
    };
    const int f = (faceId >= 0 && faceId < 6) ? faceId : 0;
    for (int j = 0; j < 3; ++j) {
        u[j] = kBasis[f][j];
        v[j] = kBasis[f][3 + j];
        n[j] = kBasis[f][6 + j];
    }
}

float safeTanBound(float rad) {
    return std::tan(std::clamp(rad, -1.45f, 1.45f));
}

std::array<float, 3> normalizeVec3(const std::array<float, 3>& v) {
    float lenSq = v[0] * v[0] + v[1] * v[1] + v[2] * v[2];
    if (lenSq <= 1e-10f) return {0.0f, 0.0f, -1.0f};
    float inv = 1.0f / std::sqrt(lenSq);
    return {v[0] * inv, v[1] * inv, v[2] * inv};
}

GLuint compileShader(GLenum type, const char* src, std::string& errorOut) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        GLint len = 0;
        glGetShaderiv(s, GL_INFO_LOG_LENGTH, &len);
        std::string log(len > 0 ? len : 1, '\0');
        glGetShaderInfoLog(s, len, nullptr, log.data());
        errorOut = "Shader compile failed: " + log;
        glDeleteShader(s);
        return 0;
    }
    return s;
}

} // namespace

AstvGlRenderer::~AstvGlRenderer() {
    shutdown();
}

bool AstvGlRenderer::init(std::string& errorOut) {
    if (!initEgl(errorOut)) return false;
    glGenVertexArrays(1, &vao_);
    initOesTextures();
    initTimerQueries();
    // Precompile common 32K HLG direct-RGB EAC SBS Display-P3 variant so frame 0 has zero hitch
    if (!getOrBuildProgram(0, 3, 1, false, true, 1, false, errorOut)) {
        shutdown();
        return false;
    }
    return true;
}

bool AstvGlRenderer::initEgl(std::string& errorOut) {
    display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display_ == EGL_NO_DISPLAY) {
        errorOut = "eglGetDisplay failed";
        return false;
    }
    EGLint major = 0, minor = 0;
    if (!eglInitialize(display_, &major, &minor)) {
        errorOut = "eglInitialize failed";
        return false;
    }

    const EGLint cfgAttribs[] = {
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_NONE
    };
    EGLint numConfigs = 0;
    if (!eglChooseConfig(display_, cfgAttribs, &config_, 1, &numConfigs) || numConfigs < 1) {
        errorOut = "eglChooseConfig failed";
        return false;
    }

    const EGLint ctxAttribs[] = {EGL_CONTEXT_MAJOR_VERSION, 3, EGL_CONTEXT_MINOR_VERSION, 2, EGL_NONE};
    context_ = eglCreateContext(display_, config_, EGL_NO_CONTEXT, ctxAttribs);
    if (context_ == EGL_NO_CONTEXT) {
        const EGLint fallbackCtx[] = {EGL_CONTEXT_MAJOR_VERSION, 3, EGL_CONTEXT_MINOR_VERSION, 0, EGL_NONE};
        context_ = eglCreateContext(display_, config_, EGL_NO_CONTEXT, fallbackCtx);
    }
    if (context_ == EGL_NO_CONTEXT) {
        errorOut = "eglCreateContext failed";
        return false;
    }

    const EGLint pbufAttribs[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    pbuffer_ = eglCreatePbufferSurface(display_, config_, pbufAttribs);
    if (pbuffer_ == EGL_NO_SURFACE || !eglMakeCurrent(display_, pbuffer_, pbuffer_, context_)) {
        errorOut = "eglMakeCurrent failed";
        return false;
    }
    LOGI("GLES: %s", reinterpret_cast<const char*>(glGetString(GL_VERSION)));
    return true;
}

const ShaderProgramVariant* AstvGlRenderer::getOrBuildProgram(
    int lapMode, int hdrMode, int splitMode, bool debugGrid, bool eacOnly, int displayGamut, bool baseEac, std::string& errorOut) {
    const uint32_t key =
        static_cast<uint32_t>(lapMode & 3) |
        (static_cast<uint32_t>(hdrMode & 7) << 2) |
        (static_cast<uint32_t>(splitMode & 3) << 5) |
        (debugGrid ? (1u << 7) : 0u) |
        (eacOnly ? (1u << 8) : 0u) |
        (static_cast<uint32_t>(displayGamut & 3) << 9) |
        (baseEac ? (1u << 11) : 0u);

    auto existing = programs_.find(key);
    if (existing != programs_.end()) {
        return &existing->second;
    }

    std::string fsSrc =
        "#version 320 es\n"
        "#extension GL_OES_EGL_image_external_essl3 : require\n"
        "#define SPEC_LAP_MODE " + std::to_string(lapMode) + "\n"
        "#define SPEC_HDR_MODE " + std::to_string(hdrMode) + "\n"
        "#define SPEC_SPLIT_MODE " + std::to_string(splitMode) + "\n"
        "#define SPEC_DEBUG_GRID " + std::to_string(debugGrid ? 1 : 0) + "\n"
        "#define SPEC_EAC_ONLY " + std::to_string(eacOnly ? 1 : 0) + "\n"
        "#define SPEC_DISPLAY_GAMUT " + std::to_string(displayGamut) + "\n"
        "#define SPEC_BASE_EAC " + std::to_string(baseEac ? 1 : 0) + "\n" +
        kFragmentShaderBody;

    GLuint vs = compileShader(GL_VERTEX_SHADER, kVertexShaderSrc, errorOut);
    if (!vs) return nullptr;
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, fsSrc.c_str(), errorOut);
    if (!fs) {
        glDeleteShader(vs);
        return nullptr;
    }

    GLuint progId = glCreateProgram();
    glAttachShader(progId, vs);
    glAttachShader(progId, fs);
    glLinkProgram(progId);
    glDeleteShader(vs);
    glDeleteShader(fs);

    GLint linked = 0;
    glGetProgramiv(progId, GL_LINK_STATUS, &linked);
    if (!linked) {
        GLint len = 0;
        glGetProgramiv(progId, GL_INFO_LOG_LENGTH, &len);
        std::string log(len > 0 ? len : 1, '\0');
        glGetProgramInfoLog(progId, len, nullptr, log.data());
        errorOut = "Program link failed: " + log;
        glDeleteProgram(progId);
        return nullptr;
    }

    ShaderProgramVariant v{};
    v.id = progId;
    v.uFovTanLoc = glGetUniformLocation(progId, "uFovTan");
    v.uViewToDomeMatLoc = glGetUniformLocation(progId, "uViewToDomeMat");
    v.uGazeDirDomeLoc = glGetUniformLocation(progId, "uGazeDirDome");
    v.uHeadDirDomeLoc = glGetUniformLocation(progId, "uHeadDirDome");
    v.uFoveaCosLoc = glGetUniformLocation(progId, "uFoveaCos");
    v.uBaseReadyLoc = glGetUniformLocation(progId, "uBaseReady");
    v.uEyeIndexLoc = glGetUniformLocation(progId, "uEyeIndex");
    v.uEyeSwapLoc = glGetUniformLocation(progId, "uEyeSwap");
    v.uBaseHFovRadLoc = glGetUniformLocation(progId, "uBaseHFovRad");
    v.uResidualGainsLoc = glGetUniformLocation(progId, "uResidualGains");
    v.uOutputBitsLoc = glGetUniformLocation(progId, "uOutputBits");
    v.uBaseTexelSizeLoc = glGetUniformLocation(progId, "uBaseTexelSize");
    v.uTileTexelSizeLoc = glGetUniformLocation(progId, "uTileTexelSize");
    v.uTexAffinesLoc = glGetUniformLocation(progId, "uTexAffines");
    v.uTileValidLoc = glGetUniformLocation(progId, "uTileValid");
    v.uTileCubeFaceLoc = glGetUniformLocation(progId, "uTileCubeFace");
    v.uTileBasisULoc = glGetUniformLocation(progId, "uTileBasisU");
    v.uTileBasisVLoc = glGetUniformLocation(progId, "uTileBasisV");
    v.uTileBasisNLoc = glGetUniformLocation(progId, "uTileBasisN");
    v.uTileBoundsLoc = glGetUniformLocation(progId, "uTileBounds");
    v.uTileMidBoundsLoc = glGetUniformLocation(progId, "uTileMidBounds");
    v.uTileHiTanBoxLoc = glGetUniformLocation(progId, "uTileHiTanBox");
    v.uTileMidTanBoxLoc = glGetUniformLocation(progId, "uTileMidTanBox");
    v.uTileFeathersLoc = glGetUniformLocation(progId, "uTileFeathers");
    v.uTileFadeAlphaLoc = glGetUniformLocation(progId, "uTileFadeAlpha");

    glUseProgram(progId);
    glUniform1i(glGetUniformLocation(progId, "uBaseTex"), 0);
    for (int i = 0; i < kMaxTileSlots; ++i) {
        std::string name = "uTileTex" + std::to_string(i);
        glUniform1i(glGetUniformLocation(progId, name.c_str()), i + 1);
    }
    glUseProgram(0);

    auto inserted = programs_.emplace(key, v);
    LOGI("Compiled specialized GLSL variant key=0x%x (lap=%d hdr=%d split=%d dbg=%d eacOnly=%d gamut=%d baseEac=%d)",
         key, lapMode, hdrMode, splitMode, debugGrid ? 1 : 0, eacOnly ? 1 : 0, displayGamut, baseEac ? 1 : 0);
    return &inserted.first->second;
}

void AstvGlRenderer::initOesTextures() {
    glGenTextures(kTotalOesTextures, oesTextures_.data());
    for (int i = 0; i < kTotalOesTextures; ++i) {
        glActiveTexture(GL_TEXTURE0 + i);
        glBindTexture(kTextureExternalOes, oesTextures_[i]);
        glTexParameteri(kTextureExternalOes, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(kTextureExternalOes, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(kTextureExternalOes, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(kTextureExternalOes, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    glBindTexture(kTextureExternalOes, 0);
}

void AstvGlRenderer::initTimerQueries() {
    GLint numExts = 0;
    glGetIntegerv(GL_NUM_EXTENSIONS, &numExts);
    for (GLint i = 0; i < numExts; ++i) {
        const GLubyte* e = glGetStringi(GL_EXTENSIONS, static_cast<GLuint>(i));
        if (e && std::strcmp(reinterpret_cast<const char*>(e), "GL_EXT_disjoint_timer_query") == 0) {
            hasTimerQuery_ = true;
            break;
        }
    }
    if (!hasTimerQuery_) return;

    pfnGenQueriesEXT_ = reinterpret_cast<PfnGenQueriesEXT>(eglGetProcAddress("glGenQueriesEXT"));
    pfnDeleteQueriesEXT_ = reinterpret_cast<PfnDeleteQueriesEXT>(eglGetProcAddress("glDeleteQueriesEXT"));
    pfnBeginQueryEXT_ = reinterpret_cast<PfnBeginQueryEXT>(eglGetProcAddress("glBeginQueryEXT"));
    pfnEndQueryEXT_ = reinterpret_cast<PfnEndQueryEXT>(eglGetProcAddress("glEndQueryEXT"));
    pfnGetQueryObjectivEXT_ = reinterpret_cast<PfnGetQueryObjectivEXT>(eglGetProcAddress("glGetQueryObjectivEXT"));
    pfnGetQueryObjectui64vEXT_ = reinterpret_cast<PfnGetQueryObjectui64vEXT>(eglGetProcAddress("glGetQueryObjectui64vEXT"));

    if (pfnGenQueriesEXT_ && pfnBeginQueryEXT_ && pfnEndQueryEXT_ && pfnGetQueryObjectivEXT_ && pfnGetQueryObjectui64vEXT_) {
        pfnGenQueriesEXT_(kTimerRingSize, timerQueries_.data());
        timerInFlight_.fill(false);
        timerAge_.fill(0);
    } else {
        hasTimerQuery_ = false;
    }
}

void AstvGlRenderer::beginGpuFrameTimer() {
    timerActiveThisFrame_ = false;
    if (!hasTimerQuery_ || timerInFlight_[timerCursor_]) return;
    GLint disjoint = 0;
    glGetIntegerv(kGpuDisjointExt, &disjoint);
    pfnBeginQueryEXT_(kTimeElapsedExt, timerQueries_[timerCursor_]);
    timerActiveThisFrame_ = true;
}

void AstvGlRenderer::endGpuFrameTimer() {
    if (!timerActiveThisFrame_) return;
    pfnEndQueryEXT_(kTimeElapsedExt);
    timerInFlight_[timerCursor_] = true;
    timerAge_[timerCursor_] = 0;
    timerCursor_ = (timerCursor_ + 1) % kTimerRingSize;
    timerActiveThisFrame_ = false;
}

double AstvGlRenderer::pollCompletedGpuTimeMs() {
    if (!hasTimerQuery_) return -1.0;
    double latestMs = -1.0;
    for (int i = 0; i < kTimerRingSize; ++i) {
        if (!timerInFlight_[i]) continue;
        GLint avail = 0;
        pfnGetQueryObjectivEXT_(timerQueries_[i], kQueryResultAvailable, &avail);
        if (avail) {
            GLuint64 ns = 0;
            pfnGetQueryObjectui64vEXT_(timerQueries_[i], kQueryResult, &ns);
            GLint disjoint = 0;
            glGetIntegerv(kGpuDisjointExt, &disjoint);
            if (!disjoint && ns > 0 && ns < 200000000ULL) {
                latestMs = static_cast<double>(ns) / 1.0e6;
            }
            timerInFlight_[i] = false;
            timerAge_[i] = 0;
        } else {
            timerAge_[i]++;
            if (timerAge_[i] > 16) {
                timerInFlight_[i] = false;
                timerAge_[i] = 0;
            }
        }
    }
    return latestMs;
}

GLuint AstvGlRenderer::getOrCreateFbo(uint32_t textureId) {
    auto it = fboCache_.find(textureId);
    if (it != fboCache_.end()) return it->second;
    GLuint fbo = 0;
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, textureId, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    fboCache_[textureId] = fbo;
    return fbo;
}

bool AstvGlRenderer::renderEye(const AstvRenderFrameData& d) {
    if (!d.swapchainTexture || d.width <= 0 || d.height <= 0) return false;

    bool eacOnly = true;
    for (int i = 0; i < kMaxTileSlots; ++i) {
        if (d.tiles[i].valid != 0 && d.tiles[i].cubeFace < 0) {
            eacOnly = false;
            break;
        }
    }
    std::string buildErr;
    const ShaderProgramVariant* prog = getOrBuildProgram(
        d.laplacianMode,
        d.hdrMode,
        d.eyeSplitMode,
        d.debugTileGrid != 0,
        eacOnly,
        d.displayGamut,
        d.baseEac != 0,
        buildErr);
    if (!prog || !prog->id) {
        LOGE("Shader variant error: %s", buildErr.c_str());
        return false;
    }

    GLuint fbo = getOrCreateFbo(d.swapchainTexture);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glViewport(0, 0, d.width, d.height);
    const GLenum discardAtt = GL_COLOR_ATTACHMENT0;
    glInvalidateFramebuffer(GL_FRAMEBUFFER, 1, &discardAtt);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_CULL_FACE);
    glDisable(GL_BLEND);

    glUseProgram(prog->id);
    glBindVertexArray(vao_);

    for (int i = 0; i < kTotalOesTextures; ++i) {
        glActiveTexture(GL_TEXTURE0 + i);
        glBindTexture(kTextureExternalOes, oesTextures_[i]);
    }

    const std::array<float, 3> gazeNorm = normalizeVec3(d.gazeDirDome);
    const std::array<float, 3> headNorm = normalizeVec3(d.headDirDome);
    constexpr float kDegToRad = 0.0174532925f;
    const float eyeInnerCos = std::cos((d.eyeTracked != 0 ? 20.0f : 22.0f) * kDegToRad);
    const float eyeOuterCos = std::cos((d.eyeTracked != 0 ? 34.0f : 36.0f) * kDegToRad);
    const float midInnerCos = std::cos((d.eyeTracked != 0 ? 38.0f : 36.0f) * kDegToRad);
    const float midOuterCos = std::cos((d.eyeTracked != 0 ? 54.0f : 50.0f) * kDegToRad);

    glUniform4f(prog->uFovTanLoc, d.tanLeft, d.tanRight, d.tanUp, d.tanDown);
    glUniformMatrix3fv(prog->uViewToDomeMatLoc, 1, GL_FALSE, d.viewToDomeMat.data());
    glUniform3fv(prog->uGazeDirDomeLoc, 1, gazeNorm.data());
    glUniform3fv(prog->uHeadDirDomeLoc, 1, headNorm.data());
    glUniform4f(prog->uFoveaCosLoc, eyeOuterCos, eyeInnerCos, midOuterCos, midInnerCos);

    glUniform1i(prog->uBaseReadyLoc, d.baseReady);
    glUniform1i(prog->uEyeIndexLoc, d.eyeIndex);
    glUniform1i(prog->uEyeSwapLoc, d.eyeSwap);
    glUniform1f(prog->uBaseHFovRadLoc, d.baseHFovRad);
    glUniform2f(prog->uResidualGainsLoc, d.residualGainHi, d.residualGainMid);
    glUniform1f(prog->uOutputBitsLoc, d.outputBits);

    glUniform2f(prog->uBaseTexelSizeLoc, d.baseTexelSize[0], d.baseTexelSize[1]);
    glUniform2f(prog->uTileTexelSizeLoc, d.tileTexelSize[0], d.tileTexelSize[1]);

    // Extract exact 2x3 UV affine rows from column-major 4x4 SurfaceTexture matrices
    float texAffines[kTotalOesTextures * 8]{};
    for (int t = 0; t < kTotalOesTextures; ++t) {
        const auto& m = d.texMatrices[t];
        texAffines[t * 8 + 0] = m[0];
        texAffines[t * 8 + 1] = m[4];
        texAffines[t * 8 + 2] = m[12];
        texAffines[t * 8 + 4] = m[1];
        texAffines[t * 8 + 5] = m[5];
        texAffines[t * 8 + 6] = m[13];
    }
    glUniform4fv(prog->uTexAffinesLoc, kTotalOesTextures * 2, texAffines);

    int32_t valid[kMaxTileSlots]{};
    int32_t cface[kMaxTileSlots]{};
    float basisU[kMaxTileSlots * 3]{};
    float basisV[kMaxTileSlots * 3]{};
    float basisN[kMaxTileSlots * 3]{};
    float bounds[kMaxTileSlots * 4]{};
    float mbounds[kMaxTileSlots * 4]{};
    float hiTanBox[kMaxTileSlots * 4]{};
    float midTanBox[kMaxTileSlots * 4]{};
    float feathers[kMaxTileSlots * 4]{};
    float fadeA[kMaxTileSlots]{};

    for (int i = 0; i < kMaxTileSlots; ++i) {
        const auto& t = d.tiles[i];
        valid[i] = t.valid;
        cface[i] = t.cubeFace;
        getEacBasisCpu(t.cubeFace, &basisU[i * 3], &basisV[i * 3], &basisN[i * 3]);
        bounds[i * 4 + 0] = t.lonMinRad;
        bounds[i * 4 + 1] = t.lonSpanRad;
        bounds[i * 4 + 2] = t.latMinRad;
        bounds[i * 4 + 3] = t.latSpanRad;
        mbounds[i * 4 + 0] = t.midLonMinRad;
        mbounds[i * 4 + 1] = t.midLonSpanRad;
        mbounds[i * 4 + 2] = t.midLatMinRad;
        mbounds[i * 4 + 3] = t.midLatSpanRad;
        if (t.valid != 0 && t.cubeFace >= 0) {
            hiTanBox[i * 4 + 0] = safeTanBound(t.lonMinRad);
            hiTanBox[i * 4 + 1] = safeTanBound(t.lonMinRad + t.lonSpanRad);
            hiTanBox[i * 4 + 2] = safeTanBound(t.latMinRad);
            hiTanBox[i * 4 + 3] = safeTanBound(t.latMinRad + t.latSpanRad);
            midTanBox[i * 4 + 0] = safeTanBound(t.midLonMinRad);
            midTanBox[i * 4 + 1] = safeTanBound(t.midLonMinRad + t.midLonSpanRad);
            midTanBox[i * 4 + 2] = safeTanBound(t.midLatMinRad);
            midTanBox[i * 4 + 3] = safeTanBound(t.midLatMinRad + t.midLatSpanRad);
        }
        feathers[i * 4 + 0] = t.featherL;
        feathers[i * 4 + 1] = t.featherR;
        feathers[i * 4 + 2] = t.featherT;
        feathers[i * 4 + 3] = t.featherB;
        fadeA[i] = t.fadeAlpha;
    }

    glUniform1iv(prog->uTileValidLoc, kMaxTileSlots, valid);
    glUniform1iv(prog->uTileCubeFaceLoc, kMaxTileSlots, cface);
    glUniform3fv(prog->uTileBasisULoc, kMaxTileSlots, basisU);
    glUniform3fv(prog->uTileBasisVLoc, kMaxTileSlots, basisV);
    glUniform3fv(prog->uTileBasisNLoc, kMaxTileSlots, basisN);
    glUniform4fv(prog->uTileBoundsLoc, kMaxTileSlots, bounds);
    glUniform4fv(prog->uTileMidBoundsLoc, kMaxTileSlots, mbounds);
    glUniform4fv(prog->uTileHiTanBoxLoc, kMaxTileSlots, hiTanBox);
    glUniform4fv(prog->uTileMidTanBoxLoc, kMaxTileSlots, midTanBox);
    glUniform4fv(prog->uTileFeathersLoc, kMaxTileSlots, feathers);
    glUniform1fv(prog->uTileFadeAlphaLoc, kMaxTileSlots, fadeA);

    glDrawArrays(GL_TRIANGLES, 0, 3);

    glBindVertexArray(0);
    glUseProgram(0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    return true;
}

bool AstvGlRenderer::uploadHudBitmap(
    uint32_t hudSwapchainTex,
    int32_t width,
    int32_t height,
    const uint8_t* rgbaBytes,
    size_t byteLen) {
    if (!hudSwapchainTex || !rgbaBytes || width <= 0 || height <= 0) return false;
    const size_t rowBytes = static_cast<size_t>(width) * 4u;
    const size_t totalBytes = rowBytes * static_cast<size_t>(height);
    if (byteLen < totalBytes) return false;

    // Android Bitmap is top-down (y=0 top); OpenGL ES / OpenXR Quad expects bottom-up (v=0 bottom).
    hudFlipBuf_.resize(totalBytes);
    for (int32_t y = 0; y < height; ++y) {
        const uint8_t* srcRow = rgbaBytes + static_cast<size_t>(height - 1 - y) * rowBytes;
        uint8_t* dstRow = hudFlipBuf_.data() + static_cast<size_t>(y) * rowBytes;
        std::memcpy(dstRow, srcRow, rowBytes);
    }

    glBindTexture(GL_TEXTURE_2D, hudSwapchainTex);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, hudFlipBuf_.data());
    glBindTexture(GL_TEXTURE_2D, 0);
    return true;
}

void AstvGlRenderer::shutdown() {
    if (display_ != EGL_NO_DISPLAY && context_ != EGL_NO_CONTEXT && pbuffer_ != EGL_NO_SURFACE) {
        eglMakeCurrent(display_, pbuffer_, pbuffer_, context_);
        if (pfnDeleteQueriesEXT_ && timerQueries_[0] != 0) {
            pfnDeleteQueriesEXT_(kTimerRingSize, timerQueries_.data());
            timerQueries_.fill(0);
        }
        for (auto& kv : fboCache_) {
            if (kv.second != 0) glDeleteFramebuffers(1, &kv.second);
        }
        fboCache_.clear();
        if (oesTextures_[0] != 0) {
            glDeleteTextures(kTotalOesTextures, oesTextures_.data());
            oesTextures_.fill(0);
        }
        if (vao_ != 0) {
            glDeleteVertexArrays(1, &vao_);
            vao_ = 0;
        }
        for (const auto& kv : programs_) {
            if (kv.second.id != 0) glDeleteProgram(kv.second.id);
        }
        programs_.clear();
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    if (display_ != EGL_NO_DISPLAY) {
        if (pbuffer_ != EGL_NO_SURFACE) {
            eglDestroySurface(display_, pbuffer_);
            pbuffer_ = EGL_NO_SURFACE;
        }
        if (context_ != EGL_NO_CONTEXT) {
            eglDestroyContext(display_, context_);
            context_ = EGL_NO_CONTEXT;
        }
        eglTerminate(display_);
        display_ = EGL_NO_DISPLAY;
    }
    config_ = nullptr;
}

} // namespace astra::xrplayer
