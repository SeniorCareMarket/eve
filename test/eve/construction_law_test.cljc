(ns eve.construction-law-test
  "The construction law as it stands (John, 2026-12-01): the kind of a value
   is decided by where it is constructed. Inside a transaction — an atom's
   swap!, an explicit domain binding (d/*domain-sio* over a domain's sio), an
   explicit-sio constructor — Eve data is constructed in its persistent kind,
   in that domain. Outside one, a constructor answers the type's VIEW over
   the values given: it owns no Eve memory, reads as the value it was given,
   and becomes persistent when it is stored.

   History of the same check: 2026-11-11 a constructor outside a context
   threw :eve.alloc/error :no-domain-context; 2026-11-14 the eve-deftype,
   dataset and array constructors answered the flat kind there instead;
   2026-12-01 the view took the place of both, for eve-deftype types
   (eve.view-kind-test) and for the map, vector and set constructors here."
  (:refer-clojure :exclude [swap!])
  (:require [clojure.test :refer [deftest is testing]]
            [eve.host :refer [swap!]]
            [eve.atom :as a]
            [eve.deftype-proto.alloc :as alloc]
            [eve.deftype-proto.data :as d]
            [eve.vec :as v]
            [eve.map :as m]
            [eve.set :as s]
            [eve.list :as l]
            ;; the view layer, where the host has one (basilisp does not load it)
            #?@(:lpy [] :default [[eve.view :as view] [eve.flat.freeze :as freeze]])))

(defn- view?
  "x is a view where the host's reads answer eve's collection views. Where they
   do not — Basilisp loads no view layer; glj read host collections out of an
   atom — a constructor outside a context answers the values given as the host
   collection, as a read does there, and the rows below test that value."
  [x]
  #?(:lpy true :glj true :default (view/view? x)))

(defn- stored?
  "x, a collection read inside a swap! out of the stored value, is the stored kind: the persistent kind; on jank,
   Glojure and babashka, whose reads inside a swap! answer a nested collection as the host's own (MEASURED 2026-12-01
   on main with plain data stored: (persistent? (get cur :v)) false on all three — babashka's is a
   clojure.lang.PersistentVector, its reader-of answering the host's collection), the host's collection — never the
   view it was."
  [x]
  #?(:bb (and (coll? x) (not (a/persistent? x)) (not (view/view? x)))
     :jank (and (coll? x) (not (a/persistent? x)) (not (view/view? x)))
     :glj (and (coll? x) (not (a/persistent? x)) (not (view/view? x)))
     ;; persistent, and not a flat chunk embedded by reference (which persistent? also answers true for)
     :lpy (a/persistent? x)
     :default (and (a/persistent? x) (not (freeze/frozen? x)))))

(deftest construction-outside-a-context-answers-the-view
  (doseq [[label thunk plain] [["eve-vec"        #(v/eve-vec [1 2 3])       [1 2 3]]
                               ["empty-vec"      #(v/empty-vec)             []]
                               ["hash-map"       #(m/hash-map :a 1 :b 2)    {:a 1 :b 2}]
                               ["empty-hash-map" #(m/empty-hash-map)        {}]
                               ["into-hash-map"  #(m/into-hash-map [[:a 1]]) {:a 1}]
                               ["hash-set"       #(s/hash-set 1 2 3)        #{1 2 3}]
                               ["empty-hash-set" #(s/empty-hash-set)        #{}]]]
    (testing label
      (let [x (thunk)]
        (is (view? x) "outside a context a constructor answers the view")
        (is (not (a/persistent? x)) "a view owns no Eve memory")
        (is (= plain x))
        (is (= x plain))
        (is (= (count plain) (count x)))))))

(deftest a-view-reads-as-the-values-given
  (let [mv (m/hash-map :a 1 :b 2)
        vv (v/eve-vec [10 20 30])
        sv (s/hash-set 1 2 3)]
    (is (= 1 (get mv :a)))
    (is (= :none (get mv :zz :none)))
    (is (contains? mv :b))
    (is (= 20 (nth vv 1)))
    (is (= [10 20 30] (vec (seq vv))))
    (is (contains? sv 2))
    (is (not (contains? sv 9)))
    (is (= 6 (reduce + 0 sv)))
    (is (= 3 (reduce (fn [acc [_ x]] (+ acc x)) 0 mv)))))

(deftest what-a-view-answers-outside-a-context-is-a-view-again
  (let [mv (assoc (m/hash-map :a 1) :b 2)
        mv- (dissoc (m/hash-map :a 1 :b 2) :a)
        vv (conj (v/eve-vec [1 2]) 3)
        sv (conj (s/hash-set 1) 2)
        sv- (disj (s/hash-set 1 2) 1)]
    (is (view? mv)) (is (= {:a 1 :b 2} mv))
    (is (view? mv-)) (is (= {:b 2} mv-))
    (is (view? vv)) (is (= [1 2 3] vv))
    (is (view? sv)) (is (= #{1 2} sv))
    (is (view? sv-)) (is (= #{2} sv-))
    (is (not (a/persistent? mv)))
    (is (not (a/persistent? vv)))
    (is (not (a/persistent? sv)))))

(deftest a-list-outside-a-context-is-the-values-given
  ;; a list has no view type: its constructor answers the values, as a host list
  (is (= '(1 2 3) (l/eve-list [1 2 3])))
  (is (= () (l/empty-list)))
  (is (not (a/persistent? (l/eve-list [1 2 3])))))

(deftest storing-a-view-builds-the-persistent-kind
  (let [ea (a/atom ::construction-law-store nil)
        seen (atom nil)
        made-outside (m/hash-map :a 1 :v (v/eve-vec [1 2 3]) :s (s/hash-set 1 2))]
    (is (not (a/persistent? made-outside)))
    (swap! ea (fn [_] made-outside))
    (swap! ea (fn [cur] (reset! seen [(a/persistent? cur) (stored? (get cur :v))]) cur))
    (is (= [true true] @seen) "inside a swap the stored value is the persistent kind, nested values too")
    (is (= {:a 1 :v [1 2 3] :s #{1 2}} (a/eve->clj @ea)))))

(deftest construction-inside-a-swap-is-persistent
  (let [ea (a/atom ::construction-law-probe [])
        seen (atom nil)]
    (swap! ea (fn [_] (let [x (v/eve-vec [1 2 3])
                            y (m/hash-map :a 1)
                            z (s/hash-set 1)]
                        (reset! seen [(a/persistent? x) (a/persistent? y) (a/persistent? z)])
                        x)))
    (is (= [true true true] @seen))
    (is (= [1 2 3] (vec @ea)))))

(deftest construction-in-an-explicit-domain-context-is-persistent
  (binding [d/*domain-sio* (alloc/heap-domain-sio! {})]
    (let [x (v/eve-vec [1 2 3])
          y (m/hash-map :a 1)]
      (is (a/persistent? x))
      (is (a/persistent? y))
      (is (= [1 2 3] (vec x)))
      (is (= {:a 1} (into {} y))))))

(deftest an-explicit-sio-constructs-in-that-domain
  (let [sio (alloc/heap-domain-sio! {})]
    (is (a/persistent? (v/eve-vec sio [1 2 3])))
    (is (a/persistent? (m/hash-map sio :a 1)))
    (is (a/persistent? (s/hash-set sio 1 2)))))

(deftest plumbing-sio-is-not-a-constructor-path
  ;; Eve's own materialization plumbing keeps its process-domain fallback;
  ;; it is not a way to construct user data (constructors never call it).
  (is (some? (alloc/plumbing-sio))))
