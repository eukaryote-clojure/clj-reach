(ns clj-router.cmd.inspect
  "def・outline・at・uses・callees の各サブコマンド。どれも、見つからなければ nil、出せたら真を返す。"
  (:require [clj-router.names :as names]
            [clj-router.source :as source]
            [clj-router.util :as u]
            [clojure.string :as str]))

;; ---- def

(defn- print-ns-form
  "そのファイルの (ns ...) フォームを原文のまま、`;; ns:` の見出しつきで出す。
   別名（:as）や :refer を確かめる手間を省くため。"
  [nss filename]
  (doseq [n (filter #(= filename (:filename %)) nss)]
    (println (str ";; ns: " (u/norm-path (:filename n)) ":" (:row n) "-" (:end-row n)))
    (println (source/slice-form (:filename n) (:row n) (:end-row n)))
    (println)))

(defn cmd-def
  "定義のフォームだけを出す。ファイルごとに、先頭へそのファイルの (ns ...) を添える。"
  [{:keys [defs nss]} target]
  (let [hits (->> (names/find-defs defs target) (sort-by (juxt :filename :row)))]
    (when (seq hits)
      (doseq [[filename ds] (group-by :filename hits)]
        (print-ns-form nss filename)
        (doseq [d ds]
          (println (str ";; " (u/norm-path (:filename d)) ":" (:row d) "-" (:end-row d)))
          (println (source/slice-form (:filename d) (:row d) (:end-row d)))
          (println)))
      true)))

;; ---- outline

(defn- arglists-str
  "arglist-strs を / で連結する。"
  [d]
  (if-let [as (seq (:arglist-strs d))] (str/join " / " as) ""))

(defn- private-mark
  "defn- 以外で private な定義なら \" [private]\"。"
  [d]
  (when (and (:private d) (not= "defn-" (u/kind-str d))) " [private]"))

(defn cmd-outline
  "名前空間ごとの関数名と引数の一覧を出す。target は ns 名またはファイル名（省略可）。"
  [{:keys [defs nss]} target]
  (let [match? (fn [ns-def]
                 (or (nil? target)
                     (= target (str (:name ns-def)))
                     (str/ends-with? (u/norm-path (:filename ns-def)) (u/norm-path target))))
        sel (->> nss (filter match?) (sort-by (juxt :filename :name)))]
    (when (seq sel)
      (doseq [n sel]
        (let [ndoc (source/form-doc n)]
          (println (str (:name n) "  (" (u/norm-path (:filename n)) ")" (when ndoc (str "  -- " ndoc)))))
        (doseq [d (->> defs
                       (filter #(and (= (:ns %) (:name n)) (= (:filename %) (:filename n))))
                       (sort-by :row))]
          (let [doc (source/form-doc d)]
            (println (str "  " (:name d) (when-let [a (not-empty (arglists-str d))] (str " " a))
                          (when-let [k (u/kind-str d)] (str "  [" k "]"))
                          (private-mark d)
                          (when doc (str "  -- " doc))))))
        (println))
      true)))

;; ---- at

(def ^:private at-window
  "at で「近くの参照」とみなす前後の行数。"
  2)

(defn- print-at
  "ファイル f の row 行について、囲む定義と近くの参照を 1 行で出す。"
  [{:keys [defs usages]} f row]
  (let [encl (->> defs (filter #(and (= f (u/norm-path (:filename %))) (<= (:row %) row (:end-row %)))) (sort-by :row))
        near (->> usages
                  (filter #(and (= f (u/norm-path (:filename %))) (<= (abs (- (:row %) row)) at-window)
                                (:to %) (not (u/core-nss (:to %)))))
                  (sort-by (juxt :row :col))
                  (map #(str (:row %) " " (u/fq (:to %) (:name %))))
                  distinct)]
    (println (str f ":" row "  "
                  (if (seq encl)
                    (str/join ", " (map #(str (u/fq (:ns %) (:name %)) " [" (u/kind-str %) "] (" (:row %) "-" (:end-row %) ")") encl))
                    "(どの定義の中でもない)")
                  "  近くの参照: " (if (seq near) (str/join ", " near) "なし")))))

(defn cmd-at
  "ファイル:行 ごとに、その行を囲む定義（範囲つき）と、前後 at-window 行で参照している var を出す。"
  [a locs]
  (doseq [loc locs]
    (if-let [[_ f r] (re-matches #"(.+):(\d+)" (str/replace (u/norm-path loc) #"^\./" ""))]
      (print-at a f (parse-long r))
      (println (str loc ": ファイル:行 の形で指定してください"))))
  true)

;; ---- uses

(def ^:private fn-kinds
  "uses で「関数」として先に出す定義の種類。"
  #{"defn" "defn-" "defmacro" "defmulti"})

(defn- print-use-line
  "定義 d 1 つの参照の数を 1 行で出す。group は指定した名前空間の集合。"
  [by-to spans group d]
  (let [test? #(= "test" (u/top-dir (:filename %)))
        lines (->> (by-to [(:ns d) (:name d)])
                   (remove #(source/in-comment? spans %))
                   (remove #(and (= (:from %) (:ns d)) (= (:from-var %) (:name d))))
                   (u/distinct-by (juxt :filename :row)))
        [tst src] ((juxt filter remove) test? lines)
        self (filter #(= (:from %) (:ns d)) src)
        grp (filter #(and (not= (:from %) (:ns d)) (group (str (:from %)))) src)
        ext (remove #(group (str (:from %))) src)]
    (println (str "  " (:name d) " [" (u/kind-str d) (when (and (:private d) (not= "defn-" (u/kind-str d))) " private") "]"
                  "  自 " (count self) "  組 " (count grp)
                  "  外 " (count ext) (when (seq ext) (str " (" (str/join ", " (sort (distinct (map :from ext)))) ")"))
                  "  test " (count tst)
                  (when (seq tst) (str " (" (str/join ", " (map u/loc-str (take 3 (sort-by (juxt :filename :row) tst))))
                                       (when (> (count tst) 3) (str "、ほかに " (- (count tst) 3) " 件（省略）")) ")"))
                  (when (empty? src) "  ← src から参照なし")))))

(defn cmd-uses
  "名前空間（複数可）の定義ごとに、参照している行の数を分類して出す。
   自＝定義した ns の中の src、組＝指定したほかの ns の src、外＝それ以外の src、test＝test の下。
   (comment ...) の中と自己再帰は数えない。"
  [{:keys [defs usages spans]} ns-names]
  (let [group (set ns-names)
        mine (->> defs (filter #(group (str (:ns %)))) (u/distinct-by (juxt :ns :name)))
        by-to (group-by (juxt :to :name) usages)]
    (when (seq mine)
      (println (str ";; 参照の行数。自＝定義した ns の中の src／組＝指定したほかの ns の src／外＝それ以外の src／"
                    "test＝test の下。comment の中と自己再帰は数えない（値渡し・let 束縛は数える）"))
      (doseq [[sec ds-all] [["== 関数（defn・defn-）" (filter #(fn-kinds (u/kind-str %)) mine)]
                            ["== 関数ではない定義（def・defonce など）— 「関数」を問う答えには入れない"
                             (remove #(fn-kinds (u/kind-str %)) mine)]]
              :when (seq ds-all)]
        (println sec)
        (doseq [[n ds] (sort-by key (group-by :ns ds-all))]
          (println (str n "  (" (u/norm-path (:filename (first ds))) ")"))
          (doseq [d (sort-by :row ds)] (print-use-line by-to spans group d))
          (println)))
      true)))

;; ---- callees

(defn cmd-callees
  "その関数の中から呼んでいる var を出す。all? が偽なら clojure.core を省く。"
  [{:keys [defs usages]} target all?]
  (let [hits (names/find-defs defs target)]
    (when (seq hits)
      (doseq [d hits]
        (println (str ";; " (u/fq (:ns d) (:name d)) "  (" (u/norm-path (:filename d)) ":" (:row d) "-" (:end-row d) ")"))
        (let [calls (->> usages
                         (filter #(and (= (:from %) (:ns d)) (= (:from-var %) (:name d))
                                       (:to %)
                                       (or all? (not (u/core-nss (:to %))))))
                         (group-by (juxt :to :name)))
              first-row (fn [us] (first (sort (keep :row us))))]
          (if (empty? calls)
            (println "  (呼び出しなし。clojure.core も見るなら --all)")
            (doseq [[[to nm] us] (sort-by (fn [[[to nm] us]] [(str to) (or (first-row us) Long/MAX_VALUE) (str nm)]) calls)]
              (println (str "  " (u/fq to nm) "  (" (count us) " 回、"
                            (if-let [r (first-row us)] (str "初出 " r " 行") "位置なし") ")"))))))
      true)))

(defn cmd-callees-tree
  "参照先を depth 段までたどり、段ごとに var を出す。プロジェクトで定義された var だけを次の段へ広げる。
   既定では clojure.core / cljs.core を省く（--all で含める）。前の段（と起点）に出た var は重ねない。"
  [{:keys [defs usages]} targets depth all?]
  (let [start (set (mapcat #(map (juxt :ns :name) (names/find-defs defs %)) targets))
        by-from (group-by (juxt :from :from-var) (filter :from-var usages))
        kind-of (into {} (map (juxt (juxt :ns :name) u/kind-str)) defs)]
    (when (seq start)
      (println (str "== 参照先を " depth " 段まで: " (str/join ", " (map #(apply u/fq %) (sort start)))))
      (loop [level 1, frontier start, seen start]
        (when (and (<= level depth) (seq frontier))
          (let [nexts (->> (mapcat by-from frontier)
                           (filter #(and (:to %) (or all? (not (u/core-nss (:to %))))))
                           (group-by (juxt :to :name))
                           (remove #(contains? seen (key %)))
                           (sort-by #(apply u/fq (key %))))]
            (println (str level " 段目（" (count nexts) "）"))
            (doseq [[k us] nexts]
              (println (str "  " (apply u/fq k)
                            (if-let [kd (kind-of k)] (str " [" kd "]") " [プロジェクト外]")
                            "  <- " (str/join ", " (distinct (map #(u/fq (:from %) (:from-var %)) us))))))
            (recur (inc level) (set (filter kind-of (map key nexts))) (into seen (map key nexts))))))
      true)))
