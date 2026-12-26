package ru.miacomsoft.cv60.ui;

import android.app.Activity;
import android.content.pm.ActivityInfo;

/**
 * Keeps the original landscape layout on tablets/TV boxes and follows the
 * physical orientation on phones.
 */
public final class OrientationSupport {
    private static final int TABLET_SMALLEST_WIDTH_DP = 600;

    private OrientationSupport() {
    }

    public static void apply(Activity activity) {
        boolean tablet = activity.getResources().getConfiguration()
                .smallestScreenWidthDp >= TABLET_SMALLEST_WIDTH_DP;
        activity.setRequestedOrientation(tablet
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
    }
}
