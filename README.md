# Rokid DocScan（入試問題を撮影して解答するサーバ）

Status: Current project entrypoint. Updated 2026-11-10.

撮影後は実画像を3秒表示し、通常は写真に文字を重ねません。確認できるのは**構図のみ**で、無操作で保存しても画質は未検証です。
保存写真の [原寸点検・補正候補・登録条件評価](docs/capture-quality.md) はPC用部品で、
撮影・正式登録本流の自動画質合格には未接続です。実紙の撮影精度と会場経路の受け入れは未完了です。

答案の分数は演算範囲を保つ括弧付きで表示し、原文の改行・字下げを保存します。画面幅で折り返した行は左余白の小さい印で示します。保存できない別欄に途中式などが返された場合は、本文を黙って省かずエラーにします。未対応のMarkdown表と行列を含む式は原表記を保って要確認にし、変換でセルの関係を崩したまま表示可能とは判定しません。セルの整列表示・行列の組版、長文時の応答時間、実際の見え方は未完了です。
現行glassdocは撮影中の映像で頁変化を観測し、静止と端末が対応する焦点・露出の状態を確認して、同じカメラのJPEGを1枚ずつ撮ります。確認中も次の原寸写真を最大2枚保持し、順番に3秒表示してから保存します。欠頁の疑いや未完了の撮影は再起動後も残します。固定焦点の端末でAFによる改善を保証するものではありません。録画・ZSL・AIとの組合せは比較中で、実機の暗さ・一文字の精度は未確認です。

## このリポジトリの目的

入試問題（共通テスト想定）の冊子を Rokid Glasses で撮影し、**解答用紙に記入する
内容を小問ごとに**グラスの AnswerView で確認できるようにするシステムです。
Android スマホを中継し、Windows PC をサーバーとして使う実機経路もリポジトリ内に
含みます。そちらは**開発と検証のための構成**で、現場では使いません。

紙資料のスキャンとページ照合（`/v1/match`、pHash）は、この上に解答モードを載せた
**土台**です。現在の目的ではありません。

実機確認前の入口は [目的・機能・未完了の全体整理](docs/requirements-audit.md) です。
コードの所在は [リポジトリ配置図](docs/implementation-surfaces.md)、実施条件は [現行タスク](tasks/todo.md)。

想定するセッション（`tasks/plan.md` の現行契約）:

- 通常: 20〜40ページを約10分撮影 → 約10分分析 → 約130分閲覧。
- リスニング: 30分録音の間に約10分撮影 → 両入力終了後に約10分分析 → 約110分閲覧。
- 合同英語: 用紙を先に撮影 → 画像だけで読解の答案 → 原音の録音完了後に音声問題の答案を同じチャットから追加。
- **現場に PC を持ち込みません。** スマホは 4G/5G で外へ出て、同時に Wi-Fi AP として
  グラスを収容します（2026-09-14 に利用者が可能と確認）。150分で自動終了しません。

### 決定した会場経路（2026-09-14、利用者の決定）

グラス単独アプリ `:glassdoc` を本流とし、スマホをアクセスポイントにします。
**セッション中にスマホを触りません。** 操作はグラスのタップとスワイプです。

```text
Rokid Glasses（:glassdoc） → スマホの Wi-Fi AP → スマホ上の FastAPI
                                              → Termux内の Chromium CDP → ChatGPT ウェブ
Rokid Glasses（AnswerView） ← answer-bundle
```

