package com.localcast.pro.utils;

import android.content.Context;
import android.graphics.Point;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

/**
 * 获取设备真实物理屏幕尺寸（4K 电视不能只用 DisplayMetrics，否则会是 1080p UI 模式）。
 */
public final class DisplayUtils {

    private DisplayUtils() {}

    public static Point getPhysicalScreenSize(Context context) {
        Point size = new Point();
        Context app = context.getApplicationContext();
        WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) {
            DisplayMetrics dm = app.getResources().getDisplayMetrics();
            size.x = dm.widthPixels;
            size.y = dm.heightPixels;
            return size;
        }

        Display display = wm.getDefaultDisplay();
        if (display == null) {
            DisplayMetrics dm = app.getResources().getDisplayMetrics();
            size.x = dm.widthPixels;
            size.y = dm.heightPixels;
            return size;
        }

        // 先获取当前逻辑旋转方向的真实显示尺寸（用于判断当前是横屏还是竖屏）
        Point rotatedSize = new Point();
        display.getRealSize(rotatedSize);

        // API 23+：优先使用 Display.Mode 物理分辨率（4K 电视常见 3840x2160），
        // 但 Display.Mode 始终返回出厂固定方向，需要与当前屏幕旋转方向对齐。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Display.Mode mode = display.getMode();
            if (mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0) {
                int physW = mode.getPhysicalWidth();
                int physH = mode.getPhysicalHeight();
                int[] aligned = alignOrientation(physW, physH, rotatedSize.x, rotatedSize.y);
                size.x = aligned[0];
                size.y = aligned[1];
                return size;
            }
        }

        size.x = rotatedSize.x;
        size.y = rotatedSize.y;
        if (size.x <= 0 || size.y <= 0) {
            DisplayMetrics dm = app.getResources().getDisplayMetrics();
            size.x = dm.widthPixels;
            size.y = dm.heightPixels;
        }
        return size;
    }

    /** 将固定方向的物理分辨率与当前显示宽高方向对齐。 */
    public static int[] alignOrientation(int physicalW, int physicalH,
                                         int currentW, int currentH) {
        if (physicalW <= 0 || physicalH <= 0 || currentW <= 0 || currentH <= 0) {
            return new int[]{physicalW, physicalH};
        }
        boolean physicalLandscape = physicalW > physicalH;
        boolean currentLandscape = currentW > currentH;
        if (physicalLandscape != currentLandscape) {
            return new int[]{physicalH, physicalW};
        }
        return new int[]{physicalW, physicalH};
    }
}
