(ns clj-router.names
  "利用者が渡した名前（ns/name や name、名前空間名）を定義に結びつける。見つからないときの候補も出す。"
  (:require [clj-router.util :as u]
            [clojure.string :as str]))

(defn split-name
  "\"ns/name\" なら [ns name]、\"name\" なら [nil name]。"
  [s]
  (if-let [[_ n nm] (re-matches #"(.+?)/(.+)" s)]
    (if (= s "/") [nil s] [n nm])
    [nil s]))

(defn find-defs
  "名前（ns/name または name）に合う var 定義を全部返す。"
  [defs target]
  (let [[n nm] (split-name target)]
    (filter #(and (= nm (str (:name %))) (or (nil? n) (= n (str (:ns %))))) defs)))

(def ^:private max-suggestions
  "見つからないときに出す候補の最大数。"
  5)

(defn- name-rank
  "候補の並び順。同じ名前空間（target に ns が付いているとき）を先に、次に前方一致、次に名前の短い順。"
  [n q d dn]
  [(if (and n (= n (str (:ns d)))) 0 1)
   (if (str/starts-with? dn q) 0 1)
   (count dn)])

(defn suggest-names
  "部分一致する var 名の候補を最大 5 件、ns/name の文字列で返す。"
  [defs target]
  (let [[n nm] (split-name target)
        q (str/lower-case nm)]
    (->> defs
         (keep (fn [d]
                 (let [dn (str/lower-case (str (:name d)))]
                   (when (or (str/includes? dn q)
                             (and (>= (count dn) 3) (str/includes? q dn)))
                     {:fq (u/fq (:ns d) (:name d)) :rank (name-rank n q d dn)}))))
         (sort-by :rank)
         (map :fq)
         distinct
         (take max-suggestions))))

(defn suggest-nss
  "部分一致する名前空間名（またはファイル名）の候補を最大 5 件返す。"
  [nss target]
  (let [q (str/lower-case (u/norm-path target))]
    (->> nss
         (filter #(or (str/includes? (str/lower-case (str (:name %))) q)
                      (str/includes? (str/lower-case (u/norm-path (:filename %))) q)))
         (map #(str (:name %)))
         distinct
         (sort-by count)
         (take max-suggestions))))

(defn print-suggestions
  "見つからなかったとき、候補があれば「もしかして」の行を出す。"
  [cands]
  (when (seq cands)
    (println "もしかして:")
    (doseq [c cands] (println (str "  " c)))))
