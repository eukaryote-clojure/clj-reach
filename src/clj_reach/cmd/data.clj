(ns clj-reach.cmd.data
  "--edn のときに出すデータ。callers・callees・def・outline・uses・path・at の結果を、文章ではなく地図（map）で返す。
   文章の出力（各 cmd-* 関数）と同じ解析の結果から作る。var の名前・名前空間はすべて文字列（EDN として読み直せるように）。
   どの関数も、見つからなければ nil を返す。"
  (:require [clj-reach.cmd.callers :as callers]
            [clj-reach.cmd.path :as path]
            [clj-reach.names :as names]
            [clj-reach.source :as source]
            [clj-reach.util :as u]
            [clojure.string :as str]))

(defn- var-name [d] (u/fq (:ns d) (:name d)))

;; ---- callers

(defn callers-data
  "target の参照箇所。各行に、囲むもの・引数の数（呼び出しでなければ nil）・dispatch 値（defmethod の行）・印・原文。"
  [{:keys [defs usages spans]} target]
  (let [hits (names/find-defs defs target)]
    (when (seq hits)
      {:query target
       :vars (mapv var-name hits)
       :refs (mapv (fn [{:keys [fname row us marks]}]
                     (let [x (first us)]
                       {:file (u/norm-path fname) :row row
                        :from (callers/from-label spans x)
                        :from-var (when (:from-var x) (u/fq (:from x) (:from-var x)))
                        :to (vec (distinct (map #(u/fq (:to %) (:name %)) us)))
                        :arities (mapv :arity (remove :defmethod us))
                        :dispatch (vec (keep #(when (:defmethod %) (source/dispatch-text %)) us))
                        :marks marks
                        :text (callers/line-text fname row)}))
                   (callers/caller-rows usages spans (set (map (juxt :ns :name) hits))))})))

(defn callers-tree-data
  "呼び出し元を depth 段まで。段ごとに {:var :via [参照先] :loc}。comment の中とトップレベルは段に入れず数だけ。"
  [{:keys [defs usages spans]} targets depth]
  (let [start (set (mapcat #(map (juxt :ns :name) (names/find-defs defs %)) targets))
        by-to (group-by (juxt :to :name) usages)]
    (when (seq start)
      (loop [level 1, frontier start, seen start, acc [], n-comment 0, n-top 0]
        (if (and (<= level depth) (seq frontier))
          (let [refs (mapcat by-to frontier)
                [cm ok] ((juxt filter remove) #(source/in-comment? spans %) refs)
                top (remove :from-var ok)
                nexts (->> (filter :from-var ok)
                           (group-by (juxt :from :from-var))
                           (remove #(contains? seen (key %)))
                           (sort-by #(apply u/fq (key %))))]
            (recur (inc level) (set (map key nexts)) (into seen (map key nexts))
                   (conj acc (mapv (fn [[k us]] {:var (apply u/fq k)
                                                 :via (vec (distinct (map #(u/fq (:to %) (:name %)) us)))
                                                 :loc (u/loc-str (first (sort-by (juxt :filename :row) us)))})
                                   nexts))
                   (+ n-comment (count cm)) (+ n-top (count top))))
          {:start (mapv #(apply u/fq %) (sort start)) :depth depth :levels acc
           :excluded {:comment n-comment :top-level n-top}})))))

;; ---- callees

(defn callees-data
  "target の関数の中から参照している var。all? が偽なら clojure.core を省く。"
  [{:keys [defs usages]} target all?]
  (let [hits (names/find-defs defs target)]
    (when (seq hits)
      (mapv (fn [d]
              {:var (var-name d) :file (u/norm-path (:filename d)) :row (:row d) :end-row (:end-row d)
               :calls (->> usages
                           (filter #(and (= (:from %) (:ns d)) (= (:from-var %) (:name d)) (:to %)
                                         (or all? (not (u/core-nss (:to %))))))
                           (group-by (juxt :to :name))
                           (map (fn [[[to nm] us]] {:var (u/fq to nm) :count (count us)
                                                    :first-row (first (sort (keep :row us)))}))
                           (sort-by (juxt :var :first-row))
                           vec)})
            hits))))

(defn callees-tree-data
  "参照先を depth 段まで。段ごとに {:var :kind :from [参照元]}。:kind が nil ならプロジェクトの外。"
  [{:keys [defs usages]} targets depth all?]
  (let [start (set (mapcat #(map (juxt :ns :name) (names/find-defs defs %)) targets))
        by-from (group-by (juxt :from :from-var) (filter :from-var usages))
        kind-of (into {} (map (juxt (juxt :ns :name) u/kind-str)) defs)]
    (when (seq start)
      (loop [level 1, frontier start, seen start, acc []]
        (if (and (<= level depth) (seq frontier))
          (let [nexts (->> (mapcat by-from frontier)
                           (filter #(and (:to %) (or all? (not (u/core-nss (:to %))))))
                           (group-by (juxt :to :name))
                           (remove #(contains? seen (key %)))
                           (sort-by #(apply u/fq (key %))))]
            (recur (inc level) (set (filter kind-of (map key nexts))) (into seen (map key nexts))
                   (conj acc (mapv (fn [[k us]] {:var (apply u/fq k) :kind (kind-of k)
                                                 :from (vec (distinct (map #(u/fq (:from %) (:from-var %)) us)))})
                                   nexts))))
          {:start (mapv #(apply u/fq %) (sort start)) :depth depth :levels acc})))))

;; ---- def・outline・at

(defn def-data
  "定義のフォームの原文と、そのファイルの (ns ...) の原文。"
  [{:keys [defs nss]} target]
  (when-let [hits (seq (sort-by (juxt :filename :row) (names/find-defs defs target)))]
    (mapv (fn [d]
            (let [n (first (filter #(= (:filename d) (:filename %)) nss))]
              {:var (var-name d) :kind (u/kind-str d) :file (u/norm-path (:filename d)) :row (:row d) :end-row (:end-row d)
               :source (source/slice-form (:filename d) (:row d) (:end-row d))
               :ns-form (when n (source/slice-form (:filename n) (:row n) (:end-row n)))}))
          hits)))

(defn outline-data
  "名前空間ごとの定義の一覧。target は ns 名かファイル名（nil なら全部）。"
  [{:keys [defs nss]} target]
  (let [match? #(or (nil? target) (= target (str (:name %)))
                    (str/ends-with? (u/norm-path (:filename %)) (u/norm-path target)))
        sel (->> nss (filter match?) (sort-by (juxt :filename :name)))]
    (when (seq sel)
      (mapv (fn [n]
              {:ns (str (:name n)) :file (u/norm-path (:filename n)) :doc (source/form-doc n)
               :defs (->> defs
                          (filter #(and (= (:ns %) (:name n)) (= (:filename %) (:filename n))))
                          (sort-by :row)
                          (mapv (fn [d] {:name (str (:name d)) :arglists (vec (:arglist-strs d)) :kind (u/kind-str d)
                                         :private (boolean (:private d)) :row (:row d) :doc (source/form-doc d)})))})
            sel))))

(defn at-data
  "ファイル:行 ごとに、囲む定義と前後 2 行の参照。"
  [{:keys [defs usages]} locs]
  (mapv (fn [loc]
          (if-let [[_ f r] (re-matches #"(.+):(\d+)" (str/replace (u/norm-path loc) #"^\./" ""))]
            (let [row (parse-long r)]
              {:loc loc :file f :row row
               :enclosing (->> defs
                               (filter #(and (= f (u/norm-path (:filename %))) (<= (:row %) row (:end-row %))))
                               (sort-by :row)
                               (mapv #(hash-map :var (var-name %) :kind (u/kind-str %) :row (:row %) :end-row (:end-row %))))
               :near (->> usages
                          (filter #(and (= f (u/norm-path (:filename %))) (<= (abs (- (:row %) row)) 2)
                                        (:to %) (not (u/core-nss (:to %)))))
                          (sort-by (juxt :row :col))
                          (map #(hash-map :row (:row %) :var (u/fq (:to %) (:name %))))
                          distinct vec)})
            {:loc loc :error "ファイル:行 の形で指定してください"}))
        locs))

;; ---- uses

(defn- use-counts
  "定義 d の参照の数を分類する（文章の uses と同じ数え方）。"
  [by-to spans group d]
  (let [test? #(= "test" (u/top-dir (:filename %)))
        lines (->> (by-to [(:ns d) (:name d)])
                   (remove #(source/in-comment? spans %))
                   (remove #(and (= (:from %) (:ns d)) (= (:from-var %) (:name d))))
                   (u/distinct-by (juxt :filename :row)))
        [tst src] ((juxt filter remove) test? lines)
        ext (remove #(group (str (:from %))) src)]
    {:var (var-name d) :kind (u/kind-str d) :private (boolean (:private d)) :file (u/norm-path (:filename d))
     :self (count (filter #(= (:from %) (:ns d)) src))
     :group (count (filter #(and (not= (:from %) (:ns d)) (group (str (:from %)))) src))
     :external (count ext) :external-nss (vec (sort (distinct (map (comp str :from) ext))))
     :test (count tst) :test-locs (mapv u/loc-str (sort-by (juxt :filename :row) tst))}))

(defn uses-data
  "名前空間（複数可）の定義ごとの参照の数。comment の中と自己再帰は数えない。"
  [{:keys [defs usages spans]} ns-names]
  (let [group (set ns-names)
        mine (->> defs (filter #(group (str (:ns %)))) (u/distinct-by (juxt :ns :name)) (sort-by (juxt (comp str :ns) :row)))
        by-to (group-by (juxt :to :name) usages)]
    (when (seq mine)
      (mapv #(use-counts by-to spans group %) mine))))

;; ---- path

(defn path-data
  "調べたい相手ごとに、changed（--to）との鎖。:direction は :affected（相手が changed を参照する）・
   :reverse（逆向きだけ）・:none。changed が見つからなければ nil。"
  [{:keys [defs] :as a} others changed all?]
  (let [cnodes (path/spec-nodes defs changed)]
    (when (seq cnodes)
      (let [g (path/src-graph a)
            chain (fn [p] (mapv #(apply u/fq %) p))]
        (mapv (fn [s]
                (let [onodes (path/spec-nodes defs s)
                      fwd (when (seq onodes) (path/find-chains g onodes cnodes all?))
                      bwd (when (and (seq onodes) (nil? fwd)) (path/find-chains g cnodes onodes all?))
                      r (or fwd bwd)]
                  (cond-> {:from s :to changed
                           :direction (cond (empty? onodes) :not-found fwd :affected bwd :reverse :else :none)}
                    r (assoc :edges (:best r) :paths (mapv chain (:paths r))))))
              others)))))
