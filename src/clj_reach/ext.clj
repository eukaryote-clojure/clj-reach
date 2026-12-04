(ns clj-reach.ext
  "clj-kondo の analysis のうち、var の参照の外にあるもの（protocol の実装・名前空間つきキーワード・Java のクラスの使用）を
   キャッシュ用の形に整える。impls・kw・class のサブコマンドだけが読む（callers などの速さに響かないよう、別のキャッシュに置く）。"
  (:require [clj-reach.util :as u]
            [clojure.string :as str]
            [rewrite-clj.zip :as z]))

(defn- lang-of-defined-by
  "protocol の実装の :defined-by（clojure.core/defrecord・cljs.core/extend-protocol など）から言語を返す。"
  [defined-by]
  (if (str/starts-with? (str defined-by) "cljs.") "cljs" "clj"))

(defn- merge-langs
  "同じ位置の項目（.cljc では clj と cljs で 2 回出る）を 1 つにまとめ、:langs に出た言語を並べる。
   lang-fn は項目から言語の文字列を返す関数。"
  [items key-fn lang-fn]
  (->> items
       (group-by key-fn)
       vals
       (map (fn [g] (assoc (first g) :langs (vec (sort (distinct (keep lang-fn g)))))))
       (sort-by (juxt :row :col))))

