(ns clj-router.test-runner
  "bb test から呼ぶ試験の入口。全部の試験の名前空間を読み込んで走らせ、失敗があれば終了コード 1 で終わる。"
  (:require [clj-router.cache-test]
            [clj-router.callers-test]
            [clj-router.commands-test]
            [clojure.test :as t]))

(defn run-all
  "全部の試験を走らせる。"
  []
  (let [{:keys [fail error]} (t/run-tests 'clj-router.callers-test
                                          'clj-router.commands-test
                                          'clj-router.cache-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
