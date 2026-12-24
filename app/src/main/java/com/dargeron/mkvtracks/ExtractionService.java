package com.dargeron.mkvtracks;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

/**
 * Keeps the process and the processor awake while {@link ExtractionSession} works, and shows its
 * progress. The session does the work, so the job does not depend on this service.
 */
public final class ExtractionService extends Service {
    private static final String CHANNEL = "track_operations";
    private static final String CANCEL = "com.dargeron.mkvtracks.CANCEL";
    private static final int RUNNING = 1;
    static final int RESULT = 2;
    private static final int UPDATE_INTERVAL_MS = 1000;
    private static final long WAKE_LIMIT_MS = 10 * 60_000L;

    /** True while the activity is on screen, where it shows results itself. */
    static boolean activityVisible;

    private final Runnable observer = this::sessionChanged;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable delayedUpdate = this::showProgress;
    private ExtractionSession session;
    private NotificationManager notifications;
    private PowerManager.WakeLock wakeLock;
    private Job watched;
    private boolean observing;
    private long wokenAt, shownAt;
    private String shown = "";

    @Override
    public void onCreate() {
        super.onCreate();
        session = ExtractionSession.get(this);
        notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.channel_description));
        notifications.createNotificationChannel(channel);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && CANCEL.equals(intent.getAction())) {
            session.cancel();
            if (!observing) stopSelf(startId);
            return START_NOT_STICKY;
        }
        // Android ends the app if a service started this way does not reach the foreground, so this comes
        // first even if the job is already done.
        enterForeground();
        watched = session.job();
        if (watched == null) {
            stop();
            return START_NOT_STICKY;
        }
        notifications.cancel(RESULT);
        stayAwake();
        if (!observing) {
            observing = true;
            session.observe(observer);
        }
        return START_NOT_STICKY;
    }

    private void enterForeground() {
        Notification notification = progressNotification();
        if (Build.VERSION.SDK_INT < 29) {
            startForeground(RUNNING, notification);
            return;
        }
        try {
            startForeground(RUNNING, notification, Build.VERSION.SDK_INT >= 35
                    ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } catch (RuntimeException error) {
            // From Android 15 each type has its own time limit per day. If one is used up, try the other.
            try {
                startForeground(RUNNING, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } catch (RuntimeException refused) {
                // The job goes on without the service for as long as Android lets the process run.
            }
        }
    }

    private void sessionChanged() {
        if (session.job() != watched || watched == null) {
            showResult();
            stop();
            return;
        }
        if (SystemClock.elapsedRealtime() - wokenAt > WAKE_LIMIT_MS / 2) stayAwake();
        // The system drops notifications that change too often, possibly including the last one.
        main.removeCallbacks(delayedUpdate);
        main.postDelayed(delayedUpdate,
                Math.max(0, shownAt + UPDATE_INTERVAL_MS - SystemClock.elapsedRealtime()));
    }

    private void showProgress() {
        if (watched == null || session.job() != watched) return;
        String state = watched.stage + watched.percent + watched.isCancelled();
        if (state.equals(shown)) return;
        shown = state;
        shownAt = SystemClock.elapsedRealtime();
        notifications.notify(RUNNING, progressNotification());
    }

    private Notification progressNotification() {
        Job job = session.job();
        Notification.Builder builder = base()
                .setContentTitle(job == null ? getString(R.string.app_name) : job.stage)
                .setOngoing(true);
        if (job == null) return builder.build();
        if (session.video() != null && job.isSave()) builder.setContentText(session.video().name);
        builder.setProgress(100, Math.max(0, job.percent), job.percent < 0);
        if (!job.isCancelled()) {
            Intent cancel = new Intent(this, ExtractionService.class).setAction(CANCEL);
            PendingIntent action = PendingIntent.getService(this, 0, cancel, PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_close),
                    getString(R.string.cancel), action).build());
        }
        return builder.build();
    }

    private void showResult() {
        Notice notice = session.notice();
        if (activityVisible || notice == null) return;
        notifications.notify(RESULT, base()
                .setContentTitle(notice.title)
                .setContentText(notice.body)
                .setStyle(new Notification.BigTextStyle().bigText(notice.body))
                .setAutoCancel(true)
                .build());
    }

    private Notification.Builder base() {
        Intent show = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(getColor(R.color.notification))
                .setContentIntent(PendingIntent.getActivity(this, 0, show, PendingIntent.FLAG_IMMUTABLE))
                .setOnlyAlertOnce(true);
    }

    /** The lock has a limit, so that a job that hangs cannot drain the battery. Progress renews it. */
    private void stayAwake() {
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MKVTracks:Extraction");
            wakeLock.setReferenceCounted(false);
        }
        wakeLock.acquire(WAKE_LIMIT_MS);
        wokenAt = SystemClock.elapsedRealtime();
    }

    private void stop() {
        watched = null;
        main.removeCallbacks(delayedUpdate);
        if (observing) session.removeObserver(observer);
        observing = false;
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onTimeout(int startId, int foregroundServiceType) {
        session.stopForTimeLimit();
        stop();
    }

    @Override
    public void onDestroy() {
        stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
