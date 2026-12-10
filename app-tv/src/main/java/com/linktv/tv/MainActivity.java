package com.linktv.tv;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.Random;

public class MainActivity extends Activity implements StreamServer.Listener {

    private StreamServer server;
    private AudioServer audioServer;
    private DiscoveryServer discoveryServer;
    private TextView statusView;
    private TextureView textureView;
    private String lanIp = "未获取到网络";
    private int pin;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        lanIp = NetworkHelper.pickLanIp();
        // 每次启动生成 6 位配对码，发送端通过 UDP 发现自动获取并在 TCP 握手时携带
        pin = 100000 + new Random().nextInt(900000);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        TextureView texture = new TextureView(this);
        textureView = texture;
        root.addView(texture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        statusView = new TextView(this);
        statusView.setTextColor(0xFFEAEAEA);
        statusView.setBackgroundColor(0xB3000000);
        statusView.setPadding(56, 44, 56, 44);
        statusView.setTextSize(24);
        statusView.setGravity(Gravity.CENTER);
        root.addView(statusView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        setContentView(root);

        audioServer = new AudioServer(pin);
        audioServer.start();
        discoveryServer = new DiscoveryServer(this, lanIp, pin);
        discoveryServer.start();

        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                if (server == null) {
                    server = new StreamServer(MainActivity.this, new Surface(st), pin);
                    server.start();
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                stopServer();
                st.release();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
        updateStatus("启动中…");
    }

    @Override
    protected void onDestroy() {
        stopServer();
        if (audioServer != null) {
            audioServer.shutdown();
            audioServer = null;
        }
        if (discoveryServer != null) {
            discoveryServer.shutdown();
            discoveryServer = null;
        }
        super.onDestroy();
    }

    @Override
    public void onStatus(final String message) {
        runOnUiThread(() -> {
            // 视频播放中隐藏状态卡避免遮挡;回到等待/断开时恢复显示。
            // 注意:不要在此重置 SurfaceView 布局,会触发 surface 重建,
            // 新会话解码器可能绑到已销毁的旧 Surface 上导致无声无输出。
            if (message.startsWith("等待手机连接") || message.startsWith("连接断开")) {
                if (statusView != null) {
                    statusView.setVisibility(android.view.View.VISIBLE);
                }
            }
            updateStatus(message);
        });
    }

    @SuppressLint("SetTextI18n")
    private void updateStatus(String message) {
        if (statusView != null) {
            statusView.setText("LinkCast 接收端\n" + lanIp + ":" + StreamServer.PORT
                    + "\n配对码 " + pin + "\n\n" + message);
        }
    }

    /** 把解码画面中裁掉顶部后的内容区等比映射到全屏(TextureView 矩阵变换)。 */
    @Override
    public void onVideoSize(final int videoWidth, final int videoHeight, final int cropTop) {
        Log.i("LinkCast", "onVideoSize " + videoWidth + "x" + videoHeight + " crop=" + cropTop);
        runOnUiThread(() -> {
            if (textureView == null || videoWidth <= 0 || videoHeight <= 0) {
                return;
            }
            if (statusView != null && statusView.getVisibility() != android.view.View.GONE) {
                statusView.setVisibility(android.view.View.GONE);
            }
            android.view.ViewGroup parent = (android.view.ViewGroup) textureView.getParent();
            if (parent == null) {
                return;
            }
            int pw = parent.getWidth();
            int ph = parent.getHeight();
            if (pw == 0 || ph == 0) {
                textureView.post(() -> onVideoSize(videoWidth, videoHeight, cropTop));
                return;
            }
            int contentH = videoHeight - Math.max(0, cropTop);
            if (contentH <= 0) {
                contentH = videoHeight;
            }
            // TextureView 默认把整帧拉伸铺满自身(畸变映射)。setTransform 叠加在其上,
            // 故矩阵需:①按真实宽高比求内容区目标尺寸 ②补偿默认拉伸的纵横畸变
            // ③水平居中 ④裁剪偏移 + 垂直居中(横屏内容高度不足时上下等宽黑边)
            float fitW = ph * (float) videoWidth / contentH;
            float fitH = (float) ph;
            if (fitW > pw) {
                fitW = pw;
                fitH = pw * (float) contentH / videoWidth;
            }
            float u = fitW / (float) videoWidth;
            Matrix m = new Matrix();
            m.setScale(fitW / pw, fitH * (float) videoHeight / (contentH * ph));
            float dx = (pw - fitW) / 2f;
            float dy = (ph - fitH) / 2f - cropTop * u;
            m.postTranslate(dx, dy);
            textureView.setTransform(m);
            Log.i("LinkCast", "变换 fitW=" + fitW + " fitH=" + fitH
                    + " scaleX=" + (fitW / pw) + " scaleY=" + (fitH * (float) videoHeight / (contentH * ph))
                    + " parent=" + pw + "x" + ph);
            if (statusView != null) {
                statusView.setVisibility(android.view.View.GONE);
            }
        });
    }

    private void stopServer() {
        if (server != null) {
            server.shutdown();
            server = null;
        }
    }
}
