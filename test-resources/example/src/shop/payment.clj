(ns shop.payment
  "protocol・multimethod・名前空間つきキーワードの例（impls と kw の試験に使う）。"
  (:require [clojure.spec.alpha :as s]))

(defprotocol Payable
  "支払いの手段。"
  (fee [this amount] "手数料を返す。")
  (label [this] "表示名を返す。"))

(defrecord Card [brand]
  Payable
  (fee [_ amount] (* amount 0.03))
  (label [_] (str "card " brand)))

(deftype Cash []
  Payable
  (fee [_ _] 0)
  (label [_] "cash"))

(defrecord Bank [bank-name])

(extend-protocol Payable
  Bank
  (fee [_ _] 100)
  (label [b] (:bank-name b)))

(defmulti receipt
  "支払い手段ごとの領収書の文面。:method で振り分ける。"
  :method)

(defmethod receipt :card [{:keys [amount]}]
  (str "card " amount))

(defmethod receipt :cash [m]
  (str "cash " (::amount m)))

(defmethod receipt :default [_]
  "unknown")

(s/def ::amount pos?)

(defn pay
  "支払う。手数料を足した額と領収書を返す。"
  [method payable amount]
  {::amount (+ amount (fee payable amount))
   :receipt (receipt {:method method :amount amount})})
