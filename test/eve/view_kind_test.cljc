(ns eve.view-kind-test
  "The three kinds of an eve-deftype by where a value is (John, 2026-12-01): inside a swap! it is PERSISTENT; between an
   atom and an IO edge — constructed outside a swap!, or read out of an atom — it is its VIEW, which owns no Eve memory;
   at an IO edge it is FLAT. Written once over eve's public API, with no ^:float64 field (basilisp cannot expand one), so
   every host that defines eve-deftypes runs it. A host that realizes no view class yet answers the flat kind where
   this says view; the assertions that name the view kind hold only where a constructor answers one (view-host?)."
  (:refer-clojure :exclude [swap! reset!])
  (:require [clojure.test :refer [deftest is testing]]
            [eve.alpha :as e]
            [eve.deftype :as edt]
            [eve.flat.chunk :as chunk]
            [eve.flat.sister :as sister]
            [eve.flat.source :as src]
            [eve.host :refer [swap! reset!]]
            ;; clojerl: its core has no volatile! (eve.host's is a process value), and a fn's return hint resolves in
            ;; its caller's namespace (chunk/chunk-bytes's ^bytes)
            #?(:clje [eve.host :refer [volatile! long double bytes shorts ints longs floats doubles objects booleans]])
            [eve.deftype-proto.data :as d]
            [eve.atom :as ea]
            [eve.tally :as tally]
            #?@(:lpy [] :default [[eve.view :as vw]])))

(defprotocol IVK
  (vk-n [this])
  (vk-label [this])
  (vk-part [this]))

(edt/deftype VKGadget [^:int32 k note]
  IVK
  (vk-n [_] k)
  (vk-label [_] note)
  (vk-part [_] nil))

(edt/deftype VKWidget [^:int32 n ^:int32 m label ^:VKGadget part]
  IVK
  (vk-n [_] n)
  (vk-label [_] label)
  (vk-part [_] part))

(defn- view? [x] (satisfies? src/IView x))
(defn- view-host? [] (view? (->VKGadget 1 "x")))
(defn- widget [] (->VKWidget 1 2 "one" (->VKGadget 10 "g1")))

(deftest outside-a-swap-a-constructor-answers-the-view
  (let [w (widget)]
    (when (view-host?)
      (is (view? w))
      (is (view? (vk-part w)))
      (is (not (satisfies? src/ISister w)) "a view is not the flat kind")
      (is (nil? (src/-source-bytes (src/-view-source w))) "a view constructed from values stands on no bytes"))
    (is (= 1 (vk-n w)))
    (is (= "one" (vk-label w)))
    (is (= 10 (vk-n (vk-part w))))
    (is (= "g1" (vk-label (vk-part w))))
    ;; by the host's own = and hash, where they reach an eve type (glojure's compare a deftype by identity: on
    ;; unmodified eve this whole file errors there; jank's = does not reach one either — both MEASURED 2026-12-01)
    #?(:glj nil
       :jank (is (= (hash w) (hash (widget))))
       :default (do (is (= w (widget)) "equal by fields")
                    (is (= (hash w) (hash (widget))))))))

(deftest inside-a-swap-a-constructor-answers-the-persistent-kind
  (let [a (e/atom ::vk-in nil)]
    (swap! a (fn [_] (let [g (->VKGadget 5 "in")] {:view? (view? g) :n (vk-n g)})))
    (is (= {:view? false :n 5} (into {} @a)))))

(deftest storing-a-view-builds-the-persistent-kind
  (testing "as the root"
    (let [a (e/atom ::vk-root nil)]
      (reset! a (->VKGadget 10 "g1"))
      (is (= {:view? false :n 10 :label "g1"}
             (let [r (volatile! nil)]
               (swap! a (fn [v] (vreset! r {:view? (view? v) :n (vk-n v) :label (vk-label v)}) v))
               @r)))))
  (testing "nested in a map, with a view in one of its own fields"
    (let [a (e/atom ::vk-nested nil)]
      (reset! a {:w (widget)})
      (is (= {:view? false :part-view? false :n 1 :part-n 10}
             (let [r (volatile! nil)]
               (swap! a (fn [m] (let [w (get m :w)]
                                  (vreset! r {:view? (view? w) :part-view? (view? (vk-part w))
                                              :n (vk-n w) :part-n (vk-n (vk-part w))})
                                  m)))
               @r))))))

(deftest outside-a-swap-a-read-answers-the-view
  (let [a (e/atom ::vk-read nil)
        w (widget)]
    (reset! a w)
    (let [r @a]
      ;; basilisp's reads still answer the flat kind (eve.atom view-read-fn: the view on reads is not enabled there —
      ;; a hang, MEASURED 2026-12-01); every other host that constructs a view reads one
      (when (and (view-host?) #?(:lpy false :default true))
        (is (view? r))
        (is (view? (vk-part r)) "a reference field of a view is a view of the same read")
        (is (identical? (vk-part r) (vk-part r)) "a field is read once a view"))
      (is (= 1 (vk-n r)))
      (is (= "one" (vk-label r)))
      (is (= 10 (vk-n (vk-part r))))
      (is (= [1 "one" 10 "g1"] [(vk-n r) (vk-label r) (vk-n (vk-part r)) (vk-label (vk-part r))])
          "field for field the value that was stored")
      #?(:glj nil
         :jank nil
         :default (is (= w r) "equal to the value that was stored")))))

