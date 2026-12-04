(ns clj-reach.source
  "ソースの原文を読む関数と、参照に付ける印（comment の中・with-redefs・片方の言語だけ）。
   印の範囲（spans-of）は解析のときに 1 回だけ調べ、キャッシュに入れる。"
  (:require [clj-reach.util :as u]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [rewrite-clj.node :as node]
            [rewrite-clj.parser :as parser]
            [rewrite-clj.zip :as z]))

;; ---- 原文の取り出し

(def source-lines
  "ファイルを UTF-8 で読み、行のベクタにする（同じファイルは 1 回だけ読む）。"
  (memoize (fn [filename]
             (vec (str/split-lines (slurp (io/file filename) :encoding "UTF-8"))))))

(def ^:private closing
  "開き括弧に対応する閉じ括弧。"
  {\( \) \[ \] \{ \}})

(defn- read-token
  "文字列 s の先頭の 1 つのフォームの原文（同じ行で閉じる括弧の組か、空白までの語）。読めなければ nil。"
  [s]
  (let [s (str/triml s)
        open (first s)]
    (if-let [close (closing open)]
      (loop [i 0, depth 0]
        (when (< i (count s))
          (let [c (nth s i)
                depth (cond (= c open) (inc depth) (= c close) (dec depth) :else depth)]
            (if (zero? depth) (subs s 0 (inc i)) (recur (inc i) depth)))))
      (not-empty (re-find #"^[^\s()\[\]{}]+" s)))))

(defn dispatch-text
  "defmethod の参照 u の dispatch 値を、原文のとおりに返す（::default を ::default のまま）。
   clj-kondo の :dispatch-val-str は ::default を別の名前空間で解決して出すことがあるため、
   名前の直後の原文を読む。読めなければ :dispatch-val-str（'x の形に戻したもの）。"
  [u]
  (or (try (let [line (get (source-lines (:filename u)) (dec (:row u)) "")
                 after (subs line (dec (:col u)))]
             (some-> (re-find #"^\S+\s+(.*)$" after) second read-token))
           (catch Exception _ nil))
      (u/dispatch-str u)))

(defn slice-form
  "row〜end-row（1 始まり）の行を原文のまま連結して返す。"
  [filename row end-row]
  (->> (source-lines filename) (drop (dec row)) (take (inc (- end-row row))) (str/join "\n")))

(defn- doc-from-source
  "フォームの原文から docstring を取る。kondo の doc は Windows で文字化けするため原文から読む。
   (defn name \"doc\" ...) / (ns name \"doc\" ...) の 3 番目が文字列ならそれを返す。"
  [form-text]
  (try
    (let [kids (->> (:children (parser/parse-string form-text))
                    (remove node/whitespace-or-comment?))
          third (nth kids 2 nil)]
      (when (and third (string? (try (node/sexpr third) (catch Exception _ nil))))
        (node/sexpr third)))
    (catch Exception _ nil)))

(defn- first-line
  "docstring の 1 行目だけ（前後の空白は除く）。"
  [s]
  (some-> s str/split-lines first str/trim not-empty))

(defn form-doc
  "定義や名前空間（:filename :row :end-row を持つ map）の docstring の 1 行目。無ければ nil。"
  [d]
  (some-> (slice-form (:filename d) (:row d) (:end-row d)) doc-from-source first-line))

;; ---- 参照の印（comment・with-redefs）

(defn- head-symbol
  "リスト zloc の先頭の記号（symbol）を返す。リストでない・先頭が記号でないときは nil。"
  [zloc]
  (when (z/list? zloc)
    (when-let [h (z/down zloc)]
      (let [s (try (z/sexpr h) (catch Exception _ nil))]
        (when (symbol? s) s)))))

(defn- argvec-str
  "引数ベクタ v の個数の説明。& があれば「最低 n 個を受け付ける（n は必須の数。可変）」。"
  [v]
  (let [fixed (count (take-while #(not= '& %) v))]
    (if (some #{'&} v) (str "最低 " fixed " 個を受け付ける（可変）") (str fixed " 個"))))

(defn- fn-shape
  "フォームが (fn ...) なら引数の個数の説明を返す。複数アリティは / でつなぐ。fn でなければ nil。"
  [form]
  (when (and (seq? form) (#{'fn 'fn* 'clojure.core/fn} (first form)))
    (let [body (if (symbol? (second form)) (nnext form) (next form))
          vecs (if (vector? (first body))
                 [(first body)]
                 (keep #(when (and (seq? %) (vector? (first %))) (first %)) body))]
      (when (seq vecs) (str/join " / " (map argvec-str vecs))))))

(def ^:private redef-text-chars
  "差し替え先を原文で示すときの最大文字数。"
  40)

(defn- redef-desc
  "with-redefs の差し替え先（値のフォームの zloc）の説明。fn なら引数の個数、constantly なら個数に依らない、
   それ以外は原文の先頭。"
  [vloc]
  (let [form (try (z/sexpr vloc) (catch Exception _ nil))
        txt (str/trim (first (str/split-lines (z/string vloc))))
        txt (if (> (count txt) redef-text-chars) (str (subs txt 0 redef-text-chars) "…") txt)]
    (cond
      (fn-shape form) (str "差し替え先 fn の引数 " (fn-shape form))
      (and (seq? form) (#{'constantly 'clojure.core/constantly} (first form))) "差し替え先 constantly＝引数の数に依らない"
      :else (str "差し替え先: " txt))))

(defn- redef-values
  "with-redefs の束縛ベクタ（zloc）から、[行 列 説明] を差し替える var ごとに返す。"
  [binding-vec]
  (loop [l (z/down binding-vec), acc []]
    (if-let [v (some-> l z/right)]
      (let [[r c] (z/position l)]
        (recur (z/right v) (conj acc [r c (redef-desc v)])))
      acc)))

(defn- top-comment-rows
  "トップレベルの (comment ...) フォームの [開始行 終了行] の一覧。"
  [zl]
  (loop [l zl, acc []]
    (if (nil? l)
      acc
      (recur (z/right l)
             (if (contains? #{'comment 'clojure.core/comment} (head-symbol l))
               (let [[[r1 _] [r2 _]] (z/position-span l)] (conj acc [r1 r2]))
               acc)))))

(defn- redef-binding-vecs
  "with-redefs の束縛ベクタ（最初のベクタ）の zloc の一覧。"
  [zl]
  (loop [l zl, acc []]
    (if (z/end? l)
      acc
      (recur (z/next l)
             (if-let [bv (when (contains? #{'with-redefs 'clojure.core/with-redefs} (head-symbol l))
                           (some-> l z/down z/right))]
               (conj acc bv)
               acc)))))

(defn parse-file
  "ファイルを読んで rewrite-clj の zipper にする。{:text 原文 :zl zipper}。読めなければ nil。
   解析のときに 1 回だけ読み、印の範囲（spans-of）と protocol を実装する型の名前の両方に使う。"
  [filename]
  (try (let [text (slurp (io/file filename) :encoding "UTF-8")]
         {:text text :zl (z/of-string text {:track-position? true})})
       (catch Exception _ nil)))

(defn spans-of
  "parse-file の結果から、印を付ける範囲を調べる。
   {:comments [[開始行 終了行]...] :redefs [[[開始行 開始列] [終了行 終了列]]...] :redef-vals [[行 列 説明]...]}
   読み込めなかったファイル（nil）は空を返す。"
  [{:keys [text zl]}]
  (try
    (let [redef-vecs (when (str/includes? text "with-redefs") (redef-binding-vecs zl))]
      {:comments (if (str/includes? text "(comment") (top-comment-rows zl) [])
       :redefs (mapv z/position-span redef-vecs)
       :redef-vals (vec (mapcat redef-values redef-vecs))})
    (catch Exception _ {:comments [] :redefs [] :redef-vals []})))

(defn- pos<=
  "[行 列] a が b より前か同じ位置か。"
  [[r1 c1] [r2 c2]]
  (or (< r1 r2) (and (= r1 r2) (<= c1 c2))))

(defn in-comment?
  "参照 u が (comment ...) の中か。spans は {ファイル名 {:comments :redefs}}（キャッシュから読んだもの）。"
  [spans u]
  ;; マクロが作る参照（clojure.core に多い）は位置を持たないことがある
  (boolean (when-let [row (:row u)]
             (some (fn [[r1 r2]] (<= r1 row r2)) (:comments (get spans (:filename u)))))))

(defn lang-mark
  "片方の言語だけで読まれる参照なら \"[cljs のみ]\" などを返す（.cljs・.clj のファイル、.cljc の #?(...) の中）。
   両方で読まれるときは nil。"
  [u]
  (let [f (str (:filename u))
        ls (:langs u)]
    (cond
      (str/ends-with? f ".cljs") "[cljs のみ]"
      (str/ends-with? f ".clj") "[clj のみ]"
      (and (str/ends-with? f ".cljc") (= 1 (count ls))) (str "[" (first ls) " のみ]"))))

(defn usage-marks
  "参照 u に付ける印の文字列のベクタ（\"(comment の中)\" \"(with-redefs)\" \"[cljs のみ]\"）。"
  [spans u]
  (let [{:keys [redefs redef-vals]} (get spans (:filename u))
        pos [(:row u) (:col u)]
        ;; 差し替え先の説明は、位置が一致するもの、なければ同じ行で 1 つだけのもの
        same-row (filter #(= (:row u) (first %)) redef-vals)
        desc (some-> (or (first (filter #(= (:col u) (second %)) same-row))
                         (when (= 1 (count same-row)) (first same-row)))
                     (nth 2))]
    (cond-> []
      (in-comment? spans u) (conj "(comment の中)")
      (some (fn [[from to]] (and (pos<= from pos) (pos<= pos to))) redefs)
      (conj (if desc (str "(with-redefs: " desc ")") "(with-redefs)"))
      (lang-mark u) (conj (lang-mark u)))))
