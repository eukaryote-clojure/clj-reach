(ns clj-reach.util
  "いくつもの名前空間で使う小さな関数。表示用のパスの整形や、var の名前の組み立てなど。"
  (:require [clojure.string :as str]))

(def core-nss
  "callees などで既定では省く名前空間（JSON から読むので文字列）。"
  #{"clojure.core" "cljs.core"})

(defn norm-path
  "表示用にパス区切りを / にそろえる。"
  [s]
  (str/replace (str s) "\\" "/"))

(defn distinct-by
  "key-fn が同じ要素を 1 つにまとめる（.cljc の言語別の重複を除くため）。"
  [key-fn coll]
  (->> coll
       (reduce (fn [m x] (if (contains? m (key-fn x)) m (assoc m (key-fn x) x))) (array-map))
       vals))

(defn core-usage?
  "参照 u の行き先が clojure.core か cljs.core か。"
  [u]
  (contains? core-nss (:to u)))

(defn fq
  "名前空間と名前から ns/name の文字列を作る。"
  [ns-sym name-sym]
  (str ns-sym "/" name-sym))

(defn top-dir
  "表示用のパスの最初のフォルダ名（src / test など）。"
  [filename]
  (first (str/split (norm-path filename) #"/")))

(defn kind-str
  "定義の種類を :defined-by から出す。clojure.core/defn → defn、clojure.test/deftest → deftest。"
  [d]
  (some-> (:defined-by d) str (str/split #"/") last))

(defn dispatch-str
  "defmethod の参照 u の dispatch 値の原文。clj-kondo は 'a/b を (quote a/b) と書くので、元の ' の形に戻す。"
  [u]
  (when-let [s (:dispatch-val-str u)]
    (if-let [[_ quoted] (re-matches #"(?s)\(quote (.+)\)" s)]
      (str "'" quoted)
      s)))

(defn loc-str
  "参照 u の位置を ファイル:行 の文字列にする。"
  [u]
  (str (norm-path (:filename u)) ":" (:row u)))
