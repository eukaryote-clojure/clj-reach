(ns clj-reach.edn-test
  "--edn（--format edn）の試験。どのサブコマンドも EDN として読み直せる地図を 1 つ出し、中身が文章の出力と合うことを確かめる。"
  (:require [clj-reach.test-helper :as h]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]))

(defn- run-edn
  "例題で clj-reach を --edn つきで動かし、[読み直した地図 終了コード] を返す。"
  [& args]
  (let [{:keys [out exit]} (apply h/run-example (concat args ["--edn"]))]
    [(edn/read-string out) exit]))

(deftest every-command-is-edn
  (testing "全サブコマンドが 1 つの地図を出し、:command にサブコマンドの名前が入る"
    (doseq [args [["callers" "shop.price/tax"] ["callers" "shop.price/tax" "--depth" "2"]
                  ["callees" "shop.checkout/checkout"] ["callees" "shop.checkout/checkout" "--depth" "2"]
                  ["uses" "shop.price"] ["path" "shop.checkout" "--to" "shop.price/tax"]
                  ["at" "src/shop/cart.clj:9"] ["def" "shop.price/tax"] ["outline" "shop.report"]
                  ["impls" "shop.payment/Payable"] ["kw" ":shop.payment/amount"] ["class" "LocalDate"] ["warm"]]]
      (let [[m exit] (apply run-edn args)]
        (is (map? m) (pr-str args))
        (is (= (first args) (:command m)) (pr-str args))
        (is (= 0 exit) (pr-str args))))))

(deftest callers-edn
  (let [[m] (run-edn "callers" "shop.price/tax")
        refs (-> m :results first :refs)]
    (is (= ["shop.price/tax"] (-> m :results first :vars)))
    (testing "行は文章と同じ 6 行。引数の数・印・原文が入る"
      (is (= ["src/shop/cart.clj:3" "src/shop/cart.clj:6" "src/shop/cart.clj:9" "src/shop/cart.clj:12"
              "src/shop/cart.clj:15" "test/shop/cart_test.clj:7"]
             (map #(str (:file %) ":" (:row %)) refs)))
      (is (= {:from "shop.cart/total" :from-var "shop.cart/total" :arities [2] :to ["shop.price/tax"]}
             (select-keys (second refs) [:from :from-var :arities :to])))
      (is (= ["(comment の中)" "[clj のみ]"] (:marks (nth refs 4))))
      (is (= "(with-redefs [price/tax (fn [a _] a)]" (:text (last refs))))))
  (testing "defmethod の行は :dispatch に dispatch 値"
    (let [[m] (run-edn "callers" "shop.payment/receipt")]
      (is (= [[":card"] [":cash"] [":default"] [] []] (map :dispatch (-> m :results first :refs)))))))

(deftest other-edn
  (testing "uses は定義ごとの数"
    (let [[m] (run-edn "uses" "shop.price" "shop.cart")]
      (is (some #(= {:var "shop.price/tax" :self 0 :group 4 :external 0 :test 1}
                    (select-keys % [:var :self :group :external :test]))
                (:results m)))))
  (testing "path は鎖を呼び出す順で"
    (let [[m] (run-edn "path" "shop.checkout" "--to" "shop.price/tax")]
      (is (= [["shop.checkout/checkout" "shop.cart/total" "shop.price/tax"]] (-> m :results first :paths)))
      (is (= :affected (-> m :results first :direction)))))
  (testing "impls は型とメソッド"
    (let [[m] (run-edn "impls" "shop.payment/Payable")]
      (is (= ["String" "string" "Card" "Cash" "Bank"] (map :type (-> m :results first :impls))))))
  (testing "def は原文と (ns ...)"
    (let [[m] (run-edn "def" "shop.price/tax")]
      (is (= "(ns shop.price)" (-> m :results first :ns-form)))
      (is (= 3 (-> m :results first :row))))))

(deftest not-found-and-errors-edn
  (testing "見つからない名前は :not-found に候補つきで入り、終了コード 1"
    (let [[m exit] (run-edn "callers" "shop.price/taxx")]
      (is (= 1 exit))
      (is (= [{:query "shop.price/taxx" :suggestions ["shop.price/tax" "shop.report/tax"]}] (:not-found m)))))
  (testing "前提の誤りは :error"
    (let [[m exit] (run-edn "callers")]
      (is (= 1 exit))
      (is (string? (:error m))))
    (is (= "path" (:command (first (run-edn "path" "shop.checkout"))))))
  (testing "--format edn も同じ"
    (is (map? (edn/read-string (:out (h/run-example "outline" "shop.price" "--format" "edn")))))))
