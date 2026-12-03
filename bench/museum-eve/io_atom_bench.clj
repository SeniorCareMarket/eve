;; Six IO <-> atom workloads: data read out of an atom (or off the IO edge), transformed in the heap outside any
;; transaction, then written to the IO edge (eve's packer: chunk/pack -> bytes) or into an atom. One EDN line each.
(require '[eve.alpha :as e] '[eve.atom :as ea] '[eve.host :as h] '[eve.flat.chunk :as chunk] '[eve.deftype :as edt])

(defprotocol IOrder (o-cust [o]) (o-total [o]) (o-status [o]))
(edt/deftype Order [^:int32 id ^:int32 cust ^:int32 total status]
  IOrder (o-cust [_] cust) (o-total [_] total) (o-status [_] status))

(def mx (java.lang.management.ManagementFactory/getThreadMXBean))
(defn alloc [] (.getCurrentThreadAllocatedBytes ^com.sun.management.ThreadMXBean mx))

(defn measure [op budget-ms]
  (op)
  (loop [n 1]
    (let [t0 (System/nanoTime) _ (dotimes [_ n] (op)) dt (/ (- (System/nanoTime) t0) 1e6)]
      (if (or (>= dt budget-ms) (>= n 1000000))
        (let [b0 (alloc) k (max 1 (min n 200))]
          (dotimes [_ k] (op))
          {:ops n :ms (long dt) :us-per-op (/ (Math/round (* 10 (/ (* 1000 dt) n))) 10.0) :kb-per-op (quot (- (alloc) b0) (* 1024 k))})
        (recur (* 2 n))))))

(def users (mapv (fn [i] {:id i :name (str "user-" i) :active (even? i) :score (mod (* 37 i) 1000)
                          :tags [(str "t" (mod i 7)) (str "t" (mod i 11))]})
                 (range 5000)))
(def orders (into {} (map (fn [i] [i {:cust (mod i 300) :total (mod (* 13 i) 500) :status (if (zero? (mod i 5)) :open :paid)}]))
                  (range 5000)))

(defn workloads []
  (let [ua (e/atom ::users nil) _ (h/reset! ua users)
        oa (e/atom ::orders nil) _ (h/reset! oa orders)
        da (e/atom ::typed nil) _ (h/reset! da (mapv (fn [i] (->Order i (mod i 300) (mod (* 13 i) 500) (if (zero? (mod i 5)) "open" "paid"))) (range 2000)))
        dom (ea/atom-domain nil)
        live (ea/lookup-or-create-mmap-atom! dom "w/live" nil) _ (h/reset! live {:inventory (into {} (map (fn [i] [i {:sku i :qty (mod i 50)}])) (range 2000)) :meta {:v 1}})
        snap (ea/lookup-or-create-mmap-atom! dom "w/snapshot" nil)
        wire (chunk/chunk-bytes (chunk/pack (vec (take 2000 users))))]
    [[:export-active-users-to-io
      "read 5,000 user maps out of an atom, keep the active ones, project {:id :name}, pack to bytes for the wire"
      #(chunk/chunk-bytes (chunk/pack (into [] (comp (filter :active) (map (fn [u] {:id (:id u) :name (:name u)}))) @ua)))]
     [:revenue-by-customer-to-io
      "read 5,000 orders out of an atom, sum paid totals per customer (reduce-kv), pack the 300-row report to bytes"
      #(chunk/chunk-bytes (chunk/pack (reduce-kv (fn [m _ o] (if (= :paid (:status o)) (update m (:cust o) (fnil + 0) (:total o)) m)) {} @oa)))]
     [:find-first-and-respond
      "read 5,000 users out of an atom, find the first with score > 990 (reduced), pack the one-row answer"
      #(chunk/chunk-bytes (chunk/pack (reduce (fn [_ u] (if (> (:score u) 990) (reduced u) nil)) nil @ua)))]
     [:typed-records-to-io
      "read 2,000 eve-deftype orders out of an atom, keep the open ones over 250, pack their ids and totals to bytes"
      #(chunk/chunk-bytes (chunk/pack (into [] (comp (filter (fn [o] (and (= "open" (o-status o)) (> (o-total o) 250))))
                                                    (map (fn [o] [(o-cust o) (o-total o)])))
                                            @da)))]
     [:snapshot-atom-to-atom
      "copy a 2,000-sku inventory read out of one atom into another atom of the same domain"
      #(h/reset! snap (:inventory @live))]
     [:ingest-from-io-into-atom
      "open a 2,000-user chunk off the wire, keep the active ones' {:id :score}, store the result into an atom"
      #(h/reset! oa (into {} (comp (filter :active) (map (fn [u] [(:id u) (:score u)]))) (chunk/open wire)))]]))

(doseq [[k doc op] (workloads)]
  (println (pr-str (merge {:io-atom k} (measure op 1000)))))
(shutdown-agents) (System/exit 0)
