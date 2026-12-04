(ns clj-reach.cmd.extra
  "impls・kw・class の各サブコマンド。var の参照（callers）では見えないものを引く。
     impls  protocol を実装する型とメソッド、multimethod の defmethod と dispatch 値
     kw     名前空間つきキーワードの定義（s/def など）と使用箇所
     class  Java のクラスの使用箇所
   どれも、データを作る関数（*-data）と、それを文章で出す関数（cmd-*）に分けてある（--edn はデータをそのまま出す）。"
  (:require [clj-reach.cmd.callers :as callers]
            [clj-reach.names :as names]
            [clj-reach.source :as source]
            [clj-reach.util :as u]
            [clojure.string :as str]))

(defn- marks-str
  "印の並びを、前に空白 2 つを付けた文字列にする。無ければ空。"
  [marks]
  (if (seq marks) (str "  " (str/join " " marks)) ""))

(defn- enclosing-var
  "defs のうち、ファイル filename の row 行を囲む定義の ns/name（いちばん内側）。無ければ nil。"
  [defs filename row]
  (some->> defs
           (filter #(and (= filename (:filename %)) (<= (:row %) row (or (:end-row %) (:row %)))))
           (sort-by :row)
           last
           ((fn [d] (u/fq (:ns d) (:name d))))))

;; ---- impls

(defn protocol?
  "定義 d が defprotocol の protocol そのものか（メソッドではない）。"
  [d]
  (and (= "defprotocol" (u/kind-str d)) (nil? (:protocol-name d))))

(defn protocol-method?
  "定義 d が protocol のメソッドか。"
  [d]
  (some? (:protocol-name d)))

(defn multi?
  "定義 d が defmulti か。"
  [d]
  (= "defmulti" (u/kind-str d)))

(defn- impl-row
  "protocol の実装 1 つを、表示とデータの両方で使う形にする。"
  [x]
  {:file (u/norm-path (:filename x)) :row (:row x) :type (:type x) :kind (:kind x)
   :method (str (:method-name x)) :langs (:langs x)
   :mark (source/lang-mark x) :text (callers/line-text (:filename x) (:row x))})

(defn- protocol-data
  "protocol d を実装する型ごとの一覧。"
  [{:keys [defs impls]} d]
  (let [methods (->> defs (filter #(and (= (str (:protocol-ns %)) (str (:ns d))) (= (str (:protocol-name %)) (str (:name d)))))
                     (sort-by :row) (mapv #(str (:name %))))
        rows (->> impls (filter #(and (= (str (:protocol-ns %)) (str (:ns d))) (= (str (:protocol-name %)) (str (:name d)))))
                  (map impl-row))
        types (->> rows
                   (group-by (juxt :file :type :kind :langs))
                   (map (fn [[[file type kind langs] rs]]
                          (let [done (set (map :method rs))]
                            {:file file :row (apply min (map :row rs)) :type type :kind kind :langs langs
                             :mark (:mark (first rs))
                             :methods (vec (filter done methods))
                             :missing (vec (remove done methods))})))
                   (sort-by (juxt :file :row)))]
    {:var (u/fq (:ns d) (:name d)) :what :protocol :methods methods :impls (vec types)}))

(defn- method-data
  "protocol のメソッド d を実装している場所の一覧。"
  [{:keys [impls]} d]
  {:var (u/fq (:ns d) (:name d)) :what :protocol-method
   :protocol (u/fq (:protocol-ns d) (:protocol-name d))
   :impls (->> impls
               (filter #(and (= (str (:protocol-ns %)) (str (:protocol-ns d))) (= (str (:protocol-name %)) (str (:protocol-name d)))
                             (= (str (:method-name %)) (str (:name d)))))
               (map impl-row)
               (sort-by (juxt :file :row))
               vec)})

(defn- multi-data
  "defmulti d の defmethod の一覧（dispatch 値つき）。"
  [{:keys [usages spans]} d]
  {:var (u/fq (:ns d) (:name d)) :what :multimethod
   :methods (->> usages
                 (filter #(and (:defmethod %) (= (str (:to %)) (str (:ns d))) (= (str (:name %)) (str (:name d)))))
                 (sort-by (juxt :filename :row))
                 (mapv (fn [x] {:file (u/norm-path (:filename x)) :row (:row x) :dispatch (source/dispatch-text x)
                                :ns (str (:from x)) :marks (source/usage-marks spans x)
                                :text (callers/line-text (:filename x) (:row x))})))})

(defn impls-data
  "名前 target に合う定義ごとに、protocol・protocol のメソッド・defmulti の実装の一覧を返す。見つからなければ nil。"
  [{:keys [defs] :as a} target]
  (when-let [hits (seq (names/find-defs defs target))]
    (mapv (fn [d]
            (cond (protocol? d) (protocol-data a d)
                  (protocol-method? d) (method-data a d)
                  (multi? d) (multi-data a d)
                  :else {:var (u/fq (:ns d) (:name d)) :what :other :kind (u/kind-str d)}))
          hits)))

(defn print-impls-1
  "impls の結果 1 つを文章で出す。"
  [{:keys [var what methods impls protocol kind] :as r}]
  (case what
    :protocol
    (do (println (str "== " var "  protocol（メソッド " (str/join "・" methods) "）  実装 " (count impls) " か所"))
        (doseq [x impls]
          (println (str (:file x) ":" (:row x) "  " (:type x) " [" (:kind x) "]  " (str/join "・" (:methods x))
                        (when (seq (:missing x)) (str "（実装なし: " (str/join "・" (:missing x)) "）"))
                        (marks-str (keep identity [(:mark x)]))))))
    :protocol-method
    (do (println (str "== " var "  protocol " protocol " のメソッド  実装 " (count impls) " か所（呼び出し元は callers）"))
        (doseq [x impls]
          (println (str (:file x) ":" (:row x) "  " (:type x) " [" (:kind x) "]" (marks-str (keep identity [(:mark x)]))
                        "  | " (:text x)))))
    :multimethod
    (do (println (str "== " var "  multimethod  defmethod " (count (:methods r)) " か所（呼び出し元は callers）"))
        (doseq [x (:methods r)]
          (println (str (:file x) ":" (:row x) "  " (:dispatch x) (marks-str (:marks x)) "  | " (:text x)))))
    :other
    (println (str "== " var "  [" kind "] は protocol・protocol のメソッド・defmulti ではない（参照は `clj-reach callers " var "`）"))))

(def impls-footer
  "impls の締めの説明。"
  (str "-- protocol の実装は defrecord・deftype・extend-type・extend-protocol・reify の中のメソッド（clj-kondo の解析）。"
       "関数の extend や、依存ライブラリの中の実装は含まない"))

(defn cmd-impls
  "impls を文章で出す。見つからなければ nil。"
  [a target]
  (when-let [rs (impls-data a target)]
    (run! print-impls-1 rs)
    true))

;; ---- kw

(defn parse-keyword
  "利用者が書いたキーワード（:a.b/c・a.b/c・::c は不可）を [ns name] にする。名前空間が無ければ [nil name]。"
  [s]
  (let [s (str/replace (str s) #"^:+" "")]
    (if-let [[_ n nm] (re-matches #"(.+?)/(.+)" s)] [n nm] [nil s])))

(defn kw-data
  "名前空間つきキーワード target の定義と使用の一覧。名前が * なら、その名前空間のキーワードを全部。
   名前空間が無い名前（:amount・::amount）は、同じ名前の名前空間つきキーワードが 1 つならそれを引き（:resolved-from に元の名前）、
   0 か 2 つ以上なら {:error :unqualified :candidates [...]}。1 つも無ければ nil。"
  [{:keys [keywords spans]} target]
  (let [[n nm] (parse-keyword target)
        ;; 名前空間の無い名前（:amount・::amount）は、同じ名前の名前空間つきキーワードを候補にする
        cands (when (nil? n)
                (->> keywords (filter #(= nm (str (:name %))))
                     (map #(str ":" (:ns %) "/" (:name %))) frequencies (sort-by key)))]
    (cond
      (= 1 (count cands))
      (assoc (kw-data {:keywords keywords :spans spans} (key (first cands))) :resolved-from (str ":" nm))

      (nil? n)
      {:keyword (str ":" nm) :error :unqualified :candidates (mapv (fn [[k c]] {:keyword k :lines c}) cands)}

      :else
      (let [hits (->> keywords
                      (filter #(and (= n (str (:ns %))) (or (= "*" nm) (= nm (str (:name %))))))
                      (sort-by (juxt :filename :row :col)))]
        (when (seq hits)
          {:keyword (str ":" n "/" nm)
           :refs (->> hits
                      (group-by (juxt :filename :row))
                      (sort-by key)
                      (mapv (fn [[[fname row] ks]]
                              (let [k (first ks)]
                                {:file (u/norm-path fname) :row row
                                 :keywords (vec (distinct (map #(str ":" (:ns %) "/" (:name %)) ks)))
                                 :from (callers/from-label spans k)
                                 :reg (some #(some-> (:reg %) str) ks)
                                 :destructuring (boolean (some :keys-destructuring ks))
                                 :marks (vec (distinct (mapcat #(source/usage-marks spans %) ks)))
                                 :text (callers/line-text fname row)}))))})))))

(defn- kw-kind
  "キーワードの行の種類の説明。"
  [r]
  (cond (:reg r) (str "定義（" (:reg r) "）")
        (:destructuring r) "分解（:keys）"
        :else "使用"))

(defn cmd-kw
  "kw を文章で出す。見つからなければ nil。"
  [a target]
  (when-let [{:keys [keyword refs error candidates resolved-from]} (kw-data a target)]
    (cond
      (seq candidates)
      (println (str "== " keyword "  名前空間つきの候補が " (count candidates) " 個ある（どれかを :名前空間/名前 で指定する）: "
                    (str/join ", " (map #(str (:keyword %) "（" (:lines %) " か所）") candidates))))

      (= :unqualified error)
      (println (str "== " keyword "  名前空間の無いキーワードは扱わない（数が多いので解析に入れていない）。Grep で探す。"
                    "::名前 なら :名前空間/名前 の形で指定する"))

      :else
      (let [defs (count (filter :reg refs))
            per-dir (->> refs (map (comp u/top-dir :file)) frequencies (sort-by key)
                         (map (fn [[d c]] (str d " " c))) (str/join "・"))]
        (println (str "== " keyword "  " (count refs) " 行（" per-dir "）うち定義 " defs " 行"
                      (when resolved-from (str "（" resolved-from " を名前空間つきの " keyword " として引いた）"))))
        (doseq [r refs]
          (println (str (:file r) ":" (:row r) "  " (:from r) "  " (kw-kind r)
                        (when (or (> (count (:keywords r)) 1) (str/ends-with? keyword "/*"))
                          (str "  " (str/join " " (:keywords r))))
                        (marks-str (:marks r)) "  | " (:text r))))))
    true))

(def kw-footer
  "kw の締めの説明。"
  (str "-- 名前空間つきキーワード（:a/b と ::b。::alias/b も解決済み）の全部。定義は s/def・re-frame の reg-* など clj-kondo が"
       "登録と分かるもの。文字列から作るキーワード（keyword 関数）は含まない"))

;; ---- class

(defn class-data
  "Java のクラス target（完全な名前か、. の後ろの短い名前）の使用の一覧。無ければ nil。"
  [{:keys [classes defs spans]} target]
  (let [hit? #(or (= target (:class %)) (str/ends-with? (str (:class %)) (str "." target)))
        hits (->> classes (filter hit?) (sort-by (juxt :filename :row :col)))]
    (when (seq hits)
      {:class target
       :refs (->> hits
                  (group-by (juxt :filename :row))
                  (sort-by key)
                  (mapv (fn [[[fname row] cs]]
                          (let [c (first cs)]
                            {:file (u/norm-path fname) :row row :classes (vec (distinct (map :class cs)))
                             :from (or (enclosing-var defs fname row) "(トップレベル)")
                             :uses (vec (distinct (map #(cond (:import %) "import"
                                                              (:method-name %) (str (last (str/split (:class %) #"\.")) "/" (:method-name %))
                                                              :else "参照")
                                                       cs)))
                             :marks (vec (distinct (keep identity [(when (source/in-comment? spans c) "(comment の中)")
                                                                   (source/lang-mark c)])))
                             :text (callers/line-text fname row)}))))})))

(defn cmd-class
  "class を文章で出す。見つからなければ nil。"
  [a target]
  (when-let [{:keys [refs]} (class-data a target)]
    (println (str "== " target "  " (count refs) " 行"))
    (doseq [r refs]
      (println (str (:file r) ":" (:row r) "  " (:from r) "  " (str/join "・" (:uses r))
                    (when (> (count (:classes r)) 1) (str "  " (str/join " " (:classes r))))
                    (marks-str (:marks r)) "  | " (:text r))))
    true))