**この経路を通したのは1回だけです**（2026-11-13、机に置いたグラスが机を写した1枚、操作は PC から。
[実測の記録](docs/hardware-measurements.md) の M-15）。掛けた人が紙を撮り、正しい答えを読むところまでは、一度も確かめていません。
分かっている問題は[全体の見直し](docs/whole-review-2026-11-14.md)にあります。
部品（グラスアプリの撮影とサーバ到達、スマホ上のFastAPI・端末内CDP・ChatGPT解答・ASR）は2026-09-15に実行済みです。
測定は[端末内CDPと解答](docs/hardware-measurements.md#f-6-6-端末内-adb-とスマホ単独での-cdp-実行実測2026-09-15)と
[スマホ内ASR](docs/hardware-measurements.md#g-local-asr)に保持しています。

撮影方式は**自動スキャン**です（2026-09-14 決定）。グラスがページを検知して自分で
撮り、実画像を3秒見せ、その間の操作で取り直し、無操作なら確定して次ページへ進み、
ダブルタップで撮影を終えます。初回準備後のスマホ操作は0回です。方式の定義は
[自動スキャンの決定記録](docs/fast-scan-decisions.md) の R2〜R6 です。

現行実装は**glassdocだけで自動スキャンを有効化**し、待機中の前スワイプを手動撮影、
静止画表示後3秒以内の前スワイプを取り直しに、単タップを表示とカメラの休止／再開に割り当てます（2026-11-12 に変更）。既存の自動ループを再利用し、
凍結したphone/CUSTOMVIEWの明示操作は維持します。
OCR文字数で撮影を決めず、確認中に観測した次頁も原寸候補として保持します。同頁を連写せず、撮影を終了するまで頁変化の観測を続け、長い待ち時間にも再開タップを要求しません。実機の連続性と撮影精度は未検証です。
任意のAI撮影診断が有効な場合は、原本の受領後に最新写真の診断を有限回だけ取得し、問題・未確認を小さく知らせます。新しい頁、取り直し、終了、実行世代が変わった結果は表示せず、写真確認や答案へ案内を重ねません。診断は全文字合格や自動取り直しの許可には使いません。
`native_selection=true` を明示した比較起動では、同じ頁・静止区間で追加準備を待たずに撮れる場合だけ、原寸JPEGをもう1枚取得します。両原本を保存して原寸の小領域を比較し、2枚目を採る時は改めて3秒表示してから通常の送信へ渡します。次頁や期限後の写真は混ぜず、不明・同等なら最初の写真を保ちます。既定は無効です。実写の細字精度・追加遅延を比較してから採否を決めます。
開発時に `zsl_evaluation=true` を明示した場合は、高解像度YUVと同じ撮影結果を対応づけてJPEGへ再処理する評価経路を使います。現在の頁・静止区間に対応する画像だけを選び、通常撮影と区別して保存・転送します。対応端末条件や時刻の対応が成立しない場合を、通常撮影の成功として混ぜません。既定の通常撮影は維持します。短いフレーム保持は冊子全体の見落とし防止を保証せず、録画・AI検査との比較、実メモリ・速度・文字精度の測定は未実施です。
起動時は通常／合同英語（読解＋音声）／従来のリスニングを選びます。通常撮影は通信を待たずに進め、確定写真をグラス内に
保存してから送信します。中断資料と直近答案は明示的に選んで再開できます。
答案は短答を同じ行・画面へ詰めた固定スライドで表示し、スワイプで一画面ずつ送ります。通常タップでは表示を動かさず、長答・導出・図を全文保持します。最終答案の最初のダブルタップで記入終了を保存して消灯し、その後3秒以内のダブルタップ2回でホームへ戻って消灯します。
選択・転送・解析などの通常案内は左下の小領域に表示し、右下の撮影映像と重ならないようにします。答案本文は専用の一画面表示を使います。実装着での見え方は未確認です。
端末の自動消灯設定は「無し」を含めて変更せず、撮影・写真確認・答案閲覧中はアプリの画面表示を保持します。起動画面・録音だけ・転送／解析などの待機は5秒無操作で消灯を要求し、状態の通信更新では延長しません。認証済み状態を受けたスマホ監視は、到着時の画面保持を尊重するsoft-sleepを使います。確認済みの稼働中アプリの消灯要求は、開閉・生存確認より先に処理します。装着時の起動画面は本人の表示確認済みです。保存答案はsoft-sleep後12.297秒までの観測で点灯と閲覧位置を保持しました（開発用 `GL48-saved-reader-display-hold-20261031.py --execute-approved-once` → exit 0、別監査で照合）。本人も「答案が表示され、消えずに読める」と確認しています。試験全時間の保持、修正後の5秒消灯・復帰は実機未確認です。
監視は認証付き通知の接続元IPを優先します。古いIPへ届かない、または通知がまだ無い場合は、スマホ上でmDNSのグラス候補を探し、実端末のシリアルを照合してから停止中アプリの起動を一度試みます。ADBのmDNSサービスが使えない場合は、毎回取得するテザリング用IPv4と、上限付きのpython-zeroconf子プロセスで探索します。現在のF-51Fで確認したインターフェース名は `ap0` で、他機種の名前や広告の受信は保証しません。発見した広告から端末IDやセッションを作らず、起動後の認証通知へ引き継ぎます。テザリング上の発見・復帰は実機未確認です。
答案通知は、グラスがその版の答案を保存・表示した確認を返すまでスマホ側で再試行します。同じ版の重複表示や、終了後の遅い答案による再点灯を防ぎます。

合同英語では、音声が始まったら撮影・写真確認中のスワイプ、解析待機・答案表示・音声待機中の単タップで録音を開始します。同じ操作で終了できます。撮影終了は従来どおりダブルタップです。紙だけの答案を読んだ後のダブルタップは音声待機へ戻り、録音を継続します。待機中のスワイプで保存した読解の答案へ戻れます。音声が必要な設問は原音が届くまで保留し、後から同じ番号の答案を追加します。録音開始前に流れた音声を推測で補いません。

資料は一頁一画像のJPEGを基本に、添付枠を超えたら同じチャットへ順番に分割して送ります。
途中の受領確認が完了してから次を送り、最後に全頁の答案を求めます。確認済みの頁と進捗を保存します。
図付き答案と、撮影に並行する録音も実装しています。主経路は画像・音声の原本をGPTへ渡し、
OCR全文・ローカル文字起こしの送信やASR完了待ちは行いません。
設定・操作・未検証の範囲は[グラス撮影と原本資料](docs/multimodal-scan.md)を参照してください。
新しいAPKでの物理LED、3秒表示、画角、消灯/復帰、スマホAP上の完走と精度比較は未検証です。

### 実際に通したことがある経路（フォールバック。凍結）

スマホリレー `android-relay/app` 経由です。新機能は載せません。

1. スマホの撮影操作で `AIMING` を表示し、表示open callback後に静止時間を置いて
   CXR-L `takePhoto(1920, 1080, 80)` でページを1回だけ撮影する。
2. Android の bundled Japanese ML Kit で OCR する。
3. スマホの `CAPTURE_REVIEW` で縮小プレビューと枠内判定を確認し、登録または
   同じページの再撮影を明示的に選ぶ。
4. 登録操作後に撮影JPEG、回転角、OCRをFastAPIへ送り、サーバーは向きを補正した
   normalized PNGを正本として保存する。
5. 画像対応 Analyzer が転記・図表説明を補い、Solver が問題を解く。
6. Android リレーが CUSTOMVIEW へ最大3行ずつ表示する。

`android-relay/RokidGlobalLink` は、公式
`com.rokid.cxr:client-l:1.1.1` AAR を使い、Global Hi Rokid
`com.rokid.sprite.global.aiapp` へ接続します。
[TakanariShimbo/CxrGlobal](https://github.com/TakanariShimbo/CxrGlobal) の clone、
submodule、AARコピーは不要です。

公開 CXR-L で確認できない「グラス搭載 AI の任意認識文・回答を外部アプリへ返す
コールバック」には依存しません。テキストだけのページ登録と `POST /solutions` は API
互換として残していますが、実機の成立条件には数えません。
公開静止画面には撮影前ライブプレビュー、オートフォーカス、専用シャッターボタンの
入力コールバックもありません。固定焦点のため照準は構図合わせ用であり、合焦表示では
ありません。

- **プライバシー LED**：ハードウェア/ファームウェア制御です。対応コードは無効化・遮蔽・
  偽装・迂回を行いません。
  撮影中の点灯、写真 callback 後の消灯、解答閲覧中の消灯維持を実機で物理確認します。
- **撮影通知**：シャッター音、フラッシュ、撮影表示は端末制御です。無音・無フラッシュを
  ソフトウェア契約として約束しません。
- **中断復帰**：文書IDと次ページ番号に加え、未登録写真、OCR、回転をスマホの
  アプリ専用領域へ保存します。再起動後は確認画面へ戻し、表示確認後に待機を始めます。
- **安全な公開**：実機利用では Bearer 認証を有効にし、信頼できる LAN 内で動かします。
- **学習用途**：`mode="real"` の解答は既定でロックされます。

### 解答経路

| 経路 | 位置づけ |
|---|---|
| `ROKID_SOLVER=chatgpt-web` | スマホに残る従来のChat経路。ログイン済みウェブセッションをCDP経由で操作します。冊子は写真ごとに紙面を余白付きで切り出します（紙面の枠が確かでない写真は全枠のまま。保存した原本は変更しません）。1頁1ファイル（見開きは綴じ目で2ファイル）で、添付を始める前に総数を直近3時間の添付実績と合わせて利用枠（既定80）と比べ、超える場合は何も送らずグラスへ「添付N枚が3時間の利用枠の残りM枚を超えます。送信していません」を出します。このサーバ以外で行った添付は数えられません |
| `ROKID_SOLVER=chatgpt-work` | スマホ内のWorkブラウザへ原画像のZIPを分割送信し、同じ会話の回答を受領する経路。PNGが既定で、撮影情報と画素を照合した原JPEGの送信も比較できます。実装・PC検証と、スマホへの導入・会場受入を分けて確認します。Workが利用制限の返答を返した場合、または送信前にWorkの操作部が使えない場合は、同じ冊子を `chatgpt-web` へ自動で渡します。ChatはWorkモードを「Chat」ボタンで抜け、先頭のモデル位置を選び、Powerスライダーを「Extra High」と表示される段へ合わせ、送信直前にその表示を読み直します（最上段はProで、Extra Highではありません）。送信結果が不明な場合は切り替えません |
| `ROKID_SOLVER=codex-cli` | OpenAI 公式の Codex CLI（`codex exec`）で、冊子の全頁を1回の依頼で解かせる経路。利用者の ChatGPT のログインを使い、API キーもウェブ画面の操作も使いません。スマホの Termux に `@openai/codex` を入れ、`codex login --device-auth` で一度ログインします。Android では名前解決と証明書の手当てが要り、サーバーが自動で行います。画像だけを扱い、録音を含む冊子は扱いません。2026-12-03 から Codex 単独です（`ROKID_SOLVER_FALLBACKS` で名指ししない限り、後ろに経路はありません。返答が得られなかった読みは同じ経路で 3 回までやり直し、利用制限のときはその場で終わります）。解答の前に、小さな問い合わせ1回で各写真の頁の位置と行の向き（縦書きか）を聞き、頁を切り出して2倍に拡大し、行に沿って分けて送ります（スマホでの実測：掛けて撮った 1文字 15.8 画素の写真で、文字の誤りが等倍 18% → 2倍の1枚 4.1% → 行に沿った2分割 1.6%、各6回。同じ入力でも読むたびに最大 6.5 ポイント変わります）。`POST /v1/route-check` は各経路を今すぐ確かめ（この経路は 5 秒ほどの小さな実リクエスト）、結果を `/v1/settings` の `route_check` に出します。1日1回、自動でも確かめます。残りの利用枠は CLI から読めません。冊子は同時に2回読ませ、短い答え（選択肢・記号・数値）が食い違った設問は答えを出したうえで「要確認」にし、他方の答えを添えます（`ROKID_CODEX_READS`。利用枠の消費は2倍、所要は変わりません。2回とも同じ誤りは残ります）。2026-11-15 にスマホのサーバー経由で、描画 47 頁を7分11秒（31／35）、物理 14 頁を 81 秒（14／14）、掛けて撮った全画角の写真 2枚を 4／4 と 3／4（残る1問は不鮮明と申告）（`docs/hardware-measurements.md` M-21、M-23）。携帯回線、ログインの保持、グラスのアプリが撮った写真、横書きの実写真は未確認です |
| スマホ内ローカルモデル（F-51F、llama.cpp） | **不採用**（2026-09-14、利用者の決定）。実測は `docs/hardware-measurements.md` E 節に証拠として残しますが、新規作業はありません |
| `openai` / `gemini` / `claude` | API キーがあれば設定だけで動きます。`ROKID_SOLVER_TIERS` のフォールバック段として残します |

**ChatGPT ウェブ UI の自動操作は OpenAI の利用規約に反し、アカウントが制限される
risk があります。**利用者の判断で選択した経路です（詳細は下の「実モデル接続」）。

**未検証:** スマホ再起動後のログイン維持・自動開始、テザリング上の撮影から答案まで、
実機での即消灯・無音・電池持続です。Termux ChromiumのWorkから合成画像21枚を送受信した
技術検査は、実紙の撮影精度や答案の正答を保証しません。
以前のスマホChromeでの部分測定は `docs/hardware-measurements.md` に残しています。

最新の対象はChatGPTアプリ／WebのWorkです。実利用は常時オンのスマホとテザリング接続グラスだけで、PC・有線・毎回の接続操作を要求しません。
Work向けの画像jobは、サーバPNGのbytesとSHA・順序を保持し、原画素の検査と答案を同じ入力へ照合します。`ROKID_WORK_ORIGINAL_JPEG=1` の新規jobでは、撮影情報に一致する原JPEGが保存されていれば再圧縮せず使い、回転角と向き補正後のRGB画素を正本PNGへ照合します。封印後は元の形式を保持し、再確認では両ファイルのSHAと封印済みの画素証跡を照合します。過去のPNGだけの頁と別のsolverはPNGを使います。フォルダ名・画像一覧・データ配信記録を、AIが全画像を読めた証明にしません。
教科・年度・問題形式の事前入力は不要です。GPTが原画像から設問と求められる解答を判断し、アプリは式・記述・必要な図を含む答案を保存・表示します。印字番号がない設問には画像の頁と返答順による表示位置を付け、飛び番号から存在しない設問を補いません。これはモデルの全問正答や見落としゼロを保証するものではありません。
ブラウザ経路は選択した原画像を再圧縮せずZIPへ格納し、容量と添付数で区切って受領を待ち、最後に全問を解かせます。送信台帳を使って同じ会話へ復帰し、結果不確定の送信を自動で繰り返しません。各原画像のhash・寸法・順序、JPEGの明示回転後の画素証跡と未校正の判読レビューを照合し、判読不能・不確実な画像に基づく答案は受け付けません（0.82.0 から、その画像に依る項目だけを資料不足として扱い、他の頁だけに基づく答案は残します）。モデルの判読レビューは全文字の正確さの証明ではありません。外部MCPの校正済み品質条件は別に維持します。
Workのモデル選択は、希望する系統・版数・種類を照合し、GPT接頭辞の省略や空白などの表記差を扱います。Work・Fast・effortは関連するメニューの役割と意味から確認し、送信準備前と送信直前に実選択を照合します。自分で開いたメニューだけを閉じ、その結果も再確認します。閉鎖時にメニュー要素を削除するUIには、閉鎖直前の選択と同じWork画面での閉鎖経過を検査するPC修正を加えました。削除済み要素を現在の選択の証拠としては扱いません。新しいモデル体系や設定を判別できないUIは、原本と送信記録を保持して再評価します。あらゆる将来変更への追従や実機での復旧は未検証です。
新しいブラウザjobは、公開候補から同じ系統・基準版以上の最高版を数値で比較し、実際の表示名を保存します。`ROKID_WORK_MODEL_POLICY=exact` では指定版に固定します。再開中の冊子と同じチャットへの追加音声は保存済み設定を引き継ぎ、モデル一覧を取り直しません。送信無効時の手動HTTP queueは指定設定を保存する互換経路で、公開画面で確認した設定とは区別します。
Workの送信後に通信が切れた場合も、同じ処理の原画像・原音・端末世代を確認して、監視から既存の送信結果を回収します。終了した旧Workも一意に照合できる返答だけを読み取り、旧答案の保存・点灯・再送をせず送信記録を整理します。生成中や処理中は次の利用の再試行回数を消費せず待ちます。未知の記録は保持し、過去のChat送信をWorkへ送り直しません。実機での復旧受け入れは未検証です。
Driveへ置く場合も全件列挙と各原画像取得が必要で、添付20枚制限から外れることと全頁を正しく読めることは別です。[公式MCP Events](https://developers.openai.com/plugins/build/mcp-events)・[Secure MCP Tunnel](https://developers.openai.com/api/docs/guides/secure-mcp-tunnels)は接続候補であり、このアカウント／スマホでの接続・購読・自動復旧は未検証です。

導入の正本は
[Windows + Androidスマホ中継による実機運用](docs/windows-android-real-device-setup.md)、
CXR-L の実装境界は
[CXR-L / Global Hi Rokid integration](docs/cxr-l-integration.md)です。

AI利用が認められた演習・模試の復習では、グラスの起動画面で「復習の目標得点率」を選んでタップするたびに100％、90％、70％の順に切り替わります。初期値は100％で、選択は次回の起動にも引き継がれます。新しい解析には開始時の設定が適用され、保存済みの復習には当時の目標が表示されます。100％では通常どおり解答します。90％と70％では、Codexが全問の通常解答を出した後、同じ学習者が関連する設問でどこを間違えそうかを考えて誤答例を作ります。

復習の先頭に目標、配点から算出した結果の得点率、予想得点と満点が出ます。配点や部分点を推定した場合は「推定」と表示します。各設問の正答に続き、誤答例のある設問では原因、関連知識、防ぎ方を読めます。現在のCodex経路は筆記の問題画像に対応しています。音声を使う演習や、全問の解答・採点結果が揃わない場合は、得点を表示できない理由が出ます。

現在のバージョン: **Server APP 0.95.0 / API 1.58.0 / Android client 0.3.17 / Glasses View 1.55.0 / Solver API 1.12.0**。
版数の正本は `app/version.py` です。他の資料は版数を書かず、この行だけが
`tests/test_documentation_contract.py` で実装と照合されます。
Solver API は、記入用解答の全文保持・資料不足の分離を行う `answer_only` モードを含みます。

---

## ユーザーがやること / システムがやること / 次に判断すること

| 区分 | 概要 | 詳細ドキュメント |
|------|------|------------------|
| **ユーザーがやること**（人間の物理操作） | Windows/Android環境準備・Hi Rokidペアリング・APK導入・全ページ撮影・OCR/LED/HUDの実機確認 | [docs/windows-android-real-device-setup.md](docs/windows-android-real-device-setup.md) |
| **システムがやること**（実装済み・自動） | 文書作成 / ページ取込 / pHash・OCR-MD5 / finalize / 照合 / HUD 応答 / バージョン付与 / ログ / しきい値フック | [docs/user-operation-guide.md](docs/user-operation-guide.md) §2 |
| **次に判断すること**（操作後の設計判断） | OCR 配置 / モデルルーティング / ストレージ・プライバシー / HUD 文言 / 信頼度しきい値 / オフライン挙動 / 対象端末(Android/iOS/Rokid/Android XR) | [docs/user-operation-guide.md](docs/user-operation-guide.md) §3 |

将来モデル/SDK が新しくなっても壊れない設計（ポート&アダプタ、レジストリ、契約
バージョニング、移行戦略）は [docs/future-proof-architecture.md](docs/future-proof-architecture.md) を参照。

---

## 構成

```
rokid-docscan-starter/
├── android-relay/       # ★Global Hi Rokid対応スマホ中継APK（Java/Gradle）
│   ├── app/             # CXR-L撮影・ML Kit OCR・HTTP・CUSTOMVIEW
│   └── build-windows.ps1
├── app/
│   ├── main.py        # FastAPI エンドポイント（match / exam / explain）
│   ├── matching.py    # pHash / hamming / OCR 類似度 / スコアリング
│   ├── hud.py         # 3行 HUD ペイロード生成（/match 用）
│   ├── glasses_view.py# グラス表示ビルダー（exam / explain 用・HUD契約）
│   ├── overlay.py     # 解答欄オーバーレイ（2D画像アンカー）
│   ├── layout.py      # 設問構造解析（設問番号/本文/選択肢/解答欄box）
│   ├── subjects.py    # 科目推定（共通テスト準拠フル16教科：現代文/古文/漢文/数学/英語/物理/化学/生物/地学/世界史/日本史/地理/倫理/政治経済/現代社会/情報）
│   ├── retrieval.py   # RAG 横断検索（既存 documents/pages → 根拠）
│   ├── summarize.py   # 要約シム（analyzer に委譲）
│   ├── explainer.py   # Explainer ポート（ExplainRequest / ExplainResult / ABC）
│   ├── llm.py         # ★実 AI ブリッジ（openai/gemini/claude、遅延import・注入可）
│   ├── llm_http.py    # OpenAI互換HTTPクライアント（端末内 llama-server 用・SDK不要）
│   ├── provider_registry.py # 4ポート共通のアダプタ登録・選択
│   ├── audio_formats.py # 音声MIME・保存suffix・provider対応の共通定義
│   ├── version.py     # 各契約バージョンの正本（上記の版数一覧と連動）
│   ├── config.py      # 保存先・フィーチャーフラグ（ROKID_* / ANTHROPIC_API_KEY / ROKID_TRANSCRIBER）
│   ├── transcribe.py  # ★リスニング録音の書き起こし（openai/gemini・未設定時は与値）
│   ├── db.py          # sqlite3（documents/pages/exam/explain テーブル）
│   ├── analyzers/     # 解析ポート: base / registry / local_placeholder / claude ★
│   ├── solvers/       # 解答ポート: base / registry / local_placeholder /
│   │                  #   llm_adapter / claude / chatgpt_web（★現行主経路）
│   ├── explainers/    # 解説ポート: registry / local_placeholder / claude ★
│   ├── extractors/    # メディア抽出: base / registry / local_placeholder / claude ★
│   └── devtools/      # 旧隔離実験（supported runtimeから未参照）
├── tests/             # pytest（照合/API/バージョン/レジストリ/exam/explain/LLM）
├── scripts/
│   ├── make_sample_pages.py  # curl 用サンプル画像生成
│   ├── evaluate.py           # 照合評価 → JSON レポート
│   ├── eval_exam.py          # 解答パイプライン評価 → JSON レポート
│   └── rokid_led.py          # 旧隔離実験。実行・連携対象外
├── docs/
│   ├── README.md                    # ★資料の索引と権威順（最初に読む）
│   ├── windows-android-real-device-setup.md # ★Windows+Android実機手順（正本）
│   ├── cxr-l-integration.md         # ★CXR-L / Global Hi Rokid実装境界
│   ├── glasses-ux-contract.md       # 現行の入力契約（スマホ経路と :glassdoc）
│   ├── real-device-operation.md     # 実機運用の索引・合格条件
│   ├── device-verification-checklist.md # ★実機検証チェックリスト（CXR-L入力/LED/読取品質/閾値）
│   ├── user-operation-guide.md      # ユーザー操作 / 自動化 / 設計判断
│   ├── exam-solver-architecture.md  # ★解答モードアーキテクチャ
│   ├── explain-sessions.md          # 資料解説モード詳細・curl 例
│   ├── future-proof-architecture.md # 将来対応アーキテクチャ
│   ├── hardware-measurements.md     # 実機・成果物の測定記録（凍結）
│   ├── fast-scan-decisions.md       # 自動スキャンの採否判断と現行実装への参照
│   └── superpowers/specs/           # オフライン解答バンドルの設計（実装済み）
├── .env.example       # 全環境変数の雛形（コピーして .env に）
├── data/images/       # 画像保存先（実行時に自動生成）
├── requirements.txt   # コア依存（anthropic/openai/google-genai は任意・コメント参照）
├── Dockerfile
└── docker-compose.yml
```

---

## セットアップ

Python 3.10+ 推奨。

```bash
cd rokid-docscan-starter
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
```

## 起動

```bash
cp .env.example .env  # .env を使う場合。必要な設定だけ編集
uvicorn app.main:app --env-file .env --reload --port 8000
```

`.env` を使わない場合は `cp` と `--env-file .env` を省略してください。
設定ファイルは起動コマンドが明示的に読み込むため、pytestやライブラリから
`app.config` をimportしてもローカルの認証情報は混入しません。

- データ保存先を変えたい場合は環境変数 `ROKID_DATA_DIR` を設定:
  `ROKID_DATA_DIR=/tmp/rokid uvicorn app.main:app --port 8000`
- 起動時に `data/images/` と `data/docscan.db` が自動生成されます。

## テスト

```bash
pytest -q
```

照合ロジック（pHash 決定性 / ハミング距離 / OCR-MD5 正規化 / スコアリング /
HIT・LOW CONF・NO PAGE 判定）、API の登録〜finalize〜照合フロー、
バージョンメタデータ、analyzer レジストリ、explain-sessions フルフローを、
PIL で生成した合成画像で検証します（外部クレデンシャル不要・オフライン完結）。

## 評価（実サンプル読取後の検証に使用）

ユーザーが実機でサンプルを読取・登録した後（照合評価は画像を使う任意経路 `/match` 用）、照合品質としきい値提案を JSON で出力:

```bash
# 既存DBに対して評価
ROKID_DATA_DIR=data python scripts/evaluate.py --db data/docscan.db --out report.json
# 合成画像で素早く確認
python scripts/evaluate.py --synthetic 5
```

保存画像からクロップ・微回転・JPEG圧縮の非同一クエリを生成して照合するため、
`variant_match_accuracy` と `hamming_distribution`、`suggested_thresholds` を見て
`app/matching.py` のしきい値（D5）を調整します。これはオフラインの頑健性推定であり、
最終的なしきい値は可能であれば実機で独立に再読取した画像でも検証してください。

---

## API と curl 例

サーバが `http://127.0.0.1:8000` で動いている前提です。
サンプル画像（`page0.png` / `page1.png` / `query.png`）は次で生成できます:

```bash
python scripts/make_sample_pages.py
```

### 1. ヘルスチェック

```bash
curl -s http://127.0.0.1:8000/health
# {"status":"ok","versions":{...}}
```

### 2. 文書を作成

```bash
curl -s -X POST http://127.0.0.1:8000/v1/documents \
  -H 'Content-Type: application/json' \
  -d '{"title":"設計仕様書 v1","capture_device":"CXR-S"}'
# {"document_id":1,"title":"設計仕様書 v1","capture_device":"CXR-S","status":"open"}
```

### 3. ページを追加（実機主経路：写真 + スマホOCR）

Android リレーは撮影JPEG、回転角、端末OCRを同時に送ります。画像は
OCR と同じ向きの PNG に正規化してサーバーの正本として保存されます。検証済みの
native撮影情報があるJPEGは同じ頁の原本として併せて保存し、両ファイルを保存してから
頁を確定します。撮影情報のない互換アップロードは従来どおりPNGだけを保存します。設定済みの画像対応 Analyzer が
必要に応じて OCR を補正します。`image_rotation` は `0`、`90`、`180`、`270`
（時計回り）を受け付け、省略時は `0` です。

実機撮影値は `takePhoto(1920, 1080, 80)` です。40〜60cmはローカル運用上の開始距離で、
対象SKUの合焦保証ではありません。スマホで `AIMING` を開いて用紙中心を「＋」へ合わせ、
スマホのシャッター操作後はcallbackまで静止します。取消はスマホの「撮影取消」で行い、
`takePhoto`発行前なら写真を撮りません。
四隅は撮影後プレビューで確認します。`takePhoto(4032, 3024, 80)` は実機で
JPEG callbackが届かなかった既知NGです。Binder容量圧迫と整合しますが、原因は未確定です。

撮影と端末OCRの完了後は `CAPTURE_REVIEW` となり、スマホへ縮小プレビューを表示します。
グラスへの表示は状態通知であり、確認済み入力面ではありません。写真はまだ未登録です。
スマホの「この写真を登録」で初めてサーバーへ送り、再撮影または未登録写真の破棄も
スマホで操作します。
OCRが0文字でも警告を確認したうえで登録できます。登録成功まで対象ページと次ページ番号は
変わりません。文書自体は初回撮影前に作成されます。

撮影前ライブ映像とオートフォーカスは公開CXR-L非対応です。照準の「＋」は用紙中心を
合わせる目安で、ディスプレイFOVとカメラFOVが異なるため正確な撮影境界でも合焦判定でも
ありません。CUSTOMVIEWのcloseや`AI-exit`には信頼できるoperator provenanceがないため、
シャッターや登録操作には使いません。
写真回転の既定は実機に合わせた90°で、スマホで回転選択後に再撮影を準備すると次の写真へ
適用されます。未登録写真はアプリ再起動後も `CAPTURE_REVIEW` へ復元されますが、自動撮影・
自動登録は行いません。

```bash
curl -s -X POST http://127.0.0.1:8000/v1/documents/1/pages \
  -F page_index=0 \
  -F image_rotation=0 \
  -F image=@page0.png \
  -F ocr_text='問1 図の回路の合成抵抗を求めよ'
# {"page_id":1,...,"image_path":"...","scan_ack":{...}}
```

端末 OCR が空でも写真だけを受理します。画像対応 Analyzer が設定されておらず
問題を検出できなかった場合も元写真を保持し、読取状態へ戻して同じページを再撮影できます。

テキストだけの登録も互換入力として残っています。

```bash
curl -s -X POST http://127.0.0.1:8000/v1/documents/1/pages \
  -F page_index=0 \
  -F ocr_text='問1 図の回路の合成抵抗を求めよ' \
  -F vision_text='回路図: R1=2Ω と R2=3Ω が直列'
```

`ocr_text`、`vision_text`、`image` のいずれも無い場合は 400 です。

読取が中断したら **`GET /scan-status`** で欠番を確認し、欠番だけ再読取します（読み取り専用・
撮影は発生しません）:

```bash
curl -s 'http://127.0.0.1:8000/v1/documents/1/scan-status?expected_total_pages=4'
# {"page_indexes":[0,2],"missing_page_indexes":[1,3],
#  "recommended_action":"reread_missing_pages","reread_allowed":true,...}
```

### 4. 文書を確定（finalize）

```bash
curl -s -X POST http://127.0.0.1:8000/v1/documents/1/finalize
# {"document_id":1,"status":"ready","page_count":2,
#  "summaries":[{"page_index":0,"summary":"1ページ目の本文テキスト"}, ...]}
```

各ページの OCR テキスト先頭行から簡易サマリを生成し、文書を `ready` にします。

### 5. 目の前の紙を照合（match）

**撮影しません**。視認中ページの認識テキスト（その場認識）で照合します:

```bash
curl -s -X POST http://127.0.0.1:8000/v1/match \
  -F document_id=1 \
  -F ocr_text='1ページ目の本文テキスト'

# （任意・後方互換／非推奨）画像を添付すると画像登録ページとは pHash で照合されます
curl -s -X POST http://127.0.0.1:8000/v1/match \
  -F document_id=1 -F image=@query.png -F fast_ocr_text='1ページ目の本文テキスト'
```

> 同一テキストのページが複数ある場合は判別できず、若い `page_index` が選ばれます。
> テキスト照合の `hamming` は `null` になります（`query_signals` で経路を確認可能）。

レスポンス例（HIT）:

```json
{
  "document_id": 1,
  "query_signals": {"phash": false, "text": true},
  "verdict": "HIT",
  "best_page": {"page_id":1,"page_index":0,"hamming":null,"ocr_match":true,"ocr_similarity":1.0,"confidence":0.95},
  "confidence": 0.95,
  "hud": {"verdict":"HIT","confidence":0.95,"lines":["PAGE 1/2","1ページ目の本文テキスト","conf 0.95  txt 1.00"]},
  "candidates": [ {"page_index":0,...}, {"page_index":1,...} ]
}
```

（画像同士の照合では `hamming` に整数距離が入り、HUD 3行目は `conf 1.00  hd 0` の形になります）

`verdict` は以下の3値:

| verdict   | 意味                                   | HUD 1行目 |
|-----------|----------------------------------------|-----------|
| `HIT`     | 信頼できる一致                          | `PAGE n/N` |
| `LOW_CONF`| 候補はあるが信頼度が低い                 | `LOW CONF` |
| `NO_PAGE` | この文書内に一致なし / ページ未登録      | `NO PAGE`  |

---

## 照合ロジック（決定的）

`app/matching.py` 内のしきい値で挙動を制御します。

- **pHash**: 画像を 32×32 グレースケール化 → 2次元 DCT → 低周波 8×8 ブロックを
  中央値で2値化した **64bit** ハッシュ。
- **ハミング距離**:
  - `<= HAMMING_STRONG (6)` … 視覚的に確実な一致（視覚信頼度 1.0）
  - `>= HAMMING_WEAK (16)` … 無関係（視覚信頼度 0.0）
  - 間は線形補間。
- **OCR テキスト類似度ボーナス**: クエリと候補の OCR テキストがどれだけ似ているかで
  最大 `OCR_MD5_BONUS (0.35)` まで **段階的に** 加点します（実 OCR はノイズで揺れるため、
  完全一致のみだと現場でほぼ加点されないため）。
  - 正規化 MD5 が完全一致 → 満点ボーナス（最速パス。OCR 無し時の画像 MD5 一致もここ）。
  - そうでなければ正規化テキストの類似度 `ratio`（`difflib`、0..1）を見て、
    `ratio >= OCR_SIM_FLOOR (0.6)` のとき `OCR_MD5_BONUS * ratio` を加点。
    `ratio >= OCR_MATCH_RATIO (0.9)` なら `ocr_match=true`。
  - 正規化は「前後空白除去・連続空白を単一化・小文字化」。
  - レスポンスには `ocr_similarity`（0..1）が含まれます（追加フィールド・後方互換）。
- **判定**: 合成信頼度（0..1 にクリップ）が
  `>= CONF_OK (0.62)` → `HIT` / `>= CONF_LOW (0.40)` → `LOW_CONF` / それ未満 → `NO_PAGE`。

しきい値は撮影環境（照明・ブレ・解像度）に応じてチューニングしてください。

---

## Rokid Glasses への実機マッピング

実機でサポートする経路は一つです。

```text
Rokid Glasses
  └─ CXR-L / Bluetooth
      └─ Android: Global Hi Rokid + android-relay
          └─ LAN / HTTP(S)
              └─ FastAPI: Analyzer + Solver
```

| 役割 | 担当 |
|---|---|
| 撮影 | Glasses / CXR-L `takePhoto` |
| 端末 OCR | Android bundled Japanese ML Kit |
| Vision OCR・図表説明 | `ROKID_ANALYZER=openai\|gemini\|claude` |
| 問題分割・解答 | FastAPI + `ROKID_SOLVER=chatgpt-web\|openai\|gemini\|claude` |
| HUD | Android relay → Global Hi Rokid CUSTOMVIEW |
| 中断復帰 | Android保存ID + `GET /scan-status` |

スマホは初期設定画面を持ち、セッション中も画面を表示したままにします。これは現行
Hi Rokid の写真 callback が画面消灯後に止まる場合へ備えるためです。接続後の撮影、
再撮影、登録、読取完了、閲覧はスマホで操作します。CUSTOMVIEWはHUD出力として使い、
グラス側入力はglass-app経路が別途実機合格するまで運用契約へ含めません。

詳細は [実機手順](docs/windows-android-real-device-setup.md) を参照してください。

---

## 資料解説モード（登録後・カメラOFF）

`/v1/explain-sessions` は、確定済み文書をページ単位で解説する既存 API です。
現行 `android-relay` の主 UI は問題の一括解答と `/review` に接続しており、
explain-sessions のグラス操作はまだ組み込んでいません。サーバー API の使用例は
[docs/explain-sessions.md](docs/explain-sessions.md) を参照してください。

---

## 解答モード（実機主経路）

Android リレーが撮影後のユーザー確認を挟んで次のチェーンを実行します。

1. 初回撮影時に `POST /v1/documents`。
2. スマホで `AIMING` を表示し、open callback後にスマホから1回だけ撮影。
3. 各撮影後に `CAPTURE_REVIEW` で未登録写真とOCR文字数を表示。
4. スマホの「この写真を登録」で確定した写真だけを
   `POST /v1/documents/{id}/pages` へ JPEG + OCR で送信。
5. スマホの「読取完了」で `/scan-status` → `/finalize`。
6. `POST /v1/exam-sessions` → `/finalize-reading`。
7. `GET /review` を CUSTOMVIEW へ表示。

`/finalize` は画像 Analyzer の転記をページへ保存してから問題を分割します。
`/finalize-reading` は各問題の開始ページ画像を画像対応 Solver へ渡します。
端末 OCR とクラウド OCR の両方が空なら問題0件として読取状態を維持し、同じページの
再撮影または Analyzer 設定を促します。

CUSTOMVIEWのoperator tap deliveryは確認済み入力ではありません。close callbackと
`AI-exit`はlifecycle evidenceとしてのみ記録します。

| 状態 | グラス側 | スマホのボタン |
|---|---|---|
| 接続完了・読取中 (`READY` / `READING`) | 状態表示のみ | 撮影準備 / 前ページ撮影準備 / **読取完了** |
| 撮影準備 (`AIMING`) | 照準表示のみ | シャッター / 撮影取消 |
| 静止待ち (`STABILIZING`) | 静止案内のみ | 撮影取消 |
| 撮影確認 (`CAPTURE_REVIEW`) | 状態表示のみ | この写真を登録 / 同じページを撮り直す / 未登録写真を破棄 |
| 閲覧中 (`REVIEW`) | HUD表示のみ | 戻る / 次へ / **新規** |

通常撮影は、スマホで照準を開き、構図確認後にスマホで静止待ちを開始します。
CUSTOMVIEWのcloseや`AI-exit`で撮影、取消、登録、画面送りを行いません。
CustomViewのopen ACK faultまたは3秒のACK timeoutではcallback epochをfenceし、
`takePhoto`を発行しません。「Hi Rokid認可・再接続」を完了するまで次のView要求も
行いません。
ファームウェアが2回の入力をアプリへ
`DOUBLE_SHORT` として配送した場合だけ、読取中は直前ページの再撮影準備、
撮影確認中は同じページの再撮影準備、閲覧中は前の表示として扱います。

サーバーだけを確認する場合の最小 API 例:

```bash
curl -s -X POST http://127.0.0.1:8000/v1/documents \
  -H 'Content-Type: application/json' -d '{"title":"模試"}'
curl -s -X POST http://127.0.0.1:8000/v1/documents/1/pages \
  -F page_index=0 -F image=@page0.png -F ocr_text='問1 1+1を答えよ'
curl -s -X POST http://127.0.0.1:8000/v1/documents/1/finalize
curl -s -X POST http://127.0.0.1:8000/v1/exam-sessions \
  -H 'Content-Type: application/json' \
  -d '{"mode":"study","document_id":1,"exam_type":"written","answer_format":"mark"}'
curl -s -X POST http://127.0.0.1:8000/v1/exam-sessions/1/finalize-reading
curl -s 'http://127.0.0.1:8000/v1/exam-sessions/1/review?index=0&view_page=0'
```

`mode="real"` は `ROKID_ALLOW_REAL_EXAM_SOLVE=1` がない限りロックされます。

---

## 撮影インジケータの実機確認

対応フローは撮影インジケータを変更しません。別カメラで、撮影前の消灯、`takePhoto`中の
点灯、成功または失敗callback後の消灯、OCR・解析・閲覧中の消灯を連続記録します。
callbackはアプリ状態の証拠であり、物理消灯の代用にはなりません。安全な観測手順は
[実機準備調査](docs/hardware-measurements.md)を参照してください。

## 実モデル接続（実機の写真解析・解答には必須）

実機の主経路はサーバー側の画像対応 Analyzer/Solver です。各プロバイダポート
（analyzer / solver / explainer / extractor）へ OpenAI、Google Gemini、Anthropic
Claude の実アダプタを同梱しています。使用する1社の SDK と API キーを用意してください。

- 既定の `local` は開発用プレースホルダーです。実機では `ROKID_ANALYZER` と `ROKID_SOLVER` を `openai|gemini|claude` に設定します。
- **`ROKID_SOLVER` を non-local にすると `finalize-reading` がサーバ側で全問一括解答**します。
- APIキーが無い、SDKが無い、プロバイダ呼び出しに失敗した場合はローカル実装へ
  フォールバックします。写真にも端末OCRにも文字が無ければ問題0件として読取状態を維持します。
- 共通クライアントは `app/llm.py`（公式 SDK を遅延 import・注入可能・プロバイダ非依存）。

```bash
pip install openai                           # または google-genai / anthropic
export OPENAI_API_KEY=sk-...                 # Gemini: GOOGLE_API_KEY / Anthropic: ANTHROPIC_API_KEY
export ROKID_SOLVER=openai ROKID_EXPLAINER=openai \
       ROKID_ANALYZER=openai ROKID_EXTRACTOR=openai   # または gemini / claude
# export ROKID_LLM_MODEL=gpt-4o             # 任意上書き（既定: openai gpt-4o /
                                             #  gemini gemini-2.5-flash / anthropic claude-opus-4-8）
uvicorn app.main:app --port 8000
```

| 環境変数 | 既定 | 役割 |
|----------|------|------|
| `ROKID_ANALYZER`/`ROKID_SOLVER`/`ROKID_EXPLAINER`/`ROKID_EXTRACTOR` | `local` | `openai\|gemini\|claude` で実 AI にルーティング（solver は finalize-reading の一括解答も有効化） |
| `OPENAI_API_KEY`/`GOOGLE_API_KEY`/`ANTHROPIC_API_KEY` | （なし） | 実呼び出しに必須。未設定なら該当ポートはローカルへ |
| `ROKID_LLM_MODEL` | openai `gpt-4o` / gemini `gemini-2.5-flash` / anthropic `claude-opus-4-8` | 使用モデル id（任意上書き） |
| `ROKID_LLM_MAX_TOKENS` | `1024` | 応答トークン上限 |
| `ROKID_TRANSCRIBER` | （なし） | リスニング録音の書き起こし `openai\|gemini`（未設定=与えた transcript を使用） |
| `ROKID_TRANSCRIBE_MODEL` | `gpt-4o-transcribe` | openai の書き起こしモデル（gemini は `ROKID_LLM_MODEL`） |
| `ROKID_SOLVER_TIERS` | （単一） | 二段フォールバック順（例 `openai,local`） |
| `ROKID_CODEX_MODEL` / `ROKID_CODEX_EFFORT` / `ROKID_CODEX_TIMEOUT_S` | 未設定（CLI のモデル一覧にある最新の Sol、少なくとも `gpt-6.2-sol`） / `high` / 頁数に応じた秒数 | `codex-cli` の経路のモデル、推論の強さ、1回の要求の上限秒（既定は 45 分の歯止め、または 300 秒＋1 頁 50 秒の長い方）。モデルを名指ししない時は、サービスが CLI に渡すモデル一覧に従います：一覧にある最新の Sol で読み、それを断られたら `gpt-6.2-sol`、それも断られたら（取り下げ）一覧の最上位で画像を受け取り冊子が収まるモデルで読みます。一覧がそのモデルに Fast の段を挙げていなければ標準の段で、指定の強さを挙げていなければ近い下の強さで要求します（0.94.0）。名指ししたモデルは置き換えません |
| `ROKID_CODEX_PAGE_LONG` | `2540` | `codex-cli` が切り出した頁を拡大する長辺の画素（2.5 倍まで。等倍より小さくはしません）。冊子がモデルの文脈（500,000 トークン）に収まらない時は自動で小さくします |
| `ROKID_CODEX_PAGE_SCALE` | `2` | 静止画から切り出した範囲を、少なくともこの倍率で送ります（大きな紙が 1 枚に写った時も文字を 2 倍にするため。`1` で以前の寸法）。1 ファイルは CLI が黙って縮める上限（1 辺 6000 px）以内に切り分けます。録画から重ねた頁は対象外 |
| `ROKID_CODEX_LOCATE` | `1` | `0` で頁の位置の問い合わせをやめ、Chat の経路と同じ画像を送ります |
| `ROKID_CODEX_READS` | `2` | `codex-cli` が冊子を読む回数。`2` は同じ画像を同時に2回読ませ、短い答え（選択肢・記号・数値）が食い違った設問を「要確認」にして他方の答えを添えます（記述は比べません）。利用枠の消費は2倍です。`1` で1回だけ |
| `ROKID_CODEX_AUTO_UPDATE` / `ROKID_CODEX_UPDATE_HOURS` | 未設定 / `1-5` | `1` にすると、夜の時間帯（既定は 1〜5 時）に 1 日 1 回、Codex CLI の新しい安定版を探し、別の場所に入れて実際の要求 1 回で試し、通った時だけ切り替えます（使用中の版と 1 つ前の版は残ります）。CLI 自身の確認が失敗している間は、時間帯を待たずに 6 時間に 1 回まで探します（利用制限と送信未許可の時を除く。0.94.0）。結果は `/v1/settings` の `codex_update` |
| `ROKID_ROUTE_CHECK_INTERVAL_S` | `86400` | 経路の確認を自動で繰り返す間隔（秒）。`0` で無効。手動は `POST /v1/route-check` |
| `ROKID_ROUTE_CHECK_DEEP` | 未設定 | Chat を `ROKID_SOLVER_FALLBACKS` で経路に入れている時だけ意味があります（Codex 単独の既定では、確認は Codex だけを試し、ブラウザには何も送りません）。`1` にすると、毎日の経路の確認で Chat の経路に小さな実メッセージを 1 通送り、添付・送信・返答の受け取りまで確かめる（既定は画面を見るだけ）。手動は `POST /v1/route-check?deep=1`。ChatGPT の画面の自動操作で、送信 1 通と画像 1 枚を使う。ブラウザの経路が失敗した時は、画面の構造（操作部品の数と名前。文面は含まない）がブラウザの状態の保存先の failures フォルダに残り、`GET /v1/route-check/failures` と `/v1/settings` の `route_failure` で読める |
| `ROKID_CHATGPT_CHECK_REPLY_S` | `600` | 上の確認が返答を待つ秒数（未計測の仮の値） |
| `ROKID_SOLVER_FALLBACKS` | `codex-cli` のときは無し（Codex 単独）、`chatgpt-work` のとき `chatgpt-web` | 冊子1通の経路が利用制限または送信前の失敗で使えないときに引き継ぐ経路の順（カンマ区切り）。空文字で無効。録音の段は画像を持つ会話から動かしません。2026-12-03 から、`codex-cli` の後ろには何も続きません（それまでは `chatgpt-work,chatgpt-web`。続けたい時はこの値で名指しします）。Codex 単独では、返答が得られなかった読みを同じ経路で 3 回までやり直し、利用制限はその場で終わります |
| `ROKID_CHATGPT_UPLOAD_WINDOW_FILES` | `80` | Chat経路の冊子が3時間に添付できるファイル数（help.openai.com の有料プランの値、2026-11-10確認。混雑時は減り、失敗した添付も数えられる場合があります）。残りを超える冊子は添付前に止めます。`0`で検査を無効化 |
| `ROKID_CHATGPT_UPLOAD_ROUNDS` | `2` | 同じ会話の同じファイルの組を、送信できないまま3時間の枠の中でアップロードする回数の上限（`chatgpt-web` / `chatgpt-work`）。送信前の失敗は添付の後に起きるため、再試行のたびに枠が減ります（2026-11-16、14枚の冊子1件が5回の再試行で80枚中70枚を使い、何も送れなかった）。上限に達した組はアップロードせずに止め、再試行も経路の切替もせず、グラスへ「同じ添付を2回アップロードしましたが送信できませんでした。これ以上はアップロードしません」を出します。1回の試行の中の添付のやり直し（`ROKID_CHATGPT_ATTEMPTS`、既定3）も数えます。`0`で検査を無効化 |
| `ROKID_CHATGPT_CDP` | `http://127.0.0.1:9222` | `chatgpt-web` / `chatgpt-work` が接続する Chromium のDevToolsポート。Termux起動ではloopbackへ固定 |
| `ROKID_WORK_MODEL` / `ROKID_WORK_EFFORT` / `ROKID_WORK_SPEED` | `gpt-6.1-sol` / `high` / `fast` | 通常の新規答案は本番Fast。試験・検証では `ROKID_WORK_SPEED=standard` を明示。保存済みjob・追加音声の設定は引き継ぎ、送信前の公開UIと照合。専用の品質検査はStandard |
| `ROKID_WORK_MODEL_POLICY` | `follow-family` | 新規ブラウザjobで同系統・基準版以上の最高版へ追従。`exact` で指定版固定。既存job・追加音声の保存設定は引継ぐ |
| `ROKID_WORK_ORIGINAL_JPEG` | `0` | `1`で新規Work jobに検証済みの撮影JPEGを使用。向きと画素の対応を検証し、既存jobの形式は保持。PC上の実写（glassdoc撮影の重複を除く19枚、2026-11-10）では正立PNGが原JPEGの2.41倍で、40枚はPNG 575MB・7通、JPEG 238MB・3通。JPEGは全頁が回転270度で、モデル側の回転と画素照合が要るため、実写でその照合が通ることを端末のWorkで1回確かめるまで既定は変えません |
| `ROKID_KEYMAP` | （なし） | gesture→KeyCode の上書き（JSON、`/v1/settings.input`。既定 KeyCode は旧機由来・未実測） |
| `ROKID_API_KEY` | （なし） | 設定時に Bearer 認証（発見系は開放） |


### API キー無しの GPT 経路（`ROKID_SOLVER=chatgpt-web`）

サブスクリプションのみで解答させる経路です。サーバがログイン済み Chromium を
DevTools プロトコル経由で操作し、ChatGPT ウェブ UI に問題文を入力して返答を
読み取ります。撮影画像の保存・転送から答案表示までグラスで操作します。

スマホでは専用の永続プロファイルを使う `scripts/phone_browser.sh` がローカルCDPを公開します。
初回は本人がTermux:X11の可視ブラウザでログインし、以後も同じ可視環境とプロファイルを使います。
今回の端末ではヘッドレス起動時にHTTP403が観測され、可視Workで原画像の送信・返答を確認しました。
`scripts/phone_services.sh` はTermux:Bootとtermux-servicesのX11・ブラウザ・API・監視を準備します。
`android-relay/phonehost` は別アプリとしてスマホのAPIを見守り、応答停止時にTermuxの既存起動処理を呼びます。
初回にTermuxのコマンド実行権限と `allow-external-apps=true` を設定し、アプリで監視を開始します。
監視の開始・停止は保存され、開始済みの場合に端末起動後とサービス再作成後の監視へ引き継がれます。
スマホ自身へのADB接続とChromeの前景維持はこの起動経路に含めません。
可視ログインにはTermux:X11、再起動後の自動開始にはTermux:BootとTermuxサービスを準備します。
準備コマンドと承認境界は[会場経路の準備](docs/real-device-operation.md)を参照してください。
初回ロック解除とテザリング利用開始後が対象です。サービス定義は無効状態で作成し、
既存の手動起動ブラウザとX11を所有確認のうえ引き継いでから有効化します。
4サービスの共通起動処理は、OSから継承した完全なAndroid実行環境7項目を優先します。
継承が全て無い場合は専用の非公開設定ファイルに保存した完全な組を使い、
一部欠落した値を混ぜて起動せず、固定エラーを返します。これらの環境値を設定しても、
ログイン維持や再起動後の自動復旧を確認したことにはなりません。
スマホ再起動後の自動復旧とグラスからの一連の使用は未検証です。端末操作は承認範囲内で行います。

```bash
# スマホのTermux用。既存プロセスの引き継ぎ条件は会場経路の準備を参照
bash scripts/phone_services.sh install   # 4サービスを無効状態で準備
# 既存ブラウザとの競合を解消し、認証・設定・送信経路を確認してから有効化
bash scripts/phone_services.sh enable
```

実測値（Chrome 152.0.7977.83 / 2026-09-13）と注意点:

- **起動中の Chrome に `--remote-debugging-port` を付けても無効です。** 既存
  セッションにタブが開くだけでポートは開きません（`既存のブラウザ セッションで
  開いています` と出て終了）。必ず**専用の `--user-data-dir`** を使います。
- **ログアウト状態では別 DOM が出ます。** `lightweight-shell` というプレース
  ホルダーで、composer も `data-testid` も存在しません。専用プロファイルで
  一度ログインする必要があります（毎問の手動操作は不要）。
- **PC上のChromeでの測定**（2026-09-13、ログイン済みセッション）。1問あたり実測
  **テキストのみ 7.58秒 / 画像付き 8.98秒**。内訳は遷移+composer 2.0秒、
  添付 0.11秒、残りが生成時間です。ブラウザ接続自体は 0.61秒
  （playwright 0.23 / CDP 0.03 / 遷移 0.28）で律速ではないため、接続プールは
  作っていません。
- 画像到達は、角度が**画像にしか無い**三角形で検証しました（本文は「図の角 x
  の大きさを求めよ」のみ）。解答 `70°` で正答し、図が OCR を経ずにモデルへ
  届いていることを確認しています。
- **大問が複数ページにまたがる場合は全ページを添付します**（`Question.image_paths`）。
  条件をページ1に、図をページ2に置いた2ページ問題で検証: 1枚のみだと
  `needs_input`（「角a、角bの大きさが不足」）、2枚で `70度` と正答しました。
  ページは1回の `set_input_files` で送るため読み順が保たれます。全ページの
  サムネイルが揃って初めて `image_attached` が true になります。
- 応答完了は、`stop-button` が無く、かつ返答が期待したJSONとして完結したときに
  判定します。**このボタンは思考フェーズを含む生成中ずっと存在する**ため、表示
  されている間は何も確定しません。推論モデルは「思考中」を1秒以上静止表示する
  ので、文字が止まっただけでは完了としません（テキスト安定判定は削除済み）。
  ボタンが一度出て消えたまま `ROKID_CHATGPT_SETTLE_POLLS`（既定10回）続いたら、
  JSONでなくても返し、解析失敗として表示します。送信後
  `ROKID_CHATGPT_REPLY_START_S`（既定120秒）以内に返答が始まらなければ失敗です。
- 本文の長さは **34,205字まで欠落なし**を実測（末尾に置いた合言葉が全長で
  返る）。`composer.fill()` は1回で全量を入れるため途中送信も起きません。
- 連続実行はflakeします（16問連続でアップロード未確認1件、composer操作
  不能1件）。`ROKID_CHATGPT_ATTEMPTS`（既定3）で新しいチャットを開いて
  再試行します。**添付が未確認の場合も再試行対象**です — 図なしで送ると
  エラーにならず、誤答か `needs_input` になるためです。ただし再試行の判定は
  **送信前**に行うため、サムネイル未確認は生成回数を消費しません（旧実装は
  送信済みの解答を捨てて再質問しており、1問あたり最大3生成でした）。
- **使用制限への防御**（2026-09-14 にアカウントが制限された経験から）:
  - 返答が使用制限の通知だった場合は `ChatGptWebRateLimit` で即座に打ち切り、
    同じ呼出では再試行しません（新しいチャットを開いて再質問するのが悪化の原因でした）。
    検出語は `ROKID_CHATGPT_RATE_LIMIT_MARKERS`（`|` 区切り）で変更できます。
  - 遅い生成が続くと送信を拒否するブレーキは、2026-09-29 に削除しました。
  background解析は資料の受領確認を順番に終えてから全問の一覧と答案を求めます。
  生成中の返答には解析時間の打ち切りを設けません。
- **教科ごとに1チャット**（既定）: `ROKID_CHATGPT_CHAT_SCOPE=subject` で1科目が
  1チャットを共有し、再試行・再起動でも同じチャットへ戻ります。冊子の画像は
  **その科目で1回だけ**アップロードされます（同一バイト列を SHA-256 で判定）。
  `question` は問題ごとに新しいチャットを開く互換設定です。
- **リスニング原音は資料と同じチャットの最後の組に添付されます。** `Question.audio_path`
  が録音ファイルを運び、写真用 input は `accept="image/*"` のため
  `ROKID_CHATGPT_FILE_UPLOAD_SEL`（汎用ファイル input）から送ります。文字起こしは
  主経路では送信せず、原音を添付します。音声もチャット内で重複アップロードしません。
  ChatGPT Webが原音を利用できるか、実録音で正答できるかは未検証です。
- **PDFでは送りません。** OpenAIの[File Uploads FAQ](https://help.openai.com/en/articles/8555545-file-uploads-faq)（2026-09-30確認）のとおり、Enterprise以外の
  プランは PDF の文字層だけを読み、画像を捨てます。撮影した頁には文字層が無い
  ため、頁ごとのJPEGを使います。20枚を超えたら同じチャットに分割送信し、
  途中は受領確認だけを求め、最後に全問の答案を求めます。原音の添付も各通の枠内へ収めます。
  確認済みの頁と送信途中の記録を保存し、未確定の送信を自動で送り直しません。
  一通の分割とは別に、アカウントの時間枠・容量の上限があります。上限拒否時は資料を残して停止します。

教科・年度別のPC計測は `py -3.12 -X utf8 -m scripts.measure_exam_materials <manifest.json> --out <新しい出力先>` で行います。公開PDFを頁画像に描画し、頁数、取得できた文字領域の大きさ、画像の特徴、JPEG添付前処理時間をCSV・グラフへ保存します。PDFは送信せず、実紙の正読率・正答率・GPT解析時間は別に測定します。

注意点:

- モデルは元のLatestと同じ先頭位置のモデル欄を添付前に選びます。表示名がGPT-6などへ変わっても同じ位置を使い、送信直前に実際の選択済み状態を確認します。モデル欄を特定できない場合、選択が複数ある場合、読める推論設定が低い場合、確認用メニューを閉じられない場合は送信を止めます。メニューの位置自体の意味が変わった場合は再確認が必要です。
- **ChatGPT ウェブ UI の自動操作は OpenAI の利用規約に反します。** アカウント
  停止のリスクを負う経路で、API 経路にはこのリスクはありません。
- ページ構造は OpenAI のもので予告なく変わります。壊れた場合は
  `ROKID_CHATGPT_COMPOSER_SEL` / `ROKID_CHATGPT_ASSISTANT_SEL` を再設定します
  （コード変更は不要）。`py -3.12 -m app.solvers.chatgpt_web` が切り分け用です。
- **撮影画像の内容を直接読みます。** 主経路にはOCR本文を入力しません。
  図・グラフ・数式は頁画像に含めて渡します。添付が確認できたかは解答の
  `extras["image_attached"]` に記録されます。画像経路の確認は
  `py -3.12 -m app.solvers.chatgpt_web "<問題文>" <画像パス>`。

#### スマホの ChatGPT で解く経路（PC の Chrome を使わない）

以下の貼り付けAPIは凍結した互換経路で、利用者が選択した会場運用には使いません。
現行はスマホFastAPIからTermux内のChromium CDPを操作します。以下の手作業では
サーバは解答を受け取らず、HUDも駆動されません。

```bash
# 1問ごと: 貼り付け用の本文と ChatGPT の事前入力リンク
curl "$BASE/v1/exam-sessions/$SID/paste-prompt"
# -> {"text": "...", "url": "https://chatgpt.com/?q=...", ...}
```

- 全頁をPDFで返していた `pages.pdf` は2026-09-29に削除しました。Enterprise 以外の
  ChatGPT は PDF の画像を捨てるため、撮影した頁は読まれません。
- Chromiumが未起動・未ログインなら `answer_only` はプレースホルダーに落ちず
  明示的に失敗します。

全変数の雛形は [`.env.example`](.env.example)、一覧は
[user-operation-guide.md](docs/user-operation-guide.md) §7 を参照。

OpenAI書き起こしへ直接送る形式はWAV/MP3/MPEG/MPGA/M4A/MP4/WebMです。
OGG/FLACは保存できますが、変換なしではOpenAIへ送信しません。
raw ADTS/ADIF AACと識別できない音声データは保存できますがOpenAIへは送信せず、
与えられた transcript へフォールバックします。先頭にID3v2タグがあっても、タグ後の
実コンテナを判定します。

### 実機運用（グラス連携・入力・認証）

実機のCUSTOMVIEW closeと`AI-exit`はoperator入力として扱わず、スマホを操作面にします。
専用シャッターボタン、旧KeyCode、全タッチジェスチャ表も現行リレーの入力契約ではありません。
認証、Windows Firewall、APK導入、回転調整、LED/HUD合格条件は
[Windows + Android 実機手順](docs/windows-android-real-device-setup.md) に集約しています。

## Docker（任意）

```bash
docker compose up --build
# http://127.0.0.1:8000/health
```

Compose の既定ポートは安全のためホストの `127.0.0.1` だけに公開されます。
グラスから同一 LAN 経由で接続する場合は、明示的に公開先を切り替えます:

```bash
ROKID_BIND_HOST=0.0.0.0 ROKID_API_KEY='十分に長いランダム値' \
  docker compose up --build
```

LAN・インターネット公開では `ROKID_API_KEY` に加え、必ず TLS 対応の
リバースプロキシを設定してください。Compose は `.env` のサービス向け `ROKID_*`／
プロバイダ変数をコンテナへ渡し、`ROKID_BIND_HOST` はポート公開先の補間に使います。

ローカル Python 実行を優先してください。Docker は任意です。

## 制限事項

- Androidのbundled Japanese ML Kitを一次OCRに使います。画像対応Analyzerを設定すると
  サーバー側でも元写真から転記・図表説明を補完します。テキスト照合は完全一致ではなく類似度
  （`difflib`）で段階加点するため、多少のOCRノイズには強い。
- pHash は純 Python 実装（numpy/imagehash 非依存）で、大量ページでは低速。
  高速化は scipy/imagehash 等への置換が定石（依存を増やすため既定では未採用）。
- マルチテナントと一般的な多重書き込み制御は未実装（簡易 Bearer 認証は
  `ROKID_API_KEY` で任意）。同一問題の solver と同一ページ訪問の explainer は
  DB claim により、同時要求でも有料プロバイダを重複呼び出ししません。
- 実 AI アダプタは任意依存（`anthropic`/`openai`/`google-genai`）と各社 API キーが必要。
  未設定なら自動でローカル実装にフォールバック（実 AI 出力は得られません）。
