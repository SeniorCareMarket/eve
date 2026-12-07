(ns eve.net.cell
  "A network atom holding any value: the value is the atom's :v entry (a network atom's value is a map — eve.net.atom).
   It is how eve.stm's NTM seats a ref's cell, its commit lock and the commit-point clock on network atoms
   (doc/network-atoms/JOURNAL-AND-NTM.md §3): (eve.stm/make-ref x {:seat {:cell (cell a) :lock (cell l)}}) and
   (eve.stm/seat-clock! (cell c)). Each operation is the network atom's own — deref is a broker deref and the blocks
   the value names fetched from the store; swap! is a CAS on the broker after the changed blocks are put — so a cell is
   exactly as atomic as its atom, and every peer holding a cell on the same atom shares it.

     (def c (cell (eve.net.atom/remote-atom {:endpoint … :domain-id … :atom-id \"clock\" :api-key …})))
     @c                 ;; nil until a value is set
     (swap! c (fnil inc 0))

   A swap whose function answers the value unchanged commits nothing (eve.net.atom's identical-value read)."
  (:require [eve.net.atom :as na]
            [eve.deftype-proto.macros :as eve]))

(declare cell-swap)

(eve/host-deftype NetCell [ra]
  clojure.lang.IDeref
  (deref [_] (:v (na/deref ra)))
  clojure.lang.IAtom
  (swap [_ f] (cell-swap ra (fn [v] (f v))))
  (swap [_ f a] (cell-swap ra (fn [v] (f v a))))
  (swap [_ f a b] (cell-swap ra (fn [v] (f v a b))))
  (swap [_ f a b more] (cell-swap ra (fn [v] (apply f v a b more))))
  (compareAndSet [_ old new]
    (let [m (na/deref ra)]
      (and (= old (:v m)) (or (= old new) (na/compare-and-set! ra m (assoc m :v new))))))
  (reset [_ new] (cell-swap ra (fn [_] new))))

(defn cell-swap
  "the new value after f, committed as the network atom's :v (nothing committed when f answers its value unchanged)"
  [ra f]
  (:v (na/swap! ra (fn [m] (let [v (:v m) nv (f v)] (if (identical? nv v) m (assoc m :v nv)))))))

(defn cell
  "the cell view of a network atom handle (eve.net.atom/remote-atom)"
  [ra]
  (NetCell. ra))

(defn handle "the network atom a cell views" [c] (.-ra c))
