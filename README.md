# clj-reach

AI エージェントが Bash から呼んで、Clojure のコードの参照をたどるためのコマンドです。「この関数はどこから呼ばれているか」「この変更はどこまで及ぶか」を、clj-kondo の解析結果から var 単位で返します。

名前の reach は「変更がどこまで届くか（reachability）」から取りました。LaToza と Myers が 2010 年の論文「Developers ask reachability questions」で、開発者がコードについて立てる問いを呼んだのと同じ言葉です。

```
$ clj-reach callers shop.price/tax
== shop.price/tax  参照 6 行（src 5・test 1）
src/shop/cart.clj:3  shop.cart (トップレベル)  値渡し  [clj のみ]  | [shop.price :refer [tax]]))
src/shop/cart.clj:6  shop.cart/total  2 個で呼ぶ  [clj のみ]  | (->> items (map #(price/tax (:price %) 0.1)) (reduce +)))
src/shop/cart.clj:9  shop.cart/total-with-fee  値渡し  [clj のみ]  | (let [f price/tax]
src/shop/cart.clj:12  shop.cart/legacy  2 個で呼ぶ  [clj のみ]  | (defn legacy [x] (tax x 0.08))
src/shop/cart.clj:15  shop.cart  2 個で呼ぶ  (comment の中) [clj のみ]  | (price/tax 100 0.1))
test/shop/cart_test.clj:7  shop.cart-test/total-test  値渡し  (with-redefs: 差し替え先 fn の引数 2 個) [clj のみ]  | (with-redefs [price/tax (fn [a _] a)]
（このあとに「実行されない行」の集計と凡例が続く。全体は下の「callers」の節）
```

