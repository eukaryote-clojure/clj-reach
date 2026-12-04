(ns clj-reach.cmd.route
  "callers・def に渡された名前を、種類で振り分けて足す節。エージェントが名前の種類を知らなくても 1 つのコマンドで引けるように。
     protocol・protocol のメソッド・defmulti → いつもの一覧の後ろに、実装・defmethod の節（impls と同じ）
     `:` で始まる名前                      → キーワードとして（kw と同じ）
     var でないクラス名らしい名前          → Java のクラスとして（class と同じ）
     見つからない名前                      → 別の種類として見つかる候補
   普通の var だけのときはこの名前空間を読み込まない（main が種類を見てから読む。既存の問い合わせを遅くしないため）。"
  (:require [clj-reach.analysis :as analysis]
            [clj-reach.cmd.extra :as extra]
            [clj-reach.util :as u]
            [clojure.string :as str]))

(def full
  "protocol の実装・キーワード・Java のクラスまで含めた解析の結果（ext のキャッシュも読む）。1 回の実行で 1 度だけ読む。"
  (memoize (fn [paths all?]
             (analysis/load-analysis (analysis/list-source-files paths) true (boolean all?) true))))

(defn impls-section
  "target の protocol・protocol のメソッド・defmulti について、実装・defmethod の節を出す。出したら真。"
  [paths all? target]
  (let [rs (remove #(= :other (:what %)) (extra/impls-data (full paths all?) target))]
    (run! extra/print-impls-1 rs)
    (boolean (seq rs))))

(defn keyword-data
  "キーワードとして引いた結果。名前空間の無い名前で候補も無いときは nil（見つからない扱い）。"
  [paths all? target]
  (let [d (extra/kw-data (full paths all?) target)]
    (when-not (and (:error d) (empty? (:candidates d))) d)))

(defn keyword-section
  "target をキーワードとして出す（kw と同じ）。見つからなければ nil。"
  [paths all? target]
  (when (keyword-data paths all? target)
    (extra/cmd-kw (full paths all?) target)))

(defn class-section
  "target を Java のクラスとして出す（class と同じ）。見つからなければ nil。"
  [paths all? target]
  (extra/cmd-class (full paths all?) target))

(def ^:private max-hints
  "別の種類の候補を種類ごとに出す最大数。"
  5)

(defn other-kinds
  "見つからない target について、別の種類として見つかる候補 {:keywords [...] :classes [...] :vars [...]}（無い種類は空）。
   名前の最後の部分（`/` と `.` の後ろ、先頭の `:` を除いたもの）が同じものを探す。"
  [paths all? target]
  (let [a (full paths all?)
        kw? (u/keyword-name? target)
        nm (-> (str target) (str/replace #"^:+" "") (str/split #"/") last)
        pick (fn [xs] (->> xs distinct sort (take max-hints) vec))]
    {:keywords (if kw? [] (pick (->> (:keywords a) (filter #(= nm (str (:name %)))) (map #(str ":" (:ns %) "/" (:name %))))))
     :classes (if kw? [] (pick (->> (:classes a) (map :class) (filter #(or (= nm %) (str/ends-with? (str %) (str "." nm)))))))
     :vars (if kw? (pick (->> (:defs a) (filter #(= nm (str (:name %)))) (map #(u/fq (:ns %) (:name %))))) [])}))

(defn other-kind-hints
  "見つからない target について、別の種類（キーワード・Java のクラス・var）として見つかる候補の行。"
  [paths all? target]
  (let [{:keys [keywords classes vars]} (other-kinds paths all? target)]
    (concat (map #(str "  キーワード " %) keywords)
            (map #(str "  Java のクラス " %) classes)
            (map #(str "  var " %) vars))))
