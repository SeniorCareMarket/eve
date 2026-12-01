(ns eve.flat.own-type-delivery-test
  "Own-type identity across the atom boundary (design call, Nov 15 2026,
   option (b) on the 96ee re-pin): an Eve deftype owns its type identity
   through the type-id registry (eve.deftype.registry). A user deftype
   SET (set-shaped: the plain set branch of the chunk writer used to
   drop its type) and a user deftype ELEMENT held in its field, stored
   in a persistent atom, deref back typed — as their type's views (John,
   2026-12-01: between an atom and an IO edge a deftype is its view; until
   then, its flat sister) — type key and fields intact, never as a plain
   flat set that drops the type.
   The eve.db.ds case behind it: DB -> BTSet (an IPersistentSet with a
   comparator field) -> Datom."
  (:refer-clojure :exclude [swap!])
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [eve.test-scratch :as scratch]
            [eve.host :refer [swap!]]
            [eve.atom :as a]
            [eve.deftype :as edt]
            [eve.deftype.registry :as reg]
            [eve.flat.chunk :as chunk]
            [eve.flat.source :as source]
            [eve.flat.sister :as sister]))

(edt/deftype Elem [^:int32 k tag])

(edt/deftype OneSet [^Elem elem label]
  clojure.lang.IPersistentSet
  (disjoin [this _] this)
  (contains [_ x] (= x elem))
  (get [_ x] (when (= x elem) elem))
  clojure.lang.IPersistentCollection
  (count [_] 1)
  (cons [this _] this)
  (empty [this] this)
  (equiv [this o] (identical? this o))
  clojure.lang.Seqable
  (seq [_] (list elem)))

(edt/deftype Holder [s note])

(def ^:private set-key "eve.flat.own-type-delivery-test/OneSet")

(def ^:private scratch-bases (atom []))

(defn- fresh-atom []
  (let [base (scratch/unique-base "own-type")
        d (a/persistent-atom-domain base :journal? false)]
    (swap! scratch-bases conj base)
    [d (a/lookup-or-create-mmap-atom! d "t/own" nil)]))

(use-fixtures :once (fn [f] (try (f) (finally (doseq [b @scratch-bases] (scratch/delete-base! b))))))

(deftest registry-names-the-types
  (is (= OneSet (:host-type (reg/lookup-type set-key))))
  (is (some? (sister/descriptor set-key))))

(def ^:private holder-key "eve.flat.own-type-delivery-test/Holder")
(def ^:private elem-key "eve.flat.own-type-delivery-test/Elem")

(defn- fm
  "A delivered deftype's field values, read through its field source. What
   a read out of an atom delivers is the type's VIEW (John, 2026-12-01:
   \"Between io and atoms ... we always use the view type\"; the flat kind is
   the IO edge's). Until then it was the type's flat sister (the value model,
   docs/ds-in-eve/EVE-FIX-PLAN.md §0); a value read back from a packed chunk
   still is, so both kinds are read here."
  [x]
  (source/-field-map (source/field-source x)))

(defn- view-of-type?
  "x is type k's VIEW, its type key intact: what a deftype is where it is
   read in place out of an atom — the root, a field, a map value, a vector
   element."
  [k x]
  (and (satisfies? source/IView x) (= k (source/-view-type-key x))))

(defn- flat-of-type?
  "x is type k's flat sister, its type key intact: what a deftype is inside
   a subtree a consuming operation packed (a list has no in-place view, so
   reading it packs it once; eve.view) and what a chunk read back holds."
  [k x]
  (and (satisfies? source/ISister x) (= k (source/-sister-type-key x))))

