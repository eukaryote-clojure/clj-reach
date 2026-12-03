(ns shop.cart
  (:require [shop.price :as price]
            [shop.price :refer [tax]]))

(defn total [items]
  (->> items (map #(price/tax (:price %) 0.1)) (reduce +)))

(defn total-with-fee [items fee]
  (let [f price/tax]
    (+ fee (f 100 0.1))))

(defn legacy [x] (tax x 0.08))

(comment
  (price/tax 100 0.1))
