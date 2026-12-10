package com.linktv.tv;

import android.util.Log;

/** 统一日志出口(两端 tag 一致为 LinkCast,便于 adb 过滤)。 */
final class LogUtil {
    private LogUtil() {
    }

    static void i(String message) {
        Log.i("LinkCast", message);
    }
}