(deftest deftype-set-and-element-deref-as-their-views
  ;; the eve.db.ds shape: a root deftype (DB) holding a deftype set
  ;; (BTSet) holding a deftype element (Datom). Each derefs as its type's
  ;; VIEW — its type key and its fields intact (John, 2026-12-01; until then
  ;; as its flat sister, and before the value model as its own class in a
  ;; private heap domain)
  (let [[d x] (fresh-atom)]
    (try
      (swap! x (fn [_] (->Holder (->OneSet (->Elem 7 "seven") "the-set") "h")))
      (let [h @x
            s (:s (fm h))
            e (:elem (fm s))]
        (is (view-of-type? holder-key h) "the deftype root did not deref as its view")
        (is (view-of-type? set-key s) "the deftype set did not deref as its view")
        (is (= "the-set" (:label (fm s))))
        (is (view-of-type? elem-key e) "the deftype element did not deref as its view")
        (is (= 7 (:k (fm e))))
        (is (= "seven" (:tag (fm e)))))
      (testing "the delivery owns its memory: it reads after the domain closes"
        (let [h @x]
          (a/close-atom-domain! d)
          (is (= "seven" (:tag (fm (:elem (fm (:s (fm h))))))))))
      (finally
        (try (a/close-atom-domain! d) (catch Throwable _ nil))))))

(deftest nested-deftype-set-keeps-its-type-key-when-packed
  (let [[d x] (fresh-atom)]
    (try
      (swap! x (fn [_] (->OneSet (->Elem 1 "one") "nested")))
      ;; inside the pin: pack the slab instance nested in a plain map
      (let [opened (a/read-pinned x (fn [v] (chunk/open (chunk/chunk-bytes (chunk/pack {:s v})))))
            s (:s opened)]
        (is (satisfies? source/ISister s)
            "a set-shaped deftype packed as a plain set (its type dropped)")
        (is (= set-key (source/-sister-type-key s))))
      (finally
        (a/close-atom-domain! d)))))

(deftest nested-deftypes-in-plain-collections-deref-typed
  ;; {:db DB}: deftypes nested in a plain map / vector / list deref typed
  ;; too, not only a root: as their VIEWS where they are read in place (a
  ;; map value, a vector element), as their flat sisters inside the list
  ;; (reading a list packs it once: it has no in-place view). (Not in a set: a set element
  ;; is keyed by its eve key bytes, and a deftype instance has none — the
  ;; store refuses it.)
  (let [[d x] (fresh-atom)]
    (try
      (swap! x (fn [_] {:db (->Holder (->OneSet (->Elem 3 "three") "s3") "h3")
                        :n 1
                        :more [(->Elem 4 "four") {:deep (list (->Elem 5 "five"))}]}))
      (let [m @x
            h (:db m)]
        (is (map? m))
        (is (= 1 (:n m)))
        (is (view-of-type? holder-key h) "a deftype nested in a map did not deref as its view")
        (is (view-of-type? set-key (:s (fm h))))
        (is (= "three" (:tag (fm (:elem (fm (:s (fm h))))))))
        (let [[e4 {:keys [deep]}] (:more m)]
          (is (view-of-type? elem-key e4) "a deftype nested in a vector did not deref as its view")
          (is (= 4 (:k (fm e4))))
          (is (every? #(flat-of-type? elem-key %) deep) "a deftype nested in a list did not deref as its flat sister")
          (is (= [5] (map #(:k (fm %)) deep)))))
      (testing "the nested delivery owns its memory: it reads after the domain closes"
        (let [m @x]
          (a/close-atom-domain! d)
          (is (= "h3" (:note (fm (:db m)))))))
      (finally
        (try (a/close-atom-domain! d) (catch Throwable _ nil))))))

(deftest plain-collection-without-own-types-still-delivers-flat
  (let [[d x] (fresh-atom)]
    (try
      (swap! x (fn [_] {:a 1 :b [1 2 3]}))
      (let [m @x]
        (is (satisfies? chunk/IFlatHandle m) "a plain map stopped delivering as a flat object")
        (is (= {:a 1 :b [1 2 3]} m)))
      (finally
        (a/close-atom-domain! d)))))
