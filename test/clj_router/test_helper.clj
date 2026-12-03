(ns clj-router.test-helper
  "試験の下ごしらえ。clj-router を別のプロセスとして例題のフォルダで動かし、出力を受け取る。
   本物の入口（-main）を通すため、プロセスを分けている（-main は System/exit を呼ぶので同じプロセスでは呼べない）。"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def repo-root
  "リポジトリの根（bb test を走らせたフォルダ）。"
  (str (fs/absolutize ".")))

(def example-dir
  "例題のプロジェクト。"
  (str (fs/path repo-root "test-resources" "example")))

(def cache-dir
  "試験だけで使うキャッシュの置き場所。走らせるたびに空から始める（初回の解析も試すため）。"
  (delay (str (fs/create-temp-dir {:prefix "clj-router-test-cache"}))))

(defn run-in
  "dir で clj-router を args で動かし、{:out 標準出力 :err 標準エラー :exit 終了コード} を返す。
   改行は \\n にそろえる（Windows では \\r\\n で出るため）。"
  [dir & args]
  (let [res (apply p/shell {:dir dir :out :string :err :string :continue true
                            :extra-env {"CLJ_ROUTER_CACHE_DIR" @cache-dir}}
                   "bb" "-cp" (str (fs/path repo-root "src")) "-m" "clj-router.main" args)]
    {:out (str/replace (:out res) "\r\n" "\n")
     :err (str/replace (:err res) "\r\n" "\n")
     :exit (:exit res)}))

(defn run-example
  "例題のプロジェクトで clj-router を動かす。"
  [& args]
  (apply run-in example-dir args))

(defn copy-example
  "例題を一時フォルダに写し、そのパスを返す（ファイルを書き換える試験用）。"
  []
  (let [dir (fs/create-temp-dir {:prefix "clj-router-example"})]
    (fs/copy-tree example-dir dir)
    (str dir)))

(defn lines
  "文字列を行に分ける。"
  [s]
  (str/split-lines s))

(defn row-locs
  "callers の出力から、参照の行の「ファイル:行」だけを順に取り出す。"
  [out]
  (->> (lines out)
       (keep #(second (re-find #"^((?:src|test)/\S+:\d+)  " %)))
       vec))