(deftest at-the-io-edge-a-view-packs-as-its-flat-kind
  (let [w (widget)
        h (chunk/open (chunk/chunk-bytes (chunk/pack w)))]
    (is (= 1 (vk-n h)))
    (is (= "one" (vk-label h)))
    (is (= 10 (vk-n (vk-part h))))
    (when (view-host?)
      (is (satisfies? src/ISister h) "what the packer wrote reads back as the flat kind")
      (is (not (view? h)))
      ;; the same value in two kinds is equal, both ways (by the host's own =, where it reaches an eve type)
      #?(:glj nil
         :jank nil
         :default (do (is (= w h) "a view equals the flat kind read back from the edge")
                      (is (= h w) "and the flat kind equals the view"))))))

(deftest thaw-materializes-a-view-as-it-does-the-flat-kind
  ;; eve.flat.sister/thaw is the generic materialization (eve.flat.freeze's plain-of): a value's field structure as host
  ;; data, field by field. The same answer whichever value-only kind the value is — its view (constructed outside a
  ;; swap!, or read out of an atom) or the flat kind read back from the edge. Not on basilisp: eve.alpha does not load
  ;; eve.flat.freeze there.
  #?(:lpy nil
     :default
     (let [w (widget)
           h (chunk/open (chunk/chunk-bytes (chunk/pack w)))
           plain {:n 1 :m 2 :label "one" :part {:k 10 :note "g1"}}
           a (e/atom ::vk-thaw nil)]
       (reset! a w)
       (is (= plain (sister/thaw h)) "the flat kind thaws to its fields")
       (is (= plain (sister/thaw w)) "a value constructed outside a swap! thaws to the same")
       (is (= plain (sister/thaw @a)) "and so does a value read out of an atom")
       (is (= "one" (:label (src/-field-map (src/field-source w)))) "one accessor reads either kind's fields")
       (is (= (src/type-key-of w) (src/type-key-of h)) "and one names either kind's type"))))

