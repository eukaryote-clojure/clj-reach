(ns clj-reach.cmd.callers
  "callers サブコマンド: var の参照箇所の一覧（--depth なら呼び出し元を段ごとに）。"
  (:require [clj-reach.names :as names]
            [clj-reach.source :as source]
            [clj-reach.util :as u]
            [clojure.string :as str]))

(def ^:private max-line-chars
  "callers の各行に添える原文の最大文字数。"
  100)

(defn line-text
  "ファイルの row 行目（1 始まり）を前後の空白を除いて返す。長ければ切り詰める。"
  [filename row]
  (let [s (str/trim (get (source/source-lines filename) (dec row) ""))]
    (if (> (count s) max-line-chars) (str (subs s 0 max-line-chars) "…") s)))

(defn- arity-str
  "同じ行の参照の一覧から「2 個で呼ぶ」「値渡し」のような説明を作る。
   kondo の :arity は呼び出しのときだけ付く（-> の中ではスレッドされた値も数える）。
   defmethod の行は、値渡しではなく「defmethod <dispatch 値>」と書く。"
  [us]
  (->> us
       (map #(cond (:defmethod %) (str "defmethod " (source/dispatch-text %))
                   (:arity %) (str (:arity %) " 個で呼ぶ")
                   :else "値渡し"))
       frequencies
       (sort-by key)
       (map (fn [[s n]] (if (> n 1) (str s "（この行に " n " 式）") s)))
       (str/join "・")))

(defn from-label
  "参照を囲むもの。関数の中なら ns/name、(comment ...) の中・トップレベルならそう書く。"
  [spans u]
  (cond
    (:from-var u) (u/fq (:from u) (:from-var u))
    (source/in-comment? spans u) (str (:from u))
    :else (str (:from u) " (トップレベル)")))

(defn- mark-kind
  "印の文字列から種類（凡例の見出し）を返す。"
  [m]
  (cond (str/starts-with? m "(with-redefs") :redefs
        (str/starts-with? m "(comment") :comment
        :else :lang))

(def ^:private legend
  "callers の締めに、出た印についてだけ添える読み方。"
  {:lang "[cljs のみ]＝JVM（clj・lein test）では読まれず実行もされない。[clj のみ] はその逆（ブラウザでは読まれない）"
   :comment "(comment の中)＝どの環境でも実行されない（＝どの試験でも気づけない）。参照の一覧・書き換えの対象には入る"
   :redefs "(with-redefs)＝呼び出しではなく差し替え。引数の数を直すかは差し替え先の fn の引数で決まる（静的には判定しない。可変なら「最低 n 個を受け付ける」と事実だけを出す。n は必須の数）"})

