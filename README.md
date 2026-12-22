# 水玉リモコン for Android TV

[**最新版の APK を入手**](https://github.com/namasugi/mizutama-tv/releases/latest/download/MizutamaTV.apk)　｜　[リリース履歴](https://github.com/namasugi/mizutama-tv/releases)　｜　[ビルド方法](#ビルドとテスト)　｜　[MIT License](LICENSE)

テレビの Bluetooth 一覧に iPhone が出てこないときに、テレビからリモコンを探して Android のペア設定を始めるアプリです。ペア設定が済んだらアプリを閉じてください。普段のキー入力はテレビ本体が受け取ります。

**配布 APK は Android TV / Google TV の Android 12 以降向けです。** iPhone 側には送信アプリ「水玉リモコン」が別途必要です。このリポジトリで配布しているのはテレビ版です。

![水玉リモコンのホーム画面。リモコンの検索、再接続の補助、自動更新を選べます](docs/images/home.png)

## テレビに入れる

1. [最新版のリリース](https://github.com/namasugi/mizutama-tv/releases/latest) から **`MizutamaTV.apk`** を入手します。インストールに必要なファイルはこの1つです。
2. テレビで直接取得できないときは、別の端末で取得し、ファイル転送アプリや USB メモリでテレビに渡します。
3. テレビで APK を開きます。許可を求められたら、APK を開いたアプリ名を確認し、そのアプリにだけインストールを許可します。初回導入のために付与した許可は、完了後に戻せます。
4. テレビのホームのアプリ一覧から「水玉リモコン」を起動します。見つからない場合は「設定 → アプリ → アプリをすべて表示」も確認してください。

> **開発版をお使いの方へ**　開発署名の 1.0 / 1.1 と公開版は同じパッケージ名で署名が異なるため、上書きできません。公開版に移行するときは、テレビ版の設定が消えることを確認したうえで開発版をアンインストールし、公開版を入れます。最初に Bluetooth のペア登録を削除する必要はありません。

## ペア設定する

1. iPhone の水玉リモコンで左上の接続マークを開きます。Wi-Fi で登録済みのテレビなら、そのテレビを選んで「Bluetooth も設定する」を押します。新規なら「機器を追加」を選びます。
2. iPhone を「ペアリング待ち」のままにして、テレビで「検索を始める」を押します。初回は付近のデバイスへのアクセスを許可します。
3. iPhone に表示されたリモコン名と照合して、テレビで「ペア設定を始める」を選びます。両方の画面の案内に従ってください。同じ名前の候補を区別できない場合は「戻る」で中断できます。
4. テレビのホームに戻り、iPhone から左右のボタンを押します。接続の表示に加えて、選択位置が実際に動くことを確認します。

## 再接続と自動更新

どちらも初期状態ではオフです。必要に応じて、テレビ版の最初の画面から個別に設定できます。

| 再接続を助ける | アプリの自動更新 |
| --- | --- |
| ![登録済みの機器を選んだあとの確認画面](docs/images/reconnect.png) | ![自動更新を有効にするか選ぶ画面](docs/images/updates.png) |
| iPhone のアプリを開き直したあとでキー入力が戻らないときに試せます。登録済みの1台を選んで「補助をオンにする」を押します。 | 「自動更新をオン」にすると、テレビを使っていないときに新しい版を確認します。更新に許可や操作が必要な場合は、この画面で案内します。 |

再接続の補助は実験機能です。iPhone のアプリを開き直した後の入力復帰は、実機では未確認です。対象を検出したときなどに短時間だけ Bluetooth のサービスを確認します。テレビの対応状況や待機中の動作によっては入力が戻らない場合があります。接続と切断を繰り返す場合は「再接続の設定 → 補助をオフにする」で停止できます。

画像は実装画面のプレビューで、機器名と識別表示にはサンプルを使っています。

今すぐ更新を確認するときは「アプリの自動更新 → 今すぐ確認」を選びます。新しい版があれば「更新を続ける」で取得します。「あとで」を選んだ版は保留されます。自動確認の時刻は Android が決めます。

## 権限とデータ

- ペア設定の検索と接続確認に Bluetooth を使います。検索結果はメモリ内にだけ保持します。Android 11 以前で通常版をビルドして使う場合は、検索のために位置情報の許可と設定が必要なことがあります。
- 再接続の補助を有効にすると、選択した機器のアドレスと補助の設定、直近の結果をテレビ内に保存します。補助をオフにすると対象のアドレスを消去します。ペア登録は Android が管理します。
- 更新時の通信先は GitHub Releases とそのファイル配信ホストです。通信時には接続元 IP アドレスや取得ファイル名などが配信サービスに伝わります。Bluetooth の機器情報やキー入力を更新先に送る機能はありません。
- インストール権限はテレビ版自身の更新に使います。APK の署名証明書、パッケージ名、配布元、版、サイズと SHA-256 を確認してから Android に渡します。

### 公開版の識別情報

| 項目 | 値 |
| --- | --- |
| パッケージ名 | `com.tamako.mizutama.tv` |
| 署名証明書の SHA-256 | `13fdcea3e013bb4ffac27246d767824c6f3c3151e121623007263a82b1a65e2f` |

ファイル自体の SHA-256 は版ごとに異なります。[各リリース](https://github.com/namasugi/mizutama-tv/releases) に記載しています。

## ビルドとテスト

Gradle 8.11.1、JDK 17 または 21、Android SDK 35、Build Tools 34.0.0 を使います。Gradle ラッパーは含めていません。以下は依存ファイルを用意済みの環境でプロジェクトのルートから実行する例です。

```sh
gradle --offline -Pandroid.builder.sdkDownload=false :app:assembleDebug
```

通常版は Android 6 以降で動作する設定です。通信と自己更新に必要な権限を含みません。開発用 APK は `app/build/outputs/apk/debug/app-debug.apk` に出力されます。

```sh
gradle --offline -Pandroid.builder.sdkDownload=false \
  -PmizutamaDirect=true -PmizutamaGitHubRepo=namasugi/mizutama-tv \
  :app:testDirectReleaseUnitTest
python3 -B -m unittest discover -s distribution
```

直接配布版のテストには通常版と共通のテストも含まれます。テストには Gradle 8.11.1 同梱の JUnit 4.13.2 と Hamcrest 1.3、配布前の検査には Python 3.9 以上を使います。[署名と配布の手順](distribution/GITHUB.md)も参照してください。

## ライセンス

アプリのソースコードと配布ツールには [MIT License](LICENSE) が適用されます。フォントにはそれぞれ SIL Open Font License 1.1 が適用されます。

- [Dela Gothic One](app/src/main/assets/fonts/OFL-DelaGothicOne.txt)
- [Zen Kaku Gothic New](app/src/main/assets/fonts/OFL-ZenKakuGothicNew.txt)
