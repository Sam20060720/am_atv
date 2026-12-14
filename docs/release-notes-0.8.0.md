# AMATV 0.8.0

## 下載 / Downloads

- `AMATV-0.8.0.apk`：標準版，Android 7 以上 / Standard, Android 7+
- `AMATV-0.8.0-font.apk`：內建 Noto Sans CJK TC 字型，Android 6 以上 / Bundled Noto Sans CJK TC font, Android 6+

兩版都支援 ARM32 和 ARM64。
Both support ARM32 and ARM64.

## 新功能 / New

- 播放 MV：搜尋結果裡的 MV 可以播放，會排進待播清單並自動接下一首 / Play music videos from search; they join the queue and auto-advance
- 觸控操作：卡片、選單、搜尋框、播放頁都能用手指操作 / Touch support for cards, menus, search and Now Playing
- 絲帶播放背景，會隨音樂律動 / New Ribbon player background that moves with the music
- 「音樂律動」開關，關掉後不分析音訊 / Music motion switch; when off, audio is not analysed
- 媒體庫「歌曲」預設依加入日期排序 / Library Songs sorted by date added by default

## 修正 / Fixes

- 開著音樂律動時，部分電視音量變小 / Lower volume on some TVs while music motion is on
- 從主畫面回來後，背景只畫在左下角 1/4 / Player background shrinking to the lower-left quarter after Home
- 大 DPI 電視的介面過小，現在每台電視的比例都一樣 / UI too small on high-DPI TVs; every TV now uses the same scale
- 繁體歌曲的歌詞會依設定顯示成簡體或繁體 / Chinese lyrics follow your Simplified or Traditional setting
- 帳號地區和網路地區不同時，「新發現」載入失敗 / New failing to load when account and network regions differ
- 電台無法開始時一直緩衝；地區限制的電台會直接說明 / Stations buffering forever; region-restricted stations now say so
- 電視時間錯誤時，登入頁一片白 / Blank sign-in page when the TV clock is wrong
- 律動關閉或播 Dolby Atmos 時，藝人旁的圖示改用模擬動畫 / Artist indicator animates when music motion is off or during Dolby Atmos

## 已知限制 / Known limitations

- MV 在沒有 HDCP 的電視上最高約 486p / Music videos top out around 486p on TVs without HDCP
- 播放清單和專輯裡的 MV 還不會列出 / Music videos are not yet listed in playlists and albums
- 無損音質目前無法選取 / Lossless is not available
