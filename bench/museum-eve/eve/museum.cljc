(ns eve.museum
  "ValueScript's vanilla shape museum (valuescript bench/museum, specs/museum/README.md), its atom probes ported to
   eve: each probe is the museum's own code with clojure.core/atom replaced by an eve atom, and its IO (a file read,
   a socket write) replaced by in-memory input from the probe's own LCG and eve's IO edge (the packer, chunk/pack ->
   bytes) or the string the probe would write. One measured region a probe, printed in the museum's own line:
   `#museum probe P units U allocs A ns T` (allocs: bytes, where the host gives a counter — the JVM)."
  (:refer-clojure :exclude [swap! reset! run!])
  (:require [clojure.string :as str]
            [eve.alpha :as e]
            [eve.host :refer [swap! reset!]]
            [eve.flat.chunk :as chunk]
            [eve.process :as proc]))

(defn- lcg [x] (mod (+ (* x 1103515245) 12345) 2147483648))

;; ---- inputs, deterministic (the museum's own LCG; words and sales rows as lib/gen.py shapes them) ----------------

(defn- word-lines [n]
  (loop [i 0 x 11 acc (transient [])]
    (if (< i n)
      (let [ws (loop [k 0 x x ws []] (if (< k 8) (recur (inc k) (lcg x) (conj ws (str "w" (mod (quot x 65536) 499)))) [x ws]))]
        (recur (inc i) (first ws) (conj! acc (str/join " " (second ws)))))
      (persistent! acc))))

(defn- sales-lines [n]
  (loop [i 0 x 5 acc (transient [])]
    (if (< i n)
      (let [x2 (lcg x) x3 (lcg x2)]
        (recur (inc i) (lcg x3)
               (conj! acc (str "region-" (mod (quot x 4096) 12) ",p" (mod x2 97) "," (inc (mod (quot x2 256) 9)) "," (+ 100 (mod (quot x3 128) 9900))))))
      (persistent! acc))))

;; ---- the probes: the museum's run bodies, eve atoms ----------------------------------------------------------------

;; c05 disk -> atom: swap_counts
(defn swap-counts [lines]
  (let [counts (e/atom ::swap-counts nil)]
    (reset! counts {})
    (doseq [line lines w (str/split line #" ")]
      (swap! counts update w (fnil inc 0)))
    [(count lines)
     [(count @counts) (reduce + (vals @counts))
      (vec (take 5 (sort-by (fn [[w n]] [(- n) w]) @counts)))]]))

;; c05 disk -> atom: swap_stats
(defn swap-stats [lines]
  (let [stats (e/atom ::swap-stats nil) rows (e/atom ::swap-rows nil)]
    (reset! stats {}) (reset! rows 0)
    (doseq [line lines]
      (let [[region _ qty cents] (str/split line #",")
            qty (parse-long qty) cents (parse-long cents)]
        (swap! rows inc)
        (swap! stats update region
               (fn [s] (if s
                         (-> s (update :n inc) (update :units + qty) (update :lo min cents) (update :hi max cents))
                         {:n 1 :units qty :lo cents :hi cents})))))
    [@rows (vec (for [[region {:keys [n units lo hi]}] (sort-by key @stats)] [region n units lo hi]))]))

;; c06 atom -> socket: snapshot_to_sink (the snapshot string is what the socket would receive)
(defn snapshot-to-sink [n]
  (let [inventory (e/atom ::inventory nil)]
    (reset! inventory {})
    (loop [i 0 x 7]
      (when (< i n)
        (let [sku (str "sku-" (mod x 997)) delta (- (mod (quot x 1024) 21) 10)]
          (swap! inventory update sku (fn [{:keys [qty moves] :or {qty 0 moves 0}}] {:qty (+ qty delta) :moves (inc moves)}))
          (recur (inc i) (lcg x)))))
    (let [out (apply str (for [[sku {:keys [qty moves]}] (sort-by key @inventory)] (str sku " " qty " " moves "\n")))]
      [n (count out)])))

;; c06 atom -> socket: events_to_sink
(defn events-to-sink [n]
  (let [session (e/atom ::session nil)
        step (fn [s amount] (let [total (+ (:total s) amount)] (assoc s :total total :count (inc (:count s)) :peak (max (:peak s) total))))
        event-line (fn [i] (let [amount (- (mod (* i 7919) 201) 100) s (swap! session step amount)]
                             (str i " " amount " " (:total s) " " (:peak s) "\n")))]
    (reset! session {:total 0 :count 0 :peak 0})
    (let [sent (reduce + (map (fn [batch] (count (apply str (map event-line batch)))) (partition-all 512 (range n))))]
      [n sent (into (sorted-map) @session)])))

;; c16 unshared atom: atom_counter
(defn atom-counter [n]
  (let [total (e/atom ::total nil) odd (e/atom ::odd nil)]
    (reset! total 0) (reset! odd 0)
    (doseq [i (range n)]
      (swap! total + (mod (* i 7919) 1000))
      (when (odd? i) (swap! odd inc)))
    [n [@total @odd]]))

;; c16 unshared atom: atom_map_accum
(defn atom-map-accum [n]
  (let [acc (e/atom ::acc nil)]
    (reset! acc {})
    (doseq [i (range n)]
      (swap! acc update (mod (* i 31) 101) (fnil + 0) i))
    (let [m @acc]
      [n [(count m) (reduce + (vals m)) (get m 7)]])))

;; c16 unshared atom: atom_vec_conj
(defn atom-vec-conj [n]
  (let [hits (e/atom ::hits nil) last-seen (e/atom ::last-seen nil)]
    (reset! hits []) (reset! last-seen nil)
    (doseq [i (range n)]
      (let [x (mod (* i 2654435761) 1000003)]
        (when (< (mod x 100) 3) (swap! hits conj x))
        (reset! last-seen x)))
    [n [(count @hits) (reduce + @hits) @last-seen]]))

;; the eve shape the museum leaves out: atom -> IO edge — a held atom's state read, transformed and packed for the wire
(defn atom-to-io-edge [n]
  (let [inventory (e/atom ::inventory-io nil)]
    (reset! inventory {})
    (loop [i 0 x 7]
      (when (< i n)
        (swap! inventory update (str "sku-" (mod x 997)) (fnil + 0) (- (mod (quot x 1024) 21) 10))
        (recur (inc i) (lcg x))))
    (let [bs (chunk/chunk-bytes (chunk/pack (into [] (comp (filter (fn [[_ q]] (pos? q))) (map (fn [[s q]] [s q]))) @inventory)))]
      [n #?(:cljs (.-length bs) :default (count bs))])))

(def probes
  [["swap_counts" :lines (fn [n] (word-lines n)) swap-counts]
   ["swap_stats" :lines (fn [n] (sales-lines n)) swap-stats]
   ["snapshot_to_sink" :n identity snapshot-to-sink]
   ["events_to_sink" :n identity events-to-sink]
   ["atom_counter" :n identity atom-counter]
   ["atom_map_accum" :n identity atom-map-accum]
   ["atom_vec_conj" :n identity atom-vec-conj]
   ["atom_to_io_edge" :n identity atom-to-io-edge]])

(defn run!
  "Every probe at size n: input built outside the measured region, the probe once untimed (a first load or compile is
   not the workload), then once measured. opts :alloc-fn (no args -> this thread's allocated bytes) where the host
   has one."
  [n {:keys [alloc-fn only]}]
  (doseq [[pname _ input f] probes
          :when (or (nil? only) (= only pname))]
    (let [in (input n)
          _ (f in)
          a0 (when alloc-fn (alloc-fn))
          t0 (proc/now-ms)
          [units result] (f in)
          ms (- (proc/now-ms) t0)
          a1 (when alloc-fn (alloc-fn))]
      (println (str "#museum probe " pname " units " units " allocs " (if alloc-fn (- a1 a0) "-")
                    " ns " (long (* 1000000 ms)) " result-hash " (hash (pr-str result)))))))

(defn -main [& args]
  (run! (parse-long (or (first args) "2000")) {:only (second args)}))
