package com.localcast.pro.ui;

import android.annotation.SuppressLint;
import android.graphics.Point;
import android.os.Build;
import android.os.Bundle;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.localcast.pro.LocalCastApplication;
import com.localcast.pro.R;
import com.localcast.pro.core.CastManager;
import com.localcast.pro.core.DeviceManager;
import com.localcast.pro.core.ReceiverManager;
import com.localcast.pro.utils.DisplayUtils;
import com.localcast.pro.utils.NetworkUtils;

import java.util.Locale;

public class ReceiverActivity extends AppCompatActivity implements SurfaceHolder.Callback {

    private View layoutRoot;
    private SurfaceView svDisplay;
    private TextView tvSenderName, tvRecvResolution, tvRecvBitrate, tvRecvLatency;
    private View layoutInfoBar, layoutControlBar;
    private MaterialButton btnDisplayMode, btnStopRecv;

    private CastManager castManager;
    private DeviceManager receiverAdvertiser;
    private int displayMode = ReceiverManager.DISPLAY_MODE_FIT;
    private final String[] modeNames = {"等比缩放", "全屏铺满", "全屏拉伸", "原始尺寸"};

    private GestureDetector gestureDetector;
    private ScaleGestureDetector scaleDetector;
    private float userScale = 1.0f;

    private int videoWidth = 0;
    private int videoHeight = 0;
    private int containerWidth = 0;
    private int containerHeight = 0;
    private int lastLayoutWidth = -1;
    private int lastLayoutHeight = -1;

    private final Runnable hideBars = () -> {
        if (isFullscreenDisplayMode()) return;
        layoutInfoBar.animate().alpha(0f).setDuration(500).start();
        layoutControlBar.animate().alpha(0f).setDuration(500).start();
    };
    private boolean barsVisible = true;

    private boolean isFullscreenDisplayMode() {
        return displayMode == ReceiverManager.DISPLAY_MODE_COVER
                || displayMode == ReceiverManager.DISPLAY_MODE_STRETCH;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_receiver);

        layoutRoot = findViewById(R.id.layout_receiver_root);
        svDisplay = findViewById(R.id.tv_display);
        svDisplay.getHolder().addCallback(this);
        tvSenderName = findViewById(R.id.tv_sender_name);
        tvRecvResolution = findViewById(R.id.tv_recv_resolution);
        tvRecvBitrate = findViewById(R.id.tv_recv_bitrate);
        tvRecvLatency = findViewById(R.id.tv_recv_latency);
        layoutInfoBar = findViewById(R.id.layout_info_bar);
        layoutControlBar = findViewById(R.id.layout_control_bar);
        btnDisplayMode = findViewById(R.id.btn_display_mode);
        btnStopRecv = findViewById(R.id.btn_stop_recv);

        layoutRoot.addOnLayoutChangeListener((v, left, top, right, bottom,
                                              oldLeft, oldTop, oldRight, oldBottom) -> {
            int w = right - left;
            int h = bottom - top;
            if (w > 0 && h > 0 && (w != containerWidth || h != containerHeight)) {
                containerWidth = w;
                containerHeight = h;
                notifyViewSizeChanged(w, h);
                applySurfaceLayout();
            }
        });

