package com.borislav007.bzview.camera;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Size;

import androidx.annotation.Nullable;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraState;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleService;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;

import com.borislav007.bzview.core.AppInfo;
import com.borislav007.bzview.core.CameraOption;
import com.borislav007.bzview.core.CameraServer;
import com.borislav007.bzview.core.NetUtil;
import com.borislav007.bzview.core.PairingInfo;
import com.borislav007.bzview.core.Protocol;
import com.borislav007.bzview.core.RemoteStatus;
import com.borislav007.bzview.core.TailscaleLink;
import com.google.common.util.concurrent.ListenableFuture;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Owns the camera and the streaming server. Runs as a foreground service so the phone
 * keeps streaming while the screen is off or the app is in the background.
 */
public class StreamService extends LifecycleService {

    public static final String ACTION_STOP = "com.borislav007.bzview.camera.STOP";

    private static final String CHANNEL_ID = "stream";
    private static final int NOTIFICATION_ID = 1;
    private static final long MIN_FRAME_INTERVAL_MS = 66; // about 15 frames per second
    private static final int JPEG_QUALITY = 70;
    private static final int MAX_PHYSICAL_FAILURES = 2;
    private static final String ALERT_CHANNEL_ID = "remote_alert";
    private static final int ALERT_NOTIFICATION_ID = 2;
    private static final long REMOTE_CHECK_INTERVAL_MS = 30_000;

    public interface Listener {
        /** Always called on the main thread. */
        void onStatusChanged();

        /** Called on the analysis thread with a JPEG frame for the on-screen preview. */
        void onPreviewFrame(byte[] jpeg);
    }

    public class LocalBinder extends Binder {
        public StreamService getService() {
            return StreamService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<CameraOption> cameras = new CopyOnWriteArrayList<>();
    private volatile List<LensCatalog.Lens> lenses = new ArrayList<>();
    /** Failed attempts to run the chosen physical lens; after too many the logical camera is used. */
    private int physicalLensFailures;
    private final RemoteWatch remoteWatch = new RemoteWatch();

    private ExecutorService analysisExecutor;
    private CameraServer server;
    private ProcessCameraProvider provider;
    private Camera camera;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private LiveData<CameraState> cameraState;
    private String token;
    private long lastFrameMs;

    private volatile boolean streaming;
    private volatile int viewerCount;
    private volatile String error;
    private volatile String host;
    private volatile boolean torchOn;
    private volatile boolean hasTorch;
    /** Camera the user chose, or null for the default back camera. */
    private volatile String selectedId;
    /** Camera that is actually in use right now. */
    private volatile String activeId;

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        selectedId = Config.selectedCamera(this);
        createChannel();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        super.onBind(intent);
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        super.onStartCommand(intent, flags, startId);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopStreamingAndSelf();
            return START_NOT_STICKY;
        }
        startStreaming();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopStreaming();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- public API (main thread)

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public boolean isStreaming() {
        return streaming;
    }

    public int getViewerCount() {
        return viewerCount;
    }

    @Nullable
    public String getError() {
        return error;
    }

    /** Every camera and lens the phone offers, each logical camera followed by its physical lenses. */
    public List<CameraOption> getCameraOptions() {
        return new ArrayList<>(cameras);
    }

    /** Id of the camera in use, or null when not streaming. */
    @Nullable
    public String getActiveCameraId() {
        return activeId;
    }

    /** Switches to another camera. Takes effect immediately while streaming. */
    public void selectCamera(String id) {
        if (id == null || !hasCamera(id)) {
            return;
        }
        selectedId = id;
        physicalLensFailures = 0;
        Config.setSelectedCamera(this, id);
        if (streaming && provider != null) {
            bindUseCases();
        }
        notifyStatus();
    }

    /** Address viewers must enter or scan, or null when there is no network address. */
    @Nullable
    public String getPairingUri() {
        PairingInfo p = pairingInfo();
        return p == null ? null : p.toUri();
    }

    /** Web viewer address for the same Wi-Fi, or null when there is no network address. */
    @Nullable
    public String getWebUri() {
        PairingInfo p = pairingInfo();
        return p == null ? null : p.toWebUrl();
    }

    /** Web viewer address through the VPN, or null when the phone has no VPN address. */
    @Nullable
    public String getRemoteWebUri() {
        PairingInfo p = pairingInfo();
        return p == null ? null : p.toRemoteWebUrl();
    }

    /** This phone's VPN (Tailscale) address, or null when it is not connected to one. */
    @Nullable
    public String getRemoteHost() {
        return streaming ? NetUtil.vpnIpv4() : null;
    }

