(ns shop.cart-test
  (:require [clojure.test :refer [deftest is]]
            [shop.cart :as cart]
            [shop.price :as price]))

(deftest total-test
  (with-redefs [price/tax (fn [a _] a)]
    (is (= 100 (cart/total [{:price 100}])))))