        castManager = ((LocalCastApplication) getApplication()).getCastManager();
        if (castManager == null) {
            Toast.makeText(this, "初始化失败，请返回重试", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        setupGestures();
        setupControls();

        String localIp = NetworkUtils.getLocalIpAddress();
        tvSenderName.setText("等待投屏… IP: " + localIp);
        Toast.makeText(this, "等待投屏连接…\n本机IP: " + localIp, Toast.LENGTH_LONG).show();

        castManager.setOnCastStateListener(new CastManager.OnCastStateListener() {
            @Override public void onModeChanged(CastManager.CastMode m) {
                if (m == CastManager.CastMode.IDLE) {
                    runOnUiThread(() -> {
                        if (!isFinishing()) finish();
                    });
                }
            }

            @Override public void onConnected(com.localcast.pro.core.DeviceInfo d) {
                runOnUiThread(() -> tvSenderName.setText("接收自 " + d.getDeviceName()));
            }

            @Override public void onDisconnected(String r) {
                runOnUiThread(() -> {
                    String currentIp = NetworkUtils.getLocalIpAddress();
                    tvSenderName.setText("等待投屏… IP: " + currentIp);
                    Toast.makeText(ReceiverActivity.this,
                            "连接断开，等待发送端重连", Toast.LENGTH_SHORT).show();
                });
            }

            @Override public void onReceiverStats(int fps, int kbps, long ms) {
                runOnUiThread(() -> {
                    tvRecvBitrate.setText(kbps < 100
                            ? kbps + " Kbps"
                            : String.format(Locale.getDefault(), "%.1f Mbps", kbps / 1000.0));
                    tvRecvLatency.setText(ms > 0 ? ms + "ms" : "--");
                    if (ms > 0) {
                        int c = ms <= 50 ? R.color.success : (ms <= 100 ? R.color.warning : R.color.md_error);
                        tvRecvLatency.setTextColor(getColor(c));
                    } else {
                        tvRecvLatency.setTextColor(getColor(R.color.md_primary_container));
                    }
                });
            }

            @Override public void onVideoSizeChanged(int w, int h) {
                runOnUiThread(() -> {
                    videoWidth = w;
                    videoHeight = h;
                    updateResolutionLabel(w, h);
                    applySurfaceLayout();
                });
            }

            @Override public void onDisplaySizeChanged(int w, int h) {
                runOnUiThread(ReceiverActivity.this::applySurfaceLayout);
            }

            @Override public void onDisplayModeChanged(int mode) {
                runOnUiThread(() -> applyDisplayMode(mode));
            }

            @Override public void onSenderStats(int f, int b, long l) {}

            @Override public void onError(String e) {
                runOnUiThread(() -> Toast.makeText(ReceiverActivity.this, e, Toast.LENGTH_LONG).show());
            }
        });

        scheduleHideBars();
        castManager.ensureReceiverReady();
        startReceiverAdvertisement();
    }

    @Override
    public void surfaceCreated(@NonNull SurfaceHolder holder) {
        Surface surface = holder.getSurface();
        if (surface != null && surface.isValid()) {
            castManager.startAsReceiver(surface);
        }
        int[] container = getContainerSize();
        notifyViewSizeChanged(container[0], container[1]);
        applySurfaceLayout();
    }

    @Override
    public void surfaceChanged(@NonNull SurfaceHolder holder, int format, int width, int height) {
        if (containerWidth <= 0 || containerHeight <= 0) {
            int[] container = getContainerSize();
            notifyViewSizeChanged(container[0], container[1]);
        }
    }

    @Override
    public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
        ReceiverManager receiverManager = castManager != null ? castManager.getReceiverManager() : null;
        if (receiverManager != null) {
            receiverManager.setSurface(null);
        }
    }

    private void notifyViewSizeChanged(int width, int height) {
        if (width <= 0 || height <= 0 || castManager == null) return;
        ReceiverManager receiverManager = castManager.getReceiverManager();
        if (receiverManager != null) {
            receiverManager.setViewSize(width, height);
        }
    }

    private int[] getContainerSize() {
        int w = layoutRoot != null ? layoutRoot.getWidth() : 0;
        int h = layoutRoot != null ? layoutRoot.getHeight() : 0;
        if (w <= 0 || h <= 0) {
            w = containerWidth;
            h = containerHeight;
        }
        if (w <= 0 || h <= 0) {
            Point physical = DisplayUtils.getPhysicalScreenSize(this);
            w = physical.x;
            h = physical.y;
        }
        return new int[]{w, h};
    }

    private int[] getVideoBufferSize() {
        int bufferW = videoWidth;
        int bufferH = videoHeight;
        if ((bufferW <= 0 || bufferH <= 0) && castManager != null) {
            bufferW = castManager.getConnectionManager().getNegotiatedWidth();
            bufferH = castManager.getConnectionManager().getNegotiatedHeight();
        }
        return new int[]{bufferW, bufferH};
    }

