# S天気 防災通知バックエンド

S天気のDevice API、気象庁XML収集、通知handoff、APNs配信を担うJava 21 / Spring Boot 4.1 / PostgreSQLサービスです。設計の正本は `/Users/saiyu74/Documents/設計書/S_Weather_防災通知サーバー設計書.md` です。

## 実装済み

- FlywayによるPostgreSQLスキーマ（端末、購読、イベント、候補、配信job、challenge、冪等記録、feed状態）
- Device APIの登録・取得・token更新・prepare・activate・購読更新・解除・イベント差分取得
- generation、強いETag、署名cursor、端末存続中（無効化後35日）の登録成功応答冪等再生
- APNs tokenのAES-256-GCM暗号化と用途分離HMAC
- JMA Atom/XMLのサイズ制限、SSRF allowlist、DTD/外部実体禁止、原本gzip監査保存
- Atom更新日時が変わらない本文差し替えを検出する6時間ごとの条件付き再監査
- 同一entry IDの本文差し替え時に両原本を隔離し、対象カテゴリの配信を運用解除まで停止
- semantic event本文差し替え時も原本を隔離し、カテゴリ単位DBロックでジョブ生成との競合を防止
- 保存原本の再展開・サイズ・SHA-256照合後にだけ正規化し、通常原本90日／確認済み隔離原本1年以上を保持
- JMA正規化SPIからイベント公開、購読照合、配信job作成までの接続
- APNs ES256 provider token、HTTP/2送信、安定した`apns-collapse-id`、要求／応答`apns-id`相関、送信試行ごとの追記監査、lease/SKIP LOCKED、送信直前再検証、応答不明終端
- APNs ExpiredProviderTokenのJWT世代一致時だけのCAS無効化・1回再送、各送信前lease延長、中間403監査・不明状態復帰・lease再延長の原子確定、最終応答監査とjob判定の行ロック付き原子確定、応答受信後の時計異常でも単調時計由来の監査時刻による既知結果確定、先行復旧した不明結果と後着既知応答の安全な収束、`IdleTimeout`・Retry-After・reason別backoff、410 timestamp境界
- 応答直後の時計異常ではAPNs status／reason／response ID／timestamp／Retry-Afterを`responseReceivedClockPaused`として監査保存するだけに留め、leaseと再送時刻を変更せず、正常時計での再起動後に行ロックして分類を再開
- 初回登録の完了済み完全一致照合をchallenge再利用判定より先に行うApp Attest専用契約
- 初回登録・購読prepareの冪等再生時の`Idempotency-Replayed: true`
- 公開status APIの送信元単位rate limit
- JMA取得、JMA HTTP、APNs HTTP、APNs workerの独立Executor
- 期限切れprepare/challenge/冪等記録のcleanup
- cleanup専用installationの10分token破棄と35日後disabled収束

## 本番有効化前の必須ゲート

次の入力物はこのリポジトリに存在しないため、推測して通知を送らないフェイルクローズです。

1. レビュー済み・content-addressed `JMAProductPolicy` とJMA区域コードマスター
2. 対象電文ごとの正常・訂正・取消・未知コードfixture
3. Apple App Attestの証明書チェーン、receipt、assertion counterを検証する本番実装
4. Apple DeveloperのAPNs `.p8`、Team ID、Key ID、正しいbundle ID

`JmaBulletinNormalizer`と`AppAttestVerifier`を正式な拡張境界として用意しています。レビュー済み実装が接続されればcollector→正規化→`DisasterEvent`公開まで進みますが、未接続時は原本を`quarantined`に保ちます。起動時ゲートにより、placeholder policyまたは正規化実装なしでのcollector有効化、APNs秘密情報不足・PKCS#8 P-256秘密鍵不正・worker数1〜64外・request timeout 1〜60秒外での配信有効化、App Attest未接続でのproduction起動を明示的に失敗させます。全ApplicationRunnerが成功して`ApplicationReadyEvent`が発行されるまではcollector、APNs worker、復旧、定期cleanupを実行しません。待機中のAPNs healthはDOWN、起動完了後は実効worker数とrequest timeoutを管理ポートへ表示します。

## ローカル起動

```bash
cp .env.example .env
# .envの4つの鍵をそれぞれ32 random bytesのBase64へ変更する
docker compose --env-file .env up -d postgres
set -a; source .env; set +a
mvn spring-boot:run
```

公開APIは `127.0.0.1:8080/v1`、管理用health/metricsは `127.0.0.1:8081` です。開発環境の保護APIには、`.env`で32文字以上にした値を `X-SWeather-Development-Proof` headerで渡します。

## category配信停止の解除

`content_invariant_violation`で停止したcategoryは、隔離原本とdry-run差分を二者確認した後だけ解除します。運用者と承認者は別々のオフラインEd25519秘密鍵で、現在のcategory、停止原因hash、有効期間、nonce、roleを含むトークンへ署名します。サーバーには公開鍵だけを設定し、異なる鍵、role、現在の停止原因、一時間以内の有効期間、24時間以内の発行、一回限りの利用を検証します。

