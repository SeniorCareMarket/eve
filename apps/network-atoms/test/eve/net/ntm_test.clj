(ns eve.net.ntm-test
  "doc/network-atoms/JOURNAL-AND-NTM.md §3, N1–N4 and N6, run on the network: eve.stm seated on network atoms
   (eve.net.ntm), the clock on one broker and each ref's cell and lock on its own broker — each broker its own process
   (eve.net.broker over an eve disk atom), every block in one store (eve.net.store, files) — and peers as separate
   processes on babashka and (JN_JVM_CP) the JVM. No coordinator: each peer runs eve.stm against the atoms.

     bb -cp <bb roots>:test:apps/network-atoms/test -m eve.runner.bb-main test eve.net.ntm-test

   Each row prints one line `JN <row> PASS|FAIL …`."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [eve.net.journal-net-test :as jt :refer [spawn wait-for exit-of kill-9! kill-all! fresh-dir report acked hosts]]))

(defn world!
  "a store and k + 1 brokers (the clock's, then one per ref seat; on the JVM with JN_JVM_CP, as journal-net-test's) over
   dir, each broker collecting in its own key space of the store: {:dir :endpoints :key}"
  [dir k]
  (let [secret (str (random-uuid)) key (str "k-" (random-uuid))
        s (spawn dir :bb "store" (str dir "/store") secret)
        store-url (str "http://127.0.0.1:" (:port (wait-for s :ready 30000)) "/blobs/")
        ;; each broker its own domain's key space in the one store (JN_KEY_PREFIX): production's per-domain bucket
        bs (mapv (fn [i] (let [d (str dir "/b" i)]
                           (.mkdirs (io/file d))
                           (binding [jt/*env* (assoc jt/*env* "JN_KEY_PREFIX" (str "b" i "."))]
                             (spawn d (jt/broker-host) "broker" d store-url secret key "60" "0"))))
                 (range (inc k)))]
    {:dir dir :key key :endpoints (mapv (fn [b] (str "http://127.0.0.1:" (:port (wait-for b :ready 120000)))) bs)}))

(defn ntm [w host & args]
  (binding [jt/*main* "eve.net.ntm"] (apply spawn (:dir w) host args)))

(defn ntm-peer [w host seat mode id n & [hold]]
  (apply ntm w host "peer" seat (str/join "," (:endpoints w)) (:key w) mode id (str n) (str (:dir w) "/" id ".log")
         (when hold ["hold"])))

(defn done-line [p ms] (try (wait-for p :done ms) (catch Exception _ nil)))

(defn final-values
  "every ref's value now, read by a fresh peer in one transaction after the others are gone"
  ([w] (final-values w "net"))
  ([w seat] (:final (wait-for (ntm-peer w :bb seat "audit" (str "fin-" (System/nanoTime)) 1) :done 300000))))

;; ── N1: the stock STM contract, every ref and the clock on network atoms ─────────────────────────────────────────

(deftest n1-portable-contract
  (let [w (world! (fresh-dir "n1") 3)
        p (ntm w (last (hosts)) "portable" (str/join "," (:endpoints w)) (:key w))
        done (done-line p 3600000)
        raw (keep :raw @(:lines p))
        summary (first (filter (fn [l] (str/starts-with? l "PROBE-STM-PORTABLE")) raw))
        fails (filter (fn [l] (str/starts-with? l "FAIL")) raw)
        ok (and done (some? summary) (str/includes? summary "ALL") (empty? fails))]
    (try
      (report "N1" ok :summary summary :seated-refs (:seated-refs done) :fails (vec fails) :brokers (count (:endpoints w)))
      (is (some? done) "the portable suite ran to its end")
      (is (empty? fails) (pr-str fails))
      (is (and summary (str/includes? summary "ALL")) summary)
      (finally (kill-all!)))))

;; ── N2: no jagged transaction — two peers transfer across brokers, a third reads all refs in one dosync ───────────

(deftest n2-no-jagged-reads
  (let [w (world! (fresh-dir "n2") 3)
        hs (hosts)
        ts [(ntm-peer w (first hs) "net" "transfer" "t0" 30) (ntm-peer w (last hs) "net" "transfer" "t1" 30)]
        a (ntm-peer w :bb "net" "audit" "a0" 60)
        exits (mapv (fn [p] (exit-of p 1800000)) (conj ts a))
        audits (acked [(str (:dir w) "/a0.log")])
        transfers (acked [(str (:dir w) "/t0.log") (str (:dir w) "/t1.log")])
        total (* 4 1000)
        bad (remove (fn [{:keys [sum]}] (= total sum)) audits)
        moved (count (distinct (map :vals audits)))
        final (final-values w)
        ok (and (every? #{0} exits) (= 60 (count audits)) (= 60 (count transfers)) (empty? bad) (= total (reduce + (:accts final)))
                (< 1 moved))]
    (try
      (report "N2" ok :transfers (count transfers) :audits (count audits) :jagged (count bad) :distinct-snapshots moved
              :final-accts (:accts final) :hosts hs :exits exits)
      (is (every? #{0} exits))
      (is (empty? bad) (pr-str (take 3 bad)))
      (is (< 1 moved) "the audits read while the transfers moved the refs")
      (finally (kill-all!)))))

;; ── N3: write skew guarded by ensure; N4: commute folds at commit ────────────────────────────────────────────────

(deftest n3-n4-skew-and-commute
  (let [w (world! (fresh-dir "n3") 3)
        hs (hosts)
        sk [(ntm-peer w (first hs) "net" "skew-x" "sx" 40) (ntm-peer w (last hs) "net" "skew-y" "sy" 40)]
        cm [(ntm-peer w (first hs) "net" "commute" "c0" 20) (ntm-peer w (last hs) "net" "commute" "c1" 20)
            (ntm-peer w :bb "net" "commute" "c2" 20)]
        exits (mapv (fn [p] (exit-of p 1800000)) (concat sk cm))
        last-final (final-values w)
        decs (count (filter (fn [l] (= :dec (:r l))) (acked [(str (:dir w) "/sx.log") (str (:dir w) "/sy.log")])))
        commits (count (acked (map (fn [i] (str (:dir w) "/c" i ".log")) (range 3))))]
    (try
      (let [xy (+ (:x last-final) (:y last-final))
            ok3 (and (every? #{0} (take 2 exits)) (= 50 xy) (= 50 decs))]
        (report "N3" ok3 :x (:x last-final) :y (:y last-final) :x+y xy :decrements decs :exits (vec (take 2 exits)))
        (is (= 50 xy) "x + y never goes below the guard: write skew is refused")
        (is (= 50 decs)))
      (let [ok4 (and (every? #{0} (drop 2 exits)) (= 60 (:counter last-final)) (= 60 commits))]
        (report "N4" ok4 :counter (:counter last-final) :commutes commits :peers 3 :exits (vec (drop 2 exits)))
        (is (= 60 (:counter last-final))))
      (finally (kill-all!)))))

;; ── N6: a peer dies holding commit locks — on disk first, then on the network ───────────────────────────────────
;; Each seat runs twice: with the waiter's staleness bound pushed past the run (JN_STALE_MS, eve.stm's old wait: the
;; gap, measured — the other peer must NOT finish) and with eve.stm's own bound (the other peer finishes, the sum of
;; the balances intact: the dead holder's transfer is all or nothing).

(defn- n6-run [seat-kind stale-ms wait-ms]
  (let [dir (fresh-dir (str "n6-" seat-kind (if stale-ms "-old" "")))
        w (if (= seat-kind "net") (world! dir 3) {:dir dir :endpoints ["-"] :key "-"})
        seat (if (= seat-kind "net") "net" (str "disk:" dir "/refs"))]
    (binding [jt/*env* (if stale-ms {"JN_STALE_MS" (str stale-ms)} {})]
      (let [holder (ntm-peer w :bb seat "transfer" "h" 5 true)
            held (wait-for holder :holding 300000)
            _ (kill-9! holder)
            t0 (System/currentTimeMillis)
            other (ntm-peer w :bb seat "transfer" "o" 3)
            done (done-line other wait-ms)
            ms (- (System/currentTimeMillis) t0)]
        (kill-9! other)
        {:held (boolean held) :done done :ms ms
         :final (when done (binding [jt/*env* {}] (final-values w seat)))}))))

(defn- n6-case [seat-kind]
  (let [old (n6-run seat-kind 3600000 45000)
        _ (kill-all!)
        new (n6-run seat-kind nil 180000)
        total (* 4 1000)
        sum (some->> new :final :accts (reduce +))
        ok (and (:held old) (nil? (:done old)) (:held new) (some? (:done new)) (= total sum))]
    (report (str "N6-" seat-kind) ok
            :old-wait (if (:done old) (str "FINISHED in " (:ms old) " ms (the gap did not show)")
                          (str "blocked " (:ms old) " ms on the dead holder's lock"))
            :resolved (if (:done new) (str "finished 3 transfers in " (:ms new) " ms") (str "did not finish in " (:ms new) " ms"))
            :final-accts (some-> new :final :accts) :sum sum
            :stale-locks-resolved (get-in new [:done :stats :stale-locks-resolved]))
    (is (nil? (:done old)) (str seat-kind ": the check sees the gap (without resolution the other peer waits)"))
    (is (some? (:done new)) (str seat-kind ": a peer continues after a lock holder dies"))
    (is (= total sum) (str seat-kind ": the dead holder's transfer is all or nothing"))
    (kill-all!)))

(deftest n6-dead-lock-holder
  (try (doseq [k ["disk" "net"]] (testing k (n6-case k)))
       (finally (kill-all!))))
