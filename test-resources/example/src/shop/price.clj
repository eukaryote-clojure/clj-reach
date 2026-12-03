(ns shop.price)

(defn tax
  "税込み価格を返す。"
  [amount rate]
  (* amount (+ 1 rate)))
