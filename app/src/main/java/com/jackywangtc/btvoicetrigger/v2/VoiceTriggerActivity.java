package com.jackywangtc.btvoicetrigger.v2;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.WindowManager;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

public class VoiceTriggerActivity extends Activity {
    // 開放給同套件的 CancelWatcherService 共用 log Tag 與取消指令
    static final String TAG = "BtVoiceTrigger";
    private static final String SERIAL_PATH = "/dev/goc_serial";
    private static final String CMD_START_VOICE = "AT#CI\r\n";
    static final String CMD_STOP_VOICE = "AT#CJ\r\n";
    static final String CMD_CANCEL_GEMINI = "input keyevent 4";

    // true：單按＝車機 Gemini、雙按＝手機助理（AT#CI）
    // false：單按＝手機助理（AT#CI）、雙按＝車機 Gemini
    private static final boolean SINGLE_TAP_CAR_GEMINI = true;

    // 219 (KEYCODE_ASSIST) 與 231 (KEYCODE_VOICE_ASSIST) 實測皆叫出 FloatyActivity；預設用 219
    private static final int CAR_GEMINI_KEYCODE = 219;

    // 方案 A：降為 0L，避免 109ms/113ms 的真實快連按被當成開關彈跳濾掉
    private static final long MIN_DOUBLE_TAP_MS = 0L;
    // 方案 A：放寬到 550L，涵蓋自然節奏偏慢（實測曾達 394ms）的連按
    private static final long DOUBLE_TAP_WINDOW_MS = 550L;

    // 分流冷卻：手機助理偶爾需 ~1.3s 才出動畫，拉長冷卻避免補按誤開車機 Gemini
    private static final long COOLDOWN_CAR_MS = 700L;
    private static final long COOLDOWN_PHONE_MS = 1500L;

    // 僅放行標準撥號字元，避免異常 tel: URI 造成 shell 注入風險
    private static final Pattern TEL_PATTERN = Pattern.compile("^[0-9+*#,;]+$");

    private static final int ACTION_CAR_GEMINI = 1;
    private static final int ACTION_PHONE_ASSISTANT = 2;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static boolean sWaitingForSecondTap = false;
    private static long sFirstTapMs = 0L;
    private static long sCooldownUntilMs = 0L;
    private static Runnable sPendingSingleTap = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 550ms 等待期間讓透明視窗不攔截觸控與焦點，避免影響車機畫面操作
        getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        overridePendingTransition(0, 0);
        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        overridePendingTransition(0, 0);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onDestroy() {
        // Activity 被系統銷毀時清掉待機任務，避免殘留錯誤狀態或記憶體洩漏
        if (!isChangingConfigurations() && sPendingSingleTap != null) {
            MAIN_HANDLER.removeCallbacks(sPendingSingleTap);
            sPendingSingleTap = null;
            sWaitingForSecondTap = false;
        }
        super.onDestroy();
    }

    private void handleIncomingIntent(Intent intent) {
        String action = intent != null ? intent.getAction() : "null";
        Uri data = intent != null ? intent.getData() : null;
        Log.d(TAG, "Launched action=" + action + " data=" + (data != null ? data.toString() : "null"));

        // 帶號碼的 tel: 連結作為備用入口，跳過雙按判定與掛斷取消監聽，直接送出 AT#CW<號碼>
        if (data != null && "tel".equalsIgnoreCase(data.getScheme())) {
            String raw = data.getSchemeSpecificPart();
            String cleaned = raw != null ? raw.replaceAll("[\\s\\-()]", "") : "";
            if (!cleaned.isEmpty() && TEL_PATTERN.matcher(cleaned).matches()) {
                cancelPendingSingleTap();
                sCooldownUntilMs = SystemClock.elapsedRealtime() + COOLDOWN_CAR_MS;
                Log.d(TAG, "Direct dial via AT#CW (len=" + cleaned.length() + ")");
                sendAtCommandAsyncAndClose("AT#CW" + cleaned + "\r\n");
                return;
            }
            Log.w(TAG, "Ignored invalid tel URI");
        }

        handleTap();
    }

