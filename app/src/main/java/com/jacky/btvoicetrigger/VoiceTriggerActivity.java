package com.jacky.btvoicetrigger;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

public class VoiceTriggerActivity extends Activity {
    private static final String TAG = "BtVoiceTrigger";
    private static final String SERIAL_PATH = "/dev/goc_serial";
    private static final String CMD_START_VOICE = "AT#CI\r\n";
    private static final String CMD_STOP_VOICE = "AT#CJ\r\n";

    // true：短時間內再按一次會改送 AT#CJ 收掉動畫（注意：若助理已自動結束，12 秒內再按會多送一次 AT#CJ）
    // false：每次只送 AT#CI 喚醒助理（建議先用 false 實測車機收音）
    private static final boolean ENABLE_TOGGLE = false;
    private static final long DEBOUNCE_MS = 600L;       // 防止按鍵彈跳連發兩次
    private static final long TOGGLE_WINDOW_MS = 12000L; // 切換模式有效時間窗（12 秒）

    private static final String PREF_NAME = "voice_trigger_state";
    private static final String KEY_LAST_TRIGGER_MS = "last_trigger_ms";
    private static final String KEY_LAST_CMD = "last_cmd";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 關閉進入動畫，讓畫面看起來幾乎不閃動
        overridePendingTransition(0, 0);
        triggerAndFinish();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // singleTask 模式下連按語音鍵會走這裡，照樣觸發指令
        overridePendingTransition(0, 0);
        triggerAndFinish();
    }

    private void triggerAndFinish() {
        final String cmd = resolveCommand();
        if (cmd == null) {
            closeSilently();
            return;
        }

        // 放到背景執行緒送出指令，避免 I/O 阻塞主執行緒；送完再關閉 Activity
        new Thread(new Runnable() {
            @Override
            public void run() {
                sendAtCommand(cmd);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        closeSilently();
                    }
                });
            }
        }).start();
    }

    private String resolveCommand() {
        SharedPreferences prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long lastMs = prefs.getLong(KEY_LAST_TRIGGER_MS, 0L);

        // 忽略 600 ms 內的重複觸發，防止按鍵彈跳誤送
        if (now - lastMs < DEBOUNCE_MS) {
            Log.d(TAG, "Ignored bounce trigger");
            return null;
        }

        String nextCmd = CMD_START_VOICE;
        if (ENABLE_TOGGLE) {
            String lastCmd = prefs.getString(KEY_LAST_CMD, CMD_STOP_VOICE);
            // 僅在上一筆是啟動語音、且仍在時間窗內時才切換成關閉指令
            if (CMD_START_VOICE.equals(lastCmd) && (now - lastMs) < TOGGLE_WINDOW_MS) {
                nextCmd = CMD_STOP_VOICE;
            }
        }

        prefs.edit()
                .putLong(KEY_LAST_TRIGGER_MS, now)
                .putString(KEY_LAST_CMD, nextCmd)
                .apply();
        return nextCmd;
    }

    private void sendAtCommand(String cmdWithCrlf) {
        // 優先直寫 /dev/goc_serial（延遲最低、不依賴 shell 子行程）
        try (FileOutputStream fos = new FileOutputStream(SERIAL_PATH)) {
            fos.write(cmdWithCrlf.getBytes(StandardCharsets.US_ASCII));
            fos.flush();
            Log.d(TAG, "Direct write OK: " + cmdWithCrlf.trim());
            return;
        } catch (Exception e) {
            // 若冷開機後權限受阻，自動改走已實測有效的系統廣播保底
            Log.w(TAG, "Direct write failed, fallback to broadcast: " + e.getMessage());
        }

        String cmdBody = cmdWithCrlf.replace("\r", "").replace("\n", "");
        Intent intent = new Intent("com.suding.main.ACTION_EXECUTE_SH");
        // 限定只送給 com.carsyso.main，避免誤觸其他接收器
        intent.setPackage("com.carsyso.main");
        // 單引號保留 \r\n 交給系統 shell 的 printf 轉換成 CR+LF (0x0D 0x0A)
        intent.putExtra("cmd", "printf '" + cmdBody + "\\r\\n' > " + SERIAL_PATH);
        sendBroadcast(intent);
        Log.d(TAG, "Broadcast fallback sent: " + cmdBody);
    }

    private void closeSilently() {
        if (!isFinishing()) {
            finish();
            overridePendingTransition(0, 0);
        }
    }
}
