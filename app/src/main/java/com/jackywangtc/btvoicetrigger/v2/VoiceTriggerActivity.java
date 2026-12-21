package com.jackywangtc.btvoicetrigger.v2;

import android.app.Activity;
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
    private static final String TAG = "BtVoiceTrigger";
    private static final String SERIAL_PATH = "/dev/goc_serial";
    private static final String CMD_START_VOICE = "AT#CI\r\n";

    // true：單按＝車機 Gemini、雙按＝手機助理（AT#CI）
    // false：單按＝手機助理（AT#CI）、雙按＝車機 Gemini
    private static final boolean SINGLE_TAP_CAR_GEMINI = true;

    // 219 (KEYCODE_ASSIST) 與 231 (KEYCODE_VOICE_ASSIST) 實測皆叫出 FloatyActivity；預設用 219
    private static final int CAR_GEMINI_KEYCODE = 219;

    private static final long MIN_DOUBLE_TAP_MS = 120L;    // 小於此值視為按鍵彈跳忽略
    private static final long DOUBLE_TAP_WINDOW_MS = 420L; // 等待第 2 下的判定時間窗
    private static final long COOLDOWN_MS = 500L;          // 執行後冷卻，擋掉三連按尾巴

    // 僅放行標準撥號字元，避免異常 tel: URI 造成 shell 注入風險
    private static final Pattern TEL_PATTERN = Pattern.compile("^[0-9+*#,;]+$");

    private static final int ACTION_CAR_GEMINI = 1;
    private static final int ACTION_PHONE_ASSISTANT = 2;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static boolean sWaitingForSecondTap = false;
    private static long sFirstTapMs = 0L;
    private static long sLastActionDoneMs = -COOLDOWN_MS;
    private static Runnable sPendingSingleTap = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 420ms 等待期間讓透明視窗不攔截觸控與焦點，避免影響車機畫面操作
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

        // 帶號碼的 tel: 連結作為備用入口，跳過雙按判定直接送出 AT#CW<號碼>
        if (data != null && "tel".equalsIgnoreCase(data.getScheme())) {
            String raw = data.getSchemeSpecificPart();
            String cleaned = raw != null ? raw.replaceAll("[\\s\\-()]", "") : "";
            if (!cleaned.isEmpty() && TEL_PATTERN.matcher(cleaned).matches()) {
                cancelPendingSingleTap();
                sLastActionDoneMs = SystemClock.elapsedRealtime();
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
                sLastActionDoneMs = now;
                int doubleAction = SINGLE_TAP_CAR_GEMINI ? ACTION_PHONE_ASSISTANT : ACTION_CAR_GEMINI;
                Log.d(TAG, "Double tap detected (" + elapsed + "ms) -> action=" + doubleAction);
                executeAction(doubleAction);
                return;
            }
        }

        if (now - sLastActionDoneMs < COOLDOWN_MS) {
            Log.d(TAG, "Ignored tap during cooldown");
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
                sLastActionDoneMs = SystemClock.elapsedRealtime();
                int singleAction = SINGLE_TAP_CAR_GEMINI ? ACTION_CAR_GEMINI : ACTION_PHONE_ASSISTANT;
                Log.d(TAG, "Single tap confirmed -> action=" + singleAction);
                executeAction(singleAction);
            }
        };
        MAIN_HANDLER.postDelayed(sPendingSingleTap, DOUBLE_TAP_WINDOW_MS);
        Log.d(TAG, "Waiting " + DOUBLE_TAP_WINDOW_MS + "ms for possible 2nd tap...");
    }

    private void executeAction(int targetAction) {
        if (targetAction == ACTION_CAR_GEMINI) {
            // 由 com.carsyso.main 的系統權限代執行 input keyevent，免 INJECT_EVENTS 權限
            sendShellCommandAsyncAndClose("input keyevent " + CAR_GEMINI_KEYCODE);
        } else {
            sendAtCommandAsyncAndClose(CMD_START_VOICE);
        }
    }

    private void sendShellCommandAsyncAndClose(final String shellCmd) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                sendShellCommand(shellCmd);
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
        new Thread(new Runnable() {
            @Override
            public void run() {
                sendAtCommand(cmdWithCrlf);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        closeSilently();
                    }
                });
            }
        }).start();
    }

    private void sendAtCommand(String cmdWithCrlf) {
        // 主力：直寫 /dev/goc_serial（延遲最低、免子行程）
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
        sendShellCommand("printf '" + cmdBody + "\\r\\n' > " + SERIAL_PATH);
    }

    private void sendShellCommand(String shellCmd) {
        Intent intent = new Intent("com.suding.main.ACTION_EXECUTE_SH");
        intent.setPackage("com.carsyso.main");
        intent.putExtra("cmd", shellCmd);
        sendBroadcast(intent);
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
