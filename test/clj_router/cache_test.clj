(ns clj-router.cache-test
  "キャッシュと warm の試験。例題を一時フォルダに写し、ファイルを書き換えて結果が追いつくかを見る。"
  (:require [babashka.fs :as fs]
            [clj-router.test-helper :as h]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest warm-test
  (let [dir (h/copy-example)]
    (testing "初回はソース 6 ファイルを解析し、変わったものが無くなるまでくり返す"
      (let [{:keys [out exit]} (h/run-in dir "warm")]
        (is (= 0 exit))
        (is (= ["warm: 解析し直したファイル 6 件" "warm: 解析し直したファイル 0 件"] (h/lines out)))))
    (testing "2 回目は解析し直さない"
      (is (= "warm: 解析し直したファイル 0 件\n" (:out (h/run-in dir "warm")))))))

(deftest edit-is-picked-up
  (let [dir (h/copy-example)
        cart (str (fs/path dir "src" "shop" "cart.clj"))]
    (is (= 6 (count (h/row-locs (:out (h/run-in dir "callers" "shop.price/tax"))))))
    (testing "ファイルを書き換えると、そのファイルだけ解析し直して結果に入る"
      (spit cart "\n(defn extra [x] (price/tax x 0.2))\n" :append true)
      (let [locs (h/row-locs (:out (h/run-in dir "callers" "shop.price/tax")))]
        (is (= 7 (count locs)))
        (is (some #{"src/shop/cart.clj:17"} locs)))
      (is (= ["warm: 解析し直したファイル 0 件"] (h/lines (:out (h/run-in dir "warm"))))))))

(deftest syntax-error-is-reported
  (let [dir (h/copy-example)]
    (spit (str (fs/path dir "src" "shop" "broken.clj")) "(ns shop.broken)\n\n(defn broken [x]\n  (inc x)\n")
    (testing "構文の誤りのあるファイルは「解析できない」と出し、ほかのファイルの結果は出す"
      (let [{:keys [out exit]} (h/run-in dir "callers" "shop.price/tax")]
        (is (= 0 exit))
        (is (str/includes? out "注意: 解析できないファイル src/shop/broken.clj（構文の誤り"))
        (is (= 6 (count (h/row-locs out))))))
    (testing "warm は失敗として終了コード 1 を返す（黙って古い結果を使わない）"
      (let [{:keys [out exit]} (h/run-in dir "warm")]
        (is (= 1 exit))
        (is (str/includes? out "warm: 失敗 解析できないファイル src/shop/broken.clj"))))))
