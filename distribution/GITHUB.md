# テレビ版を GitHub Releases から配布する

テレビ用アプリの更新に使うファイルは、署名済みの `MizutamaTV.apk` と、版番号やファイルの SHA-256 を記録した `latest.json` です。両方を同じ公開リリースに添付します。公開用リポジトリはテレビ版専用にして、別製品のリリースが「最新版」に選ばれないようにします。

## 配布元と署名

- このアプリの配布元は [namasugi/mizutama-tv](https://github.com/namasugi/mizutama-tv) です。インストール済みのアプリはこの組み合わせを使い続けます。大文字と小文字を含めて正式な表記を使い、移転や改名は避けます。非公開のリポジトリには対応していません。アプリに GitHub の認証情報は入れません。
- ソースを公開する場合は、コードのライセンス、ロゴやバナーの利用条件、同梱物の再配布条件を確認します。GitHub はリリース時のソースアーカイブも自動で提供します。鍵、個人の設定、非公開コード、実機の記録を履歴やタグにも含めないようにします。[GitHub のライセンスの説明](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/customizing-your-repository/licensing-a-repository)と[リリースの仕組み](https://docs.github.com/en/repositories/releasing-projects-on-github/about-releases)に沿って確認してください。
- 正式な APK 署名鍵を安全な場所に保管し、復元可能なバックアップを用意します。秘密鍵やパスワードは、ソース、リリース、ビルドログに含めません。配布作業に使うのは署名済みの APK と、事前に控えた公開証明書の SHA-256 です。開発用 APK と署名が異なる場合、上書き更新はできません。[Android の署名](https://developer.android.com/studio/publish/app-signing)

## ビルドと検査

`settings.gradle` のあるテレビ版のディレクトリで実行します。Gradle 8.11.1、Android SDK 35、Build Tools 34.0.0 と必要なビルド用ライブラリを用意します。例は依存ファイルを取得済みの環境用です。フォークから独自に配布する場合は、自分のリポジトリと署名鍵を使います。

```sh
REPO='namasugi/mizutama-tv'
gradle --offline -Pandroid.builder.sdkDownload=false \
  -PmizutamaDirect=true -PmizutamaGitHubRepo="$REPO" \
  :app:assembleDirectRelease
```

[アプリの設定](../app/build.gradle)で公開のたびに `versionCode` を増やし、`versionName` を更新します。出力は `app/build/outputs/apk/direct/release/app-direct-release-unsigned.apk` です。リリース用の署名は別工程です。Android Studio または [apksigner](https://developer.android.com/tools/apksigner) で署名した後、検査します。公開用ビルドでは Android Lint を含むチェックを完了させます。

- `SIGNED_APK` は署名済み APK のパス、`NEW_DIRECTORY` はまだ存在しない出力先です。
- `RELEASE_CERT_SHA256` には事前に控えた署名証明書の SHA-256 を16進64桁で指定します。検査対象からその場で取得した値を期待値にすると、署名者を取り違えても検知できません。
- 初回のみ `--first` を使います。次回以降は必ず `--previous "$PREVIOUS_LATEST_JSON"` に置き換え、前回公開したファイルを渡します。この検査はローカルで行います。

```sh
python3 -B distribution/stage_release.py \
  --apk "$SIGNED_APK" --out "$NEW_DIRECTORY" \
  --build-tools "$ANDROID_HOME/build-tools/34.0.0" \
  --signer-sha256 "$RELEASE_CERT_SHA256" \
  --github-repo "$REPO" --first
```

[検査ツール](stage_release.py) は Python 3.9 以上の標準ライブラリに加え、指定した Build Tools の `apksigner` と `aapt` を使います。APK の署名、配布元、パッケージ名、版、SDK、必要な権限を確認します。デバッグ用、テスト専用、分割 APK、32 MiB 超の APK は受け付けません。検査した APK の内容と生成した JSON は変更しません。

## リリース手順

例えば `versionCode = 2`、`versionName = 1.1` ならタグは **`v2`** です。表示用の `1.1` はタグに使いません。

1. 対応するソースでタグ `v2` のリリース下書きを作ります。
2. 出力先の `v2/MizutamaTV.apk` と `latest.json` を、ファイル名を保ったまま下書きに添付します。フォルダや ZIP はアップロードしません。
3. 2ファイル、署名者、版、タグ、リリース内容を確認します。安定版はプレリリースを外し、最新版（Latest）として公開します。公開後の差し替えを防ぐには、事前に[リリースの不変性](https://docs.github.com/en/code-security/concepts/supply-chain-security/immutable-releases)を有効にしておきます。
4. ログインしていない利用者からも次の URL で取得できること、更新情報と署名済み APK の版・サイズ・SHA-256 が一致することを確かめます。最新版を古い版に戻しても、インストール済みのアプリは降格しません。不具合の修正は新しい版番号で出します。

| 用途 | URL の例 |
| --- | --- |
| 初めて入れる人向け | `https://github.com/namasugi/mizutama-tv/releases/latest/download/MizutamaTV.apk` |
| アプリが確認する更新情報 | `https://github.com/namasugi/mizutama-tv/releases/latest/download/latest.json` |
| アプリが取得する特定の版 | `https://github.com/namasugi/mizutama-tv/releases/download/v2/MizutamaTV.apk` |

[GitHub の最新版リンク](https://docs.github.com/en/repositories/releasing-projects-on-github/linking-to-releases)を使います。アプリは同じリポジトリ内でのタグ付き情報への転送と、許可した GitHub の配信ホストへの HTTPS 転送だけを受け付けます。想定外の転送、タグと版の不一致、不正なサイズ、ハッシュ、署名、配布元の不一致では更新を中止します。GitHub の配信方法が変わった場合は、公開前に実際の転送先を再確認します。

## テレビでの動作

- 最初の APK は利用者がテレビに入れます。Android 12 以降の直接配布版で「アプリの自動更新 → 自動更新をオン」を選ぶと、通信可能でテレビが使用されていない時間に Android が定期確認します。間隔は約1日が目安で、実行時刻は OS が決めます。待機中に通信できない機種もあります。
- 「今すぐ確認」は更新情報だけを取得します。「更新を続ける」で対象の版を再確認し、APK を取得します。許可が必要な場合は「許可の設定を開く」から設定します。確認操作が必要な場合はアプリを開いた状態で進めます。バックグラウンドから確認画面を開きません。「あとで」を選んだ版は保留します。
- アプリが確認するのは自分自身の更新だけです。配布先に Bluetooth の機器情報を送る処理はありません。配布サービスからは接続元 IP や取得ファイル名など通常の HTTPS 接続情報が見えます。自動更新をオフにすると次回以降の確認と取得を停止します。既に OS が引き受けたインストールは完了する場合があります。

Android が確認を省略できるのは[自己更新の条件](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams#setRequireUserAction%28int%29)を満たしたときです。公開前に実際のテレビで、旧版からの上書き、許可の有無、確認とキャンセル、再起動、Bluetooth の再接続を確認してください。Google Play 向けの版にこの自己更新機能を含めないでください。[Google Play の権限ポリシー](https://support.google.com/googleplay/android-developer/answer/12085295?hl=ja)
