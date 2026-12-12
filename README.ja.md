# Sable Sub-Level API

[English](README.md)

この mod は Minecraft 1.21.1 の NeoForge サーバーで動き、[Sable](https://modrinth.com/mod/sable) の sub-level をすべて HTTP で返します。あわせて入っている [BlueMap](https://modrinth.com/plugin/bluemap) 用のスクリプトが、その位置を受け取り、BlueMap 自身のブロックのテクスチャで地図の上にリアルタイムで描きます。

BlueMap は保存されたワールドから地図のタイルを描くので、地形とは別に動く sub-level をタイルで追うことはできません。スクリプトは sub-level をタイルとは別の立体モデルとして地図の上に描き、届いた位置に合わせて動かします。

| 地図のタイルだけ | スクリプトあり |
|---|---|
| ![BlueMap の船着き場。船の場所は空いている](docs/images/overlay-off.jpg) | ![同じ船着き場に船と名前のラベルが表示されている](docs/images/overlay-on.jpg) |

BlueMap で同じ船着き場を写したものです。地図のタイルだけでは、船の場所は空いたままです。スクリプトを入れると、BlueMap のテクスチャで描いた船と、その名前のラベルが表示されます。

Sable は別々に物理演算されて動くブロックのまとまりを sub-level と呼びます。[Create Aeronautics](https://modrinth.com/mod/create-aeronautics) で作った船、飛行機、車は sub-level です。`/sable sub_level shatter` で切り離したブロックのように、Sable が物理演算するほかのものも sub-level に入ります。

- サーバーだけに入れる mod です。プレイヤーは入れなくてかまいません。
- ライブラリを同梱していません。Web サーバーは JDK に入っている `com.sun.net.httpserver` を使い、JSON は Minecraft に同梱されている Gson で書きます。Sable にはリフレクションで接続します。
- BlueMap がなくても動きます。その場合に使えるのは JSON のエンドポイントだけです。

## エンドポイント

ポートの初期値は `8081` です。

| パス | 返すもの |
|---|---|
| `GET /sublevels` | 把握しているすべての sub-level。id、名前、ディメンション、位置、回転、拡大率、モデルの id、読み込み中かどうか |
| `GET /sublevelsLive` | 同じ一覧を Server-Sent Events で、変わるたびに送る |
| `GET /sublevelModels/{modelId}` | sub-level のブロック（JSON） |
| `GET /sublevelModels/{modelId}.prbm?dimension=...` | 同じモデルを BlueMap の PRBM 形式の立体データにしたもの（BlueMap が必要） |
| `GET /status` | バージョン、件数、通信量のカウンター、ブロックの変化を受け取る仕組みが動いているか（`blockChangeHook`） |

`/sublevels` の1件の例です。

```json
{
  "id": "5f0c...", "dimension": "minecraft:overworld", "name": "HRI-RG54",
  "modelId": "9a41...", "x": 2526.4, "y": 71.0, "z": 257.2,
  "quaternionX": 0.0, "quaternionY": 0.38, "quaternionZ": 0.0, "quaternionW": 0.92,
  "scaleX": 1.0, "scaleY": 1.0, "scaleZ": 1.0, "loaded": true, "lastSeen": 1796700000000
}
```

チャンクが読み込まれていない sub-level も、`loaded: false` と最後に分かった位置と向きで一覧に残ります。一覧は `world/data/sablesublevelapi-sublevels.json` に保存されるので、再起動しても消えません。

### リアルタイム配信の動き

- 位置、名前、読み込みの状態のどれかが変わったときだけ送ります。位置は 1/1000 ブロック、回転は小数5桁に丸めるので、止めてある sub-level のわずかな揺れは変化に数えません。どれも動いていないあいだに流れるのは、接続を保つための15秒ごとの短いコメントと、`lastSeen` を新しくするための30秒ごとの一覧だけです。
- 1回に送るのは毎回、一覧の全体です。
- sub-level のブロックを読み直すのは、どれかのブロックが変わったときだけです。ブロックの変化は小さな Mixin を通して Sable から受け取ります。この仕組みを組み込めなかったとき（Sable がメソッドの名前を変えた場合など）は、代わりに30秒ごとに読み直します。ブロックが変わり続ける sub-level（点滅するランプやレッドストーンのクロック回路を積んだものなど）は、最初は2秒に1回まで読み直し、変化が続くあいだは間隔を倍にしていき、最長30秒まで延ばします。
- 接続ごとに専用の（仮想）スレッドが最新の一覧を送ります。遅いクライアントがいても待たされるのはそのクライアントだけで、送れなかった一覧がサーバーのメモリにたまることはありません。
- gzip を受け付けるクライアントには、リアルタイム配信も含めて圧縮して返します。
- モデルの id はブロックから計算したハッシュです。`/sublevelModels/...` の応答は中身が変わらないものとして返すので、ブラウザや CDN は最長1年キャッシュできます。
- サーバーの再起動などで接続が切れても、地図のスクリプトが自分でつなぎ直します。

## 導入

1. `sablesublevelapi-neoforge-1.21.1-<バージョン>.jar` をサーバーの `mods/` フォルダに入れます。
2. `sable-sublevels-bootstrap.js`、`sublevels.js`、`sublevel-labels.js` を BlueMap の Web のフォルダ（`bluemap/web/`）にコピーします。
3. `sable-sublevels-config.example.js` を `sable-sublevels-config.js` という名前でコピーし、`window.SABLE_SUBLEVEL_API_URL` に、ブラウザからこの mod に届くアドレスを書きます。
4. `config/bluemap/webapp.conf` の `scripts` に `sable-sublevels-bootstrap.js` を足します。
5. サーバーを再起動し、BlueMap を読み込み直します。マーカーのメニューに「Sable sub-levels」と「Sable sub-level names」が出ます。

あとでスクリプトを更新したときは、`webapp.conf` の `sable-sublevels-bootstrap.js` にバージョンを付けるか、上げます（`sable-sublevels-bootstrap.js?v=2`）。このファイルは同じバージョンを、自分が読み込むファイルにも付けます。そのためブラウザはキャッシュに残った古いファイルを使わずに新しいファイルを取り直します。

BlueMap を HTTPS で配信しているときは、この API も HTTPS で届くようにします（8081 番の前にリバースプロキシかトンネルを置きます）。HTTP のままだと、ブラウザが API への接続を止めます。

## アクセスの制限

この API には認証がありません。ポートに届く人は誰でも、すべての sub-level の位置、名前、ブロックを読めます。公開している地図に sub-level を表示できるのは、そのためです。地図を公開していないときは、このポートも外から届かないようにしてください。たとえば `serverHost` を `127.0.0.1` にして、認証のあるリバースプロキシを前に置くか、ファイアウォールでポートを閉じます。

リアルタイム配信は1つのアドレスからの接続数を `maxLiveClientsPerIp` で制限します。プロキシの後ろに置くときは `trustProxyHeaders` を有効にしてください。有効にすると、この制限はプロキシのアドレスではなく本当の接続元のアドレスごとに数えます。

## 設定

`config/sablesublevelapi-common.toml`

| 項目 | 初期値 | 内容 |
|---|---|---|
| `enabled` | `true` | Web サーバーを動かす |
| `serverHost` | `0.0.0.0` | 待ち受けるアドレス |
| `serverPort` | `8081` | ポート |
| `liveIntervalMs` | `200` | リアルタイム配信が変化を確かめる間隔（ミリ秒） |
| `maxLiveClients` | `256` | 同時に開けるリアルタイム配信の接続数 |
| `maxLiveClientsPerIp` | `8` | 1つのアドレスから開けるリアルタイム配信の接続数 |
| `trustProxyHeaders` | `false` | クライアントのアドレスを `CF-Connecting-IP` か `X-Forwarded-For` から取る。プロキシの後ろに置くときだけ有効にする |
| `compress` | `true` | 応答を gzip で圧縮する |

## 地図の設定

設定はどれも `sable-sublevels-config.js` に書きます。URL のほかは書かなくてもかまいません。

| 設定 | 初期値 | 内容 |
|---|---|---|
| `SABLE_SUBLEVEL_API_URL` | `http://localhost:8081` | この mod の Web サーバーのアドレス |
| `SABLE_SUBLEVEL_LABEL` | `Sable sub-levels` | マーカーのメニューに出る、立体モデルの項目名 |
| `SABLE_SUBLEVEL_NAMES_LABEL` | `Sable sub-level names` | マーカーのメニューに出る、名前ラベルの項目名 |
| `SABLE_SUBLEVEL_LABEL_MAX_DISTANCE` | `4096` | この距離より遠い名前ラベルは隠す |
| `SABLE_SUBLEVELS_THROUGH_TERRAIN` | `false` | sub-level を地形の手前に描く |
| `SABLE_SUBLEVEL_DIMENSION_OVERRIDES` | なし | 地図の名前からディメンションが分からないときの、地図の id とディメンションの対応 |

### ほかのスクリプトから使う

`sublevels.js` は `window.SableSubLevelOverlay` を用意します。

- `subscribe(callback)`: 接続を増やさずに、リアルタイム配信の更新を受け取ります。
- `scene`、`animate()`: Three.js のシーンと、フレームごとに位置と向きを補間する関数です。
- `toggle`: マーカーメニューの表示切り替えです。`toggle.visible` が `false` のときは描かないでください。
- `throughTerrain()`: `SABLE_SUBLEVELS_THROUGH_TERRAIN` の設定に従い、地形の手前に描くべきかを返します。
- `matchesCurrentMap(dimension)`: そのディメンションの sub-level を、いま表示している地図に出すべきかを返します。
- `hostRendered`: 通常、`sublevels.js` は BlueMap が地図を描くたびに、そのすぐあとで sub-level を描きます。BlueMap に毎フレームの描画を頼むのは、sub-level が動いている間だけです。自前のオーバーレイを描く処理を持っているスクリプトは、これを `true` にし、`animate()` を呼んで、自分の描画の中で `scene` を描けます。地形の手前に出すオーバーレイのために深度バッファを消す前に描く、といった順番を自分で決められます。

## PRBM の描画回数を減らす処理

`sublevels.js` は、モデルを初めて表示するときに次の処理をします。

- 同じマテリアルを使う不透明なグループを、インデックスバッファの並べ替えでまとめます。頂点、UV、三角形の向きは変えません。
- 半透明のグループは、ブレンドの結果が変わらないように元の順のまま残します。
- モデルの座標でのバウンディングスフィアを使って、視錐台カリングを有効にします。

処理したジオメトリはモデルの id ごとにキャッシュします。結果はブラウザのコンソールで確かめられます。

```js
console.table(window.SableSubLevelOverlay.optimizationStats());
```

不具合の原因からこの処理を外して確かめたいときは、`sable-sublevels-config.js` に `window.SABLE_SUBLEVEL_PRBM_OPTIMIZATION = false` か `window.SABLE_SUBLEVEL_FRUSTUM_CULLING = false` を書きます。

## ビルド

JDK 21 を用意して `./gradlew build` を実行すると、`build/libs/` に jar ができます。GitHub Actions は push のたびにビルドし、jar と BlueMap のスクリプトをまとめたものをアップロードします。

## ライセンス

[Apache License 2.0](LICENSE) です。Gradle のビルドファイルは NeoForge の mod のテンプレートを元にしていて、そのテンプレートは MIT ライセンスです（[TEMPLATE_LICENSE.txt](TEMPLATE_LICENSE.txt)）。