    /**
     * Local address plus, when a VPN is connected, the remote address. Without Wi-Fi but with a
     * VPN the remote address is used on its own.
     */
    @Nullable
    private PairingInfo pairingInfo() {
        if (!streaming) {
            return null;
        }
        String local = host;
        String remote = NetUtil.vpnIpv4();
        if (local == null && remote == null) {
            return null;
        }
        if (local == null) {
            return new PairingInfo(remote, Protocol.DEFAULT_PORT, token);
        }
        return new PairingInfo(local, Protocol.DEFAULT_PORT, token, remote, Protocol.DEFAULT_PORT);
    }

    private byte[] loadViewerPage() {
        try (java.io.InputStream in = getAssets().open("viewer.html")) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    public void refreshAddress() {
        host = NetUtil.localIpv4();
        if (streaming) {
            updateNotification();
        }
        notifyStatus();
    }

    public void stopStreamingAndSelf() {
        stopStreaming();
        stopSelf();
    }

    // ---------------------------------------------------------------- start / stop

    private void startStreaming() {
        if (streaming) {
            return;
        }
        error = null;
        physicalLensFailures = 0;
        TailscaleLink.ensureUp(this);
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } catch (RuntimeException e) {
            setError("Cannot run in background: " + e.getMessage());
            stopSelf();
            return;
        }

        token = Config.token(this);
        server = new CameraServer(Protocol.DEFAULT_PORT, token, new CameraServer.Listener() {
            @Override
            public void onViewerCountChanged(int count) {
                viewerCount = count;
                main.post(() -> {
                    if (streaming) {
                        updateNotification();
                    }
                    notifyStatus();
                });
            }

            @Override
            public String onCommand(String name, String arg) {
                return handleCommand(name, arg);
            }
        });
        server.setViewerPage(loadViewerPage());
        try {
            server.start();
        } catch (IOException e) {
            server = null;
            setError("Cannot open port " + Protocol.DEFAULT_PORT + ": " + e.getMessage());
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }

        streaming = true;
        host = NetUtil.localIpv4();
        acquireWakeLock();
        acquireWifiLock();
        analysisExecutor = Executors.newSingleThreadExecutor();
        updateNotification();
        bindCamera();
        remoteWatch.reset();
        main.removeCallbacks(remoteWatchTick);
        main.postDelayed(remoteWatchTick, REMOTE_CHECK_INTERVAL_MS);
        notifyStatus();
    }

    private void stopStreaming() {
        boolean wasStreaming = streaming;
        streaming = false;
        main.removeCallbacks(remoteWatchTick);
        remoteWatch.reset();
        cancelRemoteAlert();
        if (server != null) {
            server.stop();
            server = null;
        }
        if (provider != null) {
            try {
                provider.unbindAll();
            } catch (RuntimeException ignored) {
            }
        }
        camera = null;
        activeId = null;
        main.removeCallbacks(rebindRunnable);
        if (cameraState != null) {
            cameraState.removeObserver(cameraStateObserver);
            cameraState = null;
        }
        if (analysisExecutor != null) {
            analysisExecutor.shutdownNow();
            analysisExecutor = null;
        }
        releaseWakeLock();
        releaseWifiLock();
        viewerCount = 0;
        torchOn = false;
        hasTorch = false;
        if (wasStreaming) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        }
        notifyStatus();
    }

    // ---------------------------------------------------------------- camera

