package com.linktv.phone;

import android.app.Activity;
import android.os.Bundle;

/** 调试用:横屏锁定页。adb 启动它即可强制系统旋转,用于验证旋转重建链路。 */
public class FakeLandscapeActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
    }
}
