(ns eve.atom-block-test
  "FORMAT-DECISIONS §13 (the operator, 2026-12-01/02): an atom is a slab block (tag 0x21) of its domain, so a domain
   holds any number of atoms and an atom can be stored in another atom's value as a reference like any other —
   allocated, counted by the tally and reclaimed the same ways. A named atom is kept alive for good by its domain's
   registry; an anonymous one by its host object, until the host GC lets it go (unless a value holds it first).
   Pointers never leak between domains: a store refuses another domain's atom. Written once over eve's public API, so
   every host runs it (doc/unification/ATOM-BLOCKS-IMPL-PLAN.md, Tests)."
  (:refer-clojure :exclude [swap! reset!])
  (:require [clojure.test :as t :refer [deftest is testing use-fixtures]]
            [eve.alpha :as e]
            [eve.host :refer [swap! reset!]]
            ;; clojerl resolves a fn's return hint in its caller's namespace (alloc/decode-class-idx's ^long)
            #?(:clje [eve.host :refer [long double bytes shorts ints longs floats doubles objects booleans]])
            [eve.atom :as ea]
            [eve.tally :as tally]
            [eve.gc :as egc]
            [eve.deftype-proto.alloc :as alloc]
            [eve.deftype-proto.data :as d]
            #?@(:lpy [] :default [[eve.view :as view]])))

;; The counts below are read with no view holding a pin of its own: in read-end :gc (B) a swap!'s discarded answer
;; holds its pin until the host GC collects it, and a held pin keeps every flush from freeing (eve.tally-test states
;; the same premise). Read-end :commit (C) is the premise; the fixture runs the namespace in it.
#?(:lpy nil
   ;; ClojureScript: a namespace with an async test (the GC test below) takes its fixtures as a map
   :cljs (let [mode (volatile! nil)]
           (use-fixtures :once {:before (fn [] (vreset! mode (view/read-end-mode)) (view/set-read-end! :commit))
                                :after (fn [] (view/set-read-end! @mode))}))
   :default (use-fixtures :once
              (fn [f]
                (let [mode (view/read-end-mode)]
                  (view/set-read-end! :commit)
                  (try (f) (finally (view/set-read-end! mode)))))))

(defn- ds-of [a] (ea/-domain-state a))
(defn- flush! [a] (#'ea/flush-zero-queue! (ds-of a)))

(defn- refusal
  "The message f's refusal carries, or nil when f returns. (The try answers a keyword when f returns, never a literal
   nil: ClojureScript's compiler infers a fn whose try body ends in nil to answer nil, and folds (str x) of its result
   to \"\".)"
  [f]
  (let [r (try (f) ::returned
               (catch #?(:cljs :default :cljr Exception :lpy python/Exception :glj go/any :jank jank.runtime.object_ref
                         :default Throwable) ex
                 (or (ex-message ex) (str ex))))]
    (when-not (= r ::returned) r)))

;; ---------------------------------------------------------------------------
;; Many atoms: nothing bounds a domain's atoms but its slab
;; ---------------------------------------------------------------------------

(def ^:private N 100000)

(deftest a-hundred-thousand-named-atoms-in-one-domain
  ;; every eve domain capped at 255 atoms before §13 (MEASURED 2026-12-01 on main: the 256th (e/atom v) threw
  ;; "mmap-atom: no free atom slot"); a named in-process atom is now a block of the one default heap domain
  (let [as (mapv (fn [i] (e/atom (keyword "ab" (str "a" i)) i)) (range N))
        sio (ea/atom-sio (first as))]
    (is (= N (count as)))
    (is (every? (fn [a] (identical? sio (ea/atom-sio a))) as) "every named in-process atom is the one default domain's")
    (is (every? (fn [a] (some? (ea/atom-block a))) as) "each is a block")
    (is (= [] (into [] (comp (keep-indexed (fn [i a] (when-not (= i @a) [i @a]))) (take 5)) as))
        "each reads back what it was made with")
    (testing "a name opens the atom it names"
      (is (= 4242 @(e/atom :ab/a4242 :ignored)))
      (is (ea/same-atom? (nth as 4242) (e/atom :ab/a4242 nil))))
    (testing "and each one writes"
      (swap! (nth as 99999) inc)
      (is (= 100000 @(nth as 99999)))
      (is (= 99998 @(nth as 99998))))))

(deftest anonymous-atoms-past-the-old-cap
  (let [as (mapv (fn [i] (e/atom i)) (range 1000))]
    (is (= (vec (range 1000)) (mapv deref as)))
    (is (every? (fn [a] (some? (ea/atom-block a))) as))))

;; ---------------------------------------------------------------------------
;; The operator's case
;; ---------------------------------------------------------------------------
;; (Lookups here are eve.alpha's get, the vocabulary every eve value answers on every host: on babashka a value read
;; out of an atom can be a FrozenValue, which answers get but not a keyword called on it — the same on the parent
;; tree, 5fd292e, MEASURED 2026-12-02.)

(deftest the-operators-case-shares-and-does-not-throw
  ;; "(def a (e/atom ::a {:maps [{:x 1}]})) (def b (e/atom ::b [])) (swap! b conj (first (:maps @a))) — That should be
  ;; the default domain ... So, that should 'just work' and not throw, on all eve targets." (2026-12-01)
  (let [a (e/atom ::a {:maps [{:x 1}]})
        b (e/atom ::b [])]
    (is (nil? (refusal (fn [] (swap! b conj (first (e/get @a :maps)))))) "the store does not throw")
    (is (identical? (ea/atom-sio a) (ea/atom-sio b)) "two named in-process atoms are one domain")
    (is (= 1 (count @b)))
    (is (= 1 (e/get (first @b) :x)) "b holds {:x 1}")
    #?(:lpy nil :default (is (= [{:x 1}] (d/eve->clj @b))))
    (testing "and a's value is unchanged"
      (is (= 1 (e/get (first (e/get @a :maps)) :x))))))

;; ---------------------------------------------------------------------------
;; An atom in an atom: a reference like any other
;; ---------------------------------------------------------------------------

(deftest an-atom-stored-in-an-atom-is-a-counted-reference
  (let [parent (e/atom {})
        child (e/atom {:n 1})
        sio (ea/atom-sio parent)
        blk (ea/atom-block child)]
    (is (identical? sio (ea/atom-sio child)) "both in the default domain")
    (is (some? blk))
    (is (zero? (alloc/decode-class-idx blk)) "an atom is one class-0 (32-byte) block")
    (is (pos? (tally/count-of sio blk)) "its handle holds it")
    ;; a write lets its old value go by parking it; the flush frees it and lets go what it held (eve.tally): the counts
    ;; are read after a flush
    (let [c0 (tally/count-of sio blk)
          r1 (swap! parent assoc :child child)
          _ (flush! parent)
          c1 (tally/count-of sio blk)
          r2 (swap! parent dissoc :child)
          _ (flush! parent)
          c2 (tally/count-of sio blk)]
      (is (<= 1 (- c1 c0)) "storing it raises its count")
      (is (= 1 (- c1 c2)) "the parent's value is one holder: the dissoc lets exactly that count go")
      ;; (r1 may hold a handle decoded from the answer: kept reachable until here, so the arithmetic above is exact)
      (is (some? r1))
      (is (some? r2)))
    (testing "read back out, it is the same atom"
      (swap! parent assoc :child child)
      (let [c (e/get @parent :child)]
        (is (ea/same-atom? c child))
        (swap! c update :n inc)
        (is (= 2 (e/get @child :n)) "a swap through the handle read out of the parent is the child's")
        (swap! child update :n inc)
        (is (= 3 (e/get @(e/get @parent :child) :n)) "and the child's swap is seen through the parent")))
    (testing "an atom can be another atom's whole value"
      (let [holder (e/atom nil)]
        (reset! holder child)
        (is (ea/same-atom? child @holder))
        (is (= 3 (e/get @@holder :n)))))
    (testing "an atom made inside a swap! is made in that swap's domain and stored there"
      (swap! parent assoc :made (e/atom {:inner true}))
      (let [m (e/get @parent :made)]
        (is (identical? sio (ea/atom-sio m)))
        (is (true? (e/get @m :inner)))))))

;; ---------------------------------------------------------------------------
;; Freed by the tally: an anonymous atom after the host GC, and its value with it
;; ---------------------------------------------------------------------------

(defn- make-and-store!
  "An anonymous atom holding a vector, stored under :k in parent and then let go from parent: its block and its root's
   block (no handle to it escapes this fn)."
  [parent]
  (let [x (e/atom [1 2 3])
        blk (ea/atom-block x)
        root (second (ea/version x))]
    (swap! parent assoc :k x)
    (swap! parent dissoc :k)
    [blk root]))

(defn- collected?
  "One collection by the host GC and the releases it ran, then a's flush: true when no block of offs is allocated."
  [a offs]
  (egc/collect!)
  (egc/sweep!)
  (flush! a)
  (flush! a)
  (not-any? (fn [o] (alloc/allocated? (ea/atom-sio a) o)) offs))

#?(:cljs
   (deftest an-anonymous-atom-is-freed-after-the-host-gc
     ;; FinalizationRegistry runs its releases between jobs: the test yields to the event loop between collections
     (if-not (and (egc/available?) (egc/can-collect?))
       (is true "this host cannot force a collection from a test")
       (let [parent (e/atom {})
             offs (make-and-store! parent)]
         (is (every? (fn [o] (alloc/allocated? (ea/atom-sio parent) o)) offs) "held by its handle until the GC")
         (t/async done
                  (let [tries (volatile! 0)]
                    (letfn [(step []
                              (if (collected? parent offs)
                                (do (is true) (done))
                                (if (< (vswap! tries inc) 200)
                                  (js/setTimeout step 20)
                                  (do (is false "the atom and its value were not freed after 200 collections")
                                      (done)))))]
                      (js/setTimeout step 0)))))))
   :default
   (deftest an-anonymous-atom-is-freed-after-the-host-gc
     (if-not (and (egc/available?) (egc/can-collect?))
       (is true "this host cannot force a collection from a test")
       (let [parent (e/atom {})
             offs (make-and-store! parent)]
         (is (every? (fn [o] (alloc/allocated? (ea/atom-sio parent) o)) offs) "held by its handle until the GC")
         (is (loop [i 0]
               (cond (collected? parent offs) true
                     (< i 100) (recur (inc i))
                     :else false))
             "the anonymous atom's block and its value's are freed once the GC collected its handle")))))

;; ---------------------------------------------------------------------------
;; No pointer leaks between domains
;; ---------------------------------------------------------------------------

(deftest an-atom-is-refused-in-another-domains-value
  (let [other (ea/atom-domain {})
        x (e/atom {:n 1})]
    (testing "a default-domain atom stored into another domain's value"
      (let [refused (refusal (fn [] (swap! other assoc :x x)))]
        (is (some? refused))
        (is (re-find #"different slab domain" (str refused)) (str "refused with: " refused))))
    (testing "an atom made in another domain stored into a default-domain atom"
      (swap! other (fn [m] (assoc m :inner (e/atom 7))))
      (let [inner (e/get @other :inner)
            holder (e/atom {})]
        (is (= 7 @inner))
        (is (not (identical? (ds-of inner) (ds-of holder))))
        (let [refused (refusal (fn [] (swap! holder assoc :y inner)))]
          (is (some? refused))
          (is (re-find #"different slab domain" (str refused)) (str "refused with: " refused)))))))

(deftest an-atom-does-not-cross-an-io-edge
  (let [x (e/atom 1)
        refused (refusal (fn [] (eve.flat.chunk/pack {:a x})))]
    (is (some? refused))
    (is (re-find #"atom" (str refused)) (str "refused with: " refused))))