(defn- print-not-run
  "印から「JVM で実行されない行」「cljs で実行されない行」を集計して出す（該当が無ければ何も出さない）。"
  [rows]
  (let [has? (fn [r m] (some #(str/starts-with? % m) (:marks r)))
        item (fn [r] (str (:loc r) " " (str/join " " (filter #(or (str/starts-with? % "(comment") (str/starts-with? % "[")) (:marks r)))))
        jvm (filter #(or (has? % "(comment") (has? % "[cljs のみ]")) rows)
        cljs (filter #(or (has? % "(comment") (has? % "[clj のみ]")) rows)]
    (when (or (seq jvm) (seq cljs))
      (println "実行されない行（直す要否とは別の分類。with-redefs の行も、実行されなければここに入る。参照の一覧から外す理由にはしない）:")
      (when (seq jvm)
        (println (str "  JVM（clj・lein test）で実行されない " (count jvm) " 行＝直し忘れても lein test では気づけない: "
                      (str/join ", " (map item jvm)))))
      (when (seq cljs)
        (println (str "  cljs（ブラウザ・cljs のテスト）で実行されない " (count cljs) " 行: " (str/join ", " (map item cljs))))))))

(defn caller-rows
  "参照を行ごとにまとめ、表示用の {:loc :fname :row :us :marks} にする。"
  [usages spans keys*]
  (->> usages
       (filter #(contains? keys* [(:to %) (:name %)]))
       (group-by (juxt :filename :row))
       (sort-by key)
       (mapv (fn [[[fname row] us]]
               {:loc (str (u/norm-path fname) ":" row) :fname fname :row row :us us
                :marks (vec (distinct (mapcat #(source/usage-marks spans %) us)))}))))

(defn cmd-callers
  "その var を参照している箇所の一覧を、行ごとに 1 行で出す。
   各行: ファイル:行  囲む関数  引数の数（呼び出しでなければ値渡し）  印  | その行の原文
   見つからなければ nil。見つかれば、出た印の種類の集合（凡例を出すため。空の集合も真）を返す。"
  [{:keys [defs usages spans]} target]
  (let [hits (names/find-defs defs target)
        keys* (set (map (juxt :ns :name) hits))]
    (when (seq hits)
      (let [rows (caller-rows usages spans keys*)
            per-dir (->> rows (map (comp u/top-dir :fname)) frequencies (sort-by key)
                         (map (fn [[d n]] (str d " " n))) (str/join "・"))]
        (println (str "== " (str/join ", " (map #(u/fq (:ns %) (:name %)) hits))
                      "  参照 " (count rows) " 行" (when (seq rows) (str "（" per-dir "）"))))
        (doseq [{:keys [loc fname row us marks]} rows
                :let [x (first us)]]
          (println (str loc "  " (from-label spans x) "  " (arity-str us)
                        (when (> (count keys*) 1) (str "  -> " (u/fq (:to x) (:name x))))
                        (when (seq marks) (str "  " (str/join " " marks)))
                        "  | " (line-text fname row))))
        (print-not-run rows)
        (into #{} (comp (mapcat :marks) (map mark-kind)) rows)))))

(defn callers-footer
  "callers の最後に 1 回だけ出す説明。kinds は出た印の種類の集合。"
  [kinds]
  (str "-- 以上は clj-kondo が見つけた静的な参照の全部（呼び出し・値渡し・let 束縛・with-redefs・comment の中を含む）。動的な呼び出し（apply・resolve など）やキーワード経由の参照は含まない。\n"
       "   let で束縛した別名を後で使う行は var の参照ではないので一覧に出ない（別名の先は静的には追わない）。\n"
       "   「n 個で呼ぶ」はその行の呼び出し式に渡す引数の数（-> の中ではスレッドされる値も数える）"
       (when (seq kinds)
         (str "\n凡例:" (str/join "" (map #(str "\n  " (legend %)) (filter kinds [:lang :comment :redefs])))))))

(defn- print-level
  "callers --depth の 1 段分を出す。nexts は [[ns name] 参照の一覧] の並び。"
  [level nexts]
  (println (str level " 段目（" (count nexts) "）"))
  (doseq [[k us] nexts]
    (println (str "  " (apply u/fq k) "  <- " (str/join ", " (distinct (map #(u/fq (:to %) (:name %)) us)))
                  "  " (u/loc-str (first (sort-by (juxt :filename :row) us)))))))

(defn cmd-callers-tree
  "呼び出し元を depth 段までたどり、段ごとに関数名を出す。
   (comment ...) の中とトップレベルの参照は段に入れず、件数だけ出す。前の段（と起点）に出た関数は重ねない。"
  [{:keys [defs usages spans]} targets depth]
  (let [start (set (mapcat #(map (juxt :ns :name) (names/find-defs defs %)) targets))
        by-to (group-by (juxt :to :name) usages)]
    (when (seq start)
      (println (str "== 呼び出し元を " depth " 段まで: " (str/join ", " (map #(apply u/fq %) (sort start)))))
      (loop [level 1, frontier start, seen start, n-comment 0, n-top 0]
        (if (and (<= level depth) (seq frontier))
          (let [refs (mapcat by-to frontier)
                [cm ok] ((juxt filter remove) #(source/in-comment? spans %) refs)
                top (remove :from-var ok)
                nexts (->> (filter :from-var ok)
                           (group-by (juxt :from :from-var))
                           (remove #(contains? seen (key %)))
                           (sort-by #(apply u/fq (key %))))]
            (print-level level nexts)
            (recur (inc level) (set (map key nexts)) (into seen (map key nexts))
                   (+ n-comment (count cm)) (+ n-top (count top))))
          (println (str "除いた参照: comment の中 " n-comment "・トップレベル " n-top
                        "（参照の行は `clj-reach callers <名前>` で見る）"))))
      true)))
