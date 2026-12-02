;; nbb_disk_domain_child.cljs — eve.nbb-disk-domain-test's second process: a fresh nbb that loads eve's types before
;; any slab exists (as test/coop's nbb worker does), then joins the disk domain at <base>, conjoins <member> onto the
;; sorted set at :members of the atom eve/main, increments :n, and prints what it then reads.
;;
;;   nbb --classpath <the test's classpath> <eve>/test/eve/runner/nbb_disk_domain_child.cljs <base> <member>
;;
;; Run from eve/: eve.region loads eve's addon (build/Release) from the working directory.
(ns eve.runner.nbb-disk-domain-child
  (:require [eve.atom :as a]
            [eve.core :as e]
            ;; an eve type whose IMeta reads a live field (EveSortedMap's root), loaded with no slab installed: until
            ;; 2026-12-02 its load read eve memory at a nil offset and died in resolve-dv! (eve.types-js)
            [eve.sorted]))

(let [[base member] *command-line-args*
      d (a/persistent-atom-domain base)
      x (a/persistent-atom {:id :eve/main :persistent base} nil)]
  (swap! x (fn [m] (-> m (update :n inc) (update :members e/conj member))))
  (let [v @x]
    (println (pr-str {:n (:n v) :members (vec (e/seq (:members v)))})))
  (a/close-atom-domain! d))
