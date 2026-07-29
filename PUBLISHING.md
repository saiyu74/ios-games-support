# iOSゲーム共通公開手順

## 1. 公開情報を確定する

ゲームごとに次を確定する。

- App名、Bundle ID、SKU、主言語
- Support URL、Privacy URL、Marketing URL
- 説明、プロモーションテキスト、キーワード
- 主／副カテゴリ
- 販売地域、価格、リリース方式
- 年齢区分質問票
- App Privacy
- Content Rights
- 輸出コンプライアンス
- 著作権、App Review連絡先
- DSAトレーダーステータス

法的本人確認、電話番号、契約同意、税務情報はAccount Holder本人が入力する。

## 2. GitHub Pagesを準備する

1. `templates/app/` を `docs/<app-slug>/` へコピーする。
2. アプリ実装を監査し、テンプレートの変数と条件文をすべて解消する。
3. `docs/index.html` と `.github/ISSUE_TEMPLATE/*.yml` にゲームを追加する。
4. `node scripts/validate-site.mjs` を実行する。
5. push後、トップ、Support、Privacy、Content RightsがHTTP 200であることを確認する。
6. 390px程度のモバイル幅で横スクロール、文字切れ、リンク、フォーカス表示を確認する。

プライバシー文面は共通化しない。共通化するのは構造と検査項目だけであり、取得・保存・送信するデータの記述はゲームごとに確定する。

## 3. Release設定を確認する

- `PRODUCT_BUNDLE_IDENTIFIER`
- `CFBundleDisplayName`
- `MARKETING_VERSION`
- `CURRENT_PROJECT_VERSION`
- `DEVELOPMENT_TEAM`
- Releaseの自動／手動署名
- App Icon 1024×1024、alphaなし
- `PrivacyInfo.xcprivacy`
- `ITSAppUsesNonExemptEncryption`
- iOS Deployment Target、対応端末、画面方向
- Releaseで`VALIDATE_PRODUCT = YES`
- dSYM生成

## 4. Archiveを生成する

```sh
xcodebuild archive \
  -project '<PROJECT>.xcodeproj' \
  -scheme '<SCHEME>' \
  -configuration Release \
  -destination 'generic/platform=iOS' \
  -archivePath '<OUTPUT>/<APP>-<VERSION>-<BUILD>.xcarchive' \
  DEVELOPMENT_TEAM='<TEAM_ID>' \
  CODE_SIGN_STYLE=Automatic
```

確認するもの:

- Archive内のBundle ID、表示名、version、build
- `PrivacyInfo.xcprivacy`
- `ITSAppUsesNonExemptEncryption`
- `codesign --verify --deep --strict`
- `.dSYM`

## 5. App Store Connect用IPAを書き出す

ExportOptionsの主要値:

```xml
<key>destination</key>
<string>export</string>
<key>method</key>
<string>app-store-connect</string>
<key>signingStyle</key>
<string>automatic</string>
<key>teamID</key>
<string>TEAM_ID</string>
```

```sh
xcodebuild -exportArchive \
  -archivePath '<ARCHIVE>' \
  -exportPath '<EXPORT_DIR>' \
  -exportOptionsPlist '<ExportOptions.plist>' \
  -allowProvisioningUpdates
```

確認するもの:

- Apple Distribution署名
- App Store用Provisioning Profile
- `get-task-allow = false`
- `beta-reports-active = true`
- IPAのSHA-256

## 6. App Store Connectへ登録する

ビルドアップロード前に、Bundle IDに対応する新規Appレコードを作る。

- Platform: iOS
- App名
- 主言語
- Bundle ID
- SKU
- ユーザーアクセス

アプリレコードがない場合、Xcodeアップロードは`missingApp`で失敗する。この場合はビルドや署名を作り直さず、App Store Connect側のレコード作成を先に行う。

## 7. TestFlightから審査へ進む

1. IPAをアップロードする。
2. Apple側の処理完了と警告の有無を確認する。
3. TestFlight内部テスターへ配布する。
4. 起動、保存復旧、主要ゲームループ、アクセシビリティ、課金／広告がある場合はSandbox動作を確認する。
5. App Storeバージョンへビルドを選択する。
6. メタデータとスクリーンショットを最終確認する。
7. App Reviewへ提出する。
8. 原則として「審査承認後に手動リリース」を選ぶ。

## 8. 成果物を保管する

ゲームごとに以下を同じディレクトリへ保存する。

- `.xcarchive`
- App Store用`.ipa`
- `DistributionSummary.plist`
- `ExportOptions.plist`
- export/uploadログ
- `SHA256SUMS.txt`
- App Store Connect入力チェックリスト
- 提出スクリーンショット
