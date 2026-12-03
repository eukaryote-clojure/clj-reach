(ns shop.checkout
  "参照の鎖の例。checkout → cart/total → price/tax とたどれる。"
  (:require [shop.cart :as cart]
            [shop.report :as report]))

(defn checkout
  "カートの合計と報告を返す。"
  [items]
  {:total (cart/total items)
   :report (report/summary (cart/total items))})

(defn- unused-helper
  "どこからも呼ばれない関数（uses の「src から参照なし」の例）。"
  []
  :unused)
