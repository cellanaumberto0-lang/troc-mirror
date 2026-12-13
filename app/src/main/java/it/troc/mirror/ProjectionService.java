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
import android.os.IBinder;

/** Servizio in primo piano obbligatorio da Android per catturare lo schermo. */
public class ProjectionService extends Service {
    static final String EXTRA_CODE = "code";
    static final String EXTRA_DATA = "data";
    static final String ACTION_STOP = "it.troc.mirror.STOP";
    private static final String CHANNEL = "mirror";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            MirrorState.stopProjection();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA, Intent.class);
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        MediaProjection mp = (data == null) ? null : mpm.getMediaProjection(code, data);
        if (mp == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        MirrorState.setOnStopped(() -> { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); });
        MirrorState.startProjection(mp);
        return START_NOT_STICKY;
    }

    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Mirroring", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, ProjectionService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("T-Roc Mirror attivo")
                .setContentText("Lo schermo viene mostrato sull'auto")
                .addAction(new Notification.Action.Builder(null, "Ferma", stop).build())
                .setOngoing(true)
                .build();
    }

    @Override public void onDestroy() { MirrorState.stopProjection(); super.onDestroy(); }

    @Override public IBinder onBind(Intent intent) { return null; }
}
