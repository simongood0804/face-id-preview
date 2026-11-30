#include <jni.h>
#include <android/hardware_buffer_jni.h>
#include <android/log.h>
#include <cstdint>
#include <cstdlib>
#include <cstring>

#include "ahardwarebuffer_util.h"

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

#define LOG_TAG "HWBufferReader"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

/// BT.601 有限范围 YUV→RGB 系数（与旧 Kotlin 实现逐位一致，保证输出不变）。
constexpr int COEF_Y = 298;
constexpr int COEF_R_V = 409;
constexpr int COEF_G_U = 100;
constexpr int COEF_G_V = 208;
constexpr int COEF_B_U = 516;

inline uint8_t clamp_u8(int v) {
    return v < 0 ? 0 : (v > 255 ? 255 : static_cast<uint8_t>(v));
}

#if defined(__aarch64__)

/// s32 结果打包回 u8x8（先饱和到 s16，再无符号饱和到 u8）。
inline uint8x8_t pack_u8(int32x4_t lo, int32x4_t hi) {
    int16x8_t s16 = vcombine_s16(vqmovn_s32(lo), vqmovn_s32(hi));
    return vqmovun_s16(s16);
}

/**
 * 一次处理 16 个像素（源 32 字节，输出 48 字节）。
 *
 * UYVY 布局 [U][Y0][V][Y1]：vld4_u8 反交织后得到 U(8)、Y0(8)、V(8)、Y1(8)，
 * 即 8 组 U/V + 16 个 Y。32 位定点与标量实现完全一致。
 */