(deftest a-collection-view-reduces-to-what-the-stored-value-reduces-to
  ;; reduce, reduce-kv, transduce and into over a collection read out of an atom walk the pinned version in place
  ;; (eve.view: nothing packed where the read holds a pin of its own); what they answer is what the same consumer
  ;; answers over the plain value that was stored — element for element, early termination included
  (let [v (vec (range 100))
        m (into {} (map (fn [k] [k (* 2 k)])) (range 100))
        s (set (range 50))
        nested [{:a 1 :b [1 2]} {:a 2 :b [3 4]}]
        a (e/atom ::vk-coll nil)
        read-of (fn [x] (reset! a x) @a)]
    (testing "a vector"
      (let [r (read-of v)]
        (is (= (reduce + 0 v) (reduce + 0 r)))
        (is (= (reduce + v) (reduce + r)) "with no init")
        (is (= (transduce (comp (map inc) (filter even?)) + 0 v)
               (transduce (comp (map inc) (filter even?)) + 0 r)))
        (is (= (into [] (map inc) v) (into [] (map inc) r)))
        (is (= 0 (reduce (fn [_ x] (reduced x)) nil r)) "reduced stops the walk at the first element")
        (is (= 3 (reduce (fn [acc x] (if (= x 3) (reduced acc) (inc acc))) 0 r)))))
    (testing "no-init reduce of a short vector, Clojure's way"
      (is (= 0 (reduce + (read-of [])))  "(f) for none")
      (is (= 7 (reduce (fn [_ _] :never) (read-of [7]))) "the one element itself, f not called"))
    (testing "a map"
      (let [r (read-of m)]
        (is (= (reduce-kv (fn [acc k x] (+ acc k x)) 0 m) (reduce-kv (fn [acc k x] (+ acc k x)) 0 r)))
        (is (= (reduce (fn [acc en] (+ acc (key en) (val en))) 0 m)
               (reduce (fn [acc en] (+ acc (key en) (val en))) 0 r)))
        (is (= (into {} (filter (fn [en] (even? (key en)))) m)
               (into {} (filter (fn [en] (even? (key en)))) r)))))
    (testing "a set"
      (let [r (read-of s)]
        (is (= (reduce + 0 s) (reduce + 0 r)))
        (is (= s (into #{} r)))))
    (testing "nested collections: each element answers as a read does, equal to what was stored"
      (let [r (read-of nested)]
        (is (= [1 2] (into [] (map :a) r)))
        (is (= [[1 2] [3 4]] (mapv vec (into [] (map :b) r))))
        (is (= 10 (reduce (fn [acc x] (+ acc (reduce + 0 (:b x)))) 0 r)))
        ;; where the read holds a pin of its own (read-end B) the walk is in place: each nested element is a child view
        ;; of the read, not a packed flat copy. Under read-end C (no GC hook) the subtree is packed, as before.
        #?(:lpy nil
           :default (when (and (vw/view? r) (= :gc (vw/read-end-mode)))
                      (is (every? vw/view? (into [] r)) "the elements a reduce hands out are views of the read")))))
    (testing "eve-deftype elements"
      (let [gs (mapv (fn [i] (->VKGadget i "g")) (range 10))
            r (read-of gs)]
        (is (= 45 (reduce (fn [acc g] (+ acc (vk-n g))) 0 r)))
        (is (= (repeat 10 "g") (into [] (map vk-label) r)))))))

(defn- pinned?
  "Reads hold a pin of their own here (read-end B, on a host whose reads are views): a read may be used after a later
   commit. Under read-end C a read ends at its domain's next commit and a later use throws :eve/read-ended — by design —
   so no row reuses a read across a commit unless this holds."
  [x]
  #?(:lpy false
     :default (and (or (vw/view? x) (src/view-kind? x)) (= :gc (vw/read-end-mode)))))

(deftest storing-a-read-shares-what-it-reads
  ;; a view of a pinned version stored into the same domain is held by its pointer (eve.deftype-proto.data/shared-value:
  ;; one count, nothing built). What the store answers is what was read, and — where the read holds its pin — both stay
  ;; readable after the versions they came from are superseded and dropped: the count keeps them.
  (let [a (e/atom ::vk-share nil)
        w (widget)]
    (testing "an eve-deftype read, stored as the root"
      (reset! a {:w w :n 1})
      (let [r (get @a :w)
            pin? (pinned? r)]
        (reset! a r)
        (let [x @a]
          (is (= [1 "one" 10 "g1"] [(vk-n x) (vk-label x) (vk-n (vk-part x)) (vk-label (vk-part x))])
              "a read of what the store held answers the same fields"))
        (when pin?
          ;; supersede and drop the version r was read from, and the one that shared it, many times over
          (dotimes [i 20] (reset! a {:i i :junk (vec (range 50))}))
          (reset! a r)
          (dotimes [i 20] (reset! a {:i i}))
          (is (= [1 "one" 10 "g1"] [(vk-n r) (vk-label r) (vk-n (vk-part r)) (vk-label (vk-part r))])
              "the read is still what was stored")
          (reset! a r)
          (let [x @a]
            (is (= [1 "one" 10 "g1"] [(vk-n x) (vk-label x) (vk-n (vk-part x)) (vk-label (vk-part x))]))
            ;; the store held the read's own block: the root a read answers now is that block, not a copy of it
            #?(:lpy nil
               :default (when (src/view-kind? r)
                          (let [block (fn [v] (d/-root-header-off (vw/-shared (src/-view-source v))))]
                            (is (= (block r) (block x)) "the stored root is the block the read pinned"))))))))
    (testing "a root read whose block is superseded and parked on the zero queue, then stored back by its pointer"
      ;; the interleaving the tally must hold: read at epoch E (the read's pin), superseded (the slot drops it to 0:
      ;; parked, queued, kept from the flush by that pin), then re-stored by pointer (a parked 0 taken back to 1)
      (reset! a (widget))
      (let [r @a]
        (when (pinned? r)
          (reset! a {:other 1})
          #?(:lpy nil
             :default (when (src/view-kind? r)
                        (let [sio (ea/atom-sio a)
                              off (d/-root-header-off (vw/-shared (src/-view-source r)))]
                          (is (= 0 (tally/count-of sio off)) "superseded: parked at 0, kept by the read's pin")
                          (reset! a r)
                          (is (= 1 (tally/count-of sio off)) "stored back by its pointer: taken back, the slot holds it"))))
          (reset! a r)
          (dotimes [i 20] (reset! a {:i i :junk (vec (range 50))}))
          (reset! a r)
          (let [x @a]
            (is (= [1 "one" 10 "g1"] [(vk-n x) (vk-label x) (vk-n (vk-part x)) (vk-label (vk-part x))])
                "what the store holds answers the read's fields")))))
    (testing "a collection read, stored as the root"
      (reset! a {:m (into {} (map (fn [k] [k (str "v" k)])) (range 40)) :v [1 2 3]})
      (let [m (get @a :m)
            pin? (pinned? m)]
        (reset! a m)
        (is (= (into {} (map (fn [k] [k (str "v" k)])) (range 40)) (into {} @a)) "the store answers what was read")
        (when pin?
          (let [m2 @a]
            (dotimes [i 20] (reset! a {:i i :junk (vec (range 50))}))
            (is (= "v7" (get m 7)) "the first read stays readable after both versions are superseded")
            (is (= 40 (count (into {} m2))) "and so does the read of what the store shared")))))))

;; babashka: a flat value stored in an atom reads back as eve.flat.freeze's FrozenValue, which answers eve.core's
;; protocols, not a keyword invoked on it directly (sci admits clojure.lang.ILookup on a map-mode type only) — MEASURED
;; 2026-12-01 on main 6f52953 and d9e7d25. These rows read a nested key through (comp vec :b), which eve's completion for
;; babashka presents as it presents juxt's and map's keywords (a lookup through eve.core/get), so they run there too;
;; eve->clj states what was stored there.
(deftest the-elements-a-reduce-hands-out-store-into-another-atom
  ;; under read-end B a reduce over a read hands out child views (above); each stored into ANOTHER atom (another
  ;; domain) inside a swap! takes that atom's own path for a view of a foreign read — what it answers back is the
  ;; element, field for field, and eve->clj of the result is the plain value (Perf-C, 2026-12-01: the store's embed
  ;; keys on IFlatHandle, which these views carry)
  (let [src-a (e/atom ::vk-red-src nil)
        dst (e/atom ::vk-red-dst [])
        stored [{:a 1 :b [1 2]} {:a 2 :b [3 4]}]
        gs (mapv (fn [i] (->VKGadget i (str "g" i))) (range 3))]
    (reset! src-a {:maps stored :gadgets gs})
    (let [r @src-a]
      (reduce (fn [_ m] (swap! dst conj m)) nil (get r :maps))
      (reduce (fn [_ g] (swap! dst conj g)) nil (get r :gadgets)))
    (let [out @dst]
      (is (= 5 (count out)))
      (is (= [1 2] (mapv :a (take 2 out))))
      (is (= [[1 2] [3 4]] (mapv (comp vec :b) (take 2 out))))
      (is (= [0 1 2] (mapv vk-n (drop 2 out))))
      (is (= ["g0" "g1" "g2"] (mapv vk-label (drop 2 out))))
      #?(:lpy nil
         :default (is (= stored (vec (take 2 (d/eve->clj out)))) "eve->clj of what was stored is the plain value")))))

