package com.jkc.remote.simple;

/**
 * 纯计算：视频画面全屏适配，不拉伸。比例接近时等比 cover 铺满到屏幕/挖孔边缘，
 * 比例差距大时退回 fitCenter。可被 JVM 单元测试直接覆盖。
 */
public final class ViewportFit {
    private ViewportFit() {}

    public static int[] fit(int rootW, int rootH, int videoW, int videoH) {
        if (rootW <= 0 || rootH <= 0) return new int[]{0, 0};
        if (videoW <= 0 || videoH <= 0) return new int[]{rootW, rootH};
        double scale = Math.min((double) rootW / videoW, (double) rootH / videoH);
        int w = (int) Math.round(videoW * scale);
        int h = (int) Math.round(videoH * scale);
        if (w < 1) w = 1;
        if (h < 1) h = 1;
        if (w > rootW) w = rootW;
        if (h > rootH) h = rootH;
        return new int[]{w, h};
    }

    /** 允许用“等比铺满（cover，裁掉极少量边缘）”替代留黑边的最大裁切比例（每个方向）。 */
    private static final double MAX_COVER_CROP = 0.06;

    /**
     * 全屏铺满根容器（包含挖孔/摄像头区域，不预留安全区黑边）。
     * 当视频与屏幕宽高比很接近（等比放大铺满时每边裁掉的画面不超过 6%）时用 cover：
     * 保持宽高比、铺满整屏、不留任何黑边（返回的 left/top 可能为负，表示画面略超出屏幕边缘被裁掉）；
     * 宽高比差得多（例如 16:9 视频放在 20:9 屏幕）时退回 fitCenter，避免裁掉过多内容。
     * 返回 {left, top, width, height}。
     */
    public static int[] fullPlace(int rootW, int rootH, int videoW, int videoH) {
        if (rootW <= 0 || rootH <= 0) return new int[]{0, 0, 0, 0};
        if (videoW <= 0 || videoH <= 0) return new int[]{0, 0, rootW, rootH};
        double coverScale = Math.max((double) rootW / videoW, (double) rootH / videoH);
        double visibleW = rootW / coverScale;
        double visibleH = rootH / coverScale;
        double cropX = Math.max(0.0, (videoW - visibleW) / videoW);
        double cropY = Math.max(0.0, (videoH - visibleH) / videoH);
        if (cropX <= MAX_COVER_CROP && cropY <= MAX_COVER_CROP) {
            int w = (int) Math.ceil(videoW * coverScale - 1e-6);
            int h = (int) Math.ceil(videoH * coverScale - 1e-6);
            if (w < rootW) w = rootW;
            if (h < rootH) h = rootH;
            int left = (rootW - w) / 2;
            int top = (rootH - h) / 2;
            return new int[]{left, top, w, h};
        }
        int[] fit = fit(rootW, rootH, videoW, videoH);
        return new int[]{(rootW - fit[0]) / 2, (rootH - fit[1]) / 2, fit[0], fit[1]};
    }
}
