(ns shop.events
  "片方の言語だけの protocol の実装・キーワードの登録・Java のクラスの例（.cljc）。"
  (:require [shop.payment :as payment]))

(extend-protocol payment/Payable
  #?(:clj String :cljs string)
  (fee [_ _] 0)
  (label [s] s))

(def handlers
  "イベントの名前（名前空間つきキーワード）から処理への表。"
  {::paid (fn [db amount] (assoc db :shop.payment/amount amount))
   ::refunded (fn [db _] (dissoc db :shop.payment/amount))})

(defn paid-at
  "支払った日付の文字列。clj だけ Java の日付を使う。"
  []
  #?(:clj (str (java.time.LocalDate/now))
     :cljs (str (js/Date.))))
