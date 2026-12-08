(ns eve.atom-block-disk-test
  "FORMAT-DECISIONS §13 on a disk domain (ATOM-BLOCKS-IMPL-PLAN item 6): a disk domain's new atoms are blocks too,
   their commits logged by deltas keyed by block (eve.jlog). The fixture domain test/fixtures/main-slot-domain
   (written by eve 5fd292e, before §13) is a V2 domain — its tries navigate by Murmur3 — so since the XXH3-128 trie
   hash (2026-12-08, ROOT_MAGIC_V3) it is refused by name and left untouched: it pins that refusal. (It pinned, until
   then, that a pre-§13 domain's slot atoms open and write; every such domain is V2, so none can be opened now.)
   JVM and babashka: the fixture is copied with java.nio. A block atom's commit surviving a kill -9 is scripts/jlog-crash.sh's suite (its atoms are blocks now)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [eve.atom :as a]
            [eve.process :as proc]
            [eve.test-scratch :as scratch]
            [eve.deftype-proto.data :as d])
  (:import [java.nio.file Files Paths CopyOption StandardCopyOption]))

(def ^:private scratch-bases (atom []))

(defn- fresh-base [tag]
  (let [b (scratch/unique-base tag)]
    (swap! scratch-bases conj b)
    b))

(use-fixtures :once (fn [f] (try (f) (finally (doseq [b @scratch-bases] (scratch/delete-base! b))))))

(def ^:private fixture-dir "test/fixtures/main-slot-domain")
(def ^:private fixture-name "main-slots")

(defn- copy-fixture!
  "The fixture domain's files copied to base (each <fixture-name><suffix> as <base><suffix>)."
  [base]
  (proc/ensure-parent-dir! base)
  (doseq [f (.listFiles (java.io.File. ^String fixture-dir))
          :let [n (.getName ^java.io.File f)]
          :when (.startsWith n (str fixture-name "."))]
    (Files/copy (.toPath ^java.io.File f)
                (Paths/get (str base (subs n (count fixture-name))) (into-array String []))
                ^"[Ljava.nio.file.CopyOption;" (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))

(defn- open [base] (a/persistent-atom-domain base :coalesc-descriptors 256))

(defn- fixture-bytes
  "Every file of the fixture as copied to base: {suffix bytes}."
  [base]
  (let [dir (.getParentFile (java.io.File. ^String base))
        stem (.getName (java.io.File. ^String base))]
    (into {} (for [f (.listFiles dir)
                   :let [n (.getName ^java.io.File f)]
                   :when (.startsWith n (str stem "."))]
               [(subs n (count stem)) (vec (Files/readAllBytes (.toPath ^java.io.File f)))]))))

(deftest a-murmur-domain-is-refused-by-name-and-left-untouched
  ;; The fixture is a V2 domain (main 5fd292e): its tries navigate by Murmur3. This build's navigate by XXH3-128
  ;; (eve.hamt-util/key-hash, ROOT_MAGIC_V3), so reading it would misplace every key: it is refused, by name,
  ;; before any slab is mapped, and not one byte of it is written.
  (let [base (fresh-base "atom-block-main")]
    (copy-fixture! base)
    (let [before (fixture-bytes base)
          ex (try (open base) nil (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "the open is refused")
      (is (= :eve.atom/murmur-domain (:type (ex-data ex))))
      (is (= [d/ROOT_MAGIC_V2 d/ROOT_MAGIC_V3] [(:actual (ex-data ex)) (:expected (ex-data ex))]))
      (is (re-find #"V2 domain .*Murmur3.*XXH3-128" (str (ex-message ex))))
      (is (= before (fixture-bytes base)) "the refused domain's files are byte for byte as they were")
      (is (< 20 (count before)) "every file of the fixture was compared"))))

(deftest a-disk-domains-atoms-are-blocks-past-the-old-cap
  (let [base (fresh-base "atom-block-disk")
        n 300]
    (let [dom (a/persistent-atom-domain base)
          as (mapv (fn [i] (a/lookup-or-create-mmap-atom! dom (str "many/a" i) i)) (range n))
          holder (a/lookup-or-create-mmap-atom! dom "many/holder" {})]
      (is (every? (fn [x] (some? (a/atom-block x))) as) "every new disk atom is a block (the 256th threw before)")
      (swap! (nth as 299) inc)
      (swap! holder assoc :first (first as) :last (last as))
      (is (= 300 @(:last (a/eve->clj @holder))))
      (a/close-atom-domain! dom))
    (testing "reopened: each atom by its name, and the atoms another atom holds"
      (let [dom (a/persistent-atom-domain base)
            as (mapv (fn [i] (a/lookup-or-create-mmap-atom! dom (str "many/a" i) nil)) (range n))
            h (a/eve->clj @(a/lookup-or-create-mmap-atom! dom "many/holder" nil))]
        (is (= (concat (range 299) [300]) (map deref as)))
        (is (a/same-atom? (first as) (:first h)))
        (is (= 300 @(:last h)))
        (a/close-atom-domain! dom)))))