- 状態: 試作。作者の Windows 環境でだけ動作を確かめています
- 紹介記事: <記事のURL>（作った経緯と測定の詳しい話）
- ライセンス: EPL-2.0 OR GPL-2.0-or-later WITH Classpath-exception-2.0（[ライセンス](#ライセンス)）

## 目次

- [何のための道具か](#何のための道具か)
- [仕組み](#仕組み)
- [入れ方](#入れ方)
- [サブコマンド](#サブコマンド)
- [AI エージェントに渡す案内文](#ai-エージェントに渡す案内文)
- [測ったこと](#測ったこと)
- [限界](#限界)
- [試験](#試験)
- [意見の窓口](#意見の窓口)
- [ライセンス](#ライセンス)

## 何のための道具か

AI エージェントに Clojure のコードを直させると、「引数を増やしたので呼び出し元も直しました」と報告してきます。その報告に直し漏れがないかを、人が確かめるのは大変です。エージェント自身に、取り違えの少ない方法で参照を調べさせるために作りました。

grep でも参照は探せますが、取り違えが起きます。`grep tax` では、別の名前空間にある同名の `tax`、コメントや文字列の中の `tax` が混ざり、`:refer` した短い名前や別名（`price/tax`）の扱いもエージェントの読み方しだいです。clj-reach は clj-kondo の解析を使うので、次のものを取り違えません。

| 取り違えやすいもの | clj-reach の扱い |
|---|---|
| 別名（`[shop.price :as price]` の `price/tax`） | 同じ var の参照として拾う |
| `:refer` した名前（`tax`） | 同じ var の参照として拾う |
| 別の名前空間の同名の var（`shop.report/tax`） | 別の var として分ける |
| `let` で束縛した別名（`(let [f price/tax] (f 100 0.1))`） | 束縛した行は「値渡し」として拾う。`f` を呼ぶ行は var の参照ではないので出さない（出力の末尾にそう書く） |
| `with-redefs` での差し替え | 「(with-redefs)」の印と、差し替え先の `fn` の引数の数を出す |
| `(comment ...)` の中 | 「(comment の中)」の印を付け、「どの試験でも気づけない行」として集計する |
| `.cljc` の `#?(:cljs ...)` の中 | 「[cljs のみ]」の印を付ける |

人が使っても構いませんが、出力は「エージェントが読み違えないこと」を優先して作っています。1 行に情報を詰め、末尾に読み方（凡例）と注意書きを付けるのはそのためです。

## 仕組み

```
  clj-reach callers shop.price/tax
        │
        ▼
  src・test のソースファイルを列挙
        │
        ├─ キャッシュにあり（更新時刻・大きさ・clj-kondo の版が同じ） ─→ そのまま読む
        │
        └─ キャッシュに無い・変わった ─→ clj-kondo --lint（analysis を JSON で出力）
                                          │  多いときは最大 6 つ並列
                                          ▼
                                   ファイルごとにキャッシュへ書く
        │
        ▼
  var の定義・参照（どの関数の中か・引数の数・言語）と、comment・with-redefs の範囲から出力を作る
```

- **解析は clj-kondo に任せています。** clj-kondo の analysis（`:var-definitions`・`:var-usages`・`:namespace-definitions`）から、定義と参照を引きます。protocol の実装（`:protocol-impls`）・名前空間つきキーワード（`:keywords`）・Java のクラスの使用（`:java-class-usages`）も同じ 1 回の解析で受け取り、impls・kw・class が使います。clj-reach 自身は構文を解釈しません。例外は印の範囲（`(comment ...)` と `with-redefs` の位置）と、protocol を実装する型の名前で、rewrite-clj で原文を読んで調べます
- **キャッシュ:** 解析結果はソースファイル 1 つごとに一時フォルダ（`%TEMP%\clj-reach-cache-v2` など）へ JSON で置きます。変わったファイルだけを解析し直すので、1 ファイルを編集した直後の callers も速く返ります。全体をまとめた JSON も置き、何も変わっていなければそれ 1 つを読みます。protocol の実装・キーワード・Java のクラスは別の JSON に分けて置き、callers などは読みません（この分で callers が遅くならないように）
- **nREPL での温め（任意）:** `lein repl` の起動時に裏で `clj-reach warm` を走らせ、REPL が動いている間は src と test の変更を見張って温め直す仕組みを付けています（[nREPL の起動時に温める](#nrepl-の起動時に温める任意)）。無くても結果は同じで、最初の 1 回が遅くなるだけです
- **実装:** babashka（bb）のスクリプトです。bb に入っているライブラリ（babashka.process・cheshire・rewrite-clj）だけを使うので、追加の依存はありません

## 入れ方

### 必要なもの

| もの | 確かめた版 | 確かめ方 |
|---|---|---|
| [babashka](https://github.com/babashka/babashka)（bb） | v1.12.216 | `bb --version` |
| [clj-kondo](https://github.com/clj-kondo/clj-kondo)（PATH に置く） | v2026.10.26 | `clj-kondo --version` |
| [bbin](https://github.com/babashka/bbin)（bbin で入れる場合） | 0.2.5 | `bbin --version` |

Windows では、どれも [scoop](https://scoop.sh/) で入れられます（`scoop bucket add scoop-clojure https://github.com/littleli/scoop-clojure` のあと `scoop install babashka clj-kondo bbin`）。

### bbin で入れる（Windows で確認済み）

リポジトリを手元に置いてから、そのフォルダで `bbin install .` を実行します。

```
git clone https://github.com/eukaryote-clojure/clj-reach clj-reach
cd clj-reach
bbin install .
```

bbin のフォルダ（`bbin bin` で表示される場所。PATH に入れておく）に `clj-reach` と、Windows では `clj-reach.bat` が作られます。cmd・PowerShell・Git Bash のどれからでも `clj-reach` で呼べます（作者の Windows 11 で 3 つとも確かめました）。

### bbin で git から入れる

リポジトリを置かずに、GitHub から直接入れることもできます。bbin が git から取ってきて、`bb.edn` の `:bbin/bin` に書いた入口（`clj-reach`）を作ります。

```
bbin install io.github.eukaryote-clojure/clj-reach
# または URL で
bbin install https://github.com/eukaryote-clojure/clj-reach.git
# 版を決めて入れるとき
bbin install io.github.eukaryote-clojure/clj-reach --git/tag vX.Y.Z   # X.Y.Z は公開後に付ける版
```

- git から入れるときは、bbin が依存の解決（deps.clj）に Java を使う見込みです【推定】
- 公開後（2026-12-04）に、作者の Windows 11 で `bbin install io.github.eukaryote-clojure/clj-reach` と `.git` の URL の 2 通りで入り、動くことを確かめました。Mac・Linux での git からの導入は未確認です

### deps.edn・bb.edn の git 依存として使う（REPL から関数で呼ぶ）

プログラムや REPL から結果をデータで受け取りたいときは、ライブラリとして読み込み、`clj-reach.api/query` を呼びます。返る地図は、コマンドに `--edn` を付けたときと同じです（[--edn の形](#--edn-の形)）。

babashka のプロジェクト（`bb.edn`）では、依存に足すだけです。

```clojure
;; bb.edn
{:deps {io.github.eukaryote-clojure/clj-reach {:git/sha "<コミットの SHA>"}}}
```

```clojure
;; bb の REPL（作業フォルダは調べたいプロジェクト）
(require '[clj-reach.api :as reach])
(->> (reach/query "callers" "my.app/f") :results first :refs (map (juxt :file :row :arities)))
```

JVM の Clojure（`deps.edn`）では、bb に入っている 3 つのライブラリも依存に足します（clj-reach の `deps.edn` は bb 用に依存を持たないため）。

```clojure
;; deps.edn
{:aliases
 {:reach {:extra-deps {io.github.eukaryote-clojure/clj-reach {:git/sha "<コミットの SHA>"}
                       babashka/process {:mvn/version "0.5.22"}
                       cheshire/cheshire {:mvn/version "5.13.0"}
                       rewrite-clj/rewrite-clj {:mvn/version "1.1.48"}}}}}
```

`clojure -M:reach -m clj-reach.main callers my.app/f` でコマンドとしても動きます（JVM の起動のぶん、1 回に数秒かかります）。JVM での動作は、Leiningen で同じ依存を並べて確かめました（下の「試験」。Clojure CLI そのものでは試していません）。

どちらの使い方でも、別のプロセスから呼ぶなら依存は要りません。`clj-reach ... --edn` の出力を `clojure.edn/read-string` で読めば同じ地図になります。

```clojure
(require '[babashka.process :as p] '[clojure.edn :as edn])
(edn/read-string (:out (p/shell {:out :string} "clj-reach" "callers" "my.app/f" "--edn")))
```

### bbin を使わずに入れる

リポジトリの `bin` フォルダを PATH に入れます。

- Windows: `bin\clj-reach.cmd` が呼ばれます（cmd・PowerShell）
- Mac・Linux・Git Bash: `bin/clj-reach`（sh のスクリプト）が呼ばれます

どちらも、中身は `bb -cp <リポジトリ>/src -m clj-reach.main ...` を呼ぶだけです。

### Mac・Linux

作者は Mac・Linux を持っていません。GitHub Actions の macos-latest・ubuntu-latest では `bb test` と clj-kondo の lint が通っています（2026-12-04）。手元のエージェントからの使い勝手は確かめていないので、試した方は結果を教えてください。確かめ方は次のとおりです。

```
git clone https://github.com/eukaryote-clojure/clj-reach clj-reach
cd clj-reach
bb test                     # 試験（30 件）。最後に「0 failures, 0 errors.」と出れば通過
cd test-resources/example
../../bin/clj-reach callers shop.price/tax   # 上の出力例と同じ 6 行が出るか
```

### 入ったことを確かめる

例題のプロジェクトで callers を動かします。冒頭の出力例と同じものが出れば入っています。

```
cd test-resources/example
clj-reach callers shop.price/tax
```

### nREPL の起動時に温める（任意）

`lein repl` を使っているなら、起動と同時にキャッシュを温め、REPL が動いている間は src と test の変更を見張って温め直せます。`~/.lein/profiles.clj` の `:user` に次を足します（パスはリポジトリを置いた場所に変える）。

```clojure
{:user {:injections [(let [f (java.io.File. "C:/path/to/clj-reach/lein/clj_reach_watch.clj")]
                       (when (.exists f) (load-file (.getPath f))))]}}
```

- 読み込みはすぐ終わり、REPL の起動を待たせません。見張りはデーモンのスレッドなので、REPL を止めれば止まります
- 失敗しても REPL には影響しません。理由はプロジェクトの `.clj-reach/watch.log` に書きます。このフォルダは `.gitignore` に足してください
- 作者の Windows で、例題の写しに対して「起動時に温める」「ファイルを書き換えると温め直す」の 2 点を確かめました。deps.edn（Clojure CLI）の REPL 用の仕組みはまだありません

### 設定

| 項目 | 既定 | 説明 |
|---|---|---|
| `--path <dir>[,<dir>]` | カレントの `src` と `test` | 解析する対象。くり返すと足し合わせる |
| `--all` | なし | callees で clojure.core も出す。path では最短以外の経路も出す |
| `--depth N` | なし | callers・callees を N 段までたどる |
| `--to <名前>` | なし | path の「変更する側」 |
| `--edn`（`--format edn` も同じ） | なし | 文章の代わりに EDN の地図を 1 つ出す（[--edn の形](#--edn-の形)） |
| 環境変数 `CLJ_REACH_CACHE_DIR` | OS の一時フォルダ | キャッシュの置き場所。この下に `clj-reach-cache-v2` を作る |
| `.clj-kondo/config.edn` | なし | プロジェクトの clj-kondo の設定はそのまま効く（マクロの扱いなど）。変えるとキャッシュを作り直す |

## サブコマンド

出力例は、すべて例題のプロジェクト（`test-resources/example`）で実際に動かしたものです。例題は架空の小さな店のコードで、`shop.price/tax` を 5 通り（別名・`:refer`・`let` 束縛・`with-redefs`・`comment` の中）で参照し、同名の `shop.report/tax` も置いてあります。`shop.payment` と `shop.events`（.cljc）には、protocol・defrecord・deftype・extend-protocol・defmulti/defmethod・`s/def` と名前空間つきキーワード・Java のクラスの例があります。

| サブコマンド | 返すもの |
|---|---|
| [callers](#callers) | ある var の参照箇所の全部。`--depth` で呼び出し元の呼び出し元まで段ごとに。名前の種類（protocol・defmulti・キーワード・Java のクラス）を判定して、実装・defmethod・使用箇所も出す |
| [callees](#callees) | 逆向き。ある関数が参照している先。`--depth` あり |
| [path](#path) | 変更する var から調べたい名前空間・関数までの参照の鎖と、影響を受けるかどうか |
| [uses](#uses) | 名前空間の定義ごとの参照数。公開の境界や未使用の定義を見るとき |
| [at](#at) | `ファイル:行` を囲む関数と、近くで参照している var |
| [def](#def) | 定義のフォームだけ（`ns` つき） |
| [outline](#outline) | 名前空間の関数の一覧 |
| [impls](#impls) | protocol を実装する型とメソッド。multimethod の defmethod と dispatch 値（callers に渡しても同じ節が出る） |
| [kw](#kw) | 名前空間つきキーワード（spec のキー・re-frame のイベントなど）の定義と使用箇所 |
| [class](#class) | Java のクラスの使用箇所 |
| warm | 結果は出さず、キャッシュだけ作り直す（裏で呼ぶ用） |

どのサブコマンドも `--edn` を付けると、同じ結果を EDN のデータで出します（[--edn の形](#--edn-の形)）。

共通の決まり:

- 名前は `ns/name` でも `name` だけでもよく、何個でも 1 回に並べられます。`name` だけなら同名の var を全部対象にします
- `?` `!` `->` を含む名前は引用符で囲みます（`clj-reach callers "my.app/str->int"`）。囲まないとシェルが `>` をリダイレクトと読み、作業フォルダにファイルができます。名前が `-` で終わって見つからないときは、その注意を出します
- 見つからないときは部分一致の候補（最大 5 件）を出し、終了コード 1 で終わります。callers・def では、別の種類（キーワード・Java のクラス・var）として見つかる候補も出します
- 構文の誤りで解析できないファイルがあると、「注意: 解析できないファイル」と出します。そのファイルの定義と参照は結果に入っていません

### callers

**名前の種類は知らなくてかまいません。** callers（と def）は、渡された名前を clj-kondo の解析で判定して振り分けます。

| 名前 | 出るもの |
|---|---|
| 普通の関数・var | 下の参照の一覧だけ（振り分けを足す前と 1 文字も変わらない） |
| protocol・protocol のメソッド | 参照の一覧の後ろに、実装する型とメソッドの節（[impls](#impls) と同じ） |
| defmulti | 参照の一覧の後ろに、defmethod と dispatch 値の節 |
| `:` で始まる名前 | キーワードとして（[kw](#kw) と同じ）。`:amount`・`::amount` のように名前空間を省くと、同じ名前の名前空間つきキーワードが 1 つならそれを、複数なら候補を並べる |
| var でないクラス名（`LocalDate`・`java.io.File`） | Java のクラスの使用箇所（[class](#class) と同じ） |
| どれでも見つからない | 「別の種類の候補」として、同じ名前のキーワード・Java のクラス・var を出す |

種類の違う名前を 1 回に並べてもかまいません（`clj-reach callers shop.price/tax :shop.events/paid LocalDate`）。

```
$ clj-reach callers shop.price/tax
== shop.price/tax  参照 6 行（src 5・test 1）
src/shop/cart.clj:3  shop.cart (トップレベル)  値渡し  [clj のみ]  | [shop.price :refer [tax]]))
src/shop/cart.clj:6  shop.cart/total  2 個で呼ぶ  [clj のみ]  | (->> items (map #(price/tax (:price %) 0.1)) (reduce +)))
src/shop/cart.clj:9  shop.cart/total-with-fee  値渡し  [clj のみ]  | (let [f price/tax]
src/shop/cart.clj:12  shop.cart/legacy  2 個で呼ぶ  [clj のみ]  | (defn legacy [x] (tax x 0.08))
src/shop/cart.clj:15  shop.cart  2 個で呼ぶ  (comment の中) [clj のみ]  | (price/tax 100 0.1))
test/shop/cart_test.clj:7  shop.cart-test/total-test  値渡し  (with-redefs: 差し替え先 fn の引数 2 個) [clj のみ]  | (with-redefs [price/tax (fn [a _] a)]
実行されない行（直す要否とは別の分類。with-redefs の行も、実行されなければここに入る。参照の一覧から外す理由にはしない）:
  JVM（clj・lein test）で実行されない 1 行＝直し忘れても lein test では気づけない: src/shop/cart.clj:15 (comment の中) [clj のみ]
  cljs（ブラウザ・cljs のテスト）で実行されない 6 行: src/shop/cart.clj:3 [clj のみ], src/shop/cart.clj:6 [clj のみ], src/shop/cart.clj:9 [clj のみ], src/shop/cart.clj:12 [clj のみ], src/shop/cart.clj:15 (comment の中) [clj のみ], test/shop/cart_test.clj:7 [clj のみ]
-- 以上は clj-kondo が見つけた静的な参照の全部（呼び出し・値渡し・let 束縛・with-redefs・comment の中を含む）。動的な呼び出し（apply・resolve など）やキーワード経由の参照は含まない。
   let で束縛した別名を後で使う行は var の参照ではないので一覧に出ない（別名の先は静的には追わない）。
   「n 個で呼ぶ」はその行の呼び出し式に渡す引数の数（-> の中ではスレッドされる値も数える）
凡例:
  [cljs のみ]＝JVM（clj・lein test）では読まれず実行もされない。[clj のみ] はその逆（ブラウザでは読まれない）
  (comment の中)＝どの環境でも実行されない（＝どの試験でも気づけない）。参照の一覧・書き換えの対象には入る
  (with-redefs)＝呼び出しではなく差し替え。引数の数を直すかは差し替え先の fn の引数で決まる（静的には判定しない。可変なら「最低 n 個を受け付ける」と事実だけを出す。n は必須の数）
```

各行は「ファイル:行　囲む関数　引数の数　印　| その行の原文」です。

- `tax` の引数を 2 個から 3 個に増やすなら、「2 個で呼ぶ」の 6・12・15 行目は直す必要があります。値渡しの 3 行目と 9 行目は、引数の数そのものは関係しません。7 行目の `with-redefs` は、差し替え先の `fn` の引数を合わせるかどうかです
- 5 通りの参照が 6 行になるのは、`:refer` の宣言（3 行目）と、`:refer` した `tax` の呼び出し（12 行目）が別の行に出るからです
- 9 行目で `f` に束縛した `tax` を後で呼ぶ `(f 100 0.1)`（10 行目）は、出力に出ません。別名の先は静的には追わないからで、そのことを末尾に書いています
- 同名の `shop.report/tax` の参照（`src/shop/report.clj:12` など）は混ざりません

`--depth` を付けると、呼び出し元を段ごとにたどります。

```
$ clj-reach callers shop.price/tax --depth 3
== 呼び出し元を 3 段まで: shop.price/tax
1 段目（4）
  shop.cart-test/total-test  <- shop.price/tax  test/shop/cart_test.clj:7
  shop.cart/legacy  <- shop.price/tax  src/shop/cart.clj:12
  shop.cart/total  <- shop.price/tax  src/shop/cart.clj:6
  shop.cart/total-with-fee  <- shop.price/tax  src/shop/cart.clj:9
2 段目（1）
  shop.checkout/checkout  <- shop.cart/total  src/shop/checkout.clj:9
3 段目（0）
除いた参照: comment の中 1・トップレベル 1（参照の行は `clj-reach callers <名前>` で見る）
```

### callees

```
$ clj-reach callees shop.checkout/checkout
;; shop.checkout/checkout  (src/shop/checkout.clj:6-10)
  shop.cart/total  (2 回、初出 9 行)
  shop.report/summary  (1 回、初出 10 行)

$ clj-reach callees shop.checkout/checkout --depth 3
== 参照先を 3 段まで: shop.checkout/checkout
1 段目（2）
  shop.cart/total [defn]  <- shop.checkout/checkout
  shop.report/summary [defn]  <- shop.checkout/checkout
2 段目（2）
  shop.price/tax [defn]  <- shop.cart/total
  shop.report/tax [defn]  <- shop.report/summary
3 段目（0）
```

既定では clojure.core を省きます。含めるときは `--all` を付けます。

### path

変更する var を `--to` に置き、影響を調べたい相手（関数か名前空間）を並べます。向きを逆に書いても、自動で判定して出力に書きます。

```
$ clj-reach path shop.checkout shop.report/summary --to shop.price/tax
;; 辺 A→B は「A の本体に B の var 参照がある」（src だけ。test・comment の中・自己参照は除く）。向きは自動で判定
== shop.checkout（名前空間のどれかの関数） は shop.price/tax の変更の影響を受ける（shop.checkout が shop.price/tax を参照する）
  最短 2 辺・1 本
  1. 変更が伝わる順: shop.price/tax → shop.cart/total → shop.checkout/checkout
     呼び出す順:     shop.checkout/checkout → shop.cart/total → shop.price/tax
== shop.report/summary は shop.price/tax の変更の影響を受ける静的な鎖は見つからない（どちら向きにも鎖が無い。atom・動的な呼び出し・defmulti・キーワード経由・src 以外は対象外）
-- 以上は静的な参照の鎖（src だけ）で分かる範囲。「影響を受ける」＝相手の var の変更で結果が変わりうる（相手を直接・間接に参照している）。「鎖は見つからない」は影響が無いという意味ではない（atom・動的な呼び出し・defmulti・キーワード経由・src 以外は対象外）
```

`shop.report/summary` は同名の `shop.report/tax` を呼びますが、`shop.price/tax` とは別の var なので鎖になりません。`--all` を付けると、最短以外の経路（同じ関数を二度通らないもの、最大 50 本）も出します。

### uses

名前空間の定義ごとに、参照している行の数を分けて数えます。自＝定義した名前空間の中、組＝一緒に指定したほかの名前空間、外＝それ以外の src、test＝test の下です。

```
$ clj-reach uses shop.price shop.cart
;; 参照の行数。自＝定義した ns の中の src／組＝指定したほかの ns の src／外＝それ以外の src／test＝test の下。comment の中と自己再帰は数えない（値渡し・let 束縛は数える）
== 関数（defn・defn-）
shop.cart  (src/shop/cart.clj)
  total [defn]  自 0  組 0  外 2 (shop.checkout)  test 1 (test/shop/cart_test.clj:8)
  total-with-fee [defn]  自 0  組 0  外 0  test 0  ← src から参照なし
  legacy [defn]  自 0  組 0  外 0  test 0  ← src から参照なし

shop.price  (src/shop/price.clj)
  tax [defn]  自 0  組 4  外 0  test 1 (test/shop/cart_test.clj:7)
```

「組」を使うと、いくつかの名前空間をひとまとまりと見たときの公開の境界（外から使われているもの）が分かります。「← src から参照なし」は、未使用か、`defn-` にできる候補です。

### at

grep で見つけた行が、どの関数の中にあり、近くでどの var を参照しているかを返します（前後 2 行）。

```
$ clj-reach at src/shop/cart.clj:9 src/shop/cart.clj:4
src/shop/cart.clj:9  shop.cart/total-with-fee [defn] (8-10)  近くの参照: 9 shop.price/tax
src/shop/cart.clj:4  (どの定義の中でもない)  近くの参照: 3 shop.price/tax, 6 shop.price/tax
```

### def

定義のフォームを原文のまま、そのファイルの `(ns ...)` を添えて出します。`name` だけなら同名の定義を全部出します。

```
$ clj-reach def shop.price/tax
;; ns: src/shop/price.clj:1-1
(ns shop.price)

;; src/shop/price.clj:3-6
(defn tax
  "税込み価格を返す。"
  [amount rate]
  (* amount (+ 1 rate)))
```

### outline

名前空間（またはファイル）の関数の一覧を、引数・種類・docstring の 1 行目つきで出します。引数を省くと全部の名前空間です。

```
$ clj-reach outline shop.report
shop.report  (src/shop/report.clj)  -- 同名の var の例。shop.price/tax とは別の tax を定義して使う（callers shop.price/tax には出ない）。
  tax [amount rate]  [defn]  -- 報告用の税額（税込みではなく税の部分だけ）を返す。
  summary [amount]  [defn]  -- 合計と税額の説明の文字列を返す。文字列の中の tax も var の参照ではない。
```

### impls

protocol の名前なら、実装している型ごとに 1 行で、実装しているメソッド（足りないものは「実装なし」）を出します。.cljc で言語ごとに型が違うとき（`#?(:clj String :cljs string)`）は、言語ごとに分けます。

```
$ clj-reach impls shop.payment/Payable
== shop.payment/Payable  protocol（メソッド fee・label）  実装 5 か所
src/shop/events.cljc:7  String [extend-protocol]  fee・label  [clj のみ]
src/shop/events.cljc:7  string [extend-protocol]  fee・label  [cljs のみ]
src/shop/payment.clj:12  Card [defrecord]  fee・label  [clj のみ]
src/shop/payment.clj:17  Cash [deftype]  fee・label  [clj のみ]
src/shop/payment.clj:24  Bank [extend-protocol]  fee・label  [clj のみ]
-- protocol の実装は defrecord・deftype・extend-type・extend-protocol・reify の中のメソッド（clj-kondo の解析）。関数の extend や、依存ライブラリの中の実装は含まない
```

protocol のメソッドの名前（`shop.payment/fee`）なら、そのメソッドを実装している場所を原文つきで出します。メソッドを呼んでいる側は callers で引けます（protocol のメソッドの呼び出しは、ふつうの var の参照として出ます）。

defmulti の名前なら、defmethod と dispatch 値の一覧です。

```
$ clj-reach impls shop.payment/receipt
== shop.payment/receipt  multimethod  defmethod 3 か所（呼び出し元は callers）
src/shop/payment.clj:31  :card  [clj のみ]  | (defmethod receipt :card [{:keys [amount]}]
src/shop/payment.clj:34  :cash  [clj のみ]  | (defmethod receipt :cash [m]
src/shop/payment.clj:37  :default  [clj のみ]  | (defmethod receipt :default [_]
```

defmulti の callers にも defmethod の行が混ざります。その行は「値渡し」ではなく「defmethod :card」のように dispatch 値つきで出ます。

### kw

名前空間つきキーワード（`:shop.payment/amount`、`::amount`、`::payment/amount`）を、書き方によらず同じキーワードとして拾います。`s/def` や re-frame の `reg-event-db` のように clj-kondo が「登録」と分かるものは「定義」、`{:keys [...]}` の分解は「分解（:keys）」と書きます。`:shop.events/*` のように名前を `*` にすると、その名前空間のキーワードを全部出します。

```
$ clj-reach kw :shop.payment/amount
== :shop.payment/amount  6 行（src 5・test 1）うち定義 1 行
src/shop/events.cljc:12  shop.events/handlers  使用  | {::paid (fn [db amount] (assoc db :shop.payment/amount amount))
src/shop/events.cljc:13  shop.events/handlers  使用  | ::refunded (fn [db _] (dissoc db :shop.payment/amount))})
src/shop/payment.clj:35  shop.payment (トップレベル)  使用  [clj のみ]  | (str "cash " (::amount m)))
src/shop/payment.clj:40  shop.payment (トップレベル)  定義（clojure.spec.alpha/def）  [clj のみ]  | (s/def ::amount pos?)
src/shop/payment.clj:45  shop.payment/pay  使用  [clj のみ]  | {::amount (+ amount (fee payable amount))
test/shop/payment_test.clj:7  shop.payment-test/pay-test  使用  [clj のみ]  | (is (= 103.0 (::payment/amount (payment/pay :card (payment/->Card "visa") 100))))
-- 名前空間つきキーワード（:a/b と ::b。::alias/b も解決済み）の全部。定義は s/def・re-frame の reg-* など clj-kondo が登録と分かるもの。文字列から作るキーワード（keyword 関数）は含まない
```

名前空間の無いキーワード（`:amount`）は扱いません。どのファイルにも大量にあり（clj-kondo のリポジトリで約 2 万 6 千。名前空間つきは約 240）、解析の結果を重くするためです。Grep で探してください。

### class

Java のクラスの使用箇所です。完全な名前（`java.time.LocalDate`）でも、`.` の後ろの短い名前（`LocalDate`）でも引けます。

```
$ clj-reach class LocalDate
== LocalDate  1 行
src/shop/events.cljc:18  shop.events/paid-at  LocalDate/now  [clj のみ]  | #?(:clj (str (java.time.LocalDate/now))
```

### --edn の形

`--edn`（または `--format edn`）を付けると、文章の代わりに EDN の地図を 1 つ出します。REPL やほかのプログラムから組み合わせるときに使います。既定の文章の出力は変わりません。

```
$ clj-reach path shop.checkout --to shop.price/tax --edn
{:command "path", :paths ["src" "test"], :results [{:from "shop.checkout", :to "shop.price/tax", :direction :affected, :edges 2, :paths [["shop.checkout/checkout" "shop.cart/total" "shop.price/tax"]]}]}
```

- 外側は `{:command <サブコマンド> :paths <解析した対象> :results [...]}`。見つからない名前があれば `:not-found [{:query :suggestions}]`（終了コード 1）、解析できないファイルがあれば `:failed`、引数の誤りなら `{:command :error}` だけ
- var の名前・名前空間は文字列（`"shop.price/tax"`）です。`edn/read-string` でそのまま読めます

| サブコマンド | `:results` の 1 件 |
|---|---|
| callers | `{:query :vars [var...] :refs [{:file :row :from :from-var :to [var...] :arities [引数の数。値渡しは nil] :dispatch [defmethod の dispatch 値] :marks [印] :text}]}`。protocol・defmulti は `:impls [impls の 1 件...]` が付く。キーワードは kw の 1 件に `:kind :keyword`、Java のクラスは class の 1 件に `:kind :class`。見つからない名前の `:not-found` には、別の種類の候補 `:other-kinds {:keywords :classes :vars}` が付く |
| callers --depth | `{:start [var...] :depth :levels [[{:var :via [var...] :loc}]...] :excluded {:comment :top-level}}` |
| callees | `{:var :file :row :end-row :calls [{:var :count :first-row}]}` |
| callees --depth | `{:start :depth :levels [[{:var :kind :from [var...]}]...]}`（`:kind` が nil はプロジェクトの外） |
| uses | `{:var :kind :private :file :self :group :external :external-nss :test :test-locs}` |
| path | `{:from :to :direction :affected/:reverse/:none/:not-found :edges :paths [[呼び出す順の var...]]}` |
| at | `{:loc :file :row :enclosing [{:var :kind :row :end-row}] :near [{:row :var}]}` |
| def | `{:var :kind :file :row :end-row :source :ns-form}` |
| outline | `{:ns :file :doc :defs [{:name :arglists :kind :private :row :doc}]}` |
| impls | protocol は `{:var :what :protocol :methods :impls [{:file :row :type :kind :langs :methods :missing}]}`、メソッドは `{:what :protocol-method :protocol :impls [...]}`、defmulti は `{:what :multimethod :methods [{:file :row :dispatch :marks :text}]}` |
| kw | `{:keyword :refs [{:file :row :keywords :from :reg :destructuring :marks :text}]}` |
| class | `{:class :refs [{:file :row :classes :from :uses :marks :text}]}` |
| warm | `{:command "warm" :lines [文章の行] :exit 終了コード}` |

### warm

結果は出さず、変わったファイルだけを解析し直してキャッシュを作ります。動いている間にほかのファイルが変わっても拾えるよう、変わったものが無くなるまで最大 3 回くり返します。編集後のフックや nREPL の見張りから裏で呼ぶ用です。解析できないファイルがあると「warm: 失敗」と出し、終了コード 1 で終わります。

```
$ clj-reach warm
warm: 解析し直したファイル 9 件
warm: 解析し直したファイル 0 件
```

## AI エージェントに渡す案内文

道具を入れただけでは、エージェントはまず grep で探しはじめます。エージェントが読む指示書（Claude Code の `CLAUDE.md`、Codex の `AGENTS.md` など）に、使い方と決まりを書いた案内文を貼ってください。測定で使った文を clj-reach 用に直したものを [docs/agent-guide.md](docs/agent-guide.md) に置いています。

## 測ったこと

測定は、この道具が `clj-map` という名前だったころに、作者が Claude Code（`claude -p`）で行いました。「調べる課題」「直す課題」「分担」で使った版は、今の clj-reach と中身が同じです（名前と表示の一部を変え、ファイルを分けただけ。例題で全サブコマンドを動かし、出力が名前の違いを除いて一致することを確かめました）。「自作の 23 問」は、それより前の版で測っています。

- **費用の数字はすべて、サブスクリプションで使った分を API 料金に換算した試算です。** 請求された額ではありません
- 条件は 3 つです。A＝道具なし・案内文なし、B＝道具あり・案内文あり、C＝案内文だけ（道具は使えない）。C は、差が道具によるのか案内文によるのかを分けるために置きました
- モデルは Claude の Haiku 5.5・Sonnet 5.5・Haiku 4.5（直す課題では Sonnet 5 も）です

要約すると、**呼び出し元を全部挙げる「調べる課題」では費用が半分前後になり、品質は落ちませんでした。コードを書き換えさせる「直す課題」では、効果があるのかどうか、はっきりしませんでした。**

### 調べる課題: 費用と時間が半分前後に

本物のコミットから正解を機械的に作りました。問いは「この定義の変更に合わせて直す必要のある呼び出し元を、ファイル:行と囲む関数で全部挙げよ。直さなくてよい参照は挙げない」です。コードは書き換えさせず、答えだけを JSON で出させました。題材は 10 件（正解は計 110 か所）、各条件 20 回（10 題材 × 2 回）です。「全部当たり」は正解を過不足なく挙げた回の数です。

| モデル | 条件 | 全部当たり | 費用/回 | API 時間（秒） |
|---|---|---|---|---|
| Haiku 5.5 | A | 20/20 | $0.0056 | 24.1 |
| Haiku 5.5 | B | 20/20 | $0.0025 | 12.1 |
| Haiku 5.5 | C | 20/20 | $0.0048 | 21.1 |
| Sonnet 5.5 | A | 20/20 | $0.0482 | 19.4 |
| Sonnet 5.5 | B | 20/20 | $0.0338 | 10.7 |
| Sonnet 5.5 | C | 20/20 | $0.0465 | 17.9 |
| Haiku 4.5 | A | 18/20 | $0.1145 | 58.4 |
| Haiku 4.5 | B | 19/20 | $0.0493 | 34.7 |
| Haiku 4.5 | C | 14/20 | $0.1098 | 59.9 |

- 題材ごとの比の中央値で、B は A の 0.36〜0.57 倍の費用、0.41〜0.58 倍の API 時間でした。Haiku 5.5 は 10 題材すべてで B のほうが安くなりました（符号検定 p≈0.002）
- 案内文だけの C は、A の 0.85〜1.00 倍の費用で、ほぼ変わりませんでした。費用が下がったのは道具を使えたときだけです。ただし C は、予算の都合で A・B とは別の夜間に測っています
- Haiku 4.5 では品質にも差が出ました（全部当たり C 14/20 → B 19/20。1 回あたりの往復は A 17.8 回 → B 4.8 回）
- Haiku 5.5 と Sonnet 5.5 は道具なしでも全部当たりで、品質は天井に着いています。差が出たのは費用と時間だけです

### 直す課題: 効果がはっきりしなかった

OSS のコミットを題材にしました。呼び出し元を広く直す課題 8 件（本物のコミットから、ほかの名前空間の呼び出し元の変更を戻して作ったもの）と、2026 年 6 月以降にマージされた修正 9 件です。

- 呼び出し元を広く直す課題では、B で 64 回中 58 回、道具が使われました。それでも合格率はほとんど変わりませんでした（差は 1〜2 回で、偶然の範囲）。Sonnet 5.5 は A も B も 16 回中 16 回合格しています
- Sonnet 5.5 は B が A の 0.84 倍の費用、0.85 倍の API 時間で、時間は題材 16 件中 13 件で短くなりました（p≈0.02）。ただし呼び出し元を広く直す課題 8 件だけで見ると、費用の比は 1.01、API 時間の比は 0.95 で差がありません。残りの 8 件（6 月以降の修正）での得は、道具を使った回が 9 回中 2 回しかないので、道具の効果とは言いにくいものです。モデル 4 つ・比較 3 つ・指標 4 つを見ているので、「短くなる傾向がある」くらいにとどめています
- Haiku 5.5 は費用が 1.05 倍で、差はありませんでした
- 6 月以降の修正 9 件は難しく、合格率は全モデルで半分以下でした。道具が使われたのも 28 回中 3 回だけで、ここでは効果を測れていません

### 分担: Haiku 5.5 が調べ、Sonnet 5.5 が直す

Haiku 5.5 が clj-reach で調べて JSON で報告し、それを受けて Sonnet 5.5 が直す分担を、直す課題 17 件で 2 回ずつ試しました。

| パターン | 合格 | 費用/回 |
|---|---|---|
| Haiku 5.5 が調べ、Sonnet 5.5 が直す | 23/34 | $0.123 |
| Sonnet 5.5 単独（A） | 20/34 | $0.135 |
| Sonnet 5.5 単独（B） | 21/34 | $0.137 |

費用は単独の約 0.9 倍、合格は 2〜3 回多いだけで、どちらも誤差の範囲です。調べる役を Haiku 4.5 にすると、品質は同じで、費用は平均で約 2.3 倍（題材ごとの中央値で 2.5〜2.9 倍）になり、損でした。

### 最初に測った自作の 23 問（いちばん弱い証拠）

道具を作りながら、自作の問い（呼び出し元を全部挙げる、公開の境界はどこか、変更が及ぶ範囲はどこまでか、など）で 3 周、道具の出力と案内文を直しました。問いは 11 問から始め、最終周で 23 問にしました。最終版での結果は次のとおりです。満点率は採点で満点だった回の割合です。

| モデル | 道具なし: 満点率・費用/回 | 道具あり: 満点率・費用/回 | 費用の比 | 時間の比 |
|---|---|---|---|---|
| Haiku 5.5 | 91%・$0.0050 | 100%・$0.0024 | 0.47 | 0.79 |
| Sonnet 5.5 | 98%・$0.0568 | 100%・$0.0305 | 0.54 | 0.67 |
| Haiku 4.5 | 73%・$0.1389 | 91%・$0.0390 | 0.28 | 0.50 |

問いは自作で、道具の調整にも使った問いが含まれます。つまり、この問いに合わせて直した道具を同じ問いで測っています。道具なしの側は以前の記録の使い回しで、道具ありの側は Sonnet 5.5 と Haiku 4.5 が各問 1 回です。

### impls・kw・class・--edn を足した版（2026-12-04）

上の測定は、impls・kw・class・`--edn` を足す前の版です。足したあとの版で、費用と速さが落ちていないかを測り直しました（測定の仕組みの eval10）。

- 調べる課題 10 件（Haiku 5.5・Haiku 4.5、各 2 回）では、同じ午後に測った足す前の版と比べて、費用の比 0.99〜1.00、API 時間の比 0.91〜0.99（題材ごとの中央値）で、差はありませんでした
- 既存のサブコマンドの 1 回の時間は、足す前と比べて ±5% 以内でした。キャッシュを空から作る warm は 5〜13% 遅くなりました
- protocol・multimethod・キーワードを問う題材 3 件（本物のコミットから作成）では、道具なしより全部当たりが多く（Haiku 5.5 で 6/9 → 9/9、Haiku 4.5 で 3/9 → 7/9）、費用は 0.50〜0.57 倍でした。題材が 3 件なので、偶然の範囲を出ません

### callers が名前の種類を判定する版（2026-12-04）

impls・kw・class を別のサブコマンドにしただけでは、エージェントは名前の種類を先に知っている必要がありました。そこで callers（と def）が種類を判定して振り分けるようにし、案内文の追加を「種類が分からなくても callers に渡せばよい」の 1 行（+116 字）にして測りました（測定の仕組みの eval11）。

- protocol・multimethod・キーワードを問う題材 3 件では、エージェントは impls・kw を 1 回も呼ばず、callers だけで答えました。全部当たりは道具なしの Haiku 5.5 6/9・Haiku 4.5 5/9 に対して 9/9・7/9 で、impls・kw・class を並べた長い案内文のときと同じでした
- 普通の関数の問い 5 題材では、足す前の版と比べて費用の比 1.04〜1.11（題材ごとの中央値。p=0.375）で、偶然の範囲でした
- 普通の関数・var の出力は 1 文字も変えていません。問い合わせの時間は ±5% 以内でした

### 数字の信用できる範囲

- 調べる課題の題材は 10 件で、リポジトリは clj-kondo・instaparse・spec-tools・sci・aleph の 5 つです。10 件のうち 6 件が clj-kondo 自身で、clj-kondo の解析を使う道具を clj-kondo のコードで測っていることになります
- 各条件の回数は 1〜2 回で、問いごとの値は揺れます
- 調べる課題の正解は、測定のあとに 2 点直しました（`#_` で読み飛ばされる関数の中の 1 か所と、別の関数の参照 37 か所を数えない扱いに）
- 強いモデルでは、調べる課題の品質が天井に着いています。品質を上げる道具かどうかは、この測り方では分かりません
- 測定の仕組みも AI に書かせたもので、作者は細部まで検証できていません

## 限界

- **見えるのは静的な参照だけです。** `apply`・`resolve` を使った動的な呼び出し、atom を通した値の受け渡しは含みません。callers・path はキーワード経由の参照と `defmulti` の振り分けをたどりません（名前空間つきキーワードは kw、defmethod の一覧は impls で別に引けます）。path の「鎖は見つからない」は、影響が無いという意味ではありません
- 名前空間の無いキーワード（`:amount`）は kw でも扱いません。関数の `extend` で足した protocol の実装と、依存ライブラリの中の実装は impls に出ません
- `let` で束縛した別名の先は追いません（束縛した行は出し、別名を呼ぶ行は出しません）
- 参照の解決は clj-kondo に頼っています。clj-kondo が解決できないマクロ（設定の無い独自マクロなど）の中の参照は、欠けることがあります。プロジェクトの `.clj-kondo/config.edn` はそのまま効きます
- `:refer :all` や `use` で取り込んだ名前は、取り込み元の定義が変わったときにキャッシュが古くなることがあります
- path は src の中だけをたどります（test と `(comment ...)` の中は除きます）
- **手で動作を確かめたのは作者の Windows 11 だけです。** Mac・Linux は GitHub Actions で試験が通ることだけを確かめています（[確かめ方](#maclinux)）
- nREPL での温めは Leiningen 用だけです

## 試験

```
bb test
```

例題のプロジェクト（`test-resources/example`）に clj-reach を別のプロセスとしてかけ、各サブコマンドの出力を確かめます（30 件・185 項目。作者の Windows で約 25 秒）。別名・`:refer`・同名の var・`let` 束縛・`with-redefs`・`comment` の中・`.cljc` の `#?(:cljs ...)` を取り違えないこと、protocol・defrecord・deftype・extend-protocol・defmulti・名前空間つきキーワード・Java のクラスを引けること、callers・def が名前の種類を判定して振り分けること、全サブコマンドの `--edn` が読み直せる EDN を出すこと、ファイルの書き換えがキャッシュに反映されること、構文の誤りを黙って無視しないことを含みます。冒頭の出力例は、この試験で一字一句を突き合わせています。

試験は OS の一時フォルダに例題の写しとキャッシュを作ります（後片付けは OS の一時フォルダの掃除に任せています）。

`.github/workflows/test.yml` は、同じ `bb test` と clj-kondo の lint を Mac・Linux・Windows で走らせます（公開後の初回 2026-12-04 は 3 つとも通過）。

ほかに、次の 2 つを手で確かめました（2026-12-04、作者の Windows 11）。

- `bbin install .` を cmd・PowerShell・Git Bash のそれぞれから実行し（入れ先は環境変数 `BABASHKA_BBIN_BIN_DIR` で一時フォルダに）、3 つのシェルから `clj-reach` を呼べること
- JVM の Clojure（1.12.0）で、上の deps.edn と同じ版の依存（babashka/process 0.5.22・cheshire 5.13.0・rewrite-clj 1.1.48）を Leiningen で並べ、`java -cp <classpath> clojure.main -m clj-reach.main callers shop.price/tax` が bb と同じ出力を出すこと、`clj-reach.api/query` が地図を返すこと（1 回約 10 秒）

## ファイル構成

```
LICENSE                   ライセンスの全文（EPL-2.0 と Exhibit A）
bb.edn                    bbin の入口（:bbin/bin）と bb test
deps.edn                  bbin・tools.deps が読む設定（依存なし）
.github/workflows/test.yml  Mac・Linux・Windows で bb test
bin/clj-reach.cmd         bbin を使わないときの呼び出し口（Windows）
bin/clj-reach             同（Mac・Linux・Git Bash）
src/clj_reach/
  main.clj                入口・引数・warm
  analysis.clj            clj-kondo の実行と解析結果の収集
  cache.clj               キャッシュ（ファイルごと・まとめ）
  source.clj              原文の読み出しと印（comment・with-redefs・言語）
  names.clj               名前の解決と候補
  util.clj                小さな共通の関数
  cmd/callers.clj         callers
  cmd/path.clj            path
  cmd/inspect.clj         def・outline・at・uses・callees
  cmd/extra.clj           impls・kw・class
  cmd/data.clj            --edn で出すデータ（callers などの既存のサブコマンドの分）
  ext.clj                 protocol の実装・キーワード・Java のクラスをキャッシュの形に整える
  edn.clj                 --edn の出力
  api.clj                 REPL から関数で呼ぶ入口（query）
lein/clj_reach_watch.clj  nREPL の起動時に温める見張り
docs/agent-guide.md       AI エージェントに渡す案内文の例
test/                     試験
test-resources/example/   例題のプロジェクト
```

## 意見の窓口

意見は、このリポジトリの issue か、紹介記事（<記事のURL>）のコメントでお願いします。特に知りたいのは次の 4 点です。

1. 実際の開発で、こういう道具が要る場面はあるか（人間の開発者には要らなくても、AI に渡す道具としては意味があるか）
2. clojure-lsp や clj-kondo の直接利用で足りないか（clojure-lsp の `references` も試しました。精度は同じでしたが、作者の環境では毎回約 15 秒かかり、`.lsp/` を書き出すので使うのをやめました）
3. 測り方に穴はないか
4. 動的な参照をどう扱うべきか

「こういう場面では要らない」「この測り方は意味がない」といった否定的な意見も、同じくらい助かります。

## ライセンス

Copyright © 2026 eukaryote

Leiningen の既定と同じ **EPL-2.0 OR GPL-2.0-or-later WITH Classpath-exception-2.0** です。Eclipse Public License 2.0（EPL-2.0）で使えるほか、EPL-2.0 に書かれた条件を満たすときは、第 2 のライセンスとして GNU General Public License 第 2 版以降（GNU Classpath Exception つき）でも使えます。全文は [LICENSE](LICENSE) にあります。Eclipse Foundation が公開している EPL-2.0 の本文に、GPL を第 2 のライセンスとして認める Exhibit A の記載を書き入れたもので、`lein new` が作る LICENSE と同じ内容です。

> This program and the accompanying materials are made available under the
> terms of the Eclipse Public License 2.0 which is available at
> https://www.eclipse.org/legal/epl-2.0.
>
> This Source Code may also be made available under the following Secondary
> Licenses when the conditions for such availability set forth in the Eclipse
> Public License, v. 2.0 are satisfied: GNU General Public License as published by
> the Free Software Foundation, either version 2 of the License, or (at your
> option) any later version, with the GNU Classpath Exception which is available
> at https://www.gnu.org/software/classpath/license.html.
