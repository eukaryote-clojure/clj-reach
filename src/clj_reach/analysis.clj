(ns clj-reach.analysis
  "clj-kondo の analysis を走らせ、var の定義・参照・名前空間を集める。
   変わったファイルだけを解析し直し（clj-reach.cache）、多いときは clj-kondo を並列に走らせる。"
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clj-reach.cache :as cache]
            [clj-reach.source :as source]
            [clj-reach.util :as u]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private kondo-config
  "clj-kondo に渡す設定。出力は JSON（bb での読み込みが EDN の約 4 倍速い）。
   :skip-lint true は lint 警告の生成を省く設定で、解析結果（定義・参照）は変わらない。"
  (str "{:output {:format :json} :skip-lint true"
       " :analysis {:arglists true :protocol-impls true :keywords true :java-class-usages true}}"))

(def ^:private max-chunks
  "初回など多数のファイルを解析するとき、clj-kondo を並列に走らせる最大数。"
  6)

(def ^:private files-per-chunk
  "1 つの clj-kondo にまかせるファイル数の目安。"
  4)

(defn- syntax-errors
  "clj-kondo の findings から、構文の誤りを {ファイル名 最初の誤りの説明} にまとめる。"
  [findings]
  (->> findings
       (filter #(= "syntax" (:type %)))
       (reduce (fn [m x] (let [k (u/norm-path (:filename x))]
                           (if (contains? m k) m (assoc m k (str (:row x) " 行: " (:message x))))))
               {})))

(defn- run-kondo
  "files（パスの文字列）を clj-kondo で解析し、{:analysis 解析の結果 :syntax {ファイル名 最初の誤りの説明}} を返す。
   clj-kondo が動かない・出力が読めないときは nil。
   構文の誤り（閉じ括弧の不足など）のあるファイルも clj-kondo は途中まで解析して返すが、参照が欠けるので
   呼び出し側でそのファイルを「解析できなかった」として扱う。"
  [files]
  (let [res (try (apply p/shell {:out :string :err :string :continue true}
                        "clj-kondo" "--cache" "false" "--lint" (concat files ["--config" kondo-config]))
                 (catch Exception _ nil))
        parsed (try (json/parse-string (:out res) true) (catch Exception _ nil))]
    (when (:analysis parsed)
      {:analysis (:analysis parsed)
       :syntax (syntax-errors (:findings parsed))})))

(defn- shape-file
  "kondo の解析結果 a から、1 つのファイル（norm-path 済みの名前 fname）の分だけを取り出して整える。
   :filename は持たせない（読み込み時に今の表記を付ける）。"
  [a fname]
  (let [mine? #(= fname (u/norm-path (:filename %)))]
    {:defs (->> (:var-definitions a) (filter mine?) (u/distinct-by (juxt :ns :name :row))
                (mapv #(select-keys % [:ns :name :row :end-row :arglist-strs :private :defined-by :protocol-ns :protocol-name])))
     :nss (->> (:namespace-definitions a) (filter mine?) (u/distinct-by :name)
               (mapv #(select-keys % [:name :row :end-row])))
     ;; .cljc は clj と cljs で同じ参照が 2 回出る。1 つにまとめ、どちらの言語で出たかを :langs に残す
     ;; （片方の言語だけの参照は #?(:cljs ...) などの中にある）
     :usages (->> (:var-usages a) (filter mine?)
                  (group-by (juxt :row :col :to :name))
                  vals
                  (map (fn [g] (assoc (first g) :langs (vec (sort (distinct (keep :lang g)))))))
                  (sort-by (juxt :row :col))
                  ;; :defmethod と :dispatch-val-str は defmethod の行にだけ付く（ほかの参照の形は変わらない）
                  (mapv #(select-keys % [:row :col :to :name :from :from-var :arity :langs :defmethod :dispatch-val-str])))
     ;; ext の名前空間は解析し直すときだけ読む（問い合わせの起動を遅くしないため）
     :ext ((requiring-resolve 'clj-reach.ext/shape-ext) a mine? fname)}))

(defn- split-chunks
  "files を n 個の塊に分ける。大きいファイルから順に、いまいちばん軽い塊へ入れる。"
  [files n]
  (->> (sort-by #(- (.length ^java.io.File %)) files)
       (reduce (fn [cs f]
                 (let [i (first (apply min-key #(:size (second %)) (map-indexed vector cs)))]
                   (-> cs (update-in [i :size] + (.length ^java.io.File f) 5000) (update-in [i :files] conj f))))
               (vec (repeat n {:size 0 :files []})))
       (keep #(not-empty (:files %)))))

(defn- analyze-chunk
  "1 つの塊を clj-kondo にかけ、ファイルごとにキャッシュへ書く。
   items は [{:file File :stamp stamp}...]。{:failed [説明...] :fatal 真偽} を返す。
   (comment ...) と with-redefs の範囲（印に使う）もここで調べて use のキャッシュに入れる
   （callers のたびにファイルを読み直さないため）。"
  [items]
  (if-let [{a :analysis syntax :syntax} (run-kondo (map #(.getPath ^java.io.File (:file %)) items))]
    (do
      (doseq [{:keys [file stamp]} items
              :let [path (.getPath ^java.io.File file)]
              ;; 構文の誤りのあるファイルはキャッシュに書かない（次の実行でも解析し直し、失敗を出し続ける）
              :when (not (contains? syntax (u/norm-path path)))]
        (let [{:keys [defs nss usages ext]} (shape-file a (u/norm-path path))
              [core user] ((juxt filter remove) u/core-usage? usages)
              ;; 原文の読み取り（rewrite-clj）は 1 ファイル 1 回。印の範囲と protocol を実装する型の名前で使い回す
              parsed (source/parse-file path)]
          (cache/write-entry! stamp "def" {:defs defs :nss nss})
          (cache/write-entry! stamp "use" {:usages (vec user) :spans (source/spans-of parsed)})
          (cache/write-entry! stamp "core" {:usages (vec core)})
          (cache/write-entry! stamp "ext" ((requiring-resolve 'clj-reach.ext/add-impl-types) ext parsed))))
      {:failed (vec (for [[fname msg] (sort syntax)] (str fname "（構文の誤り " msg "）")))})
    {:failed [(str "clj-kondo が動かないか、出力を読めない（" (count items) " ファイル）")] :fatal true}))

(defn- analyze-files!
  "キャッシュに無いファイル items を、clj-kondo を並列に走らせて解析する。
   {:failed [解析できなかったファイルの説明...] :fatal clj-kondo そのものが動かなかったか} を返す。
   ファイルが少なければ 1 つの clj-kondo にまとめる（起動に約 0.5 秒かかるため）。"
  [items]
  ;; ext の名前空間は、並列の future の中で同時に読み込まないよう、ここで 1 回だけ読む
  (require 'clj-reach.ext)
  (let [n (-> (/ (count items) files-per-chunk) Math/ceil long (max 1) (min max-chunks))
        by-file (into {} (map (juxt #(.getPath ^java.io.File (:file %)) identity)) items)
        chunks (map (fn [fs] (mapv #(by-file (.getPath ^java.io.File %)) fs))
                    (split-chunks (map :file items) n))
        rs (->> chunks (mapv #(future (analyze-chunk %))) (mapv deref))]
    {:failed (vec (mapcat :failed rs)) :fatal (boolean (some :fatal rs))}))

(defn- entry->rows
  "1 ファイルのキャッシュ es を、:filename を付けた定義・名前空間・参照と印の範囲にする。"
  [^java.io.File file es]
  (let [fname (u/norm-path (.getPath file))
        add (fn [rows] (map #(assoc % :filename fname) rows))]
    {:defs (add (:defs (es "def")))
     :nss (add (:nss (es "def")))
     :usages (add (concat (:usages (get es "use")) (:usages (get es "core"))))
     :spans [fname (:spans (get es "use"))]
     :impls (add (:impls (get es "ext")))
     :keywords (add (:keywords (get es "ext")))
     :classes (add (:classes (get es "ext")))}))

(defn- load-analysis-per-file
  "files（File のシーケンス）の解析結果を、ファイルごとのキャッシュを使って返す。
   変わったファイル（キャッシュが無い・更新時刻か大きさが違う）だけ解析し直す。
   {:defs :usages :nss :spans :analyzed 解析し直した件数 :failed 解析できなかったファイルの説明} を返す。
   clj-kondo そのものが動かなかったら nil。構文の誤りのあるファイルは結果から除き、:failed に入れる。"
  [files with-usages? with-core? with-ext?]
  (let [kinds (cache/kinds-needed with-usages? with-core? with-ext?)
        items (mapv (fn [f] (let [s (cache/file-stamp f)] {:file f :stamp s :hit (cache/read-kinds s kinds)})) files)
        misses (remove :hit items)
        res (when (seq misses) (analyze-files! misses))]
    (when-not (:fatal res)
      (let [loaded (keep (fn [{:keys [file stamp hit]}]
                           (some->> (or hit (cache/read-kinds stamp kinds)) (entry->rows file)))
                         items)]
        {:defs (into [] (mapcat :defs) loaded)
         :nss (into [] (mapcat :nss) loaded)
         :usages (into [] (mapcat :usages) loaded)
         :spans (into {} (map :spans) loaded)
         :impls (into [] (mapcat :impls) loaded)
         :keywords (into [] (mapcat :keywords) loaded)
         :classes (into [] (mapcat :classes) loaded)
         :analyzed (count misses)
         :failed (:failed res [])}))))

(def ^:private ext-keys
  "ext のキャッシュ（protocol の実装・キーワード・Java のクラス）から読む項目。"
  [:impls :keywords :classes])

(defn load-analysis
  "files の解析結果を返す。with-usages? が偽なら定義だけ、with-core? が真なら clojure.core の参照も含める。
   with-ext? が真なら protocol の実装・名前空間つきキーワード・Java のクラスの使用も読む（impls・kw・class だけが使う）。
   参照まで読むときは、まとめのキャッシュを先に見る。clj-kondo が動かなければ nil。"
  ([files with-usages? with-core?] (load-analysis files with-usages? with-core? false))
  ([files with-usages? with-core? with-ext?]
   (if-not with-usages?
     (load-analysis-per-file files false false false)
     (let [af (cache/agg-file files (cache/kinds-needed with-usages? with-core? with-ext?))
           st (cache/agg-stamp files)]
       (if-let [hit (cache/read-agg af st)]
         (merge (select-keys hit ext-keys)
                {:defs (:defs hit) :nss (:nss hit) :usages (:usages hit) :spans (into {} (:spans hit)) :analyzed 0 :failed []})
         (when-let [a (load-analysis-per-file files with-usages? with-core? with-ext?)]
           ;; 解析できないファイルがあるときは書かない（次の実行でも失敗を出すため）
           (when (empty? (:failed a))
             (cache/write-json! af (-> (select-keys a (cond-> [:defs :nss :usages] with-ext? (into ext-keys)))
                                       (assoc :spans (vec (:spans a)) :stamp st))))
           a))))))

;; ---- 名前空間 → ファイル（clj-kondo を使わない簡単な走査）

(def ^:private source-exts #{"clj" "cljc" "cljs" "cljd" "bb"})

(defn list-source-files
  "paths（ディレクトリまたはファイル）の下のソースファイルを全部返す。"
  [paths]
  (->> paths
       (mapcat #(file-seq (io/file %)))
       (filter #(.isFile ^java.io.File %))
       (filter #(contains? source-exts (last (str/split (.getName ^java.io.File %) #"\."))))
       (sort-by #(.getPath ^java.io.File %))))

(def ^:private ns-form-re
  "行頭の (ns 名前 ...) から名前を取る。^:no-doc や ^{...} のメタデータは読み飛ばす。"
  #"(?m)^\(ns\s+(?:\^(?:\{[^}]*\}|[^\s]+)\s+)*([^\s()\[\]{}\"]+)")

(defn- ns-of-file
  "ファイルの先頭の (ns ...) から名前空間名（文字列）を返す。読めなければ nil。"
  [^java.io.File f]
  (try (second (re-find ns-form-re (slurp f :encoding "UTF-8")))
       (catch Exception _ nil)))

(defn files-for-ns
  "名前空間名に対応するファイルのパス（文字列）を全部返す（.clj と .cljs が別々にあれば両方）。
   まず名前から決め打ちし（shop.price-list → <path>/shop/price_list.clj{,c,s}）、
   当たらないときだけ全ファイルの (ns ...) を読んで探す。"
  [paths ns-name]
  (let [base (-> ns-name (str/replace "-" "_") (str/replace "." "/"))
        guessed (vec (for [p paths, ext ["clj" "cljc" "cljs"]
                           :let [f (io/file p (str base "." ext))]
                           :when (and (.isFile f) (= ns-name (ns-of-file f)))]
                       (.getPath f)))]
    (if (seq guessed)
      guessed
      (->> (list-source-files paths)
           (filter #(= ns-name (ns-of-file %)))
           (mapv #(.getPath ^java.io.File %))))))