公開鍵はX.509 SubjectPublicKeyInfo DERを標準Base64化し、`SWEATHER_CLEAR_OPERATOR_PUBLIC_KEY_BASE64`と`SWEATHER_CLEAR_APPROVER_PUBLIC_KEY_BASE64`へ設定します。秘密鍵をサーバーやリポジトリへ置いてはいけません。署名対象payloadはUTF-8の`v1|role|category|sourceHashBase64Url|expiresEpoch|issuedEpoch|uuid`、引数値はpaddingなしのcanonical `Base64URL(payload).Base64URL(Ed25519署名)`です。padding付き・非canonical表現は拒否します。`sourceHashBase64Url`は停止レコードの`source_hash`をpaddingなしBase64URL化し、`issuedEpoch < expiresEpoch <= issuedEpoch + 3600`を満たす必要があります。

```bash
java -jar target/s-weather-disaster-server-0.1.0-SNAPSHOT.jar \
  --sweather.management.clear-category=earthquake \
  --sweather.management.operator-approval="$OPERATOR_SIGNED_APPROVAL" \
  --sweather.management.approver-approval="$APPROVER_SIGNED_APPROVAL"
```

これらの署名済み承認は短命かつ一回限りです。引数をshell履歴、systemd、環境ファイルへ残さず、プロセス一覧を他利用者が閲覧できない管理端末で一時実行します。解除後は新しく公開されるイベントだけを通知対象とし、停止中イベントのpush jobは遡及作成しません。停止中イベントは認証済み履歴同期で参照します。

## 検証

```bash
mvn test
mvn package
mvn -Pdeployment-contract verify
git diff --check
```

Dockerが動作する環境ではPostgreSQLを起動してFlyway migration、V1からの更新、API・収集・配信契約試験を追加実行します。通常の`mvn test`ではDocker daemon停止時にコンテナ統合試験を明示的にスキップします。リリース判定では必ず`mvn -Pdeployment-contract verify`を使用し、このプロファイルではDockerが利用できない場合またはLinux配備契約を実行できない場合にビルドを失敗させます。systemd unitの`User=sweather`、`Group=sweather`、時刻同期の起動前確認はDockerなしでも常時検証します。

配備時は`ops/require-time-synchronized.sh`を`/opt/sweather/bin/require-time-synchronized.sh`へ配置し、root所有かつサービスユーザーが変更できない`0755`にします。systemdの`ExecStartPre`は`timedatectl show --property=NTPSynchronized --value`が厳密に`yes`を返すまでJavaを起動しません。`timedatectl`がない、照会に失敗する、未同期、または空応答の場合はフェイルクローズし、`Restart=on-failure`と10秒間隔・レート制限なしの再試行で同期完了を待ちます。

## 秘密情報

`.env`、APNs `.p8`、category解除用Ed25519秘密鍵、Cloudflare Tunnel token、DB passwordをGitへ追加しません。systemdの`EnvironmentFile`は`root:root`・`0600`、`/etc/sweather`は`root:sweather`・`0750`、Javaプロセスが直接読む`/etc/sweather/AuthKey.p8`は`root:sweather`・`0640`にします。APNs鍵と親ディレクトリはシンボリックリンク、owner／group以外への権限、group書込み、実行権限を許可せず、本番ではそれぞれのowner、group、POSIX権限を起動時に検証します。鍵ファイルは1〜16KiBに制限し、NOFOLLOWで上限付き読込みを行います。検証後に一度だけ読み込んだ同じ鍵bytesをP-256解析してメモリへ保持し、別のpath読込みへ差し替えません。検証済み鍵がキャッシュされていない状態のJWT生成は拒否します。Linuxコンテナ統合試験で`root:sweather`、`0640`／`0750`、`User=sweather`相当の可読性と別ユーザーからの拒否を確認します。解除用の秘密鍵はサーバー外で運用者・承認者が個別管理します。ログへtoken、正確なinstallation ID、通知本文を出力しません。

サーバー共通の時計整合性ガードは壁時計と単調時計の差を継続監視し、30秒を超える前進・後退を検出したプロセスでは再起動までJWT生成、JMA収集・監査、APNs送信、配送job復旧、保持期限cleanup、`/v1/**` API処理を停止し、`clockIntegrity` readinessをDOWNにします。APIは副作用の前に503 `clock_integrity_failure`を返します。時計検証と時刻取得は一体化し、検証済みの同じ`Instant`だけをDB処理へ渡します。APNsはHTTP送信直前にも再検証します。APNs応答を受信済み、またはtransport結果が確定済みの場合に限り、最後に検証済みの壁時計へ単調時計の経過を加えた監査時刻でその試行をDB確定します。この監査時刻は新しい送信・復旧・期限判定を許可せず、時計healthも復旧させません。異常な時計値でjobを期限切れにしたりlease・保持状態を変更したりしません。送信開始前に検出した場合、確保済みjobを失敗終了せずキューへ戻し、試行回数も消費しません。OSの時刻同期を復旧してからサービスを再起動します。

応答監査中に時計異常を検出したjobは、DeliveryAttemptとDeliveryJobへ既知応答を原子的に保存して`responseReceivedClockPaused`にします。この時点ではaccepted／failed／queuedへ分類せず、token無効化、Retry-After計算、lease解除も行いません。正常時計でサービスを再起動した後、保存したAPNs timestampとRetry-Afterを含む応答を行ロックし、最大100件ずつ分類します。
