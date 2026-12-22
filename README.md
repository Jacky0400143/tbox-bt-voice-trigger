# TBox 藍牙語音鍵橋接紀錄（BtVoiceTrigger v2 / 雙助理切換）

讓 **DSB-0230 / SC138（Android 13）** TBox 在原生桌面狀態下，透過方向盤語音鍵實現**單按喚醒車機 Gemini、雙按喚醒手機端 Google 助理**（送出 `AT#CI\r\n`），並於喚醒後短暫監聽**方向盤掛斷鍵取消助理**；無須使用 Root、Shizuku 或無障礙服務。

![雙助理切換架構流程圖](docs/bt_voice_flow.svg)

---

## 1. 實測環境與關鍵發現

| 項目 | 實測資訊 |
|---|---|
| 目標裝置 | DSB-0230 / SC138 TBox（Android 13，搭配 2023 Subaru Forester 5.5 代 2.0 i-S Panasonic 原廠車機，CarPlay / Android Auto 連線使用） |
| 套件與分支 | `com.jackywangtc.btvoicetrigger.v2`（`dual-tap` 分支；舊版 `main` 為 `com.jacky.btvoicetrigger`） |
| 藍牙模組 | `com.techbt.core.SuDingBTModuleSD835`（`com.carsyso.bluetooth`），未載入原生 `HeadsetClient` / `A2dpSink` |
| 序列埠節點 | `/dev/goc_serial -> /dev/pts/0`（`crw-rw-rw-`，SELinux 為 `Permissive`） |
| 系統語音設定鍵 | `Settings.System["setting_key_voice_assist"]`（預設 `none`，填入 `com.jackywangtc.btvoicetrigger.v2` 即時生效） |
| 方向盤分流點 | `MPUCarPlayManager.handleSuDingBTModuleSD835Message("IF")`（CarPlay：`RequestSiri action:2`；AA：`SdAAReverse keycode:84`）；前景為 `speedplay` / `hicar` / `iccocarlink` 時維持原攔截邏輯 |
| 備援系統廣播 | `com.suding.main.ACTION_EXECUTE_SH`（extra: `cmd`），由 `com.carsyso.main` 以 `uid=1000(system)` 執行 |
| 掛斷取消服務 | `CancelWatcherService`（短期前景服務，動態監聽 `com.suding.telephony.ACTION_END_CALL`，逾時或完成即 `stopSelf()`） |

## 2. 雙助理切換與掛斷取消行為（`v2` 方案 A+C）

| 操作 | 觸發條件 / 視窗 | 執行動作 | 備註 |
|---|---|---|---|
| **單按語音鍵** | `550 ms` 內無第 2 下 | `ACTION_EXECUTE_SH` → `input keyevent 219` | 喚醒車機 Gemini（`FloatyActivity`）；啟動 `MODE_GEMINI` 監聽 |
| **雙按語音鍵** | `0–550 ms` 內連按 2 下 | 直寫 `/dev/goc_serial` 送出 `AT#CI\r\n`（失敗改廣播保底） | 喚醒手機助理；啟動 `MODE_PHONE` 監聽 |
| **掛斷鍵取消 Gemini** | 啟動後 `0.5–15 s` 內 | `ACTION_END_CALL` → `input keyevent 4` | 收掉浮動視窗，不常駐背景 |
| **掛斷鍵取消手機助理** | 啟動後 `0.5–12 s` 內 | `ACTION_END_CALL` → 直寫 `AT#CJ\r\n` | 避免誤送返回鍵影響導航畫面 |
| **備用撥號入口** | `tel:<號碼>` URI | 直接送出 `AT#CW<號碼>\r\n` | 跳過雙按判定與掛斷監聽，僅放行標準撥號字元 |

* **按鍵邊緣與透傳：** CarPlay 與 Android Auto 皆在按下瞬間送出 `IF`，放開事件不會重複觸發；雙按等待期間透明視窗啟用 `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE`，不攔截觸控與焦點。
* **參數調校紀錄（方案 A）：** `MIN_DOUBLE_TAP_MS` 由 `120L` 改為 `0L`（實測方向盤 `194 ms` 連按受啟動延遲壓縮為 `113 ms`、面板曾見 `109 ms` 會被誤判彈跳），`DOUBLE_TAP_WINDOW_MS` 由 `420L` 改為 `550L`（涵蓋實測達 `394 ms` 的自然連按），`COOLDOWN_MS` 維持 `500L`。

