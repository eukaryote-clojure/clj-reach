(ns clj-reach.extra-test
  "impls・kw・class の試験と、defmulti の callers に defmethod がどう出るかの試験。
   例題の shop.payment（protocol・defrecord・deftype・extend-protocol・defmulti・s/def）と
   shop.events（.cljc の extend-protocol・名前空間つきキーワード・Java のクラス）を使う。"
  (:require [clj-reach.test-helper :as h]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest impls-protocol
  (let [{:keys [out exit]} (h/run-example "impls" "shop.payment/Payable")]
    (is (= 0 exit))
    (testing "型ごとに 1 行。defrecord・deftype・extend-protocol と、.cljc の言語ごとの型"
      (is (= ["== shop.payment/Payable  protocol（メソッド fee・label）  実装 5 か所"
              "src/shop/events.cljc:7  String [extend-protocol]  fee・label  [clj のみ]"
              "src/shop/events.cljc:7  string [extend-protocol]  fee・label  [cljs のみ]"
              "src/shop/payment.clj:12  Card [defrecord]  fee・label  [clj のみ]"
              "src/shop/payment.clj:17  Cash [deftype]  fee・label  [clj のみ]"
              "src/shop/payment.clj:24  Bank [extend-protocol]  fee・label  [clj のみ]"]
             (take 6 (h/lines out)))))
    (is (str/includes? out "-- protocol の実装は defrecord・deftype・extend-type・extend-protocol・reify の中のメソッド"))))

(deftest impls-method-and-multi
  (testing "protocol のメソッドは、実装している場所を原文つきで"
    (let [{:keys [out]} (h/run-example "impls" "shop.payment/fee")]
      (is (str/starts-with? out "== shop.payment/fee  protocol shop.payment/Payable のメソッド  実装 5 か所"))
      (is (str/includes? out "src/shop/payment.clj:12  Card [defrecord]  [clj のみ]  | (fee [_ amount] (* amount 0.03))"))))
  (testing "defmulti は defmethod と dispatch 値"
    (let [{:keys [out]} (h/run-example "impls" "shop.payment/receipt")]
      (is (= ["== shop.payment/receipt  multimethod  defmethod 3 か所（呼び出し元は callers）"
              "src/shop/payment.clj:31  :card  [clj のみ]  | (defmethod receipt :card [{:keys [amount]}]"
              "src/shop/payment.clj:34  :cash  [clj のみ]  | (defmethod receipt :cash [m]"
              "src/shop/payment.clj:37  :default  [clj のみ]  | (defmethod receipt :default [_]"]
             (take 4 (h/lines out))))))
  (testing "どちらでもない var はそう書き、callers を案内する"
    (is (str/includes? (:out (h/run-example "impls" "shop.price/tax"))
                       "== shop.price/tax  [defn] は protocol・protocol のメソッド・defmulti ではない")))
  (testing "見つからない名前は終了コード 1"
    (is (= 1 (:exit (h/run-example "impls" "shop.payment/Nope"))))))

(deftest callers-of-defmulti
  (let [{:keys [out]} (h/run-example "callers" "shop.payment/receipt")]
    (testing "defmethod の行は「値渡し」ではなく dispatch 値つきで"
      (is (str/includes? out "src/shop/payment.clj:31  shop.payment (トップレベル)  defmethod :card  [clj のみ]  | (defmethod receipt :card"))
      (is (not-any? #(str/includes? % "値渡し") (filter #(str/starts-with? % "src/") (h/lines out)))))
    (testing "呼び出しの行はこれまでどおり"
      (is (str/includes? out "src/shop/payment.clj:46  shop.payment/pay  1 個で呼ぶ  [clj のみ]")))))

(deftest kw-test
  (let [{:keys [out exit]} (h/run-example "kw" ":shop.payment/amount")]
    (is (= 0 exit))
    (testing "::amount・::payment/amount・:shop.payment/amount を同じキーワードとして拾い、s/def は定義と書く"
      (is (str/starts-with? out "== :shop.payment/amount  6 行（src 5・test 1）うち定義 1 行"))
      (is (str/includes? out "src/shop/payment.clj:40  shop.payment (トップレベル)  定義（clojure.spec.alpha/def）  [clj のみ]  | (s/def ::amount pos?)"))
      (is (str/includes? out "test/shop/payment_test.clj:7  shop.payment-test/pay-test  使用  [clj のみ]"))
      (is (str/includes? out "src/shop/events.cljc:12  shop.events/handlers  使用  | {::paid"))))
  (testing "コロンなしでも、:ns/* で名前空間の全部も"
    (is (str/starts-with? (:out (h/run-example "kw" "shop.events/paid")) "== :shop.events/paid  2 行（src 1・test 1）"))
    (is (str/includes? (:out (h/run-example "kw" ":shop.events/*")) "使用  :shop.events/refunded")))
  (testing "名前空間の無い名前は、同じ名前の名前空間つきキーワードが 1 つならそれとして引く"
    (is (str/includes? (:out (h/run-example "kw" ":amount")) "（:amount を名前空間つきの :shop.payment/amount として引いた）")))
  (testing "候補が複数なら並べる"
    (is (str/includes? (:out (h/run-example "kw" ":paid"))
                       "名前空間つきの候補が 2 個ある（どれかを :名前空間/名前 で指定する）: :shop.audit/paid（1 か所）, :shop.events/paid（2 か所）")))
  (testing "候補も無ければ扱わないと書く"
    (is (str/includes? (:out (h/run-example "kw" ":nothing")) "名前空間の無いキーワードは扱わない"))))

(deftest class-test
  (let [{:keys [out exit]} (h/run-example "class" "LocalDate" "java.lang.String")]
    (is (= 0 exit))
    (is (str/includes? out "== LocalDate  1 行\nsrc/shop/events.cljc:18  shop.events/paid-at  LocalDate/now  [clj のみ]"))
    (is (str/includes? out "== java.lang.String  1 行\nsrc/shop/events.cljc:6  (トップレベル)  参照  [clj のみ]"))))
