# TBox 藍牙語音鍵橋接紀錄（BtVoiceTrigger）

讓 **DSB-0230 / SC138（Android 13）** TBox 在原生桌面狀態下，透過方向盤語音鍵送出 `AT#CI\r\n` 喚醒手機端 Google 助理；無須使用 Root、 Shizuku、無障礙服務。

![流程示意圖](docs/bt_voice_flow.svg)

## 1. 實測環境與關鍵發現

| 項目 | 實測資訊 |
|---|---|
| 目標裝置 | DSB-0230 / SC138 TBox（Android 13，搭配 2023 Subaru Forester 2.0 i-S Panasonic 原廠車機透過Apple Carplay & Android Auto 連接時使用） |
| 藍牙模組 | `com.techbt.core.SuDingBTModuleSD835`（`com.carsyso.bluetooth`），未載入原生 `HeadsetClient` / `A2dpSink` |
| 序列埠節點 | `/dev/goc_serial -> /dev/pts/0`（`crw-rw-rw-`，SELinux 為 `Permissive`） |
| 系統語音設定鍵 | `Settings.System["setting_key_voice_assist"]`（預設值 `none`，填入純套件名後即時生效） |
| 方向盤分流點 | `MPUCarPlayManager.handleSuDingBTModuleSD835Message("IF")`，前景為 `speedplay` / `hicar` / `iccocarlink` 時維持原攔截邏輯 |
| 備援系統廣播 | `com.suding.main.ACTION_EXECUTE_SH`（extra: `cmd`），由 `com.carsyso.main` 以 `uid=1000(system)` 執行 |

## 2. 已排除的路線

- 🔴 **Android 原生 `BluetoothHeadsetClient`**：`dumpsys bluetooth_manager` 未載入該 Profile。
- 🔴 **`SdBluetooth` 服務／Binder 直接呼叫**：`MainSDKService`、`BtCallService` 的 `onBind()` 回傳 `null`；`TechBTService` 的 `BinderManager` 未暴露發送語音的方法。
- 🔴 **`ACTION_EXECUTE_AT_CMD`**：`logcat`（Tag: `ATWrite`）回報 `outputStream null`，與 SD835 藍牙序列埠無關。

## 3. AT 指令與實測延遲

| 指令 | Hex（含 CR+LF） | 模組回報與車機反應 |
|---|---|---|
| `AT#CI\r\n` | `41 54 23 43 49 0d 0a` | 喚醒手機 Google 助理；兩次正常喚醒分別在約 **5.1–5.2 s** 後收到 `IW`（`BTPhoneMessage(32)`）並顯示 `VoiceDialog` 動畫 |
| `AT#CJ\r\n` | `41 54 23 43 4a 0d 0a` | 約 **84 ms** 後收到 `IY`（`BTPhoneMessage(31)`），立即收掉車機動畫且不重複喚醒手機 |

## 4. 雲端打包與安裝

1. 推送至 `main` 或到 `Actions` 分頁手動執行 **Build BtVoiceTrigger APK**。
2. 建置完成後下載 `BtVoiceTrigger-apk` 壓縮檔，解壓取得 `BtVoiceTrigger.apk`。
3. 透過 ADB 安裝並掛進系統語音鍵：

```bat
:: 安裝跳板 APK
adb install -r BtVoiceTrigger.apk

:: 綁定系統語音助理按鍵（即時生效）
adb shell settings put system setting_key_voice_assist com.jacky.btvoicetrigger

:: 手動模擬觸發並查看執行通道（直寫或廣播備援）
adb logcat -c
adb shell am start -n com.jacky.btvoicetrigger/.VoiceTriggerActivity
timeout /t 2 >nul
adb logcat -d | findstr /I "BtVoiceTrigger SystemBinShExecuteReceiver BTRead"
```

### 還原原廠設定

```bat
:: 還原為預設 none 狀態
adb shell settings put system setting_key_voice_assist none
```

## 5. 注意事項與待辦

- 🟠 **重新打包簽章差異**：CI 每次產生臨時 `debug.keystore`；若更新 APK 時遇到 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，先執行 `adb uninstall com.jacky.btvoicetrigger` 再裝新版即可。
- 🟠 **韌體安全性**：`ACTION_EXECUTE_SH` 未設呼叫權限，避免在 TBox 上安裝來路不明的 APK，也勿將原廠 APK 或個人裝置資訊提交進 Repo。
- 🟠 **切換模式**：`VoiceTriggerActivity.ENABLE_TOGGLE` 預設為 `false`（純喚醒），確認實車需求後再視狀況改為 `true`。
- ⚪ **實車待驗收**：離開電腦模式裝回車上後，確認手機設為預設 Google 助理、方向盤語音鍵可喚醒、遠離手機對車機麥克風說話能正確辨識並由車上喇叭回覆。