(deftest a-packed-element-of-a-read-stores-as-itself
  ;; a consuming read (seq, and so first, doseq, map) of a collection view packs its subtree once and hands out its
  ;; elements as flat handles — a vector of maps packs as a batch, each element one ROW of it. Stored into another atom,
  ;; such an element is embedded as its own flat value. It was embedded as the whole batch (chunk/root-handle? read a
  ;; row of a root batch as the root): the store answered the whole vector where one map was stored (MEASURED
  ;; 2026-12-01 on main 6f52953, JVM).
  (let [src-a (e/atom ::vk-row-src nil)
        dst (e/atom ::vk-row-dst [])
        stored [{:a 1 :b [1 2]} {:a 2 :b [3 4]}]]
    (reset! src-a {:maps stored})
    (let [r @src-a]
      (swap! dst conj (first (seq (get r :maps))))
      (doseq [m (get r :maps)] (swap! dst conj m)))
    (let [out @dst]
      (is (= 3 (count out)))
      (is (= [1 1 2] (mapv :a out)) "each stored element is that element")
      (is (= [[1 2] [1 2] [3 4]] (mapv (comp vec :b) out)))
      #?(:lpy nil
         :default (is (= [(first stored) (first stored) (second stored)] (vec (d/eve->clj out))))))))

