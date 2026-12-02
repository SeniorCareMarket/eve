(ns eve.nbb-disk-domain-test
  "nbb: a disk (mmap) domain opened, swapped and read — eve types in the value (eve.sorted's sorted set) — in this
   process, across a reopen, and from a fresh nbb process that loads eve's types before any slab exists, as test/coop's
   nbb worker does. That load died until 2026-12-02: the nbb arm of eve.types-js captured each eve type's object with
   (type (T__new nil ...)), SCI's type calls the instance's meta, and EveSortedMap's meta reads its live field root at
   the instance's offset — nil — so resolve-dv! met class 0 with no DataView (this process, whose runner installs the
   module slabs first, read garbage at class 0 block 0 instead).

     bb test:nbb eve.nbb-disk-domain-test        (from eve/: the child loads eve's addon from build/Release)"
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nbb.classpath :as ncp]
            [eve.atom :as a]
            [eve.core :as e]
            [eve.sorted :as so]
            [eve.test-scratch :as scratch]))

(def ^:private bases (atom []))

(defn- fresh-base []
  (let [b (scratch/unique-base "nbb-disk")]
    (swap! bases conj b)
    b))

(use-fixtures :once (fn [f] (try (f) (finally (doseq [b @bases] (scratch/delete-base! b))))))

(defn- snapshot "What a value holds, as plain data." [v]
  {:n (:n v) :members (vec (e/seq (:members v)))})

(defn- with-main-atom
  "(f x) with x the atom eve/main of the disk domain at base, opened for the call and closed after it."
  [base f]
  (let [d (a/persistent-atom-domain base)
        x (a/persistent-atom {:id :eve/main :persistent base} nil)]
    (try (f x) (finally (a/close-atom-domain! d)))))

(deftest a-disk-domain-swaps-and-reads
  (let [base (fresh-base)]
    (with-main-atom base
      (fn [x]
        (swap! x (fn [_] {:n 1 :members (so/sorted-set "b" "a")}))
        (swap! x (fn [m] (-> m (update :n inc) (update :members e/conj "c"))))
        (is (= {:n 2 :members ["a" "b" "c"]} (snapshot @x)))))
    (testing "reopened: the domain's files hold what was written"
      (with-main-atom base (fn [x] (is (= {:n 2 :members ["a" "b" "c"]} (snapshot @x))))))))

(defn- child-script
  "nbb_disk_domain_child.cljs, found on this process's classpath."
  []
  (let [fs (js/require "fs")]
    (some (fn [root] (let [p (str root "/eve/runner/nbb_disk_domain_child.cljs")] (when (.existsSync fs p) p)))
          (str/split (ncp/get-classpath) (re-pattern (.-delimiter (js/require "path")))))))

(defn- run-child!
  "The child script in a fresh nbb process on this one's classpath, from this one's working directory:
   {:exit :out :err}."
  [& args]
  (let [r (.spawnSync (js/require "child_process") (.-execPath js/process)
                      (clj->js (into [(aget (.-argv js/process) 1) "--classpath" (ncp/get-classpath) (child-script)] args))
                      #js {:encoding "utf8" :cwd (.cwd js/process)})]
    {:exit (.-status r) :out (str (.-stdout r)) :err (str (.-stderr r) (some-> (.-error r) .-message))}))

(deftest a-fresh-nbb-process-joins-swaps-and-reads
  (let [base (fresh-base)]
    (with-main-atom base (fn [x] (swap! x (fn [_] {:n 1 :members (so/sorted-set "a")}))))
    (is (some? (child-script)) "the child script is on the classpath")
    (let [{:keys [exit out err]} (run-child! base "b")]
      (is (= 0 exit) (str "the child exited " exit "\n" err out))
      (is (= {:n 2 :members ["a" "b"]} (some-> out str/split-lines first edn/read-string))
          "the child read its own write"))
    (testing "this process reads the child's write"
      (with-main-atom base (fn [x] (is (= {:n 2 :members ["a" "b"]} (snapshot @x))))))))
