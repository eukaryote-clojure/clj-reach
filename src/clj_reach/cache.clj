(ns clj-reach.cache
  "解析結果のキャッシュ（一時フォルダに置く JSON）。

   解析結果は「ソースファイル 1 つにつき 4 つの JSON」で置く。
     *.def.json  定義と名前空間（def / outline が読む。小さい）
     *.use.json  clojure.core 以外の参照（callers / callees が読む）
     *.core.json clojure.core の参照（callees --all だけが読む）
     *.ext.json  protocol の実装・名前空間つきキーワード・Java のクラスの使用（impls / kw / class だけが読む）
   各ファイルに「正規化したパス・更新時刻・大きさ・プロジェクトの設定の更新時刻・clj-kondo の版」を添え、
   変わったファイルだけを解析し直す。clj-kondo は 1 つのファイルの参照を、そのファイル自身の
   ns フォーム（:require の別名・:refer）で解決するので、ほかのファイルが変わっても結果は変わらない。
   例外は :refer :all / use による取り込みで、その名前空間の定義が変わったときは参照先の解決が変わりうる。

   全体を読むとき用に、全ファイルの解析結果を 1 つにまとめた JSON（まとめのキャッシュ）も置く。"
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def cache-version
  "キャッシュの形式の版。形式を変えたら上げる。上げると古いキャッシュは使われない。"
  "2")

(def ^:private cache-dir-env
  "キャッシュの置き場所を変える環境変数の名前。"
  "CLJ_REACH_CACHE_DIR")

(defn cache-dir
  "キャッシュを置くフォルダ。環境変数 CLJ_REACH_CACHE_DIR があればその下、無ければ一時フォルダの下。
   形式の版ごとにフォルダを分ける（版の違う clj-reach を同時に使っても、互いのキャッシュを壊さない）。"
  ^java.io.File []
  (let [base (or (not-empty (System/getenv cache-dir-env)) (System/getProperty "java.io.tmpdir"))]
    (io/file base (str "clj-reach-cache-v" cache-version))))

(def ^:private config-stamp
  "プロジェクトの .clj-kondo/config.edn の更新時刻。設定が変わったらキャッシュを使わない。1 回の実行で 1 度だけ調べる。"
  (delay (let [f (io/file ".clj-kondo" "config.edn")]
           (if (.exists f) (.lastModified f) 0))))

(def ^:private kondo-version
  "clj-kondo の版（`clj-kondo --version` の出力）。版が変わると解析の結果も変わりうるので stamp に入れる。
   1 回の実行で 1 度だけ調べる。取れなければ \"?\"。"
  (delay (try (str/trim (str (:out (p/shell {:out :string :err :string :continue true} "clj-kondo" "--version"))))
              (catch Exception _ "?"))))

(defn file-stamp
  "ファイルの状態（キャッシュが有効かの判定に使う）。解析の前に取る。"
  [^java.io.File f]
  {:v cache-version :kondo @kondo-version :path (.getCanonicalPath f)
   :mtime (.lastModified f) :size (.length f) :cfg @config-stamp})

(defn- entry-file
  "キャッシュ 1 つのファイル。kind は \"def\" \"use\" \"core\"。"
  ^java.io.File [stamp kind]
  (io/file (cache-dir) (str "f" (Integer/toHexString (hash (str/lower-case (:path stamp)))) "." kind ".json")))

(defn- read-json
  "f の JSON を読み、:stamp が stamp と一致するときだけ返す。無い・壊れている・一致しないときは nil。"
  [^java.io.File f stamp]
  (try (when (.exists f)
         (let [e (json/parse-string (slurp f :encoding "UTF-8") true)]
           (when (= stamp (:stamp e)) e)))
       (catch Exception _ nil)))

(defn write-json!
  "data を JSON で f に書く。一時ファイルに書いてから置き換える（同時に書いても壊れない）。
   キャッシュなので、失敗しても黙って続ける（次回に作り直される）。"
  [^java.io.File f data]
  (try
    (let [tmp (io/file (cache-dir) (str (.getName f) "." (System/nanoTime) ".tmp"))]
      (io/make-parents f)
      (spit tmp (json/generate-string data) :encoding "UTF-8")
      (java.nio.file.Files/move (.toPath tmp) (.toPath f)
                                (into-array java.nio.file.CopyOption
                                            [java.nio.file.StandardCopyOption/REPLACE_EXISTING])))
    (catch Exception _ nil)))

(defn write-entry!
  "ファイルごとのキャッシュを書く。"
  [stamp kind data]
  (write-json! (entry-file stamp kind) (assoc data :stamp stamp)))

(defn kinds-needed
  "どのキャッシュが要るか。with-usages? が偽なら定義だけ。"
  ([with-usages? with-core?] (kinds-needed with-usages? with-core? false))
  ([with-usages? with-core? with-ext?]
   (cond-> ["def"] with-usages? (conj "use") with-core? (conj "core") with-ext? (conj "ext"))))

(defn read-kinds
  "stamp のキャッシュを kinds について読み、全部そろえば {kind エントリ} を返す。1 つでも欠ければ nil。"
  [stamp kinds]
  (let [es (map #(read-json (entry-file stamp %) stamp) kinds)]
    (when (every? some? es) (zipmap kinds es))))

;; ---- まとめのキャッシュ（callers などが全体を読むとき）
;; ファイルごとのキャッシュを 100 個ほど読むと約 1 秒かかるので、全体の解析結果を 1 つの JSON にまとめて置く。
;; 全ファイルの [パス 更新時刻 大きさ] の一覧が今と一致するときだけ使う。

(defn agg-file
  "まとめのキャッシュのファイル。作業フォルダ・読むキャッシュの種類・ファイルの一覧ごとに別。"
  ^java.io.File [files kinds]
  (io/file (cache-dir)
           (str "agg-" (Integer/toHexString (hash [(System/getProperty "user.dir") kinds
                                                   (mapv #(.getPath ^java.io.File %) files)])) ".json")))

(defn agg-stamp
  "まとめのキャッシュが有効かの判定に使う、全ファイルの状態。"
  [files]
  {:v cache-version :kondo @kondo-version :cfg @config-stamp
   :files (mapv (fn [^java.io.File f] [(.getPath f) (.lastModified f) (.length f)]) files)})

(defn read-agg
  "まとめのキャッシュ af を読む。stamp が一致しなければ nil。"
  [af stamp]
  (read-json af stamp))
