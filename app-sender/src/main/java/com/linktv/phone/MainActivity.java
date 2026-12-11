package com.linktv.phone;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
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

        setContentView(R.layout.activity_main);
        View root = findViewById(R.id.root);
        ipInput = findViewById(R.id.ip_input);
        pinInput = findViewById(R.id.pin_input);
        audioToggle = findViewById(R.id.audio_toggle);
        muteToggle = findViewById(R.id.mute_toggle);
        castButton = findViewById(R.id.cast_button);
        statusView = findViewById(R.id.status_view);
        Button scanButton = findViewById(R.id.scan_button);
        Button overlayButton = findViewById(R.id.overlay_button);

        scanButton.setOnClickListener(v -> scanDevices());
        castButton.setOnClickListener(v -> toggle());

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
        muteToggle.setOnCheckedChangeListener((b, mute) -> setPhoneMediaMuted(mute));

        // 悬浮窗授权:1px 损伤发生器需要它,防止旋转/静止后电视锁存旧帧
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
        overlayButton.setText(getString(granted ? R.string.overlay_granted
                : R.string.overlay_request));
        overlayButton.setEnabled(!granted);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ScreenCastService.setListener(this);
        // 旋转会重建 Activity,按钮状态从服务同步,避免"显示开始投屏但实际在投"
        casting = ScreenCastService.isCasting();
        castButton.setText(getString(casting ? R.string.action_stop : R.string.action_cast));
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
            setStatus(getString(mute ? R.string.status_muted : R.string.status_ready));
        }
    }

    /** 后台扫描局域网接收端，找到后自动填入 IP 与配对码。 */
    private void scanDevices() {
        setStatus(getString(R.string.status_scanning));
        new Thread(() -> {
            final java.util.List<DiscoveryCodec.Device> devices =
                    DeviceDiscovery.scan(this, 1500);
            runOnUiThread(() -> {
                if (devices.isEmpty()) {
                    setStatus(getString(R.string.status_no_device));
                    return;
                }
                DiscoveryCodec.Device first = devices.get(0);
                ipInput.setText(first.ip);
                pinInput.setText(String.valueOf(first.pin));
                setStatus(devices.size() > 1
                        ? getString(R.string.status_discovered_many, devices.size(), first.ip)
                        : getString(R.string.status_discovered_one, first.ip));
            });
        }, "LinkCast-Discovery").start();
    }

    private void toggle() {
        if (casting) {
            startService(new Intent(this, ScreenCastService.class).setAction(ScreenCastService.ACTION_STOP));
            casting = false;
            castButton.setText(getString(R.string.action_cast));
            setStatus(getString(R.string.status_stopped));
            setPhoneMediaMuted(false); // 停止投屏自动恢复手机声音
            return;
        }
        String host = ipInput.getText().toString().trim();
        if (host.isEmpty()) {
            setStatus(getString(R.string.status_host_empty));
            return;
        }
        String pinText = pinInput.getText().toString().trim();
        int pin = 0;
        if (!pinText.isEmpty()) {
            try {
                pin = Integer.parseInt(pinText);
            } catch (NumberFormatException e) {
                setStatus(getString(R.string.status_pin_invalid));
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
            setStatus(getString(R.string.status_capture_denied));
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
        castButton.setText(getString(R.string.action_stop));
        setStatus(getString(R.string.status_starting));
    }

    @Override
    public void onStatus(final String message) {
        runOnUiThread(() -> setStatus(message));
    }

    private void setStatus(String message) {
        if (statusView != null) {
            statusView.setText(message);
            // 语义色反馈:错误/警告/正常,均满足 AA 对比度
            int color;
            if (message.contains("未发现") || message.contains("请先") || message.contains("必须是")
                    || message.contains("未授权") || message.contains("失败") || message.contains("断开")) {
                color = getColor(R.color.error);
            } else if (message.contains("扫描中") || message.contains("启动中")) {
                color = getColor(R.color.warning);
            } else {
                color = getColor(R.color.on_secondary_container);
            }
            statusView.setTextColor(color);
        }
    }
}
