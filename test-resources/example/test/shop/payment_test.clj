(ns shop.payment-test
  (:require [clojure.test :refer [deftest is]]
            [shop.events :as events]
            [shop.payment :as payment]))

(deftest pay-test
  (is (= 103.0 (::payment/amount (payment/pay :card (payment/->Card "visa") 100))))
  (is (= "unknown" (payment/receipt {:method :bank})))
  (is (fn? (get events/handlers :shop.events/paid))))

(deftest audit-test
  (is (= :shop.audit/paid (keyword "shop.audit" "paid"))))
