(ns clj-reach.route-test
  "callers・def が名前の種類（protocol・defmulti・キーワード・Java のクラス）を判定して振り分ける試験。
   エージェントが種類を知らなくても、callers に渡せば実装・defmethod・使用箇所まで出ることを確かめる。"
  (:require [clj-reach.test-helper :as h]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest callers-protocol-and-multimethod
  (testing "protocol は、参照の一覧の後ろに実装する型の節と、その締めの説明が付く"
    (let [{:keys [out exit]} (h/run-example "callers" "shop.payment/Payable")]
      (is (= 0 exit))
      (is (str/starts-with? out "== shop.payment/Payable  参照 4 行（src 4）"))
      (is (str/includes? out "== shop.payment/Payable  protocol（メソッド fee・label）  実装 5 か所\nsrc/shop/events.cljc:7  String [extend-protocol]"))
      (is (str/includes? out "-- protocol の実装は defrecord・deftype"))))
  (testing "protocol のメソッドは、呼び出しの後ろに実装の場所"
    (is (str/includes? (:out (h/run-example "callers" "fee")) "== shop.payment/fee  protocol shop.payment/Payable のメソッド  実装 5 か所")))
  (testing "defmulti は defmethod と dispatch 値の節"
    (is (str/includes? (:out (h/run-example "callers" "receipt")) "== shop.payment/receipt  multimethod  defmethod 3 か所")))
  (testing "普通の関数には節も締めの説明も足さない"
    (let [out (:out (h/run-example "callers" "shop.price/tax"))]
      (is (not (str/includes? out "protocol")))
      (is (not (str/includes? out "multimethod"))))))

(deftest callers-keyword-and-class
  (testing ": で始まる名前はキーワードとして引く（名前空間を省いて候補が 1 つならそれ）"
    (let [{:keys [out exit]} (h/run-example "callers" ":amount")]
      (is (= 0 exit))
      (is (str/starts-with? out "== :shop.payment/amount  6 行（src 5・test 1）うち定義 1 行（:amount を名前空間つきの :shop.payment/amount として引いた）"))
      (is (str/includes? out "-- 名前空間つきキーワード"))
      (is (not (str/includes? out "-- 以上は clj-kondo が見つけた静的な参照")))))
  (testing "名前空間を省いて候補が複数なら並べる"
    (is (str/includes? (:out (h/run-example "callers" "::paid")) ":shop.audit/paid（1 か所）, :shop.events/paid（2 か所）")))
  (testing "var でないクラス名は Java のクラスとして引く"
    (let [{:keys [out exit]} (h/run-example "callers" "LocalDate" "java.lang.String")]
      (is (= 0 exit))
      (is (str/includes? out "== LocalDate  1 行\nsrc/shop/events.cljc:18  shop.events/paid-at  LocalDate/now"))
      (is (str/includes? out "== java.lang.String  1 行"))))
  (testing "名前を混ぜて 1 回に並べてもよい"
    (let [out (:out (h/run-example "callers" "shop.price/tax" ":shop.events/paid" "LocalDate"))]
      (is (str/includes? out "== shop.price/tax  参照 6 行"))
      (is (str/includes? out "== :shop.events/paid  2 行"))
      (is (str/includes? out "== LocalDate  1 行")))))

(deftest not-found-shows-other-kinds
  (testing "var として見つからなければ、同じ名前のキーワードを別の種類の候補として出す"
    (let [{:keys [out exit]} (h/run-example "callers" "amount")]
      (is (= 1 exit))
      (is (str/includes? out "見つかりません: amount"))
      (is (str/includes? out "別の種類の候補（callers にそのまま渡せる）:\n  キーワード :shop.payment/amount"))))
  (testing "キーワードとして見つからなければ、同じ名前の var を出す"
    (is (str/includes? (:out (h/run-example "callers" ":shop.price/tax")) "  var shop.price/tax")))
  (testing "どの種類にも無ければ、これまでどおりの案内だけ"
    (is (not (str/includes? (:out (h/run-example "callers" "shop.price/taxx")) "別の種類の候補")))))

(deftest def-routes-too
  (testing "def も defmulti なら定義の後ろに defmethod の節"
    (let [out (:out (h/run-example "def" "shop.payment/receipt"))]
      (is (str/includes? out "(defmulti receipt"))
      (is (str/includes? out "== shop.payment/receipt  multimethod  defmethod 3 か所"))))
  (testing "def のキーワードは定義（s/def）を含む一覧"
    (is (str/includes? (:out (h/run-example "def" ":shop.payment/amount")) "定義（clojure.spec.alpha/def）"))))

(deftest routing-edn
  (testing "callers --edn の protocol は :impls つき"
    (let [m (edn/read-string (:out (h/run-example "callers" "shop.payment/Payable" "--edn")))]
      (is (= ["String" "string" "Card" "Cash" "Bank"] (map :type (-> m :results first :impls first :impls))))))
  (testing "キーワード・クラスは :kind つき"
    (let [m (edn/read-string (:out (h/run-example "callers" ":amount" "LocalDate" "--edn")))]
      (is (= [:keyword :class] (map :kind (:results m))))))
  (testing "見つからない名前は :other-kinds に別の種類の候補"
    (let [m (edn/read-string (:out (h/run-example "callers" "amount" "--edn")))]
      (is (= [":shop.payment/amount"] (-> m :not-found first :other-kinds :keywords))))))
