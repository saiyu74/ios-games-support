# 余白びより App Store Connect入力チェックリスト

更新日: 2026-07-29

## 1. 実装監査結果

- [x] Bundle ID: `jp.co.jck-network.game01.yohakubiyori`
- [x] 表示名: `余白びより`
- [x] Version / Build: `1.0 (1)`
- [x] Team: `ZS59LF69W9`
- [x] iOS 17.0以上、iPhone専用
- [x] App Icon: 1024×1024
- [x] `PrivacyInfo.xcprivacy`: UserDefaults、理由コード`CA92.1`
- [x] 独自暗号化なし: `ITSAppUsesNonExemptEncryption = NO`
- [x] 外部通信なし
- [x] 広告・トラッキングなし
- [x] 解析SDKなし
- [x] StoreKit、課金、サブスクリプションなし
- [x] Game Center、iCloud、Sign in with Appleなし
- [x] アカウント、ログイン、ユーザー投稿なし
- [x] 第三者SDK・Swift Packageなし
- [x] 保存先はUserDefaultsのみ
- [x] 保存内容は進行状況、設定、端末内ランキング、バックアップ、未反映記録、復旧通知
- [x] 「進行をリセット」は盤面・スコア・手数のみ。ランキングと設定は残る
- [x] 完全削除方法はアプリ削除

## 2. 公開URL

- [x] Marketing URL: `https://saiyu74.github.io/ios-games-support/yohakubiyori/`
- [x] Support URL: `https://saiyu74.github.io/ios-games-support/yohakubiyori/support.html`
- [x] Privacy Policy URL: `https://saiyu74.github.io/ios-games-support/yohakubiyori/privacy.html`
- [x] Content Rights: `https://saiyu74.github.io/ios-games-support/yohakubiyori/content-rights.html`
- [ ] GitHub Pagesへpush後、4 URLのHTTP 200とモバイル表示を確認

## 3. App Store情報

- [ ] App Store Connectで新規Appレコードを作成
- [ ] App名: `余白びより`
- [ ] プライマリ言語: 日本語
- [ ] SKUを確定（案: `YOHABIYORI-IOS-001`）
- [ ] サブタイトル案: `余白を守る、やさしいパズル`
- [ ] プライマリカテゴリ: ゲーム > パズル
- [ ] セカンダリカテゴリ: ゲーム > カジュアル
- [ ] 著作権者の正式名称
- [ ] 標準EULA
- [ ] Kidsカテゴリを使用しない
- [ ] 年齢区分質問票を回答。実装上は暴力、性的表現、ギャンブル、交流機能なしで4+想定
- [ ] App Privacy: データ収集なし、トラッキングなし
- [ ] Content Rights質問: 下記素材証跡の確認後に回答
- [ ] 価格: 無料でよいかユーザー確認
- [ ] 販売地域: 日本のみでよいかユーザー確認
- [ ] 日本のみの場合、EU非配信として当該アプリのDSA設定を確認
- [ ] リリース方式: 手動リリースでよいかユーザー確認

## 4. 素材とContent Rights

実装に同梱されている素材:

- `AppIcon-1024.png`
- `launch-illustration-v2.png`
- `ambient.m4a`
- `place.wav`
- `line-clear.wav`
- Appleシステムフォント
- SF Symbols

提出前確認:

- [ ] アプリアイコンの制作記録または利用許諾
- [ ] 起動画面イラストの制作記録または利用許諾
- [ ] BGMの制作記録または利用許諾
- [ ] 効果音2点の制作記録または利用許諾
- [ ] 第三者名称・商標・著作物を含まないこと
- [ ] 必要なクレジット表記がないこと。必要ならアプリと権利ページへ追加

## 5. バイナリと画像

- [x] Release Archive生成
- [x] dSYM生成
- [x] PrivacyInfoがArchiveに同梱
- [x] 6.9インチ用スクリーンショット5枚: 1320×2868、JPEG、アルファなし
- [ ] Apple Distribution証明書またはクラウド管理配布証明書
- [ ] App Store配布プロファイル
- [ ] App Store Connect用IPA export
- [ ] IPAのBundle ID、Version、Build、Team、署名、PrivacyInfo、dSYM、SHA-256を再検証
- [ ] Build `1`が未使用であることを確認。使用済みなら番号を上げて再Archive

## 6. App ReviewとTestFlight

- [ ] ユーザー本人がApp Store Connectへログイン
- [ ] Review連絡先の氏名、メール、電話番号を入力
- [ ] サインイン不要、レビュー用アカウント不要と入力
- [ ] Review Notesへ操作方法を記載
- [ ] 輸出コンプライアンス: 非免除暗号化を使用しない
- [ ] TestFlight内部テストへ配布
- [ ] 盤面、得点、ゲーム終了、ランキング、設定、復旧を実機確認
- [ ] 販売地域・価格を最終確認
- [ ] 審査提出
- [ ] 承認後、手動リリース

## 7. 現在のブロッカー

- App Store ConnectのAppレコード作成状況を確認できていない
- App Store配布プロファイルがなく、Store用IPA exportは失敗
- App Store Connect APIキーがローカルにない
- Review電話番号と法的本人確認はユーザー本人対応
- 素材5点の制作記録・利用許諾証跡がリポジトリにない
- 販売地域、価格、DSA、手動リリースの最終意思決定が未確認
