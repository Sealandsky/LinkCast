package com.linktv.phone;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity implements ScreenCastService.Listener {

    private static final int REQUEST_CAPTURE = 1;
    private static final int REQUEST_NOTIFICATIONS = 2;

    private MediaProjectionManager projectionManager;
    private EditText ipInput;
    private EditText pinInput;
    private CheckBox audioToggle;
    private CheckBox muteToggle;
    private Button castButton;
    private TextView statusView;
    private String pendingHost;
    private int pendingPin;
    private boolean casting = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectionManager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        int pad = dp(24);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("LinkCast 发送端");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setGravity(Gravity.CENTER);

        ipInput = new EditText(this);
        ipInput.setHint("电视 IP 地址");
        ipInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);

        Button scanButton = new Button(this);
        scanButton.setText("扫描局域网接收端");
        scanButton.setAllCaps(false);
        scanButton.setOnClickListener(v -> scanDevices());

        pinInput = new EditText(this);
        pinInput.setHint("配对码(扫描后自动填入)");
        pinInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);

        audioToggle = new CheckBox(this);
        audioToggle.setText("同时投屏手机声音");
        audioToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        audioToggle.setChecked(true);
        audioToggle.setOnCheckedChangeListener((b, on) -> {
            // 投屏中实时开关;未投屏时记录意图,下次开始投屏时生效
            Intent i = new Intent(this, ScreenCastService.class)
                    .setAction(ScreenCastService.ACTION_AUDIO)
                    .putExtra(ScreenCastService.EXTRA_AUDIO_ON, on);
            startService(i);
            // 声音投屏关闭时,手机静音无意义,联动禁用并解除静音
            muteToggle.setEnabled(on);
            if (!on && muteToggle.isChecked()) {
                muteToggle.setChecked(false); // 触发监听 → 解除静音
            }
        });

        muteToggle = new CheckBox(this);
        muteToggle.setText("手机静音(声音只从电视出)");
        muteToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        muteToggle.setEnabled(false);
        muteToggle.setOnCheckedChangeListener((b, mute) -> setPhoneMediaMuted(mute));

        castButton = new Button(this);
        castButton.setText("开始投屏");
        castButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        castButton.setOnClickListener(v -> toggle());

        statusView = new TextView(this);
        statusView.setText("就绪");
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(0, dp(16), 0, 0);

        LinearLayout.LayoutParams match = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        root.addView(title, match);
        root.addView(ipInput, match);
        root.addView(scanButton, match);
        root.addView(pinInput, match);
        root.addView(audioToggle, match);
        root.addView(muteToggle, match);
        root.addView(castButton, match);
        root.addView(statusView, match);

        // 悬浮窗授权:1px 损伤发生器需要它,防止旋转/静止后电视锁存旧帧
        Button overlayButton = new Button(this);
        overlayButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        overlayButton.setAllCaps(false);
        root.addView(overlayButton, match);
        updateOverlayButton(overlayButton);
        overlayButton.setOnClickListener(v -> {
            if (android.provider.Settings.canDrawOverlays(this)) {
                updateOverlayButton(overlayButton);
                return;
            }
            Intent intent = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        });

        setContentView(root);
        // 状态栏 inset 供投屏协议上报(ColorOS 捕获不含状态栏区域,渲染为黑)
        root.post(() -> {
            android.view.WindowInsets wi = root.getRootWindowInsets();
            if (wi != null) {
                ScreenCastService.insetTop =
                        wi.getInsets(android.view.WindowInsets.Type.statusBars()).top;
            }
        });

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
        }
    }

    private void updateOverlayButton(Button overlayButton) {
        boolean granted = android.provider.Settings.canDrawOverlays(this);
        overlayButton.setText(granted ? "悬浮窗已授权(防旋转卡帧)"
                : "点此授权悬浮窗(防止旋转后画面卡住)");
        overlayButton.setEnabled(!granted);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ScreenCastService.setListener(this);
        // 旋转会重建 Activity,按钮状态从服务同步,避免"显示开始投屏但实际在投"
        casting = ScreenCastService.isCasting();
        castButton.setText(casting ? "停止投屏" : "开始投屏");
    }

    @Override
    protected void onPause() {
        ScreenCastService.setListener(null);
        super.onPause();
    }

    /** 静音/解除手机媒体流(实测 ColorOS 捕获在音量应用之前,静音不影响电视声音)。 */
    private void setPhoneMediaMuted(boolean mute) {
        android.media.AudioManager am = getSystemService(android.media.AudioManager.class);
        boolean now = am.isStreamMute(android.media.AudioManager.STREAM_MUSIC);
        if (now != mute) {
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                    mute ? android.media.AudioManager.ADJUST_MUTE
                            : android.media.AudioManager.ADJUST_UNMUTE,
                    0);
        }
        if (statusView != null && casting) {
            setStatus(mute ? "已静音手机,声音仅从电视出" : "就绪");
        }
    }

    /** 后台扫描局域网接收端，找到后自动填入 IP 与配对码。 */
    private void scanDevices() {
        setStatus("扫描中…");
        new Thread(() -> {
            final java.util.List<DiscoveryCodec.Device> devices =
                    DeviceDiscovery.scan(this, 1500);
            runOnUiThread(() -> {
                if (devices.isEmpty()) {
                    setStatus("未发现接收端，请确认两端同网段且接收端已打开");
                    return;
                }
                DiscoveryCodec.Device first = devices.get(0);
                ipInput.setText(first.ip);
                pinInput.setText(String.valueOf(first.pin));
                setStatus(devices.size() > 1
                        ? "发现 " + devices.size() + " 个接收端，已选 " + first.ip
                        : "已发现 " + first.ip + "，配对码已填入");
            });
        }, "LinkCast-Discovery").start();
    }

    private void toggle() {
        if (casting) {
            startService(new Intent(this, ScreenCastService.class).setAction(ScreenCastService.ACTION_STOP));
            casting = false;
            castButton.setText("开始投屏");
            setStatus("已停止");
            setPhoneMediaMuted(false); // 停止投屏自动恢复手机声音
            return;
        }
        String host = ipInput.getText().toString().trim();
        if (host.isEmpty()) {
            setStatus("请先扫描或填写接收端 IP");
            return;
        }
        String pinText = pinInput.getText().toString().trim();
        int pin = 0;
        if (!pinText.isEmpty()) {
            try {
                pin = Integer.parseInt(pinText);
            } catch (NumberFormatException e) {
                setStatus("配对码必须是数字");
                return;
            }
        }
        pendingHost = host;
        pendingPin = pin;
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQUEST_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_CAPTURE) {
            return;
        }
        if (resultCode != RESULT_OK || data == null) {
            setStatus("未授权屏幕录制");
            return;
        }
        Intent service = new Intent(this, ScreenCastService.class)
                .putExtra(ScreenCastService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(ScreenCastService.EXTRA_RESULT_DATA, data)
                .putExtra(ScreenCastService.EXTRA_HOST, pendingHost)
                .putExtra(ScreenCastService.EXTRA_PIN, pendingPin)
                .putExtra(ScreenCastService.EXTRA_AUDIO_ON, audioToggle.isChecked());
        startForegroundService(service);
        casting = true;
        castButton.setText("停止投屏");
        setStatus("启动中…");
    }

    @Override
    public void onStatus(final String message) {
        runOnUiThread(() -> setStatus(message));
    }

    private void setStatus(String message) {
        if (statusView != null) {
            statusView.setText(message);
        }
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
    }
}
