// YUV → ARGB 的 JNI 桥。原来这里是 Java 逐像素循环（每帧 528k 像素 × 3 次 ByteBuffer.get），
// 实测 15 ms/帧；改走 libyuv 的 NEON 内核后目标 1~2 ms。
// 返回值：0=成功，1=参数不可用（调用方退回 Java 循环），2=像素步长不支持快速路径。
#include <jni.h>
#include <stdint.h>

#include "libyuv.h"

extern "C" JNIEXPORT jint JNICALL
Java_com_example_carwithin_vendor_media_YuvConverter_convert(
        JNIEnv *env, jclass /* clazz */,
        jobject yBuffer, jint yStride, jint yPixelStride, jint yOffset,
        jobject uBuffer, jint uStride, jint uPixelStride, jint uOffset,
        jobject vBuffer, jint vStride, jint vPixelStride, jint vOffset,
        jobject outBuffer, jint width, jint height, jint order) {
    uint8_t *y = static_cast<uint8_t *>(env->GetDirectBufferAddress(yBuffer));
    uint8_t *u = static_cast<uint8_t *>(env->GetDirectBufferAddress(uBuffer));
    uint8_t *v = static_cast<uint8_t *>(env->GetDirectBufferAddress(vBuffer));
    uint8_t *dst = static_cast<uint8_t *>(env->GetDirectBufferAddress(outBuffer));
    if (y == nullptr || u == nullptr || v == nullptr || dst == nullptr) {
        return 1;
    }
    if (width <= 0 || height <= 0 || yStride < width) {
        return 1;
    }

    // 解码器输出的 Y 平面步长一般就是行宽；非 1 的像素步长（少见）交给 Java 兜底。
    if (yPixelStride != 1) {
        return 2;
    }

    y += yOffset;

    int ret;
    if (uPixelStride > 1) {
        // 半平面（NV12/NV21）：U、V 交织在同一个平面里，靠地址先后判断谁是第一个字节。
        bool uFirst = u < v;
        uint8_t *uv = uFirst ? u + uOffset : v + vOffset;
        int uvStride = uFirst ? uStride : vStride;
        if (order == 1) {
            ret = uFirst
                  ? libyuv::NV12ToABGR(y, yStride, uv, uvStride, dst, width * 4, width, height)
                  : libyuv::NV21ToABGR(y, yStride, uv, uvStride, dst, width * 4, width, height);
        } else {
            ret = uFirst
                  ? libyuv::NV12ToARGB(y, yStride, uv, uvStride, dst, width * 4, width, height)
                  : libyuv::NV21ToARGB(y, yStride, uv, uvStride, dst, width * 4, width, height);
        }
    } else {
        // 三平面（I420）：两路色度各自连续，步长必须是 1 才能走这个内核。
        if (uPixelStride != 1 || vPixelStride != 1) {
            return 2;
        }
        ret = order == 1
              ? libyuv::I420ToABGR(y, yStride,
                                   u + uOffset, uStride,
                                   v + vOffset, vStride,
                                   dst, width * 4, width, height)
              : libyuv::I420ToARGB(y, yStride,
                                   u + uOffset, uStride,
                                   v + vOffset, vStride,
                                   dst, width * 4, width, height);
    }
    return ret == 0 ? 0 : 2;
}
