(ns eve.atom-block-disk-test
  "FORMAT-DECISIONS §13 on a disk domain (ATOM-BLOCKS-IMPL-PLAN item 6): a disk domain's new atoms are blocks too,
   their commits logged by deltas keyed by block (eve.jlog) — and a domain written before §13, whose atoms are slots
   of its root's table, opens and writes as it did, its new atoms blocks beside its slots. The fixture domain is
   test/fixtures/main-slot-domain (written by eve 5fd292e, before §13). JVM and babashka: the fixture is copied with
   java.nio. A block atom's commit surviving a kill -9 is scripts/jlog-crash.sh's suite (its atoms are blocks now)."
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

(defn- refusal [f]
  (try (f) nil (catch Throwable ex (or (ex-message ex) (str ex)))))

(deftest a-domain-written-before-the-blocks-opens-and-writes
  (let [base (fresh-base "atom-block-main")]
    (copy-fixture! base)
    (let [dom (open base)
          x (a/lookup-or-create-mmap-atom! dom "fixture/a" nil)
          y (a/lookup-or-create-mmap-atom! dom "fixture/b" nil)]
      (testing "its atoms are the slots main made, with main's values"
        (is (= [1 2] [(a/-atom-slot-idx x) (a/-atom-slot-idx y)]))
        (is (nil? (a/atom-block x)))
        (is (= {:n 2 :tags [:x :y]} (a/eve->clj @x)))
        (is (= [1 2 3] (a/eve->clj @y))))
      (testing "they write"
        (swap! x update :n inc)
        (is (= 3 (:n (a/eve->clj @x)))))
      (testing "a new atom is a block beside them, and a slot's value may hold it"
        (let [z (a/lookup-or-create-mmap-atom! dom "fixture/c" {:made :here})]
          (is (some? (a/atom-block z)))
          (swap! y conj z)
          (is (= 4 (count (a/eve->clj @y))))
          (is (a/same-atom? z (nth (a/eve->clj @y) 3)))))
      (testing "a slot atom is the domain's root, never a value"
        (is (re-find #"not a value|cannot be stored" (str (refusal (fn [] (swap! y conj x)))))))
      (a/close-atom-domain! dom))
    (testing "reopened, every write is there"
      (let [dom (open base)
            x (a/lookup-or-create-mmap-atom! dom "fixture/a" nil)
            y (a/lookup-or-create-mmap-atom! dom "fixture/b" nil)
            z (a/lookup-or-create-mmap-atom! dom "fixture/c" nil)
            v (a/eve->clj @y)]
        (is (= {:n 3 :tags [:x :y]} (a/eve->clj @x)))
        (is (= [1 2 3] (subvec v 0 3)))
        (is (a/same-atom? z (nth v 3)))
        (is (= {:made :here} (a/eve->clj @(nth v 3))))
        (a/close-atom-domain! dom)))))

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
