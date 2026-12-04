(ns clj-reach.edn
  "--edn（--format edn）の出力。サブコマンドの結果を、文章ではなく EDN の地図 1 つで出す。

   形: {:command \"callers\" :results [...] :not-found [{:query :suggestions}] :failed [解析できないファイル]}
   :results の中身はサブコマンドごとに違う（README の「--edn の形」）。var の名前・名前空間は文字列。
   REPL からは (clojure.edn/read-string (:out (babashka.process/shell {:out :string} \"clj-reach callers a/b --edn\")))
   のように読める。"
  (:require [clj-reach.cmd.data :as data]
            [clj-reach.cmd.extra :as extra]
            [clj-reach.names :as names]))

(defn- per-target
  "名前ごとに f を呼び、{:results [見つかった結果...] :missing [見つからない名前...]} にする。"
  [f targets]
  (let [rs (map (juxt identity f) targets)]
    {:results (vec (keep second rs)) :missing (vec (map first (remove second rs)))}))

(defn- whole
  "名前の並び全体で 1 つの結果を作る f のとき。結果が nil なら名前を全部見つからないとする。"
  [r targets]
  (if (some? r) {:results (if (sequential? r) (vec r) [r]) :missing []} {:results [] :missing (vec targets)}))

(defn command-data
  "解析の結果 a でサブコマンド cmd を動かし、{:results :missing} を返す（文章は出さない）。"
  [a cmd targets {:keys [all? depth to]}]
  (case cmd
    "callers" (if depth
                (whole (data/callers-tree-data a targets depth) targets)
                (per-target #(data/callers-data a %) targets))
    "callees" (if depth
                (whole (data/callees-tree-data a targets depth all?) targets)
                (let [{:keys [results missing]} (per-target #(data/callees-data a % all?) targets)]
                  {:results (vec (apply concat results)) :missing missing}))
    "def" (let [{:keys [results missing]} (per-target #(data/def-data a %) targets)]
            {:results (vec (apply concat results)) :missing missing})
    "uses" (whole (data/uses-data a targets) targets)
    "path" (let [r (data/path-data a targets to all?)] (if r {:results r :missing []} {:results [] :missing [to]}))
    "at" {:results (data/at-data a targets) :missing []}
    "outline" (whole (data/outline-data a (first targets)) (take 1 targets))
    "impls" (let [{:keys [results missing]} (per-target #(extra/impls-data a %) targets)]
              {:results (vec (apply concat results)) :missing missing})
    "kw" (per-target #(extra/kw-data a %) targets)
    "class" (per-target #(extra/class-data a %) targets)))

(defn- suggestions
  "見つからない名前の候補（文章の「もしかして」と同じもの）。"
  [a cmd target]
  (vec (if (= cmd "outline") (names/suggest-nss (:nss a) (str target)) (names/suggest-names (:defs a) (str target)))))

(defn result
  "--edn で出す地図を作る。"
  [a cmd targets paths opts]
  (let [{:keys [results missing]} (command-data a cmd targets opts)]
    (cond-> {:command cmd :paths (vec paths) :results results}
      (seq missing) (assoc :not-found (mapv #(hash-map :query % :suggestions (suggestions a cmd %)) missing))
      (seq (:failed a)) (assoc :failed (vec (:failed a))))))

(defn print-result
  "--edn の結果を 1 つの EDN として出し、終了コード（見つからない名前があれば 1）を返す。"
  [a cmd targets paths opts]
  (let [r (result a cmd targets paths opts)]
    (prn r)
    (if (seq (:not-found r)) 1 0)))
