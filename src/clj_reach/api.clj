(ns clj-reach.api
  "REPL やほかのプログラムから clj-reach を関数として呼ぶ入口。

   (require '[clj-reach.api :as reach])
   (reach/query \"callers\" \"shop.price/tax\")          ; => {:command \"callers\" :results [...]}
   (reach/query \"impls\" \"shop.payment/Payable\" \"--path\" \"src\")

   コマンドの `clj-reach <引数> --edn` と同じ地図を返す（README の「--edn の形」）。作業フォルダ（user.dir）の
   src と test が対象で、キャッシュもコマンドと共有する。別のプロセスを起こさないので、bb の REPL からなら 1 回 0.1 秒前後。"
  (:require [clj-reach.main :as main]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn query
  "clj-reach を引数 args（サブコマンドと名前、--path などの文字列）で動かし、結果の地図を返す。
   見つからない名前は :not-found、前提の誤りは :error に入る（例外は投げない）。"
  [& args]
  (let [out (with-out-str (main/run (concat args ["--edn"])))]
    (edn/read-string (last (str/split-lines out)))))

(comment
  ;; 例題のフォルダで bb の REPL を起動したとき
  (query "callers" "shop.price/tax")
  (->> (query "callers" "shop.price/tax") :results first :refs (map (juxt :file :row :arities)))
  (query "kw" ":shop.payment/amount"))
