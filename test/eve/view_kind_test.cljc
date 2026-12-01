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
            [eve.host :refer [swap! reset!]]))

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
