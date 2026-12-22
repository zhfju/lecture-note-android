# 記 — Android 平板極簡錄音／實時逐字稿／同步翻譯 App

## 核心功能

- **中／英／中英夾雜錄音與實時轉錄**：單一 `AudioRecord`（16 kHz, 16-bit mono PCM）同步分流：
  - 本機編碼為 **`.m4a`（AAC-LC）**，支援暫停/繼續且時間軸精準對齊。
  - 即時串流至 **`gemini-transcribe-live-1`** WebSocket（自動偵測多語與中英夾雜、自動處理 `goAway` / `sessionResumption` 突破 10 分鐘連線限制）。
- **會修正的逐字稿**：句子定稿後交由 **`gemini-3.8-flash`**（設定內可切換 `gemini-3.5-flash-lite`）參考前後文修正最近 1～2 句的專有名詞、錯字、英文大小寫與標點。
- **同步繁體中文翻譯**：右側抽屜**完整展開時**即開啟翻譯（從「現在這句」開始，不回補歷史句），**完整收合時**即關閉翻譯。
- **前景背景錄音**：使用 Android Microphone Foreground Service + 通知欄控制（暫停／繼續／停止），螢幕關閉或切換 App 仍持續錄音；錄音畫面不強制保持螢幕常亮。
- **斷網容錯**：斷網時照常錄製 `.m4a` 不丟檔，連線恢復後自動續連 Gemini。
- **分別獨立導出**：
  - 錄音：`.m4a`
  - 逐字稿：`.srt`（含時間軸）
  - 翻譯稿：`.md`（純繁體中文譯文）

## 極簡手勢操作

- **左側邊緣拖曳**：跟手拖曳，放手兩段吸附（全關 `0` 或全開螢幕寬度 `1/3`），顯示尚未定稿的即時逐字稿。
- **中間區域**：顯示已定稿完整句，可自由上下滑動；停止操作 **3 秒後**自動滑回最新句子。
- **右側邊緣拖曳**：跟手拖曳，放手兩段吸附（全關 `0` 或全開螢幕寬度 `1/3`），控制翻譯開關；**不可獨立上下滑動**，與中間逐句完全對齊同步捲動。
- **回看模式**：從首頁點開任一筆錄音，沿用同一個極簡版面（不顯示左側欄），點擊任一句即可跳播錄音。

## 建置與安裝

1. 使用 **Android Studio** 開啟 `/home/antigravity/lecture-note-android`，或直接執行：
   ```bash
   ./gradlew assembleDebug
   ```
2. Debug APK 輸出路徑：
   `app/build/outputs/apk/debug/app-debug.apk`
3. 透過 USB 或檔案傳至 Android 平板安裝後，點首頁右上角齒輪輸入你的 **Gemini API Key**（加密儲存於本機）。

## 主要檔案結構

- `app/src/main/java/com/lecturenote/app/audio/AacPcmRecorder.kt` — 單一麥克風雙路錄音與 AAC `.m4a` 編碼
- `app/src/main/java/com/lecturenote/app/audio/RecordingService.kt` — 前景服務、斷網重連、滾動修正與條件式翻譯調度
- `app/src/main/java/com/lecturenote/app/gemini/GeminiLiveTranscriber.kt` — `gemini-transcribe-live-1` WebSocket 串流客戶端
- `app/src/main/java/com/lecturenote/app/gemini/GeminiTextProcessor.kt` — 句尾校對與繁體中文翻譯 REST 客戶端
- `app/src/main/java/com/lecturenote/app/data/` — Room 資料庫與加密 `AppPreferences`
- `app/src/main/java/com/lecturenote/app/export/` — `.m4a` / `.srt` / `.md` 獨立導出格式化與 SAF 儲存
- `app/src/main/java/com/lecturenote/app/ui/components/SyncedTranscriptWorkspace.kt` — 兩段吸附抽屜與同步捲動核心版面
- `app/src/main/java/com/lecturenote/app/ui/home/HomeScreen.kt` — 極簡首頁與 API Key 設定
- `app/src/main/java/com/lecturenote/app/ui/record/RecordingScreen.kt` — 極簡錄音畫面
- `app/src/main/java/com/lecturenote/app/ui/playback/PlaybackScreen.kt` — 極簡回看與跳播畫面