inline void convert16(const uint8_t* src, uint8_t* dst) {
    uint8x8x4_t v = vld4_u8(src);  // [U][Y0][V][Y1]

    const int32x4_t k128 = vdupq_n_s32(128);

    int32x4_t u_lo = vreinterpretq_s32_u32(vmovl_u16(vget_low_u16(vmovl_u8(v.val[0]))));
    int32x4_t u_hi = vreinterpretq_s32_u32(vmovl_u16(vget_high_u16(vmovl_u8(v.val[0]))));
    int32x4_t v_lo = vreinterpretq_s32_u32(vmovl_u16(vget_low_u16(vmovl_u8(v.val[2]))));
    int32x4_t v_hi = vreinterpretq_s32_u32(vmovl_u16(vget_high_u16(vmovl_u8(v.val[2]))));
    int32x4_t y0_lo = vreinterpretq_s32_u32(vmovl_u16(vget_low_u16(vmovl_u8(v.val[1]))));
    int32x4_t y0_hi = vreinterpretq_s32_u32(vmovl_u16(vget_high_u16(vmovl_u8(v.val[1]))));
    int32x4_t y1_lo = vreinterpretq_s32_u32(vmovl_u16(vget_low_u16(vmovl_u8(v.val[3]))));
    int32x4_t y1_hi = vreinterpretq_s32_u32(vmovl_u16(vget_high_u16(vmovl_u8(v.val[3]))));

    u_lo = vsubq_s32(u_lo, k128);
    u_hi = vsubq_s32(u_hi, k128);
    v_lo = vsubq_s32(v_lo, k128);
    v_hi = vsubq_s32(v_hi, k128);

    const int32x4_t k298 = vdupq_n_s32(COEF_Y);
    const int32x4_t k16 = vdupq_n_s32(16);

    int32x4_t c0_lo = vmulq_s32(vsubq_s32(y0_lo, k16), k298);
    int32x4_t c0_hi = vmulq_s32(vsubq_s32(y0_hi, k16), k298);
    int32x4_t c1_lo = vmulq_s32(vsubq_s32(y1_lo, k16), k298);
    int32x4_t c1_hi = vmulq_s32(vsubq_s32(y1_hi, k16), k298);

    // R = (298*C + 409*E + 128) >> 8
    int32x4_t r0_lo = vshrq_n_s32(vaddq_s32(vaddq_s32(c0_lo, vmulq_n_s32(v_lo, COEF_R_V)), k128), 8);
    int32x4_t r0_hi = vshrq_n_s32(vaddq_s32(vaddq_s32(c0_hi, vmulq_n_s32(v_hi, COEF_R_V)), k128), 8);
    int32x4_t r1_lo = vshrq_n_s32(vaddq_s32(vaddq_s32(c1_lo, vmulq_n_s32(v_lo, COEF_R_V)), k128), 8);
    int32x4_t r1_hi = vshrq_n_s32(vaddq_s32(vaddq_s32(c1_hi, vmulq_n_s32(v_hi, COEF_R_V)), k128), 8);

    // G = (298*C - 100*D - 208*E + 128) >> 8
    int32x4_t g0_lo = vshrq_n_s32(vaddq_s32(vsubq_s32(vsubq_s32(c0_lo, vmulq_n_s32(u_lo, COEF_G_U)),
                                                    vmulq_n_s32(v_lo, COEF_G_V)), k128), 8);
    int32x4_t g0_hi = vshrq_n_s32(vaddq_s32(vsubq_s32(vsubq_s32(c0_hi, vmulq_n_s32(u_hi, COEF_G_U)),
                                                    vmulq_n_s32(v_hi, COEF_G_V)), k128), 8);
    int32x4_t g1_lo = vshrq_n_s32(vaddq_s32(vsubq_s32(vsubq_s32(c1_lo, vmulq_n_s32(u_lo, COEF_G_U)),
                                                    vmulq_n_s32(v_lo, COEF_G_V)), k128), 8);
    int32x4_t g1_hi = vshrq_n_s32(vaddq_s32(vsubq_s32(vsubq_s32(c1_hi, vmulq_n_s32(u_hi, COEF_G_U)),
                                                    vmulq_n_s32(v_hi, COEF_G_V)), k128), 8);

    // B = (298*C + 516*D + 128) >> 8
    int32x4_t b0_lo = vshrq_n_s32(vaddq_s32(vaddq_s32(c0_lo, vmulq_n_s32(u_lo, COEF_B_U)), k128), 8);
    int32x4_t b0_hi = vshrq_n_s32(vaddq_s32(vaddq_s32(c0_hi, vmulq_n_s32(u_hi, COEF_B_U)), k128), 8);
    int32x4_t b1_lo = vshrq_n_s32(vaddq_s32(vaddq_s32(c1_lo, vmulq_n_s32(u_lo, COEF_B_U)), k128), 8);
    int32x4_t b1_hi = vshrq_n_s32(vaddq_s32(vaddq_s32(c1_hi, vmulq_n_s32(u_hi, COEF_B_U)), k128), 8);

    uint8x8_t r0 = pack_u8(r0_lo, r0_hi);
    uint8x8_t r1 = pack_u8(r1_lo, r1_hi);
    uint8x8_t g0 = pack_u8(g0_lo, g0_hi);
    uint8x8_t g1 = pack_u8(g1_lo, g1_hi);
    uint8x8_t b0 = pack_u8(b0_lo, b0_hi);
    uint8x8_t b1 = pack_u8(b1_lo, b1_hi);

    uint8x16x3_t out;
    out.val[0] = vcombine_u8(vzip1_u8(r0, r1), vzip2_u8(r0, r1));
    out.val[1] = vcombine_u8(vzip1_u8(g0, g1), vzip2_u8(g0, g1));
    out.val[2] = vcombine_u8(vzip1_u8(b0, b1), vzip2_u8(b0, b1));
    vst3q_u8(dst, out);
}

#endif  // __aarch64__

