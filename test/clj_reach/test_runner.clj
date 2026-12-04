(ns clj-reach.test-runner
  "bb test から呼ぶ試験の入口。全部の試験の名前空間を読み込んで走らせ、失敗があれば終了コード 1 で終わる。"
  (:require [clj-reach.cache-test]
            [clj-reach.callers-test]
            [clj-reach.commands-test]
            [clj-reach.edn-test]
            [clj-reach.extra-test]
            [clj-reach.route-test]
            [clojure.test :as t]))

(defn run-all
  "全部の試験を走らせる。"
  []
  (let [{:keys [fail error]} (t/run-tests 'clj-reach.callers-test
                                          'clj-reach.commands-test
                                          'clj-reach.extra-test
                                          'clj-reach.route-test
                                          'clj-reach.edn-test
                                          'clj-reach.cache-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
