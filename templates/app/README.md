# 新しいゲームのサポートページ追加手順

Archive、IPA、App Store Connectまでの全体手順は
[`PUBLISHING.md`](../../PUBLISHING.md)を参照する。

1. `docs/<app-slug>/` を作成する。
2. `*.template.html` をコピーし、`.template` を外す。
3. `{{APP_NAME}}`などの変数を置換し、`{{IF_*}}`条件をすべて実装事実に合わせて解消する。
4. アプリ名、Bundle ID、取得データ、端末内保存、通信、広告、解析、課金、外部SDK、問い合わせ先を実装と照合する。
5. `docs/index.html` のゲーム一覧へリンクを追加する。
6. `.github/ISSUE_TEMPLATE/*.yml` の対象ゲームへ追加する。
7. `app-store-connect-checklist.template.md`をゲームの提出素材フォルダへコピーして確定値を記入する。
8. `node scripts/validate-site.mjs`を実行する。
9. アクセシビリティ、390px程度のモバイル表示、公開後のHTTP 200を確認する。

プライバシーポリシーはゲームごとの実装事実を記載するため、文面を確認せず流用しないこと。