(deftest rows-of-one-batch-compare-by-value
  ;; chunk/node-equiv answers identity first — a handle on the same node (one Ctx, one offset) is that node — except at
  ;; a BATCH, whose offset every one of its rows carries: two rows of one batch are one offset and two values. The
  ;; nested :b vectors are the identity case: each get answers its own handle on the same node.
  (let [src-a (e/atom ::vk-eq-src nil)]
    (reset! src-a {:maps [{:a 1 :b [1 2]} {:a 2 :b [3 4]} {:a 1 :b [1 2]}]})
    (let [r @src-a
          [x y z] (seq (get r :maps))]
      (is (not= x y) "two rows of one batch, unequal")
      (is (= x z) "two rows of one batch, equal")
      (is (= (get x :b) (get x :b)) "two handles on one nested node")
      (is (not= (get x :b) (get y :b)))
      (is (= (get x :b) (get z :b)))
      (is (= [1 2] (vec (get x :b)))))))

(deftest named-atoms-share-the-default-domain-and-a-read-moves-between-them
  ;; the operator's case (2026-12-01): "(def a (e/atom ::a {:maps [{:x 1}]})) (def b (e/atom ::b [])) (swap! b conj
  ;; (first (:maps @a))) — That should be the default domain ... So, that should 'just work' and not throw, on all eve
  ;; targets." Every in-process atom is a slot of the one default heap domain; a value read out of one and stored into
  ;; another is that domain's, so the store shares it.
  (let [a (e/atom ::vk-dd-a nil)
        b (e/atom ::vk-dd-b nil)]
    (reset! a {:maps [{:x 1}]})
    (reset! b [])
    (is (identical? (ea/atom-sio a) (ea/atom-sio b)) "two named in-process atoms are one domain")
    (swap! b conj (first (e/get @a :maps)))
    (is (= 1 (count @b)))
    (is (= 1 (e/get (first @b) :x)))
    #?(:lpy nil :default (is (= [{:x 1}] (d/eve->clj @b))))
    (testing "and a's value is unchanged"
      (is (= 1 (e/get (first (e/get @a :maps)) :x))))))

(deftest a-collection-view-seqs-to-what-the-stored-value-seqs-to
  ;; seq over a read's collection view (first, map, filter, sort-by, for, keys, vals, doseq) walks the pinned version
  ;; in place where the read holds its pin; what each consumer answers is what it answers over the stored value
  (let [v (vec (range 100))
        m (into {} (map (fn [k] [(str "k" k) (* 3 k)])) (range 60))
        s (set (range 40))
        nested [{:a 1 :b [1 2]} {:a 2 :b [3 4]} {:a 3 :b []}]
        a (e/atom ::vk-seq nil)
        read-of (fn [x] (reset! a x) @a)]
    (testing "a vector"
      (let [r (read-of v)]
        (is (= v (vec (seq r))))
        (is (= 0 (first r)))
        (is (= (map inc v) (map inc r)))
        (is (= (filter odd? v) (filter odd? r)))
        (is (= (take 5 (drop 10 v)) (take 5 (drop 10 r))))
        (is (= (for [x v :when (zero? (mod x 25))] x) (for [x r :when (zero? (mod x 25))] x)))
        (is (nil? (seq (read-of []))) "an empty view seqs to nil")))
    (testing "a map"
      (let [r (read-of m)]
        (is (= (sort-by key m) (sort-by key r)))
        (is (= (set (keys m)) (set (keys r))))
        (is (= (reduce + (vals m)) (reduce + (vals r))))
        (is (= (into {} (seq m)) (into {} (seq r))))))
    (testing "a set"
      (let [r (read-of s)]
        (is (= (sort s) (sort r)))
        (is (= s (set (seq r))))))
    (testing "nested collections"
      (let [r (read-of nested)
            out (atom [])]
        (doseq [x r] (swap! out conj [(:a x) (vec (:b x))]))
        (is (= [[1 [1 2]] [2 [3 4]] [3 []]] @out))
        (is (= [1 2 3] (map :a r)))
        #?(:lpy nil
           :default (when (and (vw/view? r) (= :gc (vw/read-end-mode)))
                      (is (every? vw/view? (seq r)) "the elements a seq hands out are views of the read")))))))