(defn- shape-impls
  "protocol の実装（:protocol-impls）。.cljc の clj・cljs は 1 つにまとめ、:langs に残す。
   実装する型の名前はここでは分からないので、add-impl-types が原文から足す。"
  [impls]
  (->> (merge-langs impls (juxt :row :col :method-name) #(lang-of-defined-by (:defined-by %)))
       (mapv (fn [x] (-> (select-keys x [:row :col :protocol-ns :protocol-name :method-name :langs])
                         (assoc :kind (u/kind-str x)))))))

(defn- shape-keywords
  "名前空間つきのキーワード（:foo/bar と ::bar）だけを残す。名前空間の無いキーワードはどのファイルにも大量にあり
   （clj-kondo の題材で約 2 万 6 千のうち名前空間つきは約 240）、キャッシュを重くするので持たない。"
  [kws]
  (->> (filter :ns kws)
       (#(merge-langs % (juxt :row :col) (comp not-empty str :lang)))
       (mapv #(select-keys % [:row :col :ns :name :from :from-var :reg :auto-resolved :keys-destructuring :langs]))))

(defn- shape-classes
  "Java のクラスの使用。位置の無いもの（defrecord が自動で作る import など）は除く。"
  [cs]
  (->> (filter :row cs)
       (#(merge-langs % (juxt :row :col :class) (comp not-empty str :lang)))
       (mapv #(select-keys % [:row :col :class :method-name :call :import :langs]))))

(defn shape-ext
  "kondo の解析結果 a から、1 つのファイル（mine? が真になる項目）の ext の分を取り出す。"
  [a mine? _fname]
  {:impls (shape-impls (filter mine? (:protocol-impls a)))
   :keywords (shape-keywords (filter mine? (:keywords a)))
   :classes (shape-classes (filter mine? (:java-class-usages a)))})

;; ---- 実装する型の名前（原文から）

(def ^:private type-heads
  "実装する型を 2 番目に書くフォーム。"
  #{"defrecord" "deftype" "extend-type" "specify" "specify!"})

(defn- head-name
  "リストの先頭の記号の名前（名前空間を除く）。リストでない・記号でないときは nil。"
  [zloc]
  (when (z/list? zloc)
    (let [s (some-> zloc z/down z/sexpr)]
      (when (symbol? s) (name s)))))

(defn- reader-cond-branch
  "#?(:clj String :cljs string) のような読み込みの条件の原文から、lang の枝の原文を返す。読めなければ原文のまま。"
  [text lang]
  (or (when-let [[_ inner] (re-matches #"(?s)#\?@?\((.*)\)" text)]
        (try (let [m (apply hash-map (read-string (str "[" inner "]")))]
               (some-> (or (get m (keyword lang)) (get m :default)) str))
             (catch Exception _ nil)))
      text))

(defn- extend-protocol-type
  "extend-protocol の中で、メソッドの位置 mloc より前にある、いちばん近い型の名前（リストでない子）。"
  [form mloc lang]
  (let [target (z/position mloc)]
    (loop [l (some-> form z/down z/right z/right), last-type nil]
      (if (or (nil? l) (= target (z/position l)))
        (some-> last-type (reader-cond-branch lang))
        (recur (z/right l) (if (z/list? l) last-type (z/string l)))))))

(defn- strip-meta
  "^{...} や ^:private の付いた名前なら、メタデータを除いた名前の位置を返す。"
  [zloc]
  (if (= :meta (some-> zloc z/tag)) (recur (some-> zloc z/down z/rightmost)) zloc))

(defn- last-starting-at-or-before
  "兄弟の zloc の並び locs のうち、pos（[行 列]）より前か同じ位置で始まる最後のもの。
   兄弟は位置の順に並んでいるので、pos を含むフォームがあればそれになる（範囲の終わりは計算しない）。"
  [locs pos]
  (last (take-while #(<= (compare (z/position %) pos) 0) locs)))

(defn- locate
  "tops（トップレベルのフォームの zloc の並び）から、pos で始まるフォームを探す。
   トップレベルから pos を含む子へ降りていくので、ファイル全体をなめずに済む
   （rewrite-clj の find-last-by-pos は全体をなめるので大きいファイルでは 1 回 0.2 秒以上、
   各フォームの範囲の終わり（position-span）を毎回求めても 1 か所 5 ミリ秒ほどかかった）。"
  [tops pos]
  (loop [l (last-starting-at-or-before tops pos)]
    (cond
      (nil? l) nil
      (= pos (z/position l)) l
      :else (recur (some-> (z/down l) (->> (iterate z/right) (take-while some?)) (last-starting-at-or-before pos))))))

(defn- top-forms
  "ファイルの zipper zl のトップレベルのフォームの並び。"
  [zl]
  (->> zl (iterate z/right) (take-while some?) vec))

(defn- impl-type
  "tops（トップレベルのフォーム）の [row col] にあるメソッドの実装について、実装する型の名前を返す。
   defrecord・deftype・extend-type は 2 番目の名前、extend-protocol は直前の型、reify・proxy はその名前を括弧で。"
  [tops row col lang]
  (when-let [mloc (locate tops [row col])]
    (loop [l (z/up mloc)]
      (when l
        (let [h (head-name l)]
          (cond
            (type-heads h) (some-> l z/down z/right strip-meta z/string (reader-cond-branch lang))
            (= "extend-protocol" h) (extend-protocol-type l mloc lang)
            (#{"reify" "proxy"} h) (str "(" h ")")
            :else (recur (z/up l))))))))

(defn add-impl-types
  "ext の :impls の各項目に、実装する型の名前 :type を原文から足す。.cljc で言語ごとに型が違うとき
   （#?(:clj String :cljs string)）は言語ごとの項目に分ける。読めないときは :type を付けない。
   parsed は clj-reach.source/parse-file の結果（印の範囲を調べるときに読んだものを使い回す）。"
  [ext parsed]
  (if (empty? (:impls ext))
    ext
    (let [tops (some-> parsed :zl top-forms)
          typed (fn [x lang] (if-let [t (when tops (try (impl-type tops (:row x) (:col x) lang) (catch Exception _ nil)))]
                               (assoc x :type t)
                               x))]
      (assoc ext :impls
             (vec (mapcat (fn [x]
                            (let [per-lang (mapv #(assoc (typed x %) :langs [%]) (:langs x))]
                              (if (apply = (map :type per-lang)) [(assoc (first per-lang) :langs (:langs x))] per-lang)))
                          (:impls ext)))))))
