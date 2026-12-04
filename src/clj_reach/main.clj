(ns clj-reach.main
  "clj-reach の入口。引数を読み、解析してサブコマンドに渡す。

   clj-reach は Clojure のコードの var の定義と参照を、clj-kondo の analysis から引くコマンド。
   AI エージェントが Bash から呼んで、呼び出し元・参照先・参照の鎖をたどるために作った。"
  (:require [clj-reach.analysis :as analysis]
            [clj-reach.cache :as cache]
            [clj-reach.cmd.callers :as callers]
            [clj-reach.cmd.inspect :as inspect]
            [clj-reach.cmd.path :as path]
            [clj-reach.names :as names]
            [clj-reach.util :as u]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- unquote-arg
  "名前の前後に残った引用符（\" '）を外す。"
  [s]
  (str/replace (str s) #"^[\"']+|[\"']+$" ""))

(defn parse-args
  "引数を {:rest [サブコマンド 名前...] :paths :all? :depth :to :edn?} にする。--path はくり返すと足し合わせる。
   --edn と --format edn は同じ（文章ではなく EDN のデータを出す）。"
  [args]
  (loop [as args, acc {:rest []}]
    (cond
      (empty? as) acc
      (= "--all" (first as)) (recur (rest as) (assoc acc :all? true))
      (= "--edn" (first as)) (recur (rest as) (assoc acc :edn? true))
      (= "--format" (first as)) (recur (drop 2 as) (assoc acc :edn? (= "edn" (str (second as)))))
      (= "--path" (first as)) (recur (drop 2 as) (update acc :paths (fnil into []) (str/split (str (second as)) #",")))
      (= "--depth" (first as)) (recur (drop 2 as) (assoc acc :depth (parse-long (str (second as)))))
      (= "--to" (first as)) (recur (drop 2 as) (assoc acc :to (unquote-arg (second as))))
      :else (recur (rest as) (update acc :rest conj (unquote-arg (first as)))))))

(def ^:private usage
  (str "使い方: clj-reach <サブコマンド> [引数] [--path <dir>[,<dir>]] [--all] [--depth N] [--edn]\n"
       "  def <名前>...              定義のフォームだけを出す（ns/name でも name でもよい。(ns ...) も添える）\n"
       "  callers <名前>...          その var を参照している行の一覧（引数の数・印・原文つき）\n"
       "  callers <名前>... --depth N  呼び出し元を N 段まで、段ごとの関数名で\n"
       "  callees <名前>... [--all]  その関数が参照している var の一覧（既定は clojure.core を省く）\n"
       "  callees <名前>... --depth N  参照先を N 段まで、段ごとに\n"
       "  uses <ns>...               名前空間の定義ごとの参照の数（自 ns・指定した組・外の src・test）\n"
       "  path <参照する側>... --to <参照される側> [--all]  参照の鎖（src だけ）。最短の鎖と届く・届かない。--all で経路すべて\n"
       "  at <ファイル:行>...        その行を囲む定義と、前後 2 行で参照している var\n"
       "  outline [ns名|ファイル]    名前空間ごとの関数名と引数の一覧\n"
       "  impls <名前>...            protocol を実装する型とメソッド／multimethod の defmethod と dispatch 値\n"
       "  kw <:ns/名前>...           名前空間つきキーワードの定義（s/def など）と使用箇所（:ns/* でその ns の全部）\n"
       "  class <クラス>...          Java のクラスの使用箇所（完全な名前か、短い名前）\n"
       "  warm                       結果は出さず、キャッシュだけ作り直す（編集後や REPL の起動時に裏で呼ぶ）\n"
       "対象は既定でカレントの src と test。名前は何個でも 1 回に並べてよい。\n"
       "--edn（--format edn）で、文章の代わりに EDN のデータを 1 つ出す（REPL やほかのプログラムから読む用）。"))

(def ^:private commands
  #{"def" "callers" "outline" "callees" "uses" "path" "at" "warm" "impls" "kw" "class"})

(def ^:private needs-target
  #{"def" "callers" "callees" "uses" "path" "at" "impls" "kw" "class"})

(def ^:private ext-commands
  "protocol の実装・キーワード・Java のクラスの解析（ext のキャッシュ）を読むサブコマンド。"
  #{"impls" "kw" "class"})

(defn- lazy
  "名前空間 clj-reach.<ns-name> の var を、使うときに初めて読み込んで返す。
   impls・kw・class と --edn の名前空間は、callers などの既存のサブコマンドでは読み込まない
   （bb は起動のたびにソースを読むので、読み込む名前空間が増えると 1 回 20 ミリ秒ほど遅くなった）。"
  [ns-name var-name]
  (requiring-resolve (symbol (str "clj-reach." ns-name) var-name)))

(defn- scoped-files
  "def / outline で、解析するファイルを名前空間のファイルだけに絞れるときはそのパスの一覧を返す。
   絞れない（名前空間が指定されない・見つからない）ときは nil で、呼び出し側が全体を解析する。"
  [cmd target paths]
  (when-not (str/blank? target)
    (case cmd
      "def" (when-let [n (and (not (u/keyword-name? target)) (first (names/split-name target)))] (not-empty (analysis/files-for-ns paths n)))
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
    (analysis/load-analysis (analysis/list-source-files paths) true (boolean all?) (contains? ext-commands cmd))))

(defn- print-redirect-warning
  "名前が `-` で終わって見つからないときは、`->` を含む名前の引用符忘れを疑って注意を出す。
   引用符がないとシェルが `>` を出力先の指定と読み、`>` の後ろの名前のファイルが作業フォルダにできるため。
   stdout は `>` でファイルに入ってしまい画面に出ないので、注意は stderr だけに出す。ファイルは消さない。"
  [cmd target]
  (when (and (string? target) (str/ends-with? target "-"))
    (binding [*out* *err*]
      (println (str "注意: `->` を含む名前は引用符で囲んでください（例: clj-reach " cmd " \"my.app/str->int\"）。"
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
    ;; callers・def では、別の種類（キーワード・Java のクラス・var）として見つかる候補も出す（無ければ何も出さない）
    (when (and (#{"callers" "def"} cmd) (seq target))
      (when-let [hints (seq ((lazy "cmd.route" "other-kind-hints") paths false target))]
        (println "別の種類の候補（callers にそのまま渡せる）:")
        (run! println hints)))
    (println "次の手: 名前の綴りを確かめる / ns/name の形で指定する / `clj-reach outline` で名前を探す / --path で対象を広げる")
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
  [paths {:keys [all? edn?]}]
  (let [lock (lock-file paths)
        go (fn []
             (if (.createNewFile lock)
               (try
                 (loop [n 0]
                   (let [r (warm-once paths all? n)]
                     (if (= :again r) (recur (inc n)) r)))
                 (finally (.delete lock)))
               (do (println "warm: 別の warm が動いている") 0)))]
    (io/make-parents lock)
    (when (and (.exists lock) (> (- (System/currentTimeMillis) (.lastModified lock)) stale-lock-ms))
      (.delete lock))
    (if edn?
      ;; --edn では、文章の行をそのまま :lines に入れて 1 つの EDN にする
      (let [code (volatile! nil)
            out (with-out-str (vreset! code (go)))]
        (prn {:command "warm" :lines (str/split-lines out) :exit @code})
        @code)
      (go))))

;; ---- 本体

(defn- route-one
  "callers・def の名前 1 つを、種類で振り分けて出す。show は var として出す関数（見つからなければ nil）。
   普通の var はいつもどおり show だけ（出力も速さも変えない）。protocol・protocol のメソッド・defmulti は後ろに
   実装・defmethod の節を足す。`:` で始まる名前はキーワード、var でないクラス名らしい名前は Java のクラスとして引く。
   {:target :found 見つかったか :var-result show の結果 :footers 足した節の種類} を返す。"
  [a target paths all? show]
  (let [route (fn [f & args] (apply (lazy "cmd.route" f) paths all? args))]
    (if (u/keyword-name? target)
      (let [found (route "keyword-section" target)]
        {:target target :found (boolean found) :footers (when found #{:kw})})
      (if-let [r (show a target)]
        {:target target :found true :var-result r
         :footers (when (and (some u/special-def? (names/find-defs (:defs a) target)) (route "impls-section" target))
                    #{:impls})}
        {:target target :found (boolean (and (u/class-name? target) (route "class-section" target)))}))))

(defn- print-extra-footers
  "振り分けで足した節（実装・defmethod、キーワード）の締めの説明を、種類ごとに 1 回ずつ出す。"
  [res]
  (let [kinds (reduce into #{} (keep :footers res))]
    (when (:impls kinds) (println @(lazy "cmd.extra" "impls-footer")))
    (when (:kw kinds) (println @(lazy "cmd.extra" "kw-footer")))))

(defn- run-command
  "解析の結果 a でサブコマンドを動かし、見つからなかった名前の一覧を返す。"
  [a cmd targets paths {:keys [all? depth to]}]
  (case cmd
    ;; --depth のときは名前をまとめて 1 本の木にする
    "callers" (if depth
                (when-not (callers/cmd-callers-tree a targets depth) targets)
                (let [res (mapv (fn [t] (route-one a t paths all? callers/cmd-callers)) targets)
                      var-res (keep :var-result res)]
                  (when (seq var-res)
                    (println (callers/callers-footer (reduce into #{} var-res))))
                  (print-extra-footers res)
                  (map :target (remove :found res))))
    "callees" (if depth
                (when-not (inspect/cmd-callees-tree a targets depth all?) targets)
                (doall (remove #(inspect/cmd-callees a % all?) targets)))
    "def" (let [res (mapv (fn [t] (route-one a t paths all? inspect/cmd-def)) targets)]
            (print-extra-footers res)
            (map :target (remove :found res)))
    "uses" (when-not (inspect/cmd-uses a targets) targets)
    "path" (when-not (path/cmd-path a targets to all?) [to])
    "at" (when-not (inspect/cmd-at a targets) targets)
    "outline" (when-not (inspect/cmd-outline a (first targets)) [(first targets)])
    ("impls" "kw" "class")
    (let [f (lazy "cmd.extra" (str "cmd-" cmd))
          footer (some-> (lazy "cmd.extra" (str cmd "-footer")) deref)
          bad (doall (remove #(f a %) targets))]
      (when (and footer (< (count bad) (count targets))) (println footer))
      bad)))

(defn- fail
  "前提の誤りを伝えて終了コード 1 を返す。--edn なら {:command :error} の EDN で出す。"
  [opts cmd msg]
  (if (:edn? opts) (prn {:command cmd :error msg}) (println msg))
  1)

(defn- run-analyzed
  "解析してサブコマンドを動かし、終了コードを返す。--edn なら結果を EDN のデータで出す（clj-reach.edn）。"
  [cmd targets paths opts]
  (if-let [a (analyze cmd (if (= cmd "outline") (take 1 targets) targets) paths (:all? opts))]
    (if (:edn? opts)
      ((lazy "edn" "print-result") a cmd targets paths opts)
      (do (doseq [x (:failed a)]
            (println (str "注意: 解析できないファイル " x "。そのファイルの中の定義と参照は以下に出ていない")))
          (let [bad (run-command a cmd targets paths opts)]
            (doseq [t bad] (print-not-found cmd t paths a))
            (if (seq bad) 1 0))))
    (fail opts cmd "clj-kondo の解析に失敗しました。clj-kondo が PATH にあるか、--path の指定が正しいか確認してください。")))

(defn run
  "本体。引数の文字列の並びを受け取り、終了コードを返す。"
  [args]
  (let [{[cmd & targets] :rest :keys [paths] :as opts} (parse-args args)
        targets (vec (remove str/blank? targets))
        paths (or paths (filter #(.isDirectory (io/file %)) ["src" "test"]))
        missing (seq (remove #(.exists (io/file %)) paths))]
    (cond
      (not (commands cmd))
      (if (and cmd (:edn? opts)) (fail opts cmd (str "知らないサブコマンド: " cmd)) (do (println usage) (if cmd 1 0)))

      (and (needs-target cmd) (empty? targets))
      (fail opts cmd (str "名前を指定してください。例: clj-reach " cmd " my-fn"))

      (and (= "path" cmd) (str/blank? (:to opts)))
      (fail opts cmd "参照される側を --to で指定してください。例: clj-reach path shop.checkout --to shop.price/tax")

      (empty? paths)
      (fail opts cmd "解析対象がありません: カレントに src も test もありません。--path <dir> で指定してください。")

      missing
      (fail opts cmd (str "パスが存在しません: " (str/join ", " missing) "。--path の指定を確認してください。"))

      (= cmd "warm") (cmd-warm paths opts)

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