## 3. 已排除的路線

- 🔴 **Android 原生 `BluetoothHeadsetClient`**：`dumpsys bluetooth_manager` 未載入該 Profile。
- 🔴 **`SdBluetooth` 服務／Binder 直接呼叫**：`MainSDKService`、`BtCallService` 的 `onBind()` 回傳 `null`；`TechBTService` 的 `BinderManager` 未暴露發送語音的方法。
- 🔴 **`ACTION_EXECUTE_AT_CMD`**：`logcat`（Tag: `ATWrite`）回報 `outputStream null`，與 SD835 藍牙序列埠無關。

## 4. AT 指令與實測延遲（電腦模式基準）

測試環境：電腦模式、`adb shell` 搭配 `log -t TestMark` 同行程打標記。關鍵前提為**手機端預設數位助理必須設為「永遠（Always）」**，否則會出現 ~5.1 s 延遲且未見 `T0`/`T1`/`IO1` 事件。

| 測試條件與指令 | Hex（含 CR+LF） | 指令 → 模組回報（`IW` / `IY`） | 指令 → UI 反應（`VoiceDialog`） | 實測現象與備註 |
|---|---|---|---|---|
| **設為永遠**｜`AT#CI\r\n`（`R3_DIR`） | `41 54 23 43 49 0d 0a` | **163 ms** | **217 ms** | 車機動畫與手機麥克風幾乎同步開啟；伴隨 `T0`/`IO1`（`msg 20`/`23`），未說話約 **8.1–8.3 s** 後依序 `T1`/`IO1` → `MF10`/`MG3`/`IY` 自動關閉 |
| **設為永遠**｜`AT#CJ\r\n`（進行中第 3 秒） | `41 54 23 43 4a 0d 0a` | **104 ms**（`IY`×2）<br>**129 ms**（`T1`/`IO1`） | **196 ms**（`dismiss()`） | 車機立即關閉；手機端會短暫顯示一段結束收音／回覆過場動畫後關閉（`getCurrentVoiceDialState:1` 於 205 ms） |
| **設為永遠**｜`AT#CJ\r\n`（空閒補送 R2/R3） | `41 54 23 43 4a 0d 0a` | **158–186 ms** | 已提前自動 `dismiss()` | 兩筆皆在自動結束 ~1.5 s 後才送達，仍會正常回報單筆 `IY` |
| **未設永遠（對照）**｜`AT#CI\r\n`（6 輪） | `41 54 23 43 49 0d 0a` | **5107–5234 ms** | **5144–5270 ms** | 直寫 5107–5143 ms／廣播 5169–5234 ms（含 CLI 開銷多 49–59 ms），未見 `T0`/`T1`/`IO1` |
| **未設永遠（對照）**｜`AT#CJ\r\n`（進行中） | `41 54 23 43 4a 0d 0a` | **72–166 ms** | **117–226 ms** | 僅關閉車機動畫（`MG3`/`IY`），未同步影響手機端 |

> 補充：渲染耗時（`BTRead` 收到後至 UI 動作）`showVoiceDialog` 約 54 ms、`mVoiceDialog.dismiss()` 約 44 ms；`T0`/`T1`/`IO1` 推測對應 HFP SCO 語音音訊通道啟閉（尚未對照 Java 原始碼確認）。

## 5. 專案結構、打包與安裝

```text
tbox-bt-voice-trigger/
├── app/src/main/
│   ├── AndroidManifest.xml                       # 含 FOREGROUND_SERVICE 與 CancelWatcherService 宣告
│   └── java/com/jackywangtc/btvoicetrigger/v2/
│       ├── VoiceTriggerActivity.java             # 雙按狀態機、串口直寫與 Shell 廣播共用邏輯
│       └── CancelWatcherService.java             # 短期前景服務，動態監聽 ACTION_END_CALL
├── docs/
│   └── bt_voice_flow.svg                         # 實車訊號鏈與 A+C 狀態機向量圖
└── .github/workflows/
    └── build-apk.yml                             # GitHub Actions 自動編譯與簽署 APK
