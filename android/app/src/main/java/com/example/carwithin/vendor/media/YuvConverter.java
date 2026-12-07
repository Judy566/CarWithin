package com.example.carwithin.vendor.media;

import java.nio.ByteBuffer;

/**
 * YUV → ARGB 的加速入口：底层是 libyuv（NEON 汇编），输出直接写进一块本地缓冲，
 * 调用方用 {@code Bitmap.copyPixelsFromBuffer} 落地，省掉 Java 逐像素循环。
 *
 * <p>刻意做成“可以失败”的接口：so 装不上、像素步长不支持、解码器给的缓冲不是直接缓冲，
 * 都返回非 0，让调用方无声退回原来的 Java 实现，不至于因为加速路径把画面弄没。
 */
public final class YuvConverter {

    /** 走加速路径成功。 */
    public static final int OK = 0;
    /** 这一帧走不了加速路径，调用方用 Java 兜底。 */
    public static final int FALLBACK = 2;

    private static final boolean LOADED;

    static {
        boolean loaded;
        try {
            System.loadLibrary("carwithin_yuv");
            loaded = true;
        } catch (Throwable t) {
            loaded = false;
        }
        LOADED = loaded;
    }

    private YuvConverter() {
    }

    public static boolean available() {
        return LOADED;
    }

    /**
     * 把一帧 YUV420（半平面 NV12/NV21 或三平面 I420）转成 ARGB 写进 {@code out}。
     * 所有缓冲必须是直接缓冲；{@code out} 容量需 ≥ width × height × 4。
     */
    public static native int convert(
            ByteBuffer y, int yStride, int yPixelStride, int yOffset,
            ByteBuffer u, int uStride, int uPixelStride, int uOffset,
            ByteBuffer v, int vStride, int vPixelStride, int vOffset,
            ByteBuffer out, int width, int height, int order);

    private static int bitmapOrder = -1;

    /**
     * ARGB_8888 的“内存字节序”在各版本/Skia 实现里不统一，问一次真机比猜可靠：
     * 画一个已知像素（0xFF112233：R=0x11 G=0x22 B=0x33）再原样读回来：
     * 首字节是 0x11 说明内存按 R,G,B,A 排，得用 libyuv 的 ABGR；首字节 0x33 才是 B,G,R,A。
     */
    public static int bitmapByteOrder() {
        if (bitmapOrder >= 0) {
            return bitmapOrder;
        }
        int order = 0;
        try {
            android.graphics.Bitmap probe =
                    android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888);
            probe.setPixels(new int[]{0xFF112233}, 0, 1, 0, 0, 1, 1);
            ByteBuffer buffer = ByteBuffer.allocateDirect(4);
            probe.copyPixelsToBuffer(buffer);
            probe.recycle();
            order = buffer.get(0) == 0x11 ? 1 : 0;
        } catch (Throwable ignored) {
            order = 0;
        }
        bitmapOrder = order;
        return order;
    }
}
