(ns clj-router.main
  "clj-router の入口。引数を読み、解析してサブコマンドに渡す。

   clj-router は Clojure のコードの var の定義と参照を、clj-kondo の analysis から引くコマンド。
   AI エージェントが Bash から呼んで、呼び出し元・参照先・参照の鎖をたどるために作った。"
  (:require [clj-router.analysis :as analysis]
            [clj-router.cache :as cache]
            [clj-router.cmd.callers :as callers]
            [clj-router.cmd.inspect :as inspect]
            [clj-router.cmd.path :as path]
            [clj-router.names :as names]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- unquote-arg
  "名前の前後に残った引用符（\" '）を外す。"
  [s]
  (str/replace (str s) #"^[\"']+|[\"']+$" ""))

(defn parse-args
  "引数を {:rest [サブコマンド 名前...] :paths :all? :depth :to} にする。--path はくり返すと足し合わせる。"
  [args]
  (loop [as args, acc {:rest []}]
    (cond
      (empty? as) acc
      (= "--all" (first as)) (recur (rest as) (assoc acc :all? true))
      (= "--path" (first as)) (recur (drop 2 as) (update acc :paths (fnil into []) (str/split (str (second as)) #",")))
      (= "--depth" (first as)) (recur (drop 2 as) (assoc acc :depth (parse-long (str (second as)))))
      (= "--to" (first as)) (recur (drop 2 as) (assoc acc :to (unquote-arg (second as))))
      :else (recur (rest as) (update acc :rest conj (unquote-arg (first as)))))))

(def ^:private usage
  (str "使い方: clj-router <サブコマンド> [引数] [--path <dir>[,<dir>]] [--all] [--depth N]\n"
       "  def <名前>...              定義のフォームだけを出す（ns/name でも name でもよい。(ns ...) も添える）\n"
       "  callers <名前>...          その var を参照している行の一覧（引数の数・印・原文つき）\n"
       "  callers <名前>... --depth N  呼び出し元を N 段まで、段ごとの関数名で\n"
       "  callees <名前>... [--all]  その関数が参照している var の一覧（既定は clojure.core を省く）\n"
       "  callees <名前>... --depth N  参照先を N 段まで、段ごとに\n"
       "  uses <ns>...               名前空間の定義ごとの参照の数（自 ns・指定した組・外の src・test）\n"
       "  path <参照する側>... --to <参照される側> [--all]  参照の鎖（src だけ）。最短の鎖と届く・届かない。--all で経路すべて\n"
       "  at <ファイル:行>...        その行を囲む定義と、前後 2 行で参照している var\n"
       "  outline [ns名|ファイル]    名前空間ごとの関数名と引数の一覧\n"
       "  warm                       結果は出さず、キャッシュだけ作り直す（編集後や REPL の起動時に裏で呼ぶ）\n"
       "対象は既定でカレントの src と test。名前は何個でも 1 回に並べてよい。"))

(def ^:private commands
  #{"def" "callers" "outline" "callees" "uses" "path" "at" "warm"})

(def ^:private needs-target
  #{"def" "callers" "callees" "uses" "path" "at"})

(defn- scoped-files
  "def / outline で、解析するファイルを名前空間のファイルだけに絞れるときはそのパスの一覧を返す。
   絞れない（名前空間が指定されない・見つからない）ときは nil で、呼び出し側が全体を解析する。"
  [cmd target paths]
  (when-not (str/blank? target)
    (case cmd
      "def" (when-let [n (first (names/split-name target))] (not-empty (analysis/files-for-ns paths n)))
      "outline" (if (.isFile (io/file target)) [target] (not-empty (analysis/files-for-ns paths target)))
      nil)))

(defn- analyze
  "サブコマンドに合う解析を行う。def / outline は定義だけ（名前空間が分かればそのファイルだけ）、
   それ以外は全体の参照まで。"
  [cmd targets paths all?]
  (if (#{"def" "outline"} cmd)
    (let [scoped (map #(scoped-files cmd % paths) targets)]
      (analysis/load-analysis (if (and (seq scoped) (every? some? scoped))
                                (map io/file (distinct (apply concat scoped)))
                                (analysis/list-source-files paths))
                              false false))
    (analysis/load-analysis (analysis/list-source-files paths) true (boolean all?))))

(defn- print-redirect-warning
  "名前が `-` で終わって見つからないときは、`->` を含む名前の引用符忘れを疑って注意を出す。
   引用符がないとシェルが `>` を出力先の指定と読み、`>` の後ろの名前のファイルが作業フォルダにできるため。
   stdout は `>` でファイルに入ってしまい画面に出ないので、注意は stderr だけに出す。ファイルは消さない。"
  [cmd target]
  (when (and (string? target) (str/ends-with? target "-"))
    (binding [*out* *err*]
      (println (str "注意: `->` を含む名前は引用符で囲んでください（例: clj-router " cmd " \"my.app/str->int\"）。"
                    "囲まないと `>` がリダイレクトになり、作業フォルダに `>` の後ろの名前のファイルができている可能性があります。"
                    "できていたら確かめて消してください。")))))

(defn- print-not-found
  "見つからなかったときの案内と、部分一致の候補（最大 5 件）を出す。
   名前空間のファイルだけを解析していて候補が無いときは、全体を解析し直して探す。"
  [cmd target paths a]
  (let [suggest (fn [x] (if (= cmd "outline") (names/suggest-nss (:nss x) target) (names/suggest-names (:defs x) target)))
        cands (suggest a)
        cands (if (and (empty? cands) (seq target) (scoped-files cmd target paths))
                (some-> (analysis/load-analysis (analysis/list-source-files paths) false false) suggest)
                cands)]
    (println (str "見つかりません: " (or target "(対象の名前空間)") "（解析対象: " (str/join ", " paths) "）"))
    (names/print-suggestions cands)
    (println "次の手: 名前の綴りを確かめる / ns/name の形で指定する / `clj-router outline` で名前を探す / --path で対象を広げる")
    (print-redirect-warning cmd target)))

;; ---- warm

(def ^:private stale-lock-ms
  "warm の印のファイルがこれより古ければ、前の warm は止まったものとみなす。"
  120000)

(def ^:private max-warm-rounds
  "warm の間に別のファイルが編集されたときに、解析し直すくり返しの最大数。"
  3)

(defn- lock-file
  "warm の二重起動を防ぐ印のファイル。"
  ^java.io.File [paths]
  (io/file (cache/cache-dir) (str "warm-" (Integer/toHexString (hash (mapv #(.getCanonicalPath (io/file %)) paths))) ".lock")))

(defn- warm-once
  "解析を 1 回して結果を出す。続けるべきなら :again、終わりなら終了コードを返す。"
  [paths all? n]
  (let [a (analysis/load-analysis (analysis/list-source-files paths) true (boolean all?))]
    (cond
      (nil? a) (do (println "warm: 失敗 clj-kondo の解析に失敗（clj-kondo が PATH にあるか確かめる）") 1)
      (seq (:failed a)) (do (doseq [x (:failed a)] (println (str "warm: 失敗 解析できないファイル " x))) 1)
      :else (do (println (str "warm: 解析し直したファイル " (:analyzed a) " 件"))
                (if (and (pos? (:analyzed a)) (< n (dec max-warm-rounds))) :again 0)))))

(defn- cmd-warm
  "結果は出さず、キャッシュだけ作り直す。すでに別の warm が動いていれば（2 分以内の印があれば）何もしない。
   動いている間に別のファイルが編集されても拾えるよう、変わったファイルが無くなるまで最大 3 回くり返す。"
  [paths all?]
  (let [lock (lock-file paths)]
    (io/make-parents lock)
    (when (and (.exists lock) (> (- (System/currentTimeMillis) (.lastModified lock)) stale-lock-ms))
      (.delete lock))
    (if (.createNewFile lock)
      (try
        (loop [n 0]
          (let [r (warm-once paths all? n)]
            (if (= :again r) (recur (inc n)) r)))
        (finally (.delete lock)))
      (do (println "warm: 別の warm が動いている") 0))))

;; ---- 本体

(defn- run-command
  "解析の結果 a でサブコマンドを動かし、見つからなかった名前の一覧を返す。"
  [a cmd targets {:keys [all? depth to]}]
  (case cmd
    ;; --depth のときは名前をまとめて 1 本の木にする
    "callers" (if depth
                (when-not (callers/cmd-callers-tree a targets depth) targets)
                (let [res (mapv (fn [t] [t (callers/cmd-callers a t)]) targets)
                      bad (map first (remove second res))]
                  (when (< (count bad) (count targets))
                    (println (callers/callers-footer (reduce into #{} (keep second res)))))
                  bad))
    "callees" (if depth
                (when-not (inspect/cmd-callees-tree a targets depth all?) targets)
                (doall (remove #(inspect/cmd-callees a % all?) targets)))
    "def" (doall (remove #(inspect/cmd-def a %) targets))
    "uses" (when-not (inspect/cmd-uses a targets) targets)
    "path" (when-not (path/cmd-path a targets to all?) [to])
    "at" (when-not (inspect/cmd-at a targets) targets)
    "outline" (when-not (inspect/cmd-outline a (first targets)) [(first targets)])))

(defn- run-analyzed
  "解析してサブコマンドを動かし、終了コードを返す。"
  [cmd targets paths opts]
  (if-let [a (analyze cmd (if (= cmd "outline") (take 1 targets) targets) paths (:all? opts))]
    (do (doseq [x (:failed a)]
          (println (str "注意: 解析できないファイル " x "。そのファイルの中の定義と参照は以下に出ていない")))
        (let [bad (run-command a cmd targets opts)]
          (doseq [t bad] (print-not-found cmd t paths a))
          (if (seq bad) 1 0)))
    (do (println "clj-kondo の解析に失敗しました。clj-kondo が PATH にあるか、--path の指定が正しいか確認してください。") 1)))

(defn run
  "本体。引数の文字列の並びを受け取り、終了コードを返す。"
  [args]
  (let [{[cmd & targets] :rest :keys [paths] :as opts} (parse-args args)
        targets (vec (remove str/blank? targets))
        paths (or paths (filter #(.isDirectory (io/file %)) ["src" "test"]))
        missing (seq (remove #(.exists (io/file %)) paths))]
    (cond
      (not (commands cmd))
      (do (println usage) (if cmd 1 0))

      (and (needs-target cmd) (empty? targets))
      (do (println (str "名前を指定してください。例: clj-router " cmd " my-fn")) 1)

      (and (= "path" cmd) (str/blank? (:to opts)))
      (do (println "参照される側を --to で指定してください。例: clj-router path shop.checkout --to shop.price/tax") 1)

      (empty? paths)
      (do (println "解析対象がありません: カレントに src も test もありません。--path <dir> で指定してください。") 1)

      missing
      (do (println (str "パスが存在しません: " (str/join ", " missing) "。--path の指定を確認してください。")) 1)

      (= cmd "warm") (cmd-warm paths (:all? opts))

      :else (run-analyzed cmd targets paths opts))))

(defn -main
  "コマンドの入口。出力は UTF-8 で書く（Windows の端末でも日本語が化けないように）。"
  [& args]
  (let [w (java.io.PrintWriter. (java.io.OutputStreamWriter. System/out "UTF-8") true)
        ew (java.io.PrintWriter. (java.io.OutputStreamWriter. System/err "UTF-8") true)
        code (binding [*out* w *err* ew]
               (try (run args)
                    (catch Exception e (println (str "エラー: " (ex-message e))) 1)
                    (finally (.flush w) (.flush ew))))]
    (System/exit code)))