/// 一帧 UYVY → RGB888（dst 需 width*height*3 字节）。
void uyvyToRgb888(const uint8_t* src, int srcStrideBytes, uint8_t* dst,
                  int width, int height) {
    for (int y = 0; y < height; ++y) {
        const uint8_t* s = src + static_cast<size_t>(y) * srcStrideBytes;
        uint8_t* d = dst + static_cast<size_t>(y) * width * 3;
        int x = 0;
#if defined(__aarch64__)
        for (; x + 16 <= width; x += 16) {
            convert16(s + static_cast<size_t>(x) * 2, d + static_cast<size_t>(x) * 3);
        }
#endif
        for (; x + 2 <= width; x += 2) {
            const size_t si = static_cast<size_t>(x) * 2;
            const int u = s[si];
            const int y0 = s[si + 1];
            const int v = s[si + 2];
            const int y1 = s[si + 3];
            const int du = u - 128;
            const int dv = v - 128;

            const int c0 = (y0 - 16) * COEF_Y;
            d[x * 3 + 0] = clamp_u8((c0 + COEF_R_V * dv + 128) >> 8);
            d[x * 3 + 1] = clamp_u8((c0 - COEF_G_U * du - COEF_G_V * dv + 128) >> 8);
            d[x * 3 + 2] = clamp_u8((c0 + COEF_B_U * du + 128) >> 8);

            const int c1 = (y1 - 16) * COEF_Y;
            d[x * 3 + 3] = clamp_u8((c1 + COEF_R_V * dv + 128) >> 8);
            d[x * 3 + 4] = clamp_u8((c1 - COEF_G_U * du - COEF_G_V * dv + 128) >> 8);
            d[x * 3 + 5] = clamp_u8((c1 + COEF_B_U * du + 128) >> 8);
        }
    }
}

}  // namespace

