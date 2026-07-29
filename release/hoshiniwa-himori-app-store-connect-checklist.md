# 星庭ヒモリ App Store Connect入力チェックリスト

更新日: 2026-07-29

## 1. 実装監査結果

- [x] Bundle ID: `com.saiyu74.game06.hoshiniwahimori`
- [x] 表示名: `星庭ヒモリ`
- [x] Version / Build: `1.0 (1)`
- [x] Team候補: `ZS59LF69W9`（同一開発環境の公開準備済みアプリと一致）
- [x] iOS 17.0以上、iPhone専用
- [x] 横画面のみ
- [x] App Icon: 1024×1024、alphaなし
- [x] `PrivacyInfo.xcprivacy`: UserDefaults、理由コード`CA92.1`
- [x] 独自暗号化なし: `ITSAppUsesNonExemptEncryption = NO`
- [x] 外部通信なし
- [x] 広告・トラッキングなし
- [x] 解析・クラッシュ解析SDKなし
- [x] StoreKit、課金、サブスクリプションなし
- [x] Game Center、オンラインランキング、iCloud、Sign in with Appleなし
- [x] アカウント、ログイン、ユーザー投稿なし
- [x] 第三者SDK・Swift Packageなし
- [x] 保存先はUserDefaultsのみ
- [x] 保存内容はスコア、ウェーブ、操作回数、盤面、塔配置、乱数シード、進行メッセージ
- [x] 「進行をリセット」は保存中の進行を初期状態で上書き
- [x] 完全削除方法はアプリ削除

## 2. 公開URL

- [ ] Marketing URL: `https://saiyu74.github.io/ios-games-support/hoshiniwa-himori/`
- [ ] Support URL: `https://saiyu74.github.io/ios-games-support/hoshiniwa-himori/support.html`
- [ ] Privacy Policy URL: `https://saiyu74.github.io/ios-games-support/hoshiniwa-himori/privacy.html`
- [ ] Content Rights: `https://saiyu74.github.io/ios-games-support/hoshiniwa-himori/content-rights.html`
- [x] ローカルでは4ページと共通トップがHTTP 200
- [x] 390×844pxで横スクロールなし
- [ ] GitHub Pages反映後に上記4 URLのHTTP 200を再確認

## 3. App Store情報

- [ ] App Store Connectで新規Appレコードを作成
- [ ] Platform: iOS
- [ ] App名: `星庭ヒモリ`
- [ ] プライマリ言語: 日本語
- [ ] Bundle ID: `com.saiyu74.game06.hoshiniwahimori`
- [ ] SKU案: `HOSHINIWA-HIMORI-IOS-001`
- [ ] ユーザーアクセス: Full Access
- [ ] サブタイトル案: `塔を配置して星庭を守る`
- [ ] プライマリカテゴリ: ゲーム > ストラテジー
- [ ] セカンダリカテゴリ: ゲーム > カジュアル
- [ ] 著作権: `2026 saiyu74`（権利者の正式表示をAccount Holderが確認）
- [ ] 標準EULA
- [ ] Kidsカテゴリを使用しない
- [ ] 年齢区分質問票: 外部交流、ギャンブル、課金、広告なし。影の精霊への抽象的な防衛表現を質問票上で正確に申告し、Apple算出値を採用
- [ ] App Privacy: 「このアプリからデータを収集していません」
- [ ] Content Rights: 同梱画像の制作記録・利用許諾確認後に回答
- [ ] 輸出コンプライアンス: 非免除暗号化を使用しない
- [ ] DSAトレーダーステータスをAccount Holderが確認

## 4. 日本語メタデータ案

### プロモーションテキスト

星庭へ守りの塔を配置し、ウェーブを進めよう。通信やアカウント登録なしで遊べる、幻想的なオフライン防衛ゲームです。

### 説明

夜空に浮かぶ星庭へ、影が近づいています。
限られた場所へ守りの塔を配置し、ウェーブを進めながら庭の守りを強くしましょう。

特徴
・シンプルな操作で塔を配置
・ウェーブと塔の数をひと目で確認
・進行状況はiPhone内に自動保存
・インターネット接続、アカウント登録、広告、アプリ内課金なし

自分のペースで星庭の防衛を楽しめる、iPhone向け2Dタワーディフェンスです。

### キーワード

`タワーディフェンス,防衛,戦略,塔,ウェーブ,オフライン,カジュアル,星庭`

### App Review Notes案

サインイン、レビュー用アカウント、外部通信、課金はありません。「はじめる」を選択後、「配置」を繰り返すと塔が増え、ウェーブ表示が進みます。右上の設定から進行をリセットできます。進行はUserDefaultsだけへ保存します。

## 5. スクリーンショット

- [ ] App Store Connectが現在要求するiPhone表示サイズを確認
- [ ] タイトル画面
- [ ] 星庭のプレイ画面
- [ ] 塔を複数配置した状態
- [ ] ウェーブが進行した状態
- [ ] 設定・進行リセット
- [ ] 文字、端末枠、誤認させる未実装機能が写っていないことを確認

## 6. ArchiveとIPA

- [ ] generic iOS Release Archive生成
- [ ] Apple Distribution署名
- [ ] App Store用Provisioning Profile
- [ ] dSYM同梱
- [ ] `PrivacyInfo.xcprivacy`同梱
- [ ] `Info.plist`: Bundle ID、表示名、Version、Build、暗号化申告
- [ ] `codesign --verify --deep --strict`
- [ ] `app-store-connect` methodでIPA export
- [ ] `get-task-allow = false`
- [ ] `beta-reports-active = true`
- [ ] Archive、IPA、dSYMのSHA-256記録
- [ ] Build `1`が未使用であることを確認。使用済みなら番号を上げて再Archive

## 7. 配信とReview

- [ ] 販売地域をAccount Holderが決定
- [ ] 価格をAccount Holderが決定
- [ ] まずTestFlight内部テスト
- [ ] 起動、配置、保存復旧、リセット、VoiceOver、横画面を実機確認
- [ ] App Review連絡先の氏名、メール、電話番号を入力
- [ ] App Storeバージョンへ検証済みビルドを選択
- [ ] 審査提出
- [ ] 承認後の手動リリース

## 8. 現在のブロッカー

- App Store Connect Webのログイン状態と新規Appレコード作成状況を未確認
- Apple Distribution証明書／秘密鍵とApp Store配布プロファイルの有効性を未確認
- App Review連絡先電話番号、法的本人確認、DSA申告はAccount Holder本人の入力が必要
- 販売地域、価格、リリース方式の最終意思決定が必要
- App Icon、起動画面・プレイ画面画像の制作記録または利用許諾証跡を確認する必要がある
- 現実装は単一ボタン中心の簡易ゲームループであり、App Review 4.2（Minimum Functionality）を満たす完成度かリリース前に再評価が必要