    private void bindCamera() {
        final ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                provider = future.get();
            } catch (Exception e) {
                setError("Camera unavailable: " + e.getMessage());
                return;
            }
            loadCameras();
            if (streaming) {
                bindUseCases();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    /**
     * Reads the list of cameras and lenses. CameraX supplies the logical cameras; the lens
     * catalog adds the physical lenses (ultra-wide, telephoto, macro...) behind them.
     * Must run on the main thread.
     */
    private void loadCameras() {
        cameras.clear();
        lenses = new ArrayList<>();
        if (provider == null) {
            return;
        }
        List<String> logicalIds = new ArrayList<>();
        for (CameraInfo info : provider.getAvailableCameraInfos()) {
            logicalIds.add(Camera2CameraInfo.from(info).getCameraId());
        }
        List<LensCatalog.Lens> found;
        try {
            found = LensCatalog.build(this, logicalIds);
        } catch (RuntimeException e) {
            found = new ArrayList<>();
            for (String id : logicalIds) {
                found.add(new LensCatalog.Lens(id, id, null, "Camera (id " + id + ")"));
            }
        }
        lenses = found;
        for (LensCatalog.Lens lens : found) {
            cameras.add(new CameraOption(lens.id, lens.label));
        }
    }

    @Nullable
    private LensCatalog.Lens findLens(@Nullable String id) {
        if (id == null) {
            return null;
        }
        for (LensCatalog.Lens lens : lenses) {
            if (lens.id.equals(id)) {
                return lens;
            }
        }
        return null;
    }

    private boolean hasCamera(String id) {
        return findLens(id) != null;
    }

    private static CameraSelector selectorFor(@Nullable String id) {
        if (id == null) {
            return CameraSelector.DEFAULT_BACK_CAMERA;
        }
        return new CameraSelector.Builder()
                .addCameraFilter(infos -> {
                    List<CameraInfo> matches = new ArrayList<>();
                    for (CameraInfo info : infos) {
                        if (id.equals(Camera2CameraInfo.from(info).getCameraId())) {
                            matches.add(info);
                        }
                    }
                    return matches;
                })
                .build();
    }

    private void bindUseCases() {
        try {
            provider.unbindAll();
            LensCatalog.Lens wanted = findLens(selectedId);
            if (wanted != null && wanted.physicalId != null && physicalLensFailures >= MAX_PHYSICAL_FAILURES) {
                wanted = findLens(wanted.logicalId);
            }
            ImageAnalysis.Builder builder = new ImageAnalysis.Builder()
                    .setResolutionSelector(new ResolutionSelector.Builder()
                            .setResolutionStrategy(new ResolutionStrategy(new Size(1280, 720),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                            .build())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888);
            if (wanted != null && wanted.physicalId != null) {
                new Camera2Interop.Extender<>(builder).setPhysicalCameraId(wanted.physicalId);
            }
            ImageAnalysis analysis = builder.build();
            analysis.setAnalyzer(analysisExecutor, this::analyze);
            camera = provider.bindToLifecycle(this,
                    selectorFor(wanted == null ? null : wanted.logicalId), analysis);
            CameraInfo info = camera.getCameraInfo();
            activeId = wanted != null ? wanted.id : Camera2CameraInfo.from(info).getCameraId();
            hasTorch = info.hasFlashUnit();
            torchOn = false;
            error = null;
            // If Android drops the camera (e.g. after the screen locks), reopen it.
            if (cameraState != null) {
                cameraState.removeObserver(cameraStateObserver);
            }
            cameraState = info.getCameraState();
            cameraState.observe(this, cameraStateObserver);
            notifyStatus();
        } catch (Exception e) {
            LensCatalog.Lens failed = findLens(selectedId);
            if (failed != null && failed.physicalId != null && physicalLensFailures < MAX_PHYSICAL_FAILURES) {
                physicalLensFailures = MAX_PHYSICAL_FAILURES;
                bindUseCases();
                return;
            }
            activeId = null;
            setError("Cannot start camera: " + e.getMessage());
        }
    }

    private final Runnable rebindRunnable = () -> {
        if (streaming && provider != null) {
            bindUseCases();
        }
    };

    private final Observer<CameraState> cameraStateObserver = state -> {
        if (streaming && state != null && state.getError() != null) {
            LensCatalog.Lens active = findLens(activeId);
            if (active != null && active.physicalId != null) {
                physicalLensFailures++;
            }
            main.removeCallbacks(rebindRunnable);
            main.postDelayed(rebindRunnable, 2000);
        }
    };

    private void analyze(ImageProxy image) {
        try {
            CameraServer s = server;
            if (s == null || (s.getViewerCount() == 0 && listeners.isEmpty())) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (now - lastFrameMs < MIN_FRAME_INTERVAL_MS) {
                return;
            }
            lastFrameMs = now;

            Bitmap bitmap = image.toBitmap();
            int rotation = image.getImageInfo().getRotationDegrees();
            if (rotation != 0) {
                Matrix matrix = new Matrix();
                matrix.postRotate(rotation);
                Bitmap rotated = Bitmap.createBitmap(
                        bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
                bitmap.recycle();
                bitmap = rotated;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, bos);
            bitmap.recycle();
            byte[] jpeg = bos.toByteArray();

            s.publishFrame(jpeg);
            for (Listener l : listeners) {
                l.onPreviewFrame(jpeg);
            }
        } catch (RuntimeException ignored) {
            // drop this frame
        } finally {
            image.close();
        }
    }

    // ---------------------------------------------------------------- remote commands (server thread)

    private String handleCommand(String name, String arg) {
        if (Protocol.CMD_SELECT_CAMERA.equals(name)) {
            main.post(() -> selectCamera(arg));
        } else if (Protocol.CMD_TORCH.equals(name)) {
            main.post(() -> setTorch(arg));
        }
        return statusText();
    }

    private void setTorch(String arg) {
        Camera c = camera;
        if (c == null || !hasTorch) {
            return;
        }
        boolean on = Protocol.ARG_TOGGLE.equals(arg) ? !torchOn : "1".equals(arg);
        torchOn = on;
        c.getCameraControl().enableTorch(on);
    }

    private String statusText() {
        StringBuilder sb = new StringBuilder();
        sb.append("torch=").append(torchOn ? 1 : 0)
                .append("\nhasTorch=").append(hasTorch ? 1 : 0)
                .append("\nviewers=").append(viewerCount)
                .append("\ncurrent=").append(activeId == null ? "" : activeId);
        String remote = NetUtil.vpnIpv4();
        if (remote != null) {
            sb.append("\nremote=").append(remote);
        }
        sb.append('\n').append(RemoteStatus.KEY).append(remoteStatus(remote != null).wireName());
        sb.append("\nversion=").append(AppInfo.versionName(this));
        for (CameraOption c : cameras) {
            sb.append("\ncamera=").append(c.id).append('|').append(c.label);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- helpers

    private void setError(String message) {
        error = message;
        main.post(this::notifyStatus);
    }

    private void notifyStatus() {
        for (Listener l : listeners) {
            l.onStatusChanged();
        }
    }

    private void acquireWakeLock() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bzview:stream");
            wakeLock.acquire();
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null) {
            if (wakeLock.isHeld()) {
                wakeLock.release();
            }
            wakeLock = null;
        }
    }

    /** Keeps Wi-Fi fully awake, so viewers keep receiving video with the screen off. */
    private void acquireWifiLock() {
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null && wifiLock == null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "bzview:stream");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
    }

    private void releaseWifiLock() {
        if (wifiLock != null) {
            if (wifiLock.isHeld()) {
                wifiLock.release();
            }
            wifiLock = null;
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW));
            nm.createNotificationChannel(new NotificationChannel(
                    ALERT_CHANNEL_ID, getString(R.string.alert_channel), NotificationManager.IMPORTANCE_HIGH));
        }
    }

