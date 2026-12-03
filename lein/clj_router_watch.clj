;; clj-router のキャッシュを、nREPL（lein repl）の起動と一緒に温め、REPL が動いている間は src・test の変更を
;; 見張って温め直す。Leiningen の :injections から load-file で読み込む（~/.lein/profiles.clj の :user か、project.clj）。
;;   :injections [(let [f (java.io.File. "<このリポジトリを置いた場所>/lein/clj_router_watch.clj")]
;;                  (when (.exists f) (load-file (.getPath f))))]
;; - 読み込みはすぐ終わる（スレッドを起こすだけ）。REPL の起動を待たせない。
;; - 起動時に 1 回 `clj-router warm` を裏で走らせる。そのあと WatchService で src・test を見張り、
;;   .clj・.cljc・.cljs・.edn・.bb が変わったら、変更が 1 秒止むのを待って（最長 5 秒）まとめて warm する。
;;   git の切り替えやエディタでの編集でも、キャッシュが古いまま残らない。
;; - スレッドはデーモンなので、REPL（JVM）を止めると見張りも止まる。
;; - bb が無い・warm が失敗した・見張りを始められない、のどれでも REPL には影響しない（例外はすべてここで止め、
;;   理由をプロジェクトの .clj-router/watch.log に 1 行書く）。温められなくても、clj-router は呼ばれたときに
;;   変わったファイルを解析し直すので、結果は正しい（そのぶん遅くなるだけ）。
;; - clj-router の本体は、このファイルの 1 つ上のフォルダの src を使う（bb -cp <リポジトリ>/src -m clj-router.main）。
(ns clj-router-watch
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file FileSystems Path StandardWatchEventKinds WatchService Files LinkOption)
           (java.util.concurrent TimeUnit)))

(def ^:private watched-exts
  "変わったら warm するファイルの拡張子。"
  #{"clj" "cljc" "cljs" "edn" "bb"})

(def ^:private quiet-ms
  "最後の変更からこれだけ静かになったら warm する（git の切り替えのような連続した変更をまとめる）。"
  1000)

(def ^:private max-wait-ms
  "変更が続いても、最初の変更からこれだけたったら warm する。"
  5000)

(def ^:private src-dir
  "clj-router の本体の src フォルダ（load-file のときの *file* から決める）。"
  (some-> *file* io/file .getAbsoluteFile .getParentFile .getParentFile (io/file "src") str))

(def ^:private root
  "プロジェクトの根（REPL の作業フォルダ）。"
  (io/file (System/getProperty "user.dir")))

(defonce ^:private state
  ;; :running warm が動いているか / :pending 動いている間に変更があったか / :watcher WatchService
  (atom {:running false :pending false :watcher nil}))

(defn- log!
  "理由を .clj-router/watch.log に 1 行書く。書けなくても黙って続ける。"
  [& parts]
  (try
    (let [f (io/file root ".clj-router" "watch.log")]
      (io/make-parents f)
      (spit f (str (java.time.LocalDateTime/now) " " (str/join " " parts) "\n") :append true))
    (catch Throwable _ nil)))

(defn- run-warm!
  "clj-router warm を走らせて終わるのを待つ（このスレッドの中だけで待つ）。出力は捨てる。"
  []
  (try
    (let [pb (doto (ProcessBuilder. ^java.util.List ["bb" "-cp" src-dir "-m" "clj-router.main" "warm"])
               (.directory root)
               (.redirectErrorStream true)
               (.redirectOutput java.lang.ProcessBuilder$Redirect/DISCARD))
          code (.waitFor (.start pb))]
      (when-not (zero? code)
        (log! "warm が失敗（終了コード" code "）。clj-router を直接呼ぶと理由が出る（構文の誤りなど）")))
    (catch Throwable e (log! "warm を起動できない:" (.getMessage e)))))

(defn- daemon!
  "f をデーモンのスレッドで走らせる（REPL の終了を引き止めない。future は引き止めうるので使わない）。"
  [nm f]
  (doto (Thread. ^Runnable f ^String nm) (.setDaemon true) (.start)))

(defn- next-run?
  "warm を続けるか。:pending が立っていれば下ろして true、無ければ :running を下ろして false。"
  []
  (locking state
    (if (:pending @state)
      (do (swap! state assoc :pending false) true)
      (do (swap! state assoc :running false) false))))

(defn- request-warm!
  "warm を頼む。動いていなければ始め、動いていれば、終わったあとにもう 1 回走らせる印を付ける。同時には 1 つだけ。"
  []
  (when (locking state
          (if (:running @state)
            (do (swap! state assoc :pending true) false)
            (do (swap! state assoc :running true) true)))
    (daemon! "clj-router-warm"
             #(try (loop [] (run-warm!) (when (next-run?) (recur)))
                   (catch Throwable e (swap! state assoc :running false) (log! "warm のスレッドが止まった:" (.getMessage e)))))))