    private void updateResolutionLabel(int w, int h) {
        if (w <= 0 || h <= 0) return;
        int srcW = castManager != null ? castManager.getConnectionManager().getSenderWidth() : 0;
        int srcH = castManager != null ? castManager.getConnectionManager().getSenderHeight() : 0;
        String codecLabel = castManager != null
                ? com.localcast.pro.utils.CodecUtils.getCodecDisplayLabel(
                        castManager.getConnectionManager().getNegotiatedCodec())
                : "H.264";
        if (srcW > 0 && srcH > 0 && (srcW != w || srcH != h)) {
            tvRecvResolution.setText(codecLabel + " · " + w + "×" + h + " (源" + srcW + "×" + srcH + ")");
        } else {
            tvRecvResolution.setText(codecLabel + " · " + w + "×" + h);
        }
    }

    /**
     * 按显示模式直接调整 SurfaceView 布局宽高，交给 HWC 硬件视频层零拷贝缩放渲染。
     */
    private void applySurfaceLayout() {
        int[] container = getContainerSize();
        int targetW = container[0];
        int targetH = container[1];
        int[] buffer = getVideoBufferSize();
        int bufferW = buffer[0];
        int bufferH = buffer[1];
        if (targetW <= 0 || targetH <= 0) return;

        int layoutW;
        int layoutH;
        if (bufferW <= 0 || bufferH <= 0 || displayMode == ReceiverManager.DISPLAY_MODE_STRETCH) {
            layoutW = targetW;
            layoutH = targetH;
        } else {
            switch (displayMode) {
                case ReceiverManager.DISPLAY_MODE_COVER: {
                    float scale = Math.max((float) targetW / bufferW, (float) targetH / bufferH);
                    layoutW = Math.round(bufferW * scale * userScale);
                    layoutH = Math.round(bufferH * scale * userScale);
                    break;
                }
                case ReceiverManager.DISPLAY_MODE_ORIGINAL:
                    layoutW = Math.round(bufferW * userScale);
                    layoutH = Math.round(bufferH * userScale);
                    break;
                case ReceiverManager.DISPLAY_MODE_FIT:
                default: {
                    float scale = Math.min((float) targetW / bufferW, (float) targetH / bufferH);
                    layoutW = Math.round(bufferW * scale * userScale);
                    layoutH = Math.round(bufferH * scale * userScale);
                    break;
                }
            }
        }

        layoutW = Math.max(1, layoutW);
        layoutH = Math.max(1, layoutH);

        if (layoutW == lastLayoutWidth && layoutH == lastLayoutHeight) {
            return;
        }
        lastLayoutWidth = layoutW;
        lastLayoutHeight = layoutH;

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) svDisplay.getLayoutParams();
        lp.width = layoutW;
        lp.height = layoutH;
        lp.gravity = Gravity.CENTER;
        svDisplay.setLayoutParams(lp);
    }

    private void enterImmersiveFullscreen(boolean immersive) {
        View decorView = getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = decorView.getWindowInsetsController();
            if (controller != null) {
                if (immersive) {
                    controller.hide(android.view.WindowInsets.Type.statusBars()
                            | android.view.WindowInsets.Type.navigationBars());
                    controller.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    controller.show(android.view.WindowInsets.Type.statusBars()
                            | android.view.WindowInsets.Type.navigationBars());
                }
            }
        } else {
            if (immersive) {
                decorView.setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                                | View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
            } else {
                decorView.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
            }
        }
    }

    private void applyDisplayMode(int mode) {
        displayMode = mode;
        if (displayMode >= 0 && displayMode < modeNames.length) {
            btnDisplayMode.setText(modeNames[displayMode]);
        }
        userScale = 1.0f;
        lastLayoutWidth = -1;
        lastLayoutHeight = -1;
        if (isFullscreenDisplayMode()) {
            enterImmersiveFullscreen(true);
            layoutInfoBar.setVisibility(View.GONE);
            layoutControlBar.setVisibility(View.GONE);
            barsVisible = false;
        } else {
            enterImmersiveFullscreen(false);
            layoutInfoBar.setVisibility(View.VISIBLE);
            layoutControlBar.setVisibility(View.VISIBLE);
            layoutInfoBar.setAlpha(0.92f);
            layoutControlBar.setAlpha(0.92f);
            barsVisible = true;
        }
        layoutRoot.post(this::applySurfaceLayout);
    }

    private void requestDisplayMode(int mode) {
        castManager.setDisplayMode(mode);
    }

    private void setupGestures() {
        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                requestDisplayMode(displayMode == ReceiverManager.DISPLAY_MODE_FIT
                        ? ReceiverManager.DISPLAY_MODE_COVER
                        : ReceiverManager.DISPLAY_MODE_FIT);
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (isFullscreenDisplayMode()) {
                    requestDisplayMode(ReceiverManager.DISPLAY_MODE_FIT);
                    Toast.makeText(ReceiverActivity.this, modeNames[ReceiverManager.DISPLAY_MODE_FIT],
                            Toast.LENGTH_SHORT).show();
                } else {
                    toggleBars();
                }
                return true;
            }
        });

        scaleDetector = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector d) {
                        userScale *= d.getScaleFactor();
                        userScale = Math.max(0.5f, Math.min(3.0f, userScale));
                        applySurfaceLayout();
                        return true;
                    }
                });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupControls() {
        btnDisplayMode.setOnClickListener(v -> {
            int newMode = (displayMode + 1) % modeNames.length;
            requestDisplayMode(newMode);
            Toast.makeText(this, modeNames[newMode], Toast.LENGTH_SHORT).show();
        });

        btnStopRecv.setOnClickListener(v -> {
            castManager.stopCurrentMode();
            finish();
        });

        layoutRoot.setOnTouchListener((v, e) -> {
            gestureDetector.onTouchEvent(e);
            scaleDetector.onTouchEvent(e);
            if (e.getAction() == MotionEvent.ACTION_DOWN && !isFullscreenDisplayMode()) {
                showBars();
                layoutRoot.removeCallbacks(hideBars);
                layoutRoot.postDelayed(hideBars, 5000);
            } else if (e.getAction() == MotionEvent.ACTION_UP) {
                v.performClick();
            }
            return true;
        });
    }

    private void toggleBars() {
        if (barsVisible) hideBarsNow();
        else showBars();
    }

    private void showBars() {
        barsVisible = true;
        layoutInfoBar.setVisibility(View.VISIBLE);
        layoutControlBar.setVisibility(View.VISIBLE);
        layoutInfoBar.animate().alpha(0.92f).setDuration(300).start();
        layoutControlBar.animate().alpha(0.92f).setDuration(300).start();
    }

    private void hideBarsNow() {
        barsVisible = false;
        layoutInfoBar.animate().alpha(0f).setDuration(500).start();
        layoutControlBar.animate().alpha(0f).setDuration(500).start();
    }

    private void scheduleHideBars() {
        layoutRoot.postDelayed(hideBars, 5000);
    }

    @Override
    public void onBackPressed() {
        if (castManager != null) castManager.stopCurrentMode();
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        stopReceiverAdvertisement();
        if (svDisplay != null) {
            svDisplay.getHolder().removeCallback(this);
        }
        if (layoutRoot != null) {
            layoutRoot.removeCallbacks(hideBars);
        }
        super.onDestroy();
    }

    private void startReceiverAdvertisement() {
        DeviceManager.setReceiverAvailable(true);
        receiverAdvertiser = new DeviceManager();
        receiverAdvertiser.init(this);
        receiverAdvertiser.registerService(castManager.getLocalDevice());
    }

    private void stopReceiverAdvertisement() {
        DeviceManager.setReceiverAvailable(false);
        if (receiverAdvertiser != null) {
            receiverAdvertiser.unregisterService();
            receiverAdvertiser = null;
        }
    }
}
