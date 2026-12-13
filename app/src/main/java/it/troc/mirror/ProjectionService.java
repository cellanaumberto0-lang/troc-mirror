package it.troc.mirror;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** Servizio in primo piano obbligatorio da Android per catturare lo schermo. */
public class ProjectionService extends Service {
    static final String EXTRA_CODE = "code";
    static final String EXTRA_DATA = "data";
    static final String ACTION_STOP = "it.troc.mirror.STOP";
    private static final String CHANNEL = "mirror";

    private PowerManager.WakeLock wakeLock;
    private final Runnable stateListener = () -> {
        if (!MirrorState.isRunning()) shutdown();
    };

    @Override
    public void onCreate() {
        super.onCreate();
        MirrorState.init(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            MirrorState.stopProjection();
            shutdown();
            return START_NOT_STICKY;
        }

        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(EXTRA_DATA, Intent.class)
                : intent.getParcelableExtra(EXTRA_DATA);
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        MediaProjection mp = (data == null) ? null : mpm.getMediaProjection(code, data);
        if (mp == null) {
            shutdown();
            return START_NOT_STICKY;
        }
        MirrorState.removeListener(stateListener);
        MirrorState.addListener(stateListener);
        MirrorState.startProjection(mp);
        acquireWakeLock();
        return START_NOT_STICKY;
    }

    /** Tiene acceso lo schermo del telefono (luminosità ridotta) finché dura il mirroring. */
    @SuppressWarnings("deprecation")
    private void acquireWakeLock() {
        if (wakeLock != null) return;
        PowerManager pm = getSystemService(PowerManager.class);
        wakeLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "TRocMirror:screen");
        wakeLock.acquire(6 * 60 * 60 * 1000L);
    }

    private void shutdown() {
        MirrorState.removeListener(stateListener);
        if (wakeLock != null) {
            if (wakeLock.isHeld()) wakeLock.release();
            wakeLock = null;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Mirroring", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, ProjectionService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("T-Roc Mirror attivo")
                .setContentText("Lo schermo viene mostrato sull'auto")
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Ferma", stop).build())
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        MirrorState.removeListener(stateListener);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        MirrorState.stopProjection();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
