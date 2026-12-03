(ns clj-router.cmd.path
  "path サブコマンド: 変更する var から、調べたい関数・名前空間までの参照の鎖（src だけ）。"
  (:require [clj-router.names :as names]
            [clj-router.source :as source]
            [clj-router.util :as u]
            [clojure.string :as str]))

(def ^:private max-paths
  "path で出す経路の上限（膨れる組で止まらないため）。"
  50)

(defn- src-graph
  "src の中の参照のグラフ {[ns name] #{[ns name]...}}。辺 A→B は「A の本体に B の var 参照がある」。
   test・(comment ...) の中・トップレベル・自己参照は除く。"
  [{:keys [usages spans]}]
  (->> usages
       (filter #(and (:from-var %) (:to %) (= "src" (u/top-dir (:filename %))) (not (source/in-comment? spans %))))
       (map (fn [x] [[(str (:from x)) (str (:from-var x))] [(str (:to x)) (str (:name x))]]))
       (remove (fn [[a b]] (= a b)))
       (reduce (fn [g [a b]] (update g a (fnil conj #{}) b)) {})))

(defn- dist-to
  "グラフ g で、各節から goals（節の集合）のどれかまでの最短の段数 {節 段数}（goals は 0）。届かない節は含まない。"
  [g goals]
  (let [rev (reduce-kv (fn [m a bs] (reduce #(update %1 %2 (fnil conj #{}) a) m bs)) {} g)]
    (loop [frontier (vec goals), dist (zipmap goals (repeat 0))]
      (if (empty? frontier)
        dist
        (let [nexts (->> frontier
                         (mapcat (fn [x] (map #(vector % (inc (dist x))) (rev x))))
                         (remove #(contains? dist (first %))))
              dist' (reduce (fn [m [x d]] (if (contains? m x) m (assoc m x d))) dist nexts)]
          (recur (vec (distinct (map first nexts))) dist'))))))

(defn- walk-paths
  "start から goals（節の集合）のどれかへの経路を最大 max-paths 本返す。
   shortest? なら最短の経路だけ、偽なら同じ節を二度通らない経路すべて。"
  [g dist start goals shortest?]
  (let [out (atom [])]
    (letfn [(go [node path seen]
              (when (< (count @out) max-paths)
                (if (contains? goals node)
                  (swap! out conj path)
                  (doseq [n (sort (g node))
                          :when (and (contains? dist n) (not (seen n))
                                     (or (not shortest?) (= (dist n) (dec (dist node)))))]
                    (go n (conj path n) (conj seen n))))))]
      (go start [start] #{start}))
    @out))

(defn- spec-nodes
  "path の指定（ns/name か名前空間）を節の集合にする。"
  [defs s]
  (let [ds (if (str/includes? s "/")
             (names/find-defs defs s)
             (filter #(= s (str (:ns %))) defs))]
    (set (map (juxt (comp str :ns) (comp str :name)) ds))))

(defn- spec-label
  "path の指定の表示名。名前空間ならそう書き添える。"
  [s]
  (if (str/includes? s "/") s (str s "（名前空間のどれかの関数）")))

(defn- chain-str [p] (str/join " → " (map #(apply u/fq %) p)))

(defn- find-chains
  "from の節の集合から to の節の集合への鎖を探す。届かなければ nil、届けば {:best 最短の辺の数 :paths 経路}。"
  [g from to all?]
  (let [dist (dist-to g to)
        reach (filter #(contains? dist %) from)]
    (when (seq reach)
      (let [best (apply min (map dist reach))
            starts (sort (if all? reach (filter #(= best (dist %)) reach)))]
        {:best best
         :paths (vec (take max-paths (mapcat #(walk-paths g dist % to (not all?)) starts)))}))))

(defn- print-chains
  "鎖を「変更が伝わる順」と「呼び出す順」の両方で出す。p は呼び出す側から並んだ節の列。"
  [{:keys [best paths]} all?]
  (println (str "  " (if all?
                       (str "同じ関数を二度通らない経路 " (count paths) " 本" (when (= max-paths (count paths)) "（上限で打ち切り）"))
                       (str "最短 " best " 辺・" (count paths) " 本"))))
  (doseq [[i p] (map-indexed vector paths)]
    (println (str "  " (inc i) ". 変更が伝わる順: " (chain-str (reverse p))))
    (println (str "     呼び出す順:     " (chain-str p)))))

(def ^:private out-of-scope
  "静的な鎖で分からないものの一覧（出力の注意書きに使う）。"
  "atom・動的な呼び出し・defmulti・キーワード経由・src 以外は対象外")

(def ^:private path-footer
  (str "-- 以上は静的な参照の鎖（src だけ）で分かる範囲。「影響を受ける」＝相手の var の変更で結果が変わりうる（相手を直接・間接に参照している）。"
       "「鎖は見つからない」は影響が無いという意味ではない（" out-of-scope "）"))

(defn- print-one
  "指定 s と変更する側 changed の組 1 つについて、鎖を探して出す。"
  [g defs cnodes changed s all?]
  (let [clabel (spec-label changed)
        onodes (spec-nodes defs s)
        fwd (when (seq onodes) (find-chains g onodes cnodes all?))
        bwd (when (and (seq onodes) (nil? fwd)) (find-chains g cnodes onodes all?))]
    (cond
      (empty? onodes) (println (str "== " s ": 見つかりません（ns/name か名前空間で指定する）"))
      fwd (do (println (str "== " (spec-label s) " は " clabel " の変更の影響を受ける（" s " が " changed " を参照する）"))
              (print-chains fwd all?))
      bwd (do (println (str "== " (spec-label s) " は " clabel " の変更の影響を受ける静的な鎖は見つからない（" out-of-scope "）。逆向きの鎖だけがある: "
                            changed " が " s " を参照する（" changed " は " s " の変更の影響を受ける）"))
              (print-chains bwd all?))
      :else (println (str "== " (spec-label s) " は " clabel " の変更の影響を受ける静的な鎖は見つからない（どちら向きにも鎖が無い。" out-of-scope "）")))))

(defn cmd-path
  "指定の組ごとに参照の鎖を出す。向きは自動で判定する（指定の向きで届かなければ逆向きも試す）。
   others は調べたい相手（名前か名前空間）の並び、changed は --to に置いた変更する側。
   changed が見つからなければ nil。"
  [{:keys [defs] :as a} others changed all?]
  (let [cnodes (spec-nodes defs changed)]
    (when (seq cnodes)
      (let [g (src-graph a)]
        (println ";; 辺 A→B は「A の本体に B の var 参照がある」（src だけ。test・comment の中・自己参照は除く）。向きは自動で判定")
        (doseq [s others] (print-one g defs cnodes changed s all?))
        (println path-footer)
        true))))
