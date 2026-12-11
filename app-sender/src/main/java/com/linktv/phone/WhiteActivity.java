package com.linktv.phone;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

/**
 * 标定页:全屏白底,四边 10dp 彩条(上红/下蓝/左绿/右黄)。
 * 投到电视后测量各彩条位置,即可精确判定捕获/显示链路的边界行为。
 */
public class WhiteActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.WHITE);
        int s = dp(10);
        strip(root, Color.RED, s, ViewGroup.LayoutParams.MATCH_PARENT, s,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.TOP);
        strip(root, Color.BLUE, s, ViewGroup.LayoutParams.MATCH_PARENT, s,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.BOTTOM);
        strip(root, Color.GREEN, ViewGroup.LayoutParams.MATCH_PARENT, s,
                ViewGroup.LayoutParams.MATCH_PARENT, s, Gravity.LEFT);
        strip(root, Color.YELLOW, ViewGroup.LayoutParams.MATCH_PARENT, s,
                ViewGroup.LayoutParams.MATCH_PARENT, s, Gravity.RIGHT);
        setContentView(root);
    }

    private void strip(FrameLayout root, int color, int w, int h, int ml, int mt, int gravity) {
        View v = new View(this);
        v.setBackgroundColor(color);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
        p.gravity = gravity;
        root.addView(v, p);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
