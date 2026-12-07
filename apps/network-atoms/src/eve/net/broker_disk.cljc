(ns eve.net.broker-disk
  "eve.net.broker's rows in an eve disk atom, so a local broker survives a restart: (broker/broker {:rows (disk-rows
   domain)}). Apart from eve.net.broker because it needs eve.atom (eve/deftype), and the passive broker does not."
  (:require [eve.atom :as ea]
            [eve.deftype-proto.data :as ed]
            [eve.host :as host]
            [eve.net.broker :as broker]))

(defn disk-rows
  "rows as one map in the eve atom named nm (default \"eve.net.broker/rows\") of domain (an eve disk domain): every
   change one eve swap. The leases stay in memory (a restart outlives every TTL)"
  ([domain] (disk-rows domain "eve.net.broker/rows"))
  ([domain nm]
   ;; the rows map is worked on as the eve map it is: a change assocs the entries it changes (the swap writes only
   ;; their paths) and a read converts only the entry asked for. Converting the whole map each way made every CAS cost
   ;; the whole domain's rows — with the domain's HOLDERS entry in the map, 5x a plain row's (measured on the JVM:
   ;; 30 CASes 22.8–25.1 s against 3.9–6.5 s, JOURNAL-AND-NTM.md §5 D8), enough for J4's churn to outlive its lease
   (let [a (ea/lookup-or-create-mmap-atom! domain nm {})
         change! (fn [g]
                   (let [out (host/volatile! nil)]
                     ;; g answers host data for what leaves the swap: the value it read is not kept past it
                     (host/swap! a (fn [cur] (let [[m o] (g (or cur {}))] (vreset! out o) m)))
                     @out))
         ls (broker/lease-ops (atom {}) :leases)]
     (reify broker/IAtomRows
       (-row [_ aid] (ea/read-pinned a (fn [cur] (when cur (ed/eve->clj (get cur aid))))))
       (-create! [_ aid initial-key]
         (change! (fn [m] (if-let [row (get m aid)]
                            [m (ed/eve->clj row)]
                            (let [row {:root_key initial-key :epoch 0}] [(assoc m aid row) row])))))
       (-cas! [_ aid old-key fields] (change! (fn [m] (let [[m [won row]] (broker/row-step m aid old-key fields)] [m [won (ed/eve->clj row)]]))))
       (-holders [_ ks] (ea/read-pinned a (fn [cur] (let [h (when cur (get cur broker/HOLDERS))]
                                                      (into {} (keep (fn [k] (when-let [as (when h (get h k))] [k (ed/eve->clj as)])))
                                                            ks)))))
       (-lease! [_ aid epoch expires-at] ((:lease! ls) aid epoch expires-at))
       (-release! [_ lid] ((:release! ls) lid))
       (-renew! [_ lid now expires-at] ((:renew! ls) lid now expires-at))
       (-lease-floor [_ now] ((:floor ls) now))))))
