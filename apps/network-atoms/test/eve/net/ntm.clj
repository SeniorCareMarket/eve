(ns eve.net.ntm
  "NTM: eve.stm over network atoms, leaderless (doc/network-atoms/JOURNAL-AND-NTM.md §3). A peer process seats the
   commit-point clock and every ref on network atoms — the clock on the first broker, ref i's cell and commit lock on
   broker 1 + (i mod K), each broker its own process — and runs the SAME eve.stm code a thread runs against refs: lock,
   validate, claim, install, against the atoms, with no coordinator. Every peer makes its refs in one order (the lock
   order). SEAT \"disk:DIR\" seats the same refs on eve disk domains under DIR instead (the disk tier, for N6's
   measurement on disk first).

     bb -cp … -m eve.net.ntm portable ENDPOINTS API-KEY                     (N1: test/eve/stm/portable.cljc)
     bb -cp … -m eve.net.ntm peer SEAT ENDPOINTS API-KEY MODE PEER-ID N LOG [hold]

   ENDPOINTS: broker URLs, comma-separated (the clock's first). MODE transfer | audit | skew-x | skew-y | commute. A
   peer prints {:ready …}, appends one EDN line per committed transaction to LOG, prints {:done …} and exits 0. With
   hold, the peer's first commit stops inside its commit section, holding its commit locks (a validator that prints
   {:holding …} and blocks), until it is killed."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [eve.atom :as ea]
            [eve.net.atom :as na]
            [eve.net.cell :as cell]
            [eve.net.platform :as platform]
            [eve.stm :as stm]))

(defn say [m] (println (pr-str m)) (flush))

(def REFS "the transfer world's refs" 4)
(def START "each transfer ref's starting balance" 1000)

(defn- net-cell [endpoint api-key atom-id]
  (let [cfg {:endpoint endpoint :domain-id "jn" :atom-id atom-id :api-key api-key}
        ra (na/remote-atom cfg (platform/platform))]
    ((requiring-resolve 'eve.net.run/run) (platform/platform) ((requiring-resolve 'eve.net.wire/create) cfg))
    (cell/cell ra)))

(defn seat-of
  "{:clock atom :seat-for (fn [name] seat)} for SEAT over the endpoints"
  [seat endpoints api-key]
  (if (str/starts-with? seat "disk:")
    (let [dir (subs seat 5)]
      {:clock (ea/lookup-or-create-mmap-atom! (ea/persistent-atom-domain (str dir "/clock")) "clock" 0)
       :seat-for (fn [_ nm] {:domain-path (str dir "/" nm) :name nm})})
    (let [eps (vec endpoints)]
      {:clock (net-cell (first eps) api-key "clock")
       :seat-for (fn [i nm] (let [ep (nth eps (inc (mod i (dec (count eps)))))]
                              {:cell (net-cell ep api-key nm) :lock (net-cell ep api-key (str nm "-lock")) :id nm}))})))

(defn seat-clock!
  "the clock seated, holding 0 when it holds nothing yet"
  [c]
  (swap! c (fn [v] (if (nil? v) 0 v)))
  (stm/seat-clock! c))

(defn- holder
  "a validator that, the first time it runs (inside a commit section, the locks held), prints {:holding …} and blocks"
  [peer-id]
  (let [first? (atom true)]
    (fn [_] (when (compare-and-set! first? true false)
              (say {:holding peer-id})
              @(promise))
      true)))

(defn peer-role [seat endpoints api-key mode peer-id n log hold?]
  (let [{:keys [clock seat-for]} (seat-of seat endpoints api-key)
        _ (seat-clock! clock)
        v (when hold? (holder peer-id))
        mk (fn [i nm x] (stm/make-ref x (cond-> {:seat (seat-for i nm)} v (assoc :validator v))))
        refs (mapv (fn [i] (mk i (str "acct-" i) START)) (range REFS))
        [x y] [(mk 0 "skew-x" 50) (mk 1 "skew-y" 50)]
        counter (mk 2 "counter" 0)
        logf (io/file log)
        rng (java.util.Random. (hash peer-id))
        out (fn [m] (spit logf (str (pr-str (assoc m :p peer-id)) "\n") :append true))]
    (say {:ready :ntm-peer :id peer-id :mode mode})
    (dotimes [k n]
      (case mode
        "transfer" (let [a (.nextInt rng REFS) b (mod (+ a 1 (.nextInt rng (dec REFS))) REFS) amt (inc (.nextInt rng 5))]
                     (stm/run-in-transaction (fn [] (stm/alter* (nth refs a) - [amt]) (stm/alter* (nth refs b) + [amt])))
                     (out {:k k :from a :to b :amt amt}))
        "audit" (let [vs (stm/run-in-transaction (fn [] (mapv stm/deref-ref refs)))]
                  (out {:k k :vals vs :sum (reduce + vs)}))
        ;; write skew: each side lowers its own ref only while x + y stays above 50, ENSURING the other's
        "skew-x" (let [r (stm/run-in-transaction (fn [] (stm/ensure* y)
                                                   (if (> (+ (stm/deref-ref x) (stm/deref-ref y)) 50) (do (stm/alter* x dec []) :dec) :held)))]
                   (out {:k k :r r}))
        "skew-y" (let [r (stm/run-in-transaction (fn [] (stm/ensure* x)
                                                   (if (> (+ (stm/deref-ref x) (stm/deref-ref y)) 50) (do (stm/alter* y dec []) :dec) :held)))]
                   (out {:k k :r r}))
        "commute" (do (stm/run-in-transaction (fn [] (stm/commute* counter inc [])))
                      (out {:k k}))))
    (say {:done :ntm-peer :id peer-id :final {:accts (mapv stm/deref-ref refs) :x (stm/deref-ref x) :y (stm/deref-ref y)
                                              :counter (stm/deref-ref counter)}
          :stats (stm/stats)})
    (shutdown-agents)
    (System/exit 0)))

(defn portable-role
  "N1: test/eve/stm/portable.cljc with every ref and the clock seated on network atoms"
  [endpoints api-key]
  (let [{:keys [clock seat-for]} (seat-of "net" endpoints api-key)
        n (atom 0)]
    (seat-clock! clock)
    (load-file "test/eve/stm/portable.cljc")
    (let [mk (fn [v & [opts]] (let [i (swap! n inc)] (stm/make-ref v (assoc (or opts {}) :seat (seat-for i (str "pr-" i))))))]
      (with-redefs-fn {(resolve 'stm-portable/mk) mk} (fn [] ((resolve 'stm-portable/run)))))
    (say {:done :portable :seated-refs @n})
    (shutdown-agents)
    (System/exit 0)))

(defn -main [role & args]
  ;; JN_STALE_MS: how long a waiter watches one holder's seated lock before resolving it as dead
  ;; (eve.stm/*seated-lock-stale-ms*; N6's before-measurement sets it past the run to watch the old wait)
  (when-let [ms (System/getenv "JN_STALE_MS")]
    (alter-var-root #'stm/*seated-lock-stale-ms* (constantly (parse-long ms))))
  (case role
    "portable" (let [[eps k] args] (portable-role (str/split eps #",") k))
    "peer" (let [[seat eps k mode id n log hold] args]
             (peer-role seat (str/split eps #",") k mode id (parse-long n) log (= hold "hold")))))
