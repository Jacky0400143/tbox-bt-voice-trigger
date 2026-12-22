package com.jackywangtc.btvoicetrigger.v2;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

public class CancelWatcherService extends Service {
    private static final String TAG = VoiceTriggerActivity.TAG;
    private static final String CHANNEL_ID = "cancel_watcher";
    private static final int NOTIF_ID = 1001;

    // CarPlay 實測按掛斷鍵發出的非受保護系統廣播（Android Auto 通道待裝機驗證）
    private static final String ACTION_END_CALL = "com.suding.telephony.ACTION_END_CALL";

    public static final String EXTRA_MODE = "mode";
    public static final int MODE_GEMINI = 1;
    public static final int MODE_PHONE = 2;

    // 忽略啟動後 500ms 內的誤按或殘留廣播；逾時後自動收掉服務不常駐
    private static final long DEBOUNCE_MS = 500L;
    private static final long GEMINI_WINDOW_MS = 15000L;
    private static final long PHONE_WINDOW_MS = 12000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int activeMode = 0;
    private int lastStartId = 0;
    private long startedAtMs = 0L;
    private boolean receiverRegistered = false;

    private final Runnable timeoutTask = new Runnable() {
        @Override
        public void run() {
            Log.d(TAG, "CancelWatcher timeout -> stopSelf");
            activeMode = 0;
            stopSelf(lastStartId);
        }
    };

    private final BroadcastReceiver endCallReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_END_CALL.equals(intent.getAction())) {
                return;
            }
            if (activeMode == 0) {
                return;
            }
            long elapsed = SystemClock.elapsedRealtime() - startedAtMs;
            if (elapsed < DEBOUNCE_MS) {
                Log.d(TAG, "Ignored END_CALL within debounce: " + elapsed + "ms");
                return;
            }

            // 立刻鎖定狀態與反註冊，避免連發兩筆廣播重複送出取消指令
            final Context appCtx = getApplicationContext();
            final int modeToCancel = activeMode;
            final int stopId = lastStartId;
            activeMode = 0;
            handler.removeCallbacks(timeoutTask);
            unregisterEndCallReceiverSafely();
            Log.d(TAG, "ACTION_END_CALL caught (mode=" + modeToCancel + ", elapsed=" + elapsed + "ms)");

            // 等背景指令確實送完才呼叫 stopSelf(stopId)，避免服務提早退場
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        dispatchCancel(appCtx, modeToCancel);
                    } finally {
                        stopSelf(stopId);
                    }
                }
            }).start();
        }
    };

    /** 啟動短期掛斷鍵監聽；若系統擋下 FGS 啟動，只記警告不影響主要喚醒流程 */
    public static void watch(Context context, int mode) {
        try {
            Intent svc = new Intent(context, CancelWatcherService.class);
            svc.putExtra(EXTRA_MODE, mode);
            context.startForegroundService(svc);
        } catch (Exception e) {
            Log.w(TAG, "CancelWatcher start skipped: " + e.getMessage());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureNotificationChannel();
        startForeground(NOTIF_ID, buildNotification());
        registerEndCallReceiver();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        activeMode = (intent != null) ? intent.getIntExtra(EXTRA_MODE, 0) : 0;
        if (activeMode != MODE_GEMINI && activeMode != MODE_PHONE) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        // 若前一次剛在 onReceive 反註冊、隨即又再喚醒助理，這裡補掛回接收器
        if (!receiverRegistered) {
            registerEndCallReceiver();
        }
        startedAtMs = SystemClock.elapsedRealtime();
        long windowMs = (activeMode == MODE_GEMINI) ? GEMINI_WINDOW_MS : PHONE_WINDOW_MS;

        handler.removeCallbacks(timeoutTask);
        handler.postDelayed(timeoutTask, windowMs);
        Log.d(TAG, "CancelWatcher armed: mode=" + activeMode + ", window=" + windowMs + "ms");
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(timeoutTask);
        unregisterEndCallReceiverSafely();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void dispatchCancel(Context appCtx, int mode) {
        if (mode == MODE_GEMINI) {
            VoiceTriggerActivity.sendShellCommand(appCtx, VoiceTriggerActivity.CMD_CANCEL_GEMINI);
        } else if (mode == MODE_PHONE) {
            VoiceTriggerActivity.sendAtCommand(appCtx, VoiceTriggerActivity.CMD_STOP_VOICE);
        }
    }

    private void registerEndCallReceiver() {
        IntentFilter filter = new IntentFilter(ACTION_END_CALL);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(endCallReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(endCallReceiver, filter);
        }
        receiverRegistered = true;
    }

    private void unregisterEndCallReceiverSafely() {
        if (!receiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(endCallReceiver);
        } catch (IllegalArgumentException ignored) {
            // 防止重複反註冊拋錯
        }
        receiverRegistered = false;
    }

    private void ensureNotificationChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "掛斷鍵取消監聽", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("雙助理切換")
                .setContentText("待機監聽掛斷鍵取消")
                .setSmallIcon(android.R.drawable.ic_menu_close_clear_cancel)
                .setOngoing(true)
                .build();
    }
}
