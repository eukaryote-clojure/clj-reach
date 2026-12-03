(ns shop.format
  "片方の言語だけで読まれる参照の例（.cljc の #?(...) の中）。"
  (:require [shop.report :as report]))

(defn label
  "税額の表示用の文字列を返す。cljs のときだけ税額を添える。"
  [amount]
  #?(:clj (str amount)
     :cljs (str amount " (tax " (report/tax amount 0.1) ")")))
