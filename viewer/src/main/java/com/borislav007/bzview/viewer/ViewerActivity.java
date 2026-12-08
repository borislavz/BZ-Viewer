package com.borislav007.bzview.viewer;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.borislav007.bzview.core.AppInfo;
import com.borislav007.bzview.core.CameraOption;
import com.borislav007.bzview.core.MjpegClient;
import com.borislav007.bzview.core.PairingInfo;
import com.borislav007.bzview.core.Protocol;
import com.borislav007.bzview.core.RemoteStatus;
import com.borislav007.bzview.core.TailscaleLink;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Viewer phone screen: shows the live video of a paired camera phone. */
public class ViewerActivity extends AppCompatActivity {

    private static final String PREFS = "bzview_viewer";
    private static final String KEY_URI = "camera_uri";
    private static final String KEY_BRIGHT = "bright";
    private static final String KEY_MOTION = "motion";
    /** The motion check looks at a picture about this many pixels wide. */
    private static final int MOTION_GRID_WIDTH = 80;
    /** Smallest piece of the picture (in pixels) that is still checked for movement. */
    private static final int MOTION_MIN_AREA = 32;
    private static final int COLOR_MOTION = 0xFFFFEB3B;
    private static final long STATUS_HIDE_DELAY_MS = 3000;
    private static final String KEY_BRIGHT_LEVEL = "brightness_level";
    /** Picture brightness per level (normal, brighter, brightest): color gain and a lift on the 0-255 scale. */
    private static final float[] BRIGHT_GAIN = {1f, 1.35f, 1.8f};
    private static final float[] BRIGHT_OFFSET = {0f, 25f, 55f};
    /** Button fill per level: green, dark yellow, light yellow (and the darker look while pressed). */
    private static final int[] BRIGHT_FILL = {0xFF388E3C, 0xFFB8860B, 0xFFFFF59D};
    private static final int[] BRIGHT_FILL_PRESSED = {0xFF2E7D32, 0xFF8D6608, 0xFFFFEE58};
    /** No new frame for this long means the stream has stalled. */
    private static final long STALL_MS = 2500;
    private static final long BADGE_TICK_MS = 500;
    private static final int COLOR_LIVE = 0xFF4CAF50;
    private static final int COLOR_WAIT = 0xFFFFB300;
    private static final int COLOR_STALLED = 0xFFFF9800;
    private static final int COLOR_REMOTE_ON = 0xFF2196F3;
    private static final int COLOR_REMOTE_OFF = 0xFFF44336;
    private static final int COLOR_CLOCK = 0xFFFFFFFF;
    /** After asking Tailscale to connect at start-up, wait this long before telling the user it did not. */
    private static final long TAILSCALE_GRACE_MS = 8000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicReference<Bitmap> pendingFrame = new AtomicReference<>();

    private ImageView videoView;
    private ZoomPanController zoom;
    private int lastFrameWidth;
    private int lastFrameHeight;
    private TextView statusText;
    private TextView liveBadge;
    private TextView tailscaleDot;
    private int shownTailscaleColor;
    private TextView remoteHint;
    private int shownHint;
    private long tailscaleGraceUntilMs;
    /** True once the camera has answered a status request on this connection. */
    private volatile boolean statusReceived;
    private String shownBadge = "";
    private final SimpleDateFormat clockFormat = new SimpleDateFormat("HH:mm:ss", Locale.US);
    // Written on the network thread, read on the UI thread.
    private volatile long lastFrameArrivalMs;
    private volatile long lastCameraTimeMs;
    private volatile long connectedAtMs;
    private final Runnable badgeTick = new Runnable() {
        @Override
        public void run() {
            updateLiveBadge();
            ui.postDelayed(this, BADGE_TICK_MS);
        }
    };
    /** How often the camera is asked for its status while connected (remote access state). */
    private static final long STATUS_POLL_MS = 20000;
    private volatile RemoteStatus remoteStatus = RemoteStatus.NONE;
    private final Runnable statusPoll = new Runnable() {
        @Override
        public void run() {
            if (connected) {
                fetchStatus(0);
            }
            ui.postDelayed(this, STATUS_POLL_MS);
        }
    };
    private static final String TAILSCALE_PACKAGE = "com.tailscale.ipn";
    private static final String TAILSCALE_DOWNLOAD = "https://tailscale.com/download";
    private Button cameraButton;
    private Button torchButton;
    private Button disconnectButton;
    private Button tailscaleButton;
    private Button fullscreenButton;
    private Button brightButton;
    private int brightLevel;
    private Button motionButton;
    private int motionLevel;
    /** Null while motion highlighting is off. Set on the UI thread, read on the network thread. */
    private volatile MotionDetector.Sensitivity motionSensitivity;
    private volatile boolean motionReset;
    /** The part of the picture the detector is currently watching (network thread only). */
    private float[] motionArea;
    private final MotionDetector motionDetector = new MotionDetector();
    private Button exitFullscreenButton;
    private LinearLayout controlBar;
    private boolean fullscreen;