extern "C" {

/**
 * 读取相机 HardwareBuffer 并直接转换为 RGB888（UYVY → RGB，NEON）。
 *
 * 与旧「先 memcpy 出 UYVY 到 Java，再在算法线程用 Kotlin 逐像素转 RGB」相比：
 * - 不再分配 width*height*2 的 UYVY Java 数组（省一次大块分配 + GC 压力）；
 * - 转换由 NEON 完成（标量 ~33ms → ~10ms），且算法线程不再被转换占用。
 *
 * 返回 width*height*3 的 RGB888；黑帧返回 null。
 */
JNIEXPORT jbyteArray JNICALL
Java_com_skyworth_faceid_core_NativeFrameReader_nativeReadHardwareBufferRgb(
    JNIEnv *env, jclass /*clazz*/,
    jobject hw_buffer, jint width, jint height) {

    AHardwareBuffer *native_buf = AHardwareBuffer_fromHardwareBuffer(env, hw_buffer);
    if (!native_buf) { LOGE("fromHB failed"); return nullptr; }

    AHardwareBuffer_acquire(native_buf);

    void *data = nullptr;
    int ret = AHardwareBuffer_lock(native_buf,
                                   AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
                                   -1, nullptr, &data);
    if (ret != 0) {
        AHardwareBuffer_release(native_buf);
        LOGE("lock failed: %d", ret);
        return nullptr;
    }

    // 相机帧为 UYVY（2 字节/像素）。
    //
    // 关键：AHardwareBuffer 的**分配高度**可能远大于**有效图像高度**
    // （真机实测 1600x3900 的 buffer 里只装了 1600x1300 的画面，有效画面在顶部）。
    // 所以调用方传入的 width/height 是**有效图像尺寸**，这里只读前 height 行，
    // 每行只取 width*2 字节；行间距按 buffer 的真实 stride 走（可能含对齐填充）。
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(native_buf, &desc);
    const int srcStrideBytes = hbRowStrideBytes(desc);

    int rows = height;
    if (srcStrideBytes <= 0 || width <= 0 || height <= 0) {
        AHardwareBuffer_unlock(native_buf, nullptr);
        AHardwareBuffer_release(native_buf);
        LOGE("bad geometry: %dx%d stride=%d", width, height, srcStrideBytes);
        return nullptr;
    }
    if (static_cast<unsigned int>(rows) > desc.height) {
        LOGW("requested %d rows but buffer height=%u, clamping", rows, desc.height);
        rows = static_cast<int>(desc.height);
    }

    const uint8_t *src = static_cast<const uint8_t *>(data);

    // 黑帧检测：采样中心 3x3 的 Y0（亮度）分量（UYVY 布局 [U][Y0][V][Y1]）。
    bool is_black = true;
    const int cy = rows / 2;
    const int cx = width / 2;
    for (int dy = -1; dy <= 1 && is_black; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            const int row = cy + dy;
            const int col = cx + dx;
            if (row < 0 || row >= rows || col < 0 || col >= width) continue;
            const uint8_t *p = src + static_cast<size_t>(row) * srcStrideBytes +
                               static_cast<size_t>(col) * 2;
            if (p[1] > 10) { is_black = false; break; }
        }
    }

    jbyteArray result = env->NewByteArray(static_cast<jsize>(width) * height * 3);
    if (!result) {
        AHardwareBuffer_unlock(native_buf, nullptr);
        AHardwareBuffer_release(native_buf);
        return nullptr;
    }

    // Critical 访问：直接拿到 Java 数组的连续内存（pinned），避免
    // GetByteArrayElements 的「拷入 + 拷回」两次 6MB 级内存搬运。
    auto *dst = static_cast<uint8_t *>(env->GetPrimitiveArrayCritical(result, nullptr));
    if (!dst) {
        env->DeleteLocalRef(result);
        AHardwareBuffer_unlock(native_buf, nullptr);
        AHardwareBuffer_release(native_buf);
        return nullptr;
    }

    // gralloc 映射在本平台不可缓存：直读转换实测 ~35ms/帧，而先整块拷到普通内存
    // 再 NEON 转换合计 ~22ms（拷贝 ~11ms + 转换 ~10ms），故先拷后转。
    // 缓冲按线程复用：多路相机回调并发时互不踩踏。
    const size_t rowBytes = static_cast<size_t>(width) * 2;
    const size_t total = rowBytes * static_cast<size_t>(rows);
    thread_local uint8_t *s_scratch = nullptr;
    thread_local size_t s_scratch_size = 0;
    if (s_scratch_size < total) {
        free(s_scratch);
        s_scratch = static_cast<uint8_t *>(malloc(total));
        s_scratch_size = s_scratch ? total : 0;
    }

    const uint8_t *cached = src;
    if (s_scratch != nullptr) {
        if (srcStrideBytes == static_cast<int>(rowBytes)) {
            // 行内无填充 → 整块连续，一次 memcpy（比 1300 次逐行拷贝快）
            memcpy(s_scratch, src, total);
        } else {
            for (int y = 0; y < rows; ++y) {
                memcpy(s_scratch + static_cast<size_t>(y) * rowBytes,
                       src + static_cast<size_t>(y) * srcStrideBytes, rowBytes);
            }
        }
        cached = s_scratch;
    }

    uyvyToRgb888(cached, static_cast<int>(rowBytes), dst, width, rows);

    env->ReleasePrimitiveArrayCritical(result, dst, 0);
    AHardwareBuffer_unlock(native_buf, nullptr);
    AHardwareBuffer_release(native_buf);

    if (is_black) {
        LOGW("black frame detected %dx%d, dropping", width, height);
        env->DeleteLocalRef(result);
        return nullptr;
    }
    return result;
}

/**
 * 读取相机 HardwareBuffer 并转换为 RGB888，**写入调用方提供的数组**（RgbFramePool 复用）。
 *
 * 与 [nativeReadHardwareBufferRgb] 的区别：不分配 Java 数组，配合缓冲池可消除
 * 每帧 width*height*3（1600×1300 约 6.2MB）的分配与 GC 压力。
 *
 * @return true 成功；false = 黑帧 / 几何非法 / 数组容量不足。
 */
