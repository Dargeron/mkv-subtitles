package com.dargeron.mkvtracks;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

public final class ExtractionService extends Service {
    private static final String CHANNEL = "track_operations";
    private static final String CANCEL = "com.dargeron.mkvtracks.CANCEL";
    private static final int RUNNING_NOTIFICATION = 1;
    private static final int RESULT_NOTIFICATION = 2;

    private final Runnable observer = this::refreshNotification;
    private ExtractionSession session;
    private ExtractionSession.Job active;
    private NotificationManager notifications;
    private PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        session = ExtractionSession.get(this);
        notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "MKV track operations",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Progress and results for opening videos and saving tracks");
        notifications.createNotificationChannel(channel);
        session.observe(observer);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && CANCEL.equals(intent.getAction())) {
            if (active != null) session.cancel();
            else if (session.current == null) stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        ExtractionSession.Job job = session.current;
        if (active != null) return START_NOT_STICKY;
        if (job == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            Notification notification = runningNotification(job);
            if (Build.VERSION.SDK_INT >= 35) {
                startForeground(RUNNING_NOTIFICATION, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(RUNNING_NOTIFICATION, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(RUNNING_NOTIFICATION, notification);
            }
            notifications.cancel(RESULT_NOTIFICATION);
            PowerManager power = getSystemService(PowerManager.class);
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MKVTracks:Extraction");
            wakeLock.acquire();
        } catch (RuntimeException error) {
            endForeground();
            session.failToStart(job);
            return START_NOT_STICKY;
        }

        active = job;
        session.run(job, () -> finish(job));
        return START_NOT_STICKY;
    }

    private void refreshNotification() {
        if (active != null && session.current == active) {
            notifications.notify(RUNNING_NOTIFICATION, runningNotification(active));
        }
    }

    private Notification runningNotification(ExtractionSession.Job job) {
        Notification.Builder notification = baseNotification()
                .setContentTitle(job.isExport() ? "Extracting MKV track" : "Opening MKV")
                .setContentText(session.status)
                .setOngoing(true)
                .setProgress(100, Math.max(0, job.progress), job.progress < 0);
        if (!job.isCancelled()) {
            Intent cancel = new Intent(this, ExtractionService.class).setAction(CANCEL);
            PendingIntent action = PendingIntent.getService(this, 0, cancel,
                    PendingIntent.FLAG_IMMUTABLE);
            notification.addAction(new Notification.Action.Builder(
                    null, "Cancel", action).build());
        }
        return notification.build();
    }

    private Notification.Builder baseNotification() {
        Intent showApp = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, showApp, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(0xFF53DFC8)
                .setContentIntent(open)
                .setOnlyAlertOnce(true);
    }

    private void finish(ExtractionSession.Job job) {
        if (active != job) return;
        try {
            if (session.saved || session.failed) {
                String title = session.saved ? "MKV track saved" : "MKV operation failed";
                notifications.notify(RESULT_NOTIFICATION, baseNotification()
                        .setContentTitle(title)
                        .setContentText(session.status)
                        .setStyle(new Notification.BigTextStyle().bigText(session.status))
                        .setAutoCancel(true)
                        .build());
            }
        } finally {
            endForeground();
        }
    }

    private void endForeground() {
        active = null;
        releaseWakeLock();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    @Override
    public void onTimeout(int startId, int foregroundServiceType) {
        if (active != null) session.cancel();
        endForeground();
    }

    @Override
    public void onDestroy() {
        if (active != null) session.cancel();
        active = null;
        session.removeObserver(observer);
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
