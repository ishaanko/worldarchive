package dev.ishaanko.worldarchive.ui.model;

public final class ScreenGeometry {
    private ScreenGeometry() {
    }

    public static int contentWidth(int screenWidth, int min, int max, int margin) {
        return Math.min(max, Math.max(min, screenWidth - margin));
    }

    public static int centerX(int screenWidth, int contentWidth) {
        return (screenWidth - contentWidth) / 2;
    }

    public static int anchorMiddle(int minY, int screenHeight, int offset) {
        return Math.max(minY, screenHeight / 2 + offset);
    }
}