JNIEXPORT jboolean JNICALL
Java_com_skyworth_faceid_core_NativeFrameReader_nativeReadHardwareBufferRgbInto(
    JNIEnv *env, jclass /*clazz*/,
    jobject hw_buffer, jint width, jint height, jbyteArray out) {

    if (out == nullptr || width <= 0 || height <= 0) return JNI_FALSE;

    AHardwareBuffer *native_buf = AHardwareBuffer_fromHardwareBuffer(env, hw_buffer);
    if (!native_buf) { LOGE("fromHB failed"); return JNI_FALSE; }

    AHardwareBuffer_acquire(native_buf);

    void *data = nullptr;
    int ret = AHardwareBuffer_lock(native_buf,
                                   AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
                                   -1, nullptr, &data);
    if (ret != 0) {
        AHardwareBuffer_release(native_buf);
        LOGE("lock failed: %d", ret);
        return JNI_FALSE;
    }

    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(native_buf, &desc);
    const int srcStrideBytes = hbRowStrideBytes(desc);

    int rows = height;
    if (srcStrideBytes <= 0) {
        AHardwareBuffer_unlock(native_buf, nullptr);
        AHardwareBuffer_release(native_buf);
        LOGE("bad geometry: %dx%d stride=%d", width, height, srcStrideBytes);
        return JNI_FALSE;
    }
    if (static_cast<unsigned int>(rows) > desc.height) {
        LOGW("requested %d rows but buffer height=%u, clamping", rows, desc.height);
        rows = static_cast<int>(desc.height);
    }

    const uint8_t *src = static_cast<const uint8_t *>(data);

    // 黑帧检测（写入前判断，避免白做一次转换）
    bool is_black = true;
    const int cy = rows / 2;
    const int cx = width / 2;
    for (int dy = -1; dy <= 1 && is_black; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            const int row = cy + dy;
            const int col = cx + dx;
            if (row < 0 || row >= rows || col < 0 || col >= width) continue;
            const uint8_t *p = src + static_cast<size_t>(row) * srcStrideBytes +
                               static_cast<size_t>(col) * 2;
            if (p[1] > 10) { is_black = false; break; }
        }
    }
    if (is_black) {
        AHardwareBuffer_unlock(native_buf, nullptr);
        AHardwareBuffer_release(native_buf);
        LOGW("black frame detected %dx%d, dropping", width, height);
        return JNI_FALSE;
    }

    const jsize need = static_cast<jsize>(width) * height * 3;
    if (env->GetArrayLength(out) < need) {
        AHardwareBuffer_unlock(native_buf, nullptr);
        AHardwareBuffer_release(native_buf);
        LOGE("out too small: need=%d cap=%d", need, env->GetArrayLength(out));
        return JNI_FALSE;
    }

    // Critical 访问：直接拿到调用方复用数组的连续内存，零拷贝写入。
    auto *dst = static_cast<uint8_t *>(env->GetPrimitiveArrayCritical(out, nullptr));
    if (!dst) {
        AHardwareBuffer_unlock(native_buf, nullptr);
        AHardwareBuffer_release(native_buf);
        return JNI_FALSE;
    }

    // gralloc 不可缓存：先整块拷到普通内存再 NEON 转换（见上方说明）。
    const size_t rowBytes = static_cast<size_t>(width) * 2;
    const size_t total = rowBytes * static_cast<size_t>(rows);
    thread_local uint8_t *t_scratch = nullptr;
    thread_local size_t t_scratch_size = 0;
    if (t_scratch_size < total) {
        free(t_scratch);
        t_scratch = static_cast<uint8_t *>(malloc(total));
        t_scratch_size = t_scratch ? total : 0;
    }

    const uint8_t *cached = src;
    if (t_scratch != nullptr) {
        if (srcStrideBytes == static_cast<int>(rowBytes)) {
            memcpy(t_scratch, src, total);
        } else {
            for (int y = 0; y < rows; ++y) {
                memcpy(t_scratch + static_cast<size_t>(y) * rowBytes,
                       src + static_cast<size_t>(y) * srcStrideBytes, rowBytes);
            }
        }
        cached = t_scratch;
    }

    uyvyToRgb888(cached, static_cast<int>(rowBytes), dst, width, rows);

    env->ReleasePrimitiveArrayCritical(out, dst, 0);
    AHardwareBuffer_unlock(native_buf, nullptr);
    AHardwareBuffer_release(native_buf);
    return JNI_TRUE;
}

}
