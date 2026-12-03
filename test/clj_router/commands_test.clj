(ns clj-router.commands-test
  "callers 以外のサブコマンド（callees・uses・path・at・def・outline）と、使い方の表示の試験。"
  (:require [clj-router.test-helper :as h]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest callees-test
  (let [{:keys [out exit]} (h/run-example "callees" "shop.checkout/checkout")]
    (is (= 0 exit))
    (is (= [";; shop.checkout/checkout  (src/shop/checkout.clj:6-10)"
            "  shop.cart/total  (2 回、初出 9 行)"
            "  shop.report/summary  (1 回、初出 10 行)"]
           (h/lines out))))
  (testing "--depth で段ごとに。同名の tax も別の var として出る"
    (let [{:keys [out]} (h/run-example "callees" "shop.checkout/checkout" "--depth" "3")]
      (is (str/includes? out "2 段目（2）\n  shop.price/tax [defn]  <- shop.cart/total\n  shop.report/tax [defn]  <- shop.report/summary")))))

(deftest uses-test
  (let [{:keys [out exit]} (h/run-example "uses" "shop.price" "shop.cart")]
    (is (= 0 exit))
    (testing "comment の中は数えない（tax の src の参照は 5 行のうち 4 行）"
      (is (str/includes? out "  tax [defn]  自 0  組 4  外 0  test 1 (test/shop/cart_test.clj:7)")))
    (is (str/includes? out "  total [defn]  自 0  組 0  外 2 (shop.checkout)  test 1 (test/shop/cart_test.clj:8)")))
  (testing "どこからも参照されない defn- を見つける"
    (let [{:keys [out]} (h/run-example "uses" "shop.checkout")]
      (is (str/includes? out "  unused-helper [defn-]  自 0  組 0  外 0  test 0  ← src から参照なし")))))

(deftest path-test
  (let [{:keys [out exit]} (h/run-example "path" "shop.checkout" "shop.report/summary" "--to" "shop.price/tax")]
    (is (= 0 exit))
    (testing "届く組は最短の鎖を両方の向きで"
      (is (str/includes? out "== shop.checkout（名前空間のどれかの関数） は shop.price/tax の変更の影響を受ける"))
      (is (str/includes? out "1. 変更が伝わる順: shop.price/tax → shop.cart/total → shop.checkout/checkout")))
    (testing "同名の shop.report/tax を通る道は鎖に数えない"
      (is (str/includes? out "== shop.report/summary は shop.price/tax の変更の影響を受ける静的な鎖は見つからない（どちら向きにも鎖が無い。"))))
  (testing "向きを逆に書いても判定して、逆向きの鎖だと書く"
    (let [{:keys [out]} (h/run-example "path" "shop.price/tax" "--to" "shop.checkout/checkout")]
      (is (str/includes? out "逆向きの鎖だけがある: shop.checkout/checkout が shop.price/tax を参照する")))))

(deftest at-test
  (let [{:keys [out exit]} (h/run-example "at" "src/shop/cart.clj:9" "src/shop/cart.clj:4")]
    (is (= 0 exit))
    (is (= ["src/shop/cart.clj:9  shop.cart/total-with-fee [defn] (8-10)  近くの参照: 9 shop.price/tax"
            "src/shop/cart.clj:4  (どの定義の中でもない)  近くの参照: 3 shop.price/tax, 6 shop.price/tax"]
           (h/lines out)))))

(deftest def-test
  (testing "ns/name なら 1 つだけ、(ns ...) を添えて"
    (let [{:keys [out exit]} (h/run-example "def" "shop.price/tax")]
      (is (= 0 exit))
      (is (str/starts-with? out ";; ns: src/shop/price.clj:1-1\n(ns shop.price)\n\n;; src/shop/price.clj:3-6\n(defn tax"))
      (is (not (str/includes? out "report.clj")))))
  (testing "name だけなら同名の定義を全部"
    (let [{:keys [out]} (h/run-example "def" "tax")]
      (is (str/includes? out ";; src/shop/price.clj:3-6"))
      (is (str/includes? out ";; src/shop/report.clj:4-7")))))

(deftest outline-test
  (let [{:keys [out exit]} (h/run-example "outline" "shop.report")]
    (is (= 0 exit))
    (is (= ["shop.report  (src/shop/report.clj)  -- 同名の var の例。shop.price/tax とは別の tax を定義して使う（callers shop.price/tax には出ない）。"
            "  tax [amount rate]  [defn]  -- 報告用の税額（税込みではなく税の部分だけ）を返す。"
            "  summary [amount]  [defn]  -- 合計と税額の説明の文字列を返す。文字列の中の tax も var の参照ではない。"]
           (h/lines out))))
  (testing "ファイル名でも引ける"
    (is (str/starts-with? (:out (h/run-example "outline" "src/shop/report.clj")) "shop.report  (src/shop/report.clj)"))))

(deftest usage-and-errors
  (testing "引数なしは使い方を出して 0、知らないサブコマンドは 1"
    (let [{:keys [out exit]} (h/run-example)]
      (is (= 0 exit))
      (is (str/starts-with? out "使い方: clj-router <サブコマンド>")))
    (is (= 1 (:exit (h/run-example "bogus")))))
  (testing "名前の要るサブコマンドで名前が無いときは 1"
    (is (= 1 (:exit (h/run-example "callers")))))
  (testing "path で --to が無いときは 1"
    (is (str/includes? (:out (h/run-example "path" "shop.checkout")) "--to で指定してください")))
  (testing "存在しない --path は 1"
    (let [{:keys [out exit]} (h/run-example "callers" "shop.price/tax" "--path" "no-such-dir")]
      (is (= 1 exit))
      (is (str/includes? out "パスが存在しません: no-such-dir")))))