(defn- register-tree!
  "dir の下のフォルダを全部 ws に登録する。"
  [^WatchService ws ^java.io.File dir]
  (doseq [^java.io.File d (filter #(.isDirectory ^java.io.File %) (file-seq dir))]
    (.register (.toPath d) ws (into-array [StandardWatchEventKinds/ENTRY_CREATE
                                           StandardWatchEventKinds/ENTRY_MODIFY
                                           StandardWatchEventKinds/ENTRY_DELETE]))))

(defn- source-event?
  "変更のイベントが見張る拡張子のファイルか。"
  [^java.nio.file.WatchEvent ev]
  (let [n (str (.context ev))]
    (contains? watched-exts (str/lower-case (or (second (re-find #"\.([A-Za-z]+)$" n)) "")))))

(defn- handle-key!
  "WatchKey のイベントを読み、ソースの変更があれば true。新しいフォルダは登録する。"
  [^WatchService ws key]
  (let [dir ^Path (.watchable ^java.nio.file.WatchKey key)
        evs (.pollEvents ^java.nio.file.WatchKey key)
        changed? (some source-event? evs)]
    (doseq [^java.nio.file.WatchEvent ev evs
            :let [p (.resolve dir ^Path (.context ev))]
            :when (and (= StandardWatchEventKinds/ENTRY_CREATE (.kind ev))
                       (Files/isDirectory p (make-array LinkOption 0)))]
      (register-tree! ws (.toFile p)))
    (.reset ^java.nio.file.WatchKey key)
    changed?))

(defn- drain-burst!
  "続けて来る変更をまとめる。quiet-ms の間なにも来ないか、t0 から max-wait-ms たったら戻る。"
  [^WatchService ws t0]
  (loop []
    (let [k2 (.poll ws quiet-ms TimeUnit/MILLISECONDS)]
      (when (and k2 (< (- (System/currentTimeMillis) t0) max-wait-ms))
        (handle-key! ws k2)
        (recur)))))

(defn- watch-loop!
  "変更を待ち、静かになったら（最長 max-wait-ms で）warm を頼む。WatchService が閉じたら終わる。"
  [^WatchService ws]
  (try
    (loop []
      (when (handle-key! ws (.take ws))
        (drain-burst! ws (System/currentTimeMillis))
        (request-warm!))
      (recur))
    (catch java.nio.file.ClosedWatchServiceException _ nil)
    (catch InterruptedException _ nil)
    (catch Throwable e (log! "見張りが止まった:" (.getMessage e)))))

(defn start!
  "起動時の warm と、src・test の見張りを始める。すでに始めていれば何もしない。何があっても例外を外に出さない。"
  []
  (try
    (let [dirs (filter #(.isDirectory ^java.io.File %) [(io/file root "src") (io/file root "test")])]
      (when (and src-dir (seq dirs) (nil? (:watcher @state)))
        (request-warm!)
        (let [ws (.newWatchService (FileSystems/getDefault))]
          (swap! state assoc :watcher ws)
          (doseq [d dirs] (register-tree! ws d))
          (daemon! "clj-router-watch" #(watch-loop! ws)))))
    (catch Throwable e (log! "見張りを始められない:" (.getMessage e)))))

(defn stop!
  "見張りを止める（REPL を止めれば自然に止まるので、ふだんは呼ばなくてよい）。"
  []
  (when-let [^WatchService ws (:watcher @state)]
    (.close ws)
    (swap! state assoc :watcher nil)))

(start!)
