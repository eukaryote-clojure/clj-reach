(ns shop.report
  "同名の var の例。shop.price/tax とは別の tax を定義して使う（callers shop.price/tax には出ない）。")

(defn tax
  "報告用の税額（税込みではなく税の部分だけ）を返す。"
  [amount rate]
  (* amount rate))

(defn summary
  "合計と税額の説明の文字列を返す。文字列の中の tax も var の参照ではない。"
  [amount]
  (str "tax: " (tax amount 0.1)))