    private PairingInfo info;
    private MjpegClient client;
    /** True while the stream comes over the remote (VPN) route instead of the local network. */
    private volatile boolean viaRemote;
    private boolean connected;
    private boolean hasTorch;
    private boolean torchOn;

    private final ActivityResultLauncher<Intent> scanLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    PairingInfo scanned = PairingInfo.parse(result.getData().getStringExtra(ScanActivity.EXTRA_URI));
                    if (scanned != null) {
                        pair(scanned);
                    }
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_viewer);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        View root = findViewById(R.id.root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        videoView = findViewById(R.id.videoView);
        zoom = new ZoomPanController(this, videoView, root);
        statusText = findViewById(R.id.statusText);
        liveBadge = findViewById(R.id.liveBadge);
        tailscaleDot = findViewById(R.id.tailscaleDot);
        tailscaleDot.setOnClickListener(v -> onTailscaleDotClicked());
        remoteHint = findViewById(R.id.remoteHint);
        remoteHint.setOnClickListener(v -> onTailscaleDotClicked());
        ((TextView) findViewById(R.id.versionText)).setText(getString(R.string.version_format, AppInfo.minorVersion(AppInfo.versionName(this))));
        cameraButton = findViewById(R.id.cameraButton);
        // Half of the width and height as corner size makes a true oval, not a pill.
        ((com.google.android.material.button.MaterialButton) cameraButton).setShapeAppearanceModel(
                ((com.google.android.material.button.MaterialButton) cameraButton)
                        .getShapeAppearanceModel().toBuilder()
                        .setAllCorners(com.google.android.material.shape.CornerFamily.ROUNDED, 0f)
                        .setAllCornerSizes(new com.google.android.material.shape.RelativeCornerSize(0.5f))
                        .build());
        torchButton = findViewById(R.id.torchButton);
        disconnectButton = findViewById(R.id.disconnectButton);

        findViewById(R.id.scanButton).setOnClickListener(v ->
                scanLauncher.launch(new Intent(this, ScanActivity.class)));
        findViewById(R.id.addressButton).setOnClickListener(v -> showAddressDialog());
        cameraButton.setOnClickListener(v -> showCameraPicker());
        torchButton.setOnClickListener(v -> runCommand(Protocol.CMD_TORCH, Protocol.ARG_TOGGLE));
        disconnectButton.setOnClickListener(v -> forgetCamera());
        controlBar = findViewById(R.id.controlBar);
        fullscreenButton = findViewById(R.id.fullscreenButton);
        exitFullscreenButton = findViewById(R.id.exitFullscreenButton);
        fullscreenButton.setOnClickListener(v -> setFullscreen(true));
        exitFullscreenButton.setOnClickListener(v -> setFullscreen(false));
        findViewById(R.id.exitButton).setOnClickListener(v -> finishAndRemoveTask());
        tailscaleButton = findViewById(R.id.tailscaleButton);
        tailscaleButton.setOnClickListener(v -> openTailscaleInstall());
        tailscaleButton.setEnabled(!TailscaleLink.isInstalled(this));
        brightButton = findViewById(R.id.brightButton);
        brightButton.setOnClickListener(v -> setBrightLevel((brightLevel + 1) % BRIGHT_GAIN.length));
        SharedPreferences prefs = getPreferences();
        // The old on/off choice becomes the first brighter level.
        setBrightLevel(prefs.getInt(KEY_BRIGHT_LEVEL, prefs.getBoolean(KEY_BRIGHT, false) ? 1 : 0));
        motionButton = findViewById(R.id.motionButton);
        motionButton.setOnClickListener(v -> setMotionLevel((motionLevel + 1) % 4));
        setMotionLevel(getPreferences().getInt(KEY_MOTION, 0));
        // Back leaves full screen first; a second Back exits the app as usual.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (fullscreen) {
                    setFullscreen(false);
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });

        info = PairingInfo.parse(getPreferences().getString(KEY_URI, null));
        showStatus(getString(info == null ? R.string.not_paired : R.string.connecting), false);
        updateButtons();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (info != null && client == null) {
            connect();
        }
        ui.removeCallbacks(badgeTick);
        ui.post(badgeTick);
        ui.removeCallbacks(statusPoll);
        ui.postDelayed(statusPoll, STATUS_POLL_MS);
        if (!TailscaleLink.ensureUp(this)) {
            tailscaleGraceUntilMs = SystemClock.elapsedRealtime() + TAILSCALE_GRACE_MS;
        }
    }

    @Override
    protected void onStop() {
        ui.removeCallbacks(badgeTick);
        ui.removeCallbacks(statusPoll);
        disconnect();
        super.onStop();
    }

    // ---------------------------------------------------------------- pairing

    private void pair(PairingInfo newInfo) {
        disconnect();
        zoom.reset();
        info = newInfo;
        getPreferences().edit().putString(KEY_URI, newInfo.toUri()).apply();
        connect();
    }

    private void forgetCamera() {
        disconnect();
        info = null;
        getPreferences().edit().remove(KEY_URI).apply();
        videoView.setImageDrawable(null);
        zoom.reset();
        showStatus(getString(R.string.not_paired), false);
        updateButtons();
    }

    private void showAddressDialog() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint(R.string.address_hint);
        if (info != null) {
            input.setText(info.toUri());
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.enter_address)
                .setView(input)
                .setPositiveButton(R.string.connect, (d, w) -> {
                    PairingInfo parsed = PairingInfo.parse(input.getText().toString());
                    if (parsed == null) {
                        Toast.makeText(this, R.string.invalid_address, Toast.LENGTH_LONG).show();
                    } else {
                        pair(parsed);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ---------------------------------------------------------------- connection

    private void connect() {
        if (info == null) {
            return;
        }
        disconnect();
        motionReset = true;
        showStatus(getString(R.string.connecting_to, info.host), false);
        client = new MjpegClient(info, new MjpegClient.Listener() {
            @Override
            public void onRouteChosen(boolean remote) {
                viaRemote = remote;
            }

            @Override
            public void onConnected() {
                connectedAtMs = SystemClock.elapsedRealtime();
                runOnUiThread(() -> {
                    connected = true;
                    String where = info == null ? ""
                            : (viaRemote && info.remoteHost != null ? info.remoteHost : info.host);
                    showStatus(getString(R.string.connected_to, where), true);
                    updateButtons();
                    fetchStatus(0);
                });
            }

            @Override
            public void onFrame(byte[] jpeg, long cameraTimeMs) {
                Bitmap bitmap = decodeFrame(jpeg);
                if (bitmap == null) {
                    return;
                }
                lastCameraTimeMs = cameraTimeMs;
                lastFrameArrivalMs = SystemClock.elapsedRealtime();
                // Keep only the newest frame so a slow UI never builds up a backlog.
                if (pendingFrame.getAndSet(bitmap) == null) {
                    runOnUiThread(ViewerActivity.this::showPendingFrame);
                }
            }

            @Override
            public void onDisconnected(String reason) {
                runOnUiThread(() -> {
                    connected = false;
                    showStatus(getString(R.string.reconnecting, reason), false);
                    updateButtons();
                });
            }
        });
        client.start();
        updateButtons();
    }

    /**
     * Decodes one frame. With motion highlighting on, also finds the moving areas and draws a
     * frame around each straight into the picture, so the highlight follows zoom and pan.
     */
    private Bitmap decodeFrame(byte[] jpeg) {
        MotionDetector.Sensitivity sensitivity = motionSensitivity;
        if (sensitivity == null) {
            return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        }
        BitmapFactory.Options full = new BitmapFactory.Options();
        full.inMutable = true;
        Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, full);
        if (bitmap == null) {
            return null;
        }
        if (motionReset) {
            motionReset = false;
            motionDetector.reset();
        }
        // Only the part of the picture on screen is watched: zoomed in, that is a smaller area,
        // looked at in finer detail, and movement off screen is ignored.
        float[] area = zoom.visibleArea();
        boolean wholePicture = area[0] <= 0.001f && area[1] <= 0.001f && area[2] >= 0.999f && area[3] >= 0.999f;
        if (!sameArea(area, motionArea)) {
            motionArea = area;
            motionDetector.reset();
        }
        int fullW = bitmap.getWidth();
        int fullH = bitmap.getHeight();
        int left = wholePicture ? 0 : Math.round(area[0] * fullW);
        int top = wholePicture ? 0 : Math.round(area[1] * fullH);
        int right = wholePicture ? fullW : Math.round(area[2] * fullW);
        int bottom = wholePicture ? fullH : Math.round(area[3] * fullH);
        if (right - left < MOTION_MIN_AREA || bottom - top < MOTION_MIN_AREA) {
            return bitmap;
        }
        // A reduced decode (the JPEG decoder averages blocks of pixels) keeps camera noise out.
        int sample = 1;
        while ((right - left) / (sample * 2) >= MOTION_GRID_WIDTH) {
            sample *= 2;
        }
        BitmapFactory.Options small = new BitmapFactory.Options();
        small.inSampleSize = sample;
        Bitmap grid = decodeArea(jpeg, wholePicture, new Rect(left, top, right, bottom), small);
        if (grid == null) {
            return bitmap;
        }
        int w = grid.getWidth();
        int h = grid.getHeight();
        int[] pixels = new int[w * h];
        grid.getPixels(pixels, 0, w, 0, 0, w, h);
        grid.recycle();
        for (int i = 0; i < pixels.length; i++) {
            int p = pixels[i];
            pixels[i] = (((p >> 16) & 0xFF) * 77 + ((p >> 8) & 0xFF) * 150 + (p & 0xFF) * 29) >> 8;
        }
        List<MotionDetector.Region> regions =
                motionDetector.detect(pixels, w, h, sensitivity, SystemClock.elapsedRealtime());
        if (!regions.isEmpty()) {
            drawMotion(bitmap, regions, new Rect(left, top, right, bottom));
        }        return bitmap;
    }

    private static boolean sameArea(float[] a, float[] b) {
        if (b == null) {
            return false;
        }
        for (int i = 0; i < 4; i++) {
            if (Math.abs(a[i] - b[i]) > 0.003f) {
                return false;
            }
        }
        return true;
    }

    private static Bitmap decodeArea(byte[] jpeg, boolean whole, Rect area, BitmapFactory.Options options) {
        if (whole) {
            return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        }
        try {
            BitmapRegionDecoder decoder = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.length, false);
            try {
                return decoder.decodeRegion(area, options);
            } finally {
                decoder.recycle();
            }
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    /** Frames the moving areas; {@code area} is the part of the picture they were found in. */
    private static void drawMotion(Bitmap bitmap, List<MotionDetector.Region> regions, Rect area) {
        float width = area.width();
        float height = area.height();
        float stroke = Math.max(2f, width / 160f);
        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(stroke);
        line.setColor(COLOR_MOTION);
        Paint fill = new Paint();
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(COLOR_MOTION);
        fill.setAlpha(36);
        Canvas canvas = new Canvas(bitmap);
        for (MotionDetector.Region r : regions) {
            RectF box = new RectF(area.left + r.left * width, area.top + r.top * height,
                    area.left + r.right * width, area.top + r.bottom * height);
            canvas.drawRect(box, fill);
            canvas.drawRect(box, line);
        }
    }

    /** The Motion button shows a person: standing for Off, then walking, jogging and sprinting. */
    private void showMotionIcon(int icon, int description) {
        ((com.google.android.material.button.MaterialButton) motionButton).setIcon(getDrawable(icon));
        motionButton.setContentDescription(getString(description));
        // Green while detection is off, the usual blue while it is on.
        ((com.google.android.material.button.MaterialButton) motionButton).setBackgroundTintList(
                motionLevel == 0
                        ? new android.content.res.ColorStateList(
                                new int[][]{{android.R.attr.state_pressed}, {}},
                                new int[]{0xFF2E7D32, 0xFF388E3C})
                        : getColorStateList(R.color.control_button_bg));
    }

    private void setMotionLevel(int level) {
        motionLevel = level;
        switch (level) {
            case 1:
                motionSensitivity = MotionDetector.Sensitivity.LOW;
                showMotionIcon(R.drawable.ic_motion_low, R.string.motion_low);
                break;
            case 2:
                motionSensitivity = MotionDetector.Sensitivity.MEDIUM;
                showMotionIcon(R.drawable.ic_motion_med, R.string.motion_medium);
                break;
            case 3:
                motionSensitivity = MotionDetector.Sensitivity.HIGH;
                showMotionIcon(R.drawable.ic_motion_high, R.string.motion_high);
                break;
            default:
                motionSensitivity = null;
                showMotionIcon(R.drawable.ic_motion_off, R.string.motion_off);
                break;
        }
        motionReset = true;
        getPreferences().edit().putInt(KEY_MOTION, level).apply();
    }

    private void disconnect() {
        if (client != null) {
            client.stop();
            client = null;
        }
        connected = false;
        remoteStatus = RemoteStatus.NONE;
        statusReceived = false;
        pendingFrame.set(null);
        updateButtons();
    }

    private void showPendingFrame() {
        Bitmap bitmap = pendingFrame.getAndSet(null);
        if (bitmap != null) {
            videoView.setImageBitmap(bitmap);
            updateLiveBadge();
            if (bitmap.getWidth() != lastFrameWidth || bitmap.getHeight() != lastFrameHeight) {
                lastFrameWidth = bitmap.getWidth();
                lastFrameHeight = bitmap.getHeight();
                zoom.refresh(); // picture shape changed (e.g. another camera): re-fit the zoom
            }
        }
    }

    // ---------------------------------------------------------------- remote controls

    private void runCommand(final String name, final String arg) {
        final PairingInfo target = info;
        if (target == null) {
            return;
        }
        new Thread(() -> {
            try {
                parseStatus(MjpegClient.sendCommand(target, name, arg));
            } catch (IOException e) {
                runOnUiThread(() -> Toast.makeText(this, R.string.command_failed, Toast.LENGTH_SHORT).show());
            }
        }, "bzview-command").start();
        // The camera applies the change a moment later; read the status again afterwards.
        fetchStatus(900);
    }

    /** Asks the camera phone for its camera list, then shows a picker. */
    private void showCameraPicker() {
        final PairingInfo target = info;
        if (target == null) {
            return;
        }
        new Thread(() -> {
            try {
                String status = MjpegClient.sendCommand(target, Protocol.CMD_STATUS, null);
                List<CameraOption> options = CameraOption.parseAll(status);
                String current = CameraOption.parseCurrent(status);
                runOnUiThread(() -> presentCameraPicker(target, options, current));
            } catch (IOException e) {
                runOnUiThread(() -> Toast.makeText(this, R.string.command_failed, Toast.LENGTH_SHORT).show());
            }
        }, "bzview-cameras").start();
    }

    private void presentCameraPicker(PairingInfo target, List<CameraOption> options, String current) {
        if (options.isEmpty()) {
            Toast.makeText(this, R.string.no_cameras, Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[options.size()];
        int checked = -1;
        for (int i = 0; i < options.size(); i++) {
            labels[i] = options.get(i).label;
            if (options.get(i).id.equals(current)) {
                checked = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.choose_camera)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    runCommand(Protocol.CMD_SELECT_CAMERA, options.get(which).id);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void fetchStatus(long delayMs) {
        final PairingInfo target = info;
        if (target == null) {
            return;
        }
        ui.postDelayed(() -> new Thread(() -> {
            try {
                parseStatus(MjpegClient.sendCommand(target, Protocol.CMD_STATUS, null));
            } catch (IOException ignored) {
            }
        }, "bzview-status").start(), delayMs);
    }

    private void parseStatus(String text) {
        final PairingInfo learned = info != null ? info.withReportedRemote(text) : null;
        if (learned != null) {
            runOnUiThread(() -> {
                if (info == null) {
                    return;
                }
                info = learned; // the camera told us its remote (Tailscale) address
                getPreferences().edit().putString(KEY_URI, learned.toUri()).apply();
                if (client != null) {
                    client.updatePairing(learned);
                }
            });
        }
        boolean torch = false;
        boolean flash = false;
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if ("torch=1".equals(trimmed)) {
                torch = true;
            } else if ("hasTorch=1".equals(trimmed)) {
                flash = true;
            }
        }
        final boolean torchFinal = torch;
        final boolean flashFinal = flash;
        final RemoteStatus remoteFinal = RemoteStatus.parse(text);
        runOnUiThread(() -> {
            torchOn = torchFinal;
            hasTorch = flashFinal;
            if (remoteFinal == RemoteStatus.ASSIST && remoteStatus != RemoteStatus.ASSIST) {
                Toast.makeText(this, R.string.remote_assist_toast, Toast.LENGTH_LONG).show();
            }
            remoteStatus = remoteFinal;
            statusReceived = true;
            updateButtons();
            updateLiveBadge();
        });
    }

    // ---------------------------------------------------------------- UI helpers

    /** Hides the system bars and the control bar, leaving only the video. */
    private void setFullscreen(boolean on) {
        fullscreen = on;
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (on) {
            controller.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsetsCompat.Type.systemBars());
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars());
        }
        controlBar.setVisibility(on ? View.GONE : View.VISIBLE);
        exitFullscreenButton.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    /**
     * Shows whether the stream is alive. The badge is not part of the zoomed picture, so it is
     * always visible: the text is green with the camera's capture time while frames arrive, amber
     * while connecting or stalled, with the clock in white.
     */
    private void updateLiveBadge() {
        updateTailscaleDot();
        updateRemoteHint();
        if (info == null) {
            liveBadge.setText("");
            shownBadge = "";
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long lastFrame = lastFrameArrivalMs;
        long since = connectedAtMs;
        boolean haveFrame = connected && lastFrame > 0 && lastFrame >= since;
        int color;
        String text;
        int clockFrom = -1;
        if (!connected) {
            color = COLOR_WAIT;
            text = getString(R.string.badge_connecting);
        } else if (haveFrame && now - lastFrame <= STALL_MS) {
            long t = lastCameraTimeMs > 0 ? lastCameraTimeMs : System.currentTimeMillis();
            color = COLOR_LIVE;
            String label = getString(viaRemote ? R.string.badge_remote : R.string.badge_local);
            clockFrom = label.length() + 2;
            text = label + "  " + clockFormat.format(new Date(t));
        } else if (!haveFrame && now - since <= STALL_MS) {
            color = COLOR_WAIT;
            text = getString(R.string.badge_connecting);
        } else {
            long stalledSince = haveFrame ? lastFrame : since;
            color = COLOR_STALLED;
            text = getString(R.string.badge_no_video, (now - stalledSince) / 1000);
        }
        String key = color + text;
        liveBadge.setVisibility(View.VISIBLE);
        if (key.equals(shownBadge)) {
            return;
        }
        shownBadge = key;
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        sb.setSpan(new ForegroundColorSpan(color), 0, clockFrom > 0 ? clockFrom : sb.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (clockFrom > 0) {
            sb.setSpan(new ForegroundColorSpan(COLOR_CLOCK), clockFrom, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        liveBadge.setText(sb);
    }

    /**
     * When remote viewing is not possible, says why and what to do, on lines below the info bar
     * (not squeezed into the bar). Shown only while paired and not in full screen.
     */
    private void updateRemoteHint() {
        int res = 0;
        if (info != null && !fullscreen && !remotePossible()) {
            if (!TailscaleLink.isRunning()) {
                if (SystemClock.elapsedRealtime() >= tailscaleGraceUntilMs) {
                    res = TailscaleLink.isInstalled(this) ? R.string.hint_tailscale_off : R.string.hint_tailscale_missing;
                }
            } else if (connected && statusReceived) {
                switch (remoteStatus) {
                    case DOWN:
                        res = R.string.hint_camera_down;
                        break;
                    case ASSIST:
                        res = R.string.hint_camera_assist;
                        break;
                    default:
                        res = R.string.hint_camera_none;
                        break;
                }
            }
        }
        if (res == shownHint) {
            return;
        }
        shownHint = res;
        if (res == 0) {
            remoteHint.setVisibility(View.GONE);
        } else {
            remoteHint.setText(res);
            remoteHint.setVisibility(View.VISIBLE);
        }
    }

    /**
     * Remote viewing is possible when Tailscale runs on this phone and the camera phone is
     * reachable that way: we are already on the remote route, or the camera reports it is ready.
     */
    private boolean remotePossible() {
        if (!TailscaleLink.isRunning()) {
            return false;
        }
        return (connected && viaRemote) || remoteStatus == RemoteStatus.READY;
    }

    /** Blue when remote viewing is possible, red when not. */
    private void updateTailscaleDot() {
        int color = remotePossible() ? COLOR_REMOTE_ON : COLOR_REMOTE_OFF;
        if (color != shownTailscaleColor) {
            shownTailscaleColor = color;
            tailscaleDot.setTextColor(color);
        }
        boolean missing = !TailscaleLink.isInstalled(this);
        if (tailscaleButton.isEnabled() != missing) {
            tailscaleButton.setEnabled(missing);
        }
    }

    /** Tapping the red dot asks Tailscale to connect and opens it, or opens its store page when missing. */
    private void onTailscaleDotClicked() {
        if (remotePossible()) {
            Toast.makeText(this, R.string.remote_possible_toast, Toast.LENGTH_SHORT).show();
            return;
        }
        if (TailscaleLink.isRunning()) {
            Toast.makeText(this, R.string.remote_not_ready_toast, Toast.LENGTH_LONG).show();
            return;
        }
        Intent launch = TailscaleLink.launchIntent(this);
        if (launch == null) {
            openTailscaleInstall();
            return;
        }
        TailscaleLink.requestConnect(this);
        startActivity(launch);
    }

    /**
     * Brightens the picture on this phone only. The button is a bulb whose glow and fill colour
     * match the current level: normal (green), brighter (dark yellow), brightest (light yellow).
     */
    private void setBrightLevel(int level) {
        brightLevel = level;
        if (level > 0) {
            float g = BRIGHT_GAIN[level];
            float o = BRIGHT_OFFSET[level];
            ColorMatrix m = new ColorMatrix(new float[]{
                    g, 0, 0, 0, o,
                    0, g, 0, 0, o,
                    0, 0, g, 0, o,
                    0, 0, 0, 1, 0});
            videoView.setColorFilter(new ColorMatrixColorFilter(m));
        } else {
            videoView.clearColorFilter();
        }
        int icon;
        int description;
        switch (level) {
            case 1:
                icon = R.drawable.ic_bulb_brighter;
                description = R.string.brightness_brighter;
                break;
            case 2:
                icon = R.drawable.ic_bulb_brightest;
                description = R.string.brightness_brightest;
                break;
            default:
                icon = R.drawable.ic_bulb_normal;
                description = R.string.brightness_normal;
                break;
        }
        com.google.android.material.button.MaterialButton button =
                (com.google.android.material.button.MaterialButton) brightButton;
        button.setIcon(getDrawable(icon));
        button.setContentDescription(getString(description));
        button.setBackgroundTintList(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_pressed}, {}},
                new int[]{BRIGHT_FILL_PRESSED[level], BRIGHT_FILL[level]}));
        getPreferences().edit().putInt(KEY_BRIGHT_LEVEL, level).apply();
    }

    private void updateButtons() {
        cameraButton.setEnabled(connected);
        torchButton.setEnabled(connected && hasTorch);
        torchButton.setText(torchOn ? R.string.torch_off : R.string.torch_on);
        disconnectButton.setEnabled(info != null);
    }

    /** Opens the Tailscale listing in the Play Store, or its download page when no store is available. */
    private void openTailscaleInstall() {
        Intent store = new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://play.google.com/store/apps/details?id=" + TAILSCALE_PACKAGE));
        try {
            startActivity(store);
        } catch (ActivityNotFoundException e) {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(TAILSCALE_DOWNLOAD)));
        }
    }

    private void showStatus(String text, boolean autoHide) {
        statusText.setText(text);
        statusText.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideStatus);
        if (autoHide) {
            ui.postDelayed(hideStatus, STATUS_HIDE_DELAY_MS);
        }
    }

    private final Runnable hideStatus = () -> {
        if (connected) {
            statusText.setVisibility(View.GONE);
        }
    };

    private SharedPreferences getPreferences() {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
