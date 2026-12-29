/*
 * card_bg_blur_jni.cpp — C++ 离屏高速盒式模糊（O(W*H) 滑动窗口算法，与半径无关）
 *
 * 用途：为听歌识曲层叠卡片生成高质量模糊背景纹理，对比纯 Kotlin 嵌套循环实现；
 * 仅处理 ARGB int 数组，不依赖任何额外 DLL（随 kugou_bridge.dll 一起编译）。
 * 许可证：MIT（本项目自有实现）。
 */
#include <jni.h>
#include <algorithm>
#include <vector>
#include <cstdint>

namespace {

inline void boxBlurH(const uint32_t* src, uint32_t* dst, int w, int h, int radius) {
    if (w <= 0 || h <= 0 || radius <= 0) {
        std::copy(src, src + (size_t)w * (size_t)h, dst);
        return;
    }
    const int div = radius * 2 + 1;
    for (int y = 0; y < h; ++y) {
        const uint32_t* row = src + y * w;
        uint32_t* outRow = dst + y * w;
        int aSum = 0, rSum = 0, gSum = 0, bSum = 0;

        for (int k = -radius; k <= radius; ++k) {
            const int sx = std::clamp(k, 0, w - 1);
            const uint32_t p = row[sx];
            aSum += (int)((p >> 24) & 0xFF);
            rSum += (int)((p >> 16) & 0xFF);
            gSum += (int)((p >> 8) & 0xFF);
            bSum += (int)(p & 0xFF);
        }

        for (int x = 0; x < w; ++x) {
            outRow[x] = ((uint32_t)(aSum / div) << 24) |
                        ((uint32_t)(rSum / div) << 16) |
                        ((uint32_t)(gSum / div) << 8) |
                        ((uint32_t)(bSum / div));

            const int addX = std::clamp(x + radius + 1, 0, w - 1);
            const int subX = std::clamp(x - radius, 0, w - 1);
            const uint32_t pAdd = row[addX];
            const uint32_t pSub = row[subX];
            aSum += (int)((pAdd >> 24) & 0xFF) - (int)((pSub >> 24) & 0xFF);
            rSum += (int)((pAdd >> 16) & 0xFF) - (int)((pSub >> 16) & 0xFF);
            gSum += (int)((pAdd >> 8) & 0xFF) - (int)((pSub >> 8) & 0xFF);
            bSum += (int)(pAdd & 0xFF) - (int)(pSub & 0xFF);
        }
    }
}

inline void boxBlurV(const uint32_t* src, uint32_t* dst, int w, int h, int radius) {
    if (w <= 0 || h <= 0 || radius <= 0) {
        std::copy(src, src + (size_t)w * (size_t)h, dst);
        return;
    }
    const int div = radius * 2 + 1;
    for (int x = 0; x < w; ++x) {
        int aSum = 0, rSum = 0, gSum = 0, bSum = 0;

        for (int k = -radius; k <= radius; ++k) {
            const int sy = std::clamp(k, 0, h - 1);
            const uint32_t p = src[sy * w + x];
            aSum += (int)((p >> 24) & 0xFF);
            rSum += (int)((p >> 16) & 0xFF);
            gSum += (int)((p >> 8) & 0xFF);
            bSum += (int)(p & 0xFF);
        }

        for (int y = 0; y < h; ++y) {
            dst[y * w + x] = ((uint32_t)(aSum / div) << 24) |
                             ((uint32_t)(rSum / div) << 16) |
                             ((uint32_t)(gSum / div) << 8) |
                             ((uint32_t)(bSum / div));

            const int addY = std::clamp(y + radius + 1, 0, h - 1);
            const int subY = std::clamp(y - radius, 0, h - 1);
            const uint32_t pAdd = src[addY * w + x];
            const uint32_t pSub = src[subY * w + x];
            aSum += (int)((pAdd >> 24) & 0xFF) - (int)((pSub >> 24) & 0xFF);
            rSum += (int)((pAdd >> 16) & 0xFF) - (int)((pSub >> 16) & 0xFF);
            gSum += (int)((pAdd >> 8) & 0xFF) - (int)((pSub >> 8) & 0xFF);
            bSum += (int)(pAdd & 0xFF) - (int)(pSub & 0xFF);
        }
    }
}

} // namespace

extern "C" {

JNIEXPORT jintArray JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nBoxBlurArgb(
    JNIEnv* env,
    jclass,
    jintArray srcArray,
    jint width,
    jint height,
    jint radius,
    jint passes
) {
    if (srcArray == nullptr || width <= 0 || height <= 0 || radius <= 0 || passes <= 0) {
        return nullptr;
    }
    const jsize count = width * height;
    if (env->GetArrayLength(srcArray) < count) {
        return nullptr;
    }
    const int safePasses = std::clamp((int)passes, 1, 5);
    const int safeRadius = std::clamp((int)radius, 1, 64);

    std::vector<uint32_t> bufA((size_t)count);
    std::vector<uint32_t> bufB((size_t)count);
    env->GetIntArrayRegion(srcArray, 0, count, reinterpret_cast<jint*>(bufA.data()));

    for (int p = 0; p < safePasses; ++p) {
        boxBlurH(bufA.data(), bufB.data(), width, height, safeRadius);
        boxBlurV(bufB.data(), bufA.data(), width, height, safeRadius);
    }

    jintArray out = env->NewIntArray(count);
    if (out != nullptr) {
        env->SetIntArrayRegion(out, 0, count, reinterpret_cast<const jint*>(bufA.data()));
    }
    return out;
}

} // extern "C"
