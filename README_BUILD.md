# 可編譯 Android APP 專案包（含自動相簿截圖監聽 + 小白卡辨識 + 手動退路）

本專案已整合 `外送助手_v29_24_auto.html`（置於 `app/src/main/assets/index.html`）與 Android WebView 專案骨架，並加入相簿新截圖偵測推送至 `window.handleAutoScreenshot(...)`，同時保留手動選圖與手動輸入退路。

## 編譯方式
- 在 Android Studio 開啟此資料夾後執行 **Build -> Build Bundle(s) / APK(s) -> Build APK(s)**，或於終端機執行 `gradle assembleDebug`（若本機已有 `gradlew` 可直接跑 `./gradlew assembleDebug`）。
- 產出路徑：`app/build/outputs/apk/debug/app-debug.apk`。