    private void handleTap() {
        long now = SystemClock.elapsedRealtime();

        if (sWaitingForSecondTap) {
            long elapsed = now - sFirstTapMs;
            if (elapsed < MIN_DOUBLE_TAP_MS) {
                Log.d(TAG, "Ignored switch bounce: " + elapsed + "ms");
                return;
            }
            if (elapsed <= DOUBLE_TAP_WINDOW_MS) {
                cancelPendingSingleTap();
                int doubleAction = SINGLE_TAP_CAR_GEMINI ? ACTION_PHONE_ASSISTANT : ACTION_CAR_GEMINI;
                Log.d(TAG, "Double tap detected (" + elapsed + "ms) -> action=" + doubleAction);
                executeAction(doubleAction);
                return;
            }
        }

        // 冷卻期間直接吞掉連按尾巴，不重設單按起點
        if (now < sCooldownUntilMs) {
            Log.d(TAG, "Ignored tap during cooldown (" + (sCooldownUntilMs - now) + "ms left)");
            closeSilently();
            return;
        }

        sWaitingForSecondTap = true;
        sFirstTapMs = now;
        cancelPendingRunnableOnly();

        sPendingSingleTap = new Runnable() {
            @Override
            public void run() {
                sPendingSingleTap = null;
                sWaitingForSecondTap = false;
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                int singleAction = SINGLE_TAP_CAR_GEMINI ? ACTION_CAR_GEMINI : ACTION_PHONE_ASSISTANT;
                Log.d(TAG, "Single tap confirmed -> action=" + singleAction);
                executeAction(singleAction);
            }
        };
        MAIN_HANDLER.postDelayed(sPendingSingleTap, DOUBLE_TAP_WINDOW_MS);
        Log.d(TAG, "Waiting " + DOUBLE_TAP_WINDOW_MS + "ms for possible 2nd tap...");
    }

    private void executeAction(int targetAction) {
        long cooldownMs = (targetAction == ACTION_PHONE_ASSISTANT)
                ? COOLDOWN_PHONE_MS
                : COOLDOWN_CAR_MS;
        sCooldownUntilMs = SystemClock.elapsedRealtime() + cooldownMs;

        Context appCtx = getApplicationContext();
        if (targetAction == ACTION_CAR_GEMINI) {
            // 方案 C：喚醒車機 Gemini 時同步啟動短期掛斷鍵監聽（模式 1 → 送 keyevent 4）
            CancelWatcherService.watch(appCtx, CancelWatcherService.MODE_GEMINI);
            // 由 com.carsyso.main 的系統權限代執行 input keyevent，免 INJECT_EVENTS 權限
            sendShellCommandAsyncAndClose("input keyevent " + CAR_GEMINI_KEYCODE);
        } else {
            // 方案 C：喚醒手機助理時同步啟動短期掛斷鍵監聽（模式 2 → 送 AT#CJ）
            CancelWatcherService.watch(appCtx, CancelWatcherService.MODE_PHONE);
            sendAtCommandAsyncAndClose(CMD_START_VOICE);
        }
    }

    private void sendShellCommandAsyncAndClose(final String shellCmd) {
        // 先取 ApplicationContext，避免背景執行緒執行期間 Activity 已銷毀
        final Context appCtx = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                sendShellCommand(appCtx, shellCmd);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        closeSilently();
                    }
                });
            }
        }).start();
    }

    private void sendAtCommandAsyncAndClose(final String cmdWithCrlf) {
        final Context appCtx = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                sendAtCommand(appCtx, cmdWithCrlf);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        closeSilently();
                    }
                });
            }
        }).start();
    }

    /** 主力直寫 /dev/goc_serial；失敗時改走系統廣播保底（供 CancelWatcherService 共用） */
    static void sendAtCommand(Context context, String cmdWithCrlf) {
        try (FileOutputStream fos = new FileOutputStream(SERIAL_PATH)) {
            fos.write(cmdWithCrlf.getBytes(StandardCharsets.US_ASCII));
            fos.flush();
            Log.d(TAG, "Direct write OK: " + cmdWithCrlf.trim());
            return;
        } catch (Exception e) {
            Log.w(TAG, "Direct write failed, fallback to broadcast: " + e.getMessage());
        }

        // 保底：寫檔失敗時透過 ACTION_EXECUTE_SH 代執行 printf
        String cmdBody = cmdWithCrlf.replace("\r", "").replace("\n", "");
        sendShellCommand(context, "printf '" + cmdBody + "\\r\\n' > " + SERIAL_PATH);
    }

    /** 透過 com.carsyso.main 的 SystemBinShExecuteReceiver 代執行 shell 指令（供共用） */
    static void sendShellCommand(Context context, String shellCmd) {
        Intent intent = new Intent("com.suding.main.ACTION_EXECUTE_SH");
        intent.setPackage("com.carsyso.main");
        intent.putExtra("cmd", shellCmd);
        context.sendBroadcast(intent);
        Log.d(TAG, "Shell broadcast sent: " + shellCmd);
    }

    private void cancelPendingSingleTap() {
        cancelPendingRunnableOnly();
        sWaitingForSecondTap = false;
    }

    private void cancelPendingRunnableOnly() {
        if (sPendingSingleTap != null) {
            MAIN_HANDLER.removeCallbacks(sPendingSingleTap);
            sPendingSingleTap = null;
        }
    }

    private void closeSilently() {
        if (!isFinishing() && !isDestroyed()) {
            finish();
            overridePendingTransition(0, 0);
        }
    }
}
