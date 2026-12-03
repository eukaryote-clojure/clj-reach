(ns clj-router.callers-test
  "callers の試験。別名・:refer・let 束縛・with-redefs・comment の中・同名の var を取り違えないことを確かめる。"
  (:require [clj-router.test-helper :as h]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private expected-tax-rows
  "callers shop.price/tax の見出しと参照の行（README と紹介記事に載せている出力と同じ）。"
  ["== shop.price/tax  参照 6 行（src 5・test 1）"
   "src/shop/cart.clj:3  shop.cart (トップレベル)  値渡し  [clj のみ]  | [shop.price :refer [tax]]))"
   "src/shop/cart.clj:6  shop.cart/total  2 個で呼ぶ  [clj のみ]  | (->> items (map #(price/tax (:price %) 0.1)) (reduce +)))"
   "src/shop/cart.clj:9  shop.cart/total-with-fee  値渡し  [clj のみ]  | (let [f price/tax]"
   "src/shop/cart.clj:12  shop.cart/legacy  2 個で呼ぶ  [clj のみ]  | (defn legacy [x] (tax x 0.08))"
   "src/shop/cart.clj:15  shop.cart  2 個で呼ぶ  (comment の中) [clj のみ]  | (price/tax 100 0.1))"
   "test/shop/cart_test.clj:7  shop.cart-test/total-test  値渡し  (with-redefs: 差し替え先 fn の引数 2 個) [clj のみ]  | (with-redefs [price/tax (fn [a _] a)]"])

(deftest callers-shop-price-tax
  (let [{:keys [out exit]} (h/run-example "callers" "shop.price/tax")
        ls (h/lines out)]
    (is (= 0 exit))
    (testing "見出しと参照の行が、記事と README の出力例と一字一句同じ"
      (is (= expected-tax-rows (take 7 ls))))
    (testing "別名（price/tax）と :refer（tax）の両方を拾う"
      (is (some #(str/starts-with? % "src/shop/cart.clj:6  shop.cart/total  2 個で呼ぶ") ls))
      (is (some #(str/starts-with? % "src/shop/cart.clj:12  shop.cart/legacy  2 個で呼ぶ") ls)))
    (testing "let で束縛した別名を呼ぶ行（(f 100 0.1) の 10 行目）は var の参照ではないので出ない"
      (is (not (some #(str/starts-with? % "src/shop/cart.clj:10") ls))))
    (testing "同名の別の var（shop.report/tax）の参照は混ざらない"
      (is (not (some #(str/includes? % "report.clj") (h/row-locs out))))
      (is (not (some #(str/includes? % "format.cljc") (h/row-locs out)))))
    (testing "comment の中は「JVM で実行されない行」に集計される"
      (is (str/includes? out "JVM（clj・lein test）で実行されない 1 行＝直し忘れても lein test では気づけない: src/shop/cart.clj:15 (comment の中) [clj のみ]")))
    (testing "締めの説明と、出た印の凡例"
      (is (str/includes? out "let で束縛した別名を後で使う行は var の参照ではないので一覧に出ない"))
      (is (str/includes? out "凡例:"))
      (is (str/includes? out "(with-redefs)＝呼び出しではなく差し替え")))))

(deftest callers-same-name-other-ns
  (let [{:keys [out exit]} (h/run-example "callers" "shop.report/tax")]
    (is (= 0 exit))
    (is (= ["src/shop/format.cljc:9" "src/shop/report.clj:12"] (h/row-locs out)))
    (testing ".cljc の #?(:cljs ...) の中は [cljs のみ]"
      (is (str/includes? out "src/shop/format.cljc:9  shop.format/label  2 個で呼ぶ  [cljs のみ]")))
    (testing "shop.price/tax の参照は混ざらない"
      (is (not (str/includes? out "cart.clj"))))))

(deftest callers-unqualified-name
  (testing "ns を付けない名前は同名の var を全部対象にし、各行に行き先を書く"
    (let [{:keys [out exit]} (h/run-example "callers" "tax")]
      (is (= 0 exit))
      (is (str/starts-with? out "== shop.price/tax, shop.report/tax  参照 8 行（src 7・test 1）"))
      (is (str/includes? out "src/shop/report.clj:12  shop.report/summary  2 個で呼ぶ  -> shop.report/tax"))
      (is (str/includes? out "src/shop/cart.clj:6  shop.cart/total  2 個で呼ぶ  -> shop.price/tax")))))

(deftest callers-several-names
  (testing "名前を並べると、名前ごとに見出しを出し、締めの説明は最後に 1 回だけ"
    (let [{:keys [out exit]} (h/run-example "callers" "shop.report/tax" "shop.cart/total")]
      (is (= 0 exit))
      (is (str/includes? out "== shop.report/tax  参照 2 行（src 2）"))
      (is (str/includes? out "== shop.cart/total  参照 3 行（src 2・test 1）"))
      (is (= 1 (count (re-seq #"-- 以上は clj-kondo が見つけた" out)))))))

(deftest callers-depth
  (let [{:keys [out exit]} (h/run-example "callers" "shop.price/tax" "--depth" "3")]
    (is (= 0 exit))
    (is (str/includes? out "1 段目（4）"))
    (is (str/includes? out "  shop.cart/total-with-fee  <- shop.price/tax  src/shop/cart.clj:9"))
    (is (str/includes? out "2 段目（1）\n  shop.checkout/checkout  <- shop.cart/total  src/shop/checkout.clj:9"))
    (is (str/includes? out "除いた参照: comment の中 1・トップレベル 1"))))

(deftest callers-not-found
  (testing "見つからないときは候補を出し、終了コード 1"
    (let [{:keys [out exit]} (h/run-example "callers" "shop.price/taxx")]
      (is (= 1 exit))
      (is (str/includes? out "見つかりません: shop.price/taxx"))
      (is (str/includes? out "もしかして:\n  shop.price/tax\n  shop.report/tax"))))
  (testing "名前が - で終わるときは、-> の引用符忘れの注意を標準エラーに出す"
    (let [{:keys [err exit]} (h/run-example "callers" "shop.price/str-")]
      (is (= 1 exit))
      (is (str/includes? err "`->` を含む名前は引用符で囲んでください")))))