    // ---------------------------------------------------------------- remote access watchdog

    /** True while Tailscale had been working but is now disconnected. */
    public boolean isRemoteLost() {
        return remoteWatch.isLost();
    }

    /** True when Tailscale did not come back by itself and someone must open it on this phone. */
    public boolean needsRemoteAssist() {
        return remoteWatch.needsAssist();
    }

    private RemoteStatus remoteStatus(boolean up) {
        if (up) {
            return RemoteStatus.READY;
        }
        if (remoteWatch.needsAssist()) {
            return RemoteStatus.ASSIST;
        }
        return remoteWatch.isLost() ? RemoteStatus.DOWN : RemoteStatus.NONE;
    }

    private final Runnable remoteWatchTick = new Runnable() {
        @Override
        public void run() {
            if (!streaming) {
                return;
            }
            boolean up = NetUtil.vpnIpv4() != null;
            if (up) {
                Config.markRemoteSeen(StreamService.this);
            }
            boolean armed = Config.remoteSeen(StreamService.this) && TailscaleLink.isInstalled(StreamService.this);
            RemoteWatch.Result result = remoteWatch.check(up, armed, SystemClock.elapsedRealtime());
            if (result.reconnect) {
                TailscaleLink.requestConnect(StreamService.this);
            }
            if (result.changed) {
                if (remoteWatch.isLost()) {
                    showRemoteAlert(remoteWatch.needsAssist());
                } else {
                    cancelRemoteAlert();
                }
                updateNotification();
                notifyStatus();
            }
            main.postDelayed(this, REMOTE_CHECK_INTERVAL_MS);
        }
    };

    private void showRemoteAlert(boolean needsHelp) {
        String alertText = getString(needsHelp ? R.string.alert_text_assist : R.string.alert_text);
        Intent target = TailscaleLink.launchIntent(this);
        PendingIntent open = target != null
                ? PendingIntent.getActivity(this, 2, target,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                : PendingIntent.getActivity(this, 0,
                        new Intent(this, CameraActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent reconnect = PendingIntent.getBroadcast(this, 3, TailscaleLink.connectIntent(),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification alert = new NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_camera)
                .setContentTitle(getString(R.string.alert_title))
                .setContentText(alertText)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(alertText))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setAutoCancel(true)
                .setContentIntent(open)
                .addAction(0, getString(R.string.reconnect), reconnect)
                .build();
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(ALERT_NOTIFICATION_ID, alert);
    }

    private void cancelRemoteAlert() {
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(ALERT_NOTIFICATION_ID);
    }

    private Notification buildNotification() {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, CameraActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, StreamService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String text = getString(remoteWatch.isLost()
                ? R.string.notification_text_remote_down : R.string.notification_text, viewerCount);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_camera)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(0, getString(R.string.stop), stop)
                .build();
    }

    private void updateNotification() {
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                .notify(NOTIFICATION_ID, buildNotification());
    }
}
