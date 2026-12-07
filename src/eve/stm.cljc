(ns eve.stm
  "eve.stm — software transactional memory in Eve, on Eve atoms,
  with no host STM beneath: stock Clojure STM semantics
  (clojure.lang.LockingTransaction / RT / Ref) over a per-ref
  construction in which every dynamic is replaced by an Eve
  primitive. The user page is doc/stm.md.

  THE CONSTRUCTION

  Each ref's cell is the SOLE atom of its own Eve atom domain
  (ea/make-atom-domain), so the cell's contention domain is the
  ref itself; a ref IS a one-atom domain.

  The cell: {:txid :val :touched :failures}. txid is in
  commit-point units — one committed tx advances its refs' txids
  by exactly 1.

  A transaction attempt carries a read point p (a value of the
  commit-point clock) and reads each ref as of p from its
  versioned history — point -> value entries capped at
  :max-history (default 10) — folded with the attempt's own
  writes. A read is never a value staged at a later point: the
  multi-ref snapshot defect this prevents is the JAGGED
  transaction, a combination of ref values that never existed at
  one commit point. (A single atom's snapshot cannot tear; the
  defect lives in the layer above the atoms.)

  Commit: lock each written/ensured ref in creation order (a CAS
  claim on the ref's own lock atom, carrying the attempt),
  validate (ensured and altered refs' txids must equal the values
  the attempt read — commute writes are not validated and fold at
  install), claim the next commit point from the commit-point
  clock (an Eve atom of one long: CAS-increment), install each
  written ref with ONE CAS on its own cell atom (the value, its
  history entry, and its pending send queue ride the same CAS),
  run validators, release agents. The point is claimed before
  the first install and held until the last, so no reader sees
  part of a commit.

  THERE IS NO SINGLE ATOMIC SWAP ANYWHERE IN THE CONSTRUCTION:
  the atomic unit is one CAS per ref, which is also the unit
  contention can collide on.

  Retry: ordinary retries are unbounded and never counted. A
  retry whose cause is a basis fault (a cell whose txid/failures
  lie beyond the commit-point clock — only a write that bypassed
  this layer can produce one) is counted per run-in-transaction
  invocation and bounded: at the bound (10,000, stock
  LockingTransaction RETRY_LIMIT parity) the runner throws
  IllegalStateException (\"Transaction failed after reaching retry
  limit\") instead of spinning.

  WATCHES AND VALIDATORS live in the ref record itself: a watch
  map and a validator fn in the ref's own state atom. The
  mechanics are the trunk watch core in eve.atom (registry ops,
  the validator check, the firing loop) — one implementation
  for atoms and refs. This layer adds the transactional
  scheduling: validators run at commit against final values,
  and watches fire once per written ref after the winning
  installs, exactly as an atom's watches fire on every
  successful swap.

  The SINGLE-WRITER CONTRACT: a ref's cell is written ONLY
  through this namespace — a winning commit's install CAS, the
  sends this namespace releases at commit, and make-ref at
  creation.
  A body writing a cell atom directly is outside the contract:
  state that needs uncoordinated writers is a plain Eve atom, not
  a ref. An out-of-band write can move a cell where no legal
  commit sequence can put it; the basis-fault bound above is the
  runner's answer.

  INTERRUPTION is cooperative, as it must be at the Eve level:
  the runner checks the running thread's interrupt state once per
  attempt and abandons with InterruptedException. On the JVM seat
  that is the thread's own flag.

  AGENTS: Eve has no agent machinery in its standalone tree, so
  sends are a SEAM here, not an assumption: dispatch! holds a
  message in the attempt record inside a transaction and releases
  it through the installed send dispatcher exactly once, after the
  winning commit; outside a transaction it dispatches immediately.
  An Eve agent layer, when built, installs its executor as the
  dispatcher.

  CONTENTION DOMAINS ARE TIERED: a ref's Eve domain is its
  contention domain at the memory tier; a disk-tier atom's
  contention domain is a process; a network-tier atom's is a
  whole server — in a network organization each ref is its own
  server with its own atom broker, and cross-broker commit is
  protocol design, not a substrate primitive.

  MEMORY LAW: all transactional state lives in atoms — cells in
  Eve atoms (one per ref domain), the clock in one atom, attempt
  records and ref state in per-scope host atoms. No journals, no
  side tables outliving their scope, no counters on headers.

  DISK-TIER SEATING: the construction above is the memory tier —
  its clock is one host atom and its locks live in refs' host
  state atoms, so one process's transactions are the whole world.
  seat-clock! + make-ref's :seat opt seat the SAME mechanism at
  the disk tier: the clock in a shared persistent Eve atom, each
  ref's cell in its own persistent domain, and its commit lock in
  the cell's Eve meta-atom (eve.atom/meta-atom) — the seating
  that scopes for two processes to transact against the same
  refs. Nothing else changes: lock order, validation, claim,
  install and retry are the same code paths, dispatched on where
  the state lives.

  HISTORY ENCODING: this release stores the versioned history
  in the FLAT encoding — one flat [p1 v1 p2 v2 ...] vector per
  cell (collated from lane-m/stm-standing on the operator's
  ruling, Nov 15 2026; the cell comment below gives the
  measurement that convicted the old shape). The prior encoding
  (a vector of {:point :value} maps) does not read under this
  one and this one does not read it: worlds seated under the
  old encoding must be re-created — there is no in-place
  migration.

  The construction is written against deref / CAS / own-domain
  atoms only, so the port surface per target is the seat's atom +
  domain affordances."
  (:refer-clojure :exclude [ref alter commute ref-set ensure sync dosync
                            ref-history-count ref-min-history ref-max-history
                            swap! reset! compare-and-set!])
  (:require [eve.atom :as ea]
            ;; The core of some seats (notably clojerl) accepts only its
            ;; own Atom. Ref cells / seated clocks and locks are Eve atoms;
            ;; the host seam dispatches both those and ordinary host atoms.
            [eve.host :refer [swap! reset! compare-and-set!]]
            ;; eve.process exists only in the adapter Eve tree; the
            ;; seats that need its clock (below) are exactly the ones
            ;; that tree serves
            #?@(:lpy [[eve.process :as proc]]
                :cljr [[eve.process :as proc]]
                :clje [[eve.process :as proc]]
                :jank [[eve.process :as proc]])))

;; ---------------------------------------------------------------------------
;; the retry signal: ONE shared exception instance, thrown by a failed
;; validation, caught only by run-in-transaction (by its ex-data mark).
;; User code catching ExceptionInfo/Throwable around a dosync body can
;; swallow it -- the JVM's RetryEx has exactly the same exposure.

(defonce ^:private retry-signals (atom {}))

(defn- retry-ex
  "The retry signal for a cause: one cached instance per cause (the
   shared-instance economy of the single signal, kept), its ex-data
   carrying :eve.stm/retry-cause so the runner can count retries BY
   CAUSE (Agent 3's measurement, Q-STM-WAIT): :body-wait,
   :validator-bound, :validation, :history-trim, :install-cas,
   :lock-taken (a seated commit whose lock was taken from it as a
   dead holder's: its claim refused, see resolve-stale-lock!),
   :unspecified. (No :writer-lock: lock! waits for the writer lock
   without a bound and never retries.)"
  ([] (retry-ex :unspecified))
  ([cause]
   (or (get @retry-signals cause)
       (let [e (ex-info "eve.stm: transaction retry"
                        {:eve.stm/retry true :eve.stm/retry-cause cause})]
         (swap! retry-signals assoc cause e)
         e))))

(defn- signal-of
  "The STM signal an exception carries, or nil. On most seats a
   signal reaches the runner as itself. On the CLR seat, .NET wraps
   anything thrown inside a comparison callback (Array.Sort) into
   System.InvalidOperationException (\"Failed to compare two
   elements in the array\"), with the original as InnerException —
   a retry signal thrown through such a sort arrived wrapped and
   the runner missed it (F-ANTS-5, ants lane smoke-cljr4 trace).
   One level: .NET wraps once. Other seats: identity."
  [e]
  #?(:cljr (if (or (:eve.stm/retry (ex-data e))
                   (:eve.stm/basis-fault (ex-data e))
                   (:eve.stm/interrupted (ex-data e)))
             e
             (let [inner (some-> e .InnerException)]
               (when (and inner
                          (or (:eve.stm/retry (ex-data inner))
                              (:eve.stm/basis-fault (ex-data inner))
                              (:eve.stm/interrupted (ex-data inner))))
                 inner)))
     :default e))

(defn retry-ex? [e]
  (boolean (and (map? (ex-data (signal-of e))) (:eve.stm/retry (ex-data (signal-of e))))))

;; ---------------------------------------------------------------------------
;; the basis-fault signal: the retry signal's sibling, thrown instead
;; of it when a failure carries the out-of-band signature (a cell
;; standing beyond the commit-point clock -- see beyond-clock?). The
;; runner counts these per transaction invocation and, at
;; basis-fault-limit, faults the transaction (IllegalStateException)
;; rather than retrying.

(defonce ^:private basis-fault-signal (atom nil))

(defn- basis-fault-ex []
  (or @basis-fault-signal
      (let [e (ex-info "eve.stm: transaction basis fault (cell moved outside the STM)"
                       {:eve.stm/basis-fault true})]
        (reset! basis-fault-signal e)
        e)))

(defn basis-fault-ex? [e]
  (boolean (and (map? (ex-data (signal-of e))) (:eve.stm/basis-fault (ex-data (signal-of e))))))

;; ---------------------------------------------------------------------------
;; host seam: the few things this layer needs from the seat — a wall
;; clock, a sleep, an interrupt flag, and the seat's exception shapes.
;; The clock uses eve.atom's own idiom (#?(:cljs (js/Date.now)
;; :default (System/currentTimeMillis))) on the seats that have a
;; System, and Eve's portable adapter clock (eve.process/now-ms) on
;; the seats that do not (Basilisp, ClojureCLR, clojerl — the reason
;; eve.process exists). The exception
;; constructors are reader arms in this one file (not per-host
;; forks): stock's classes where the seat has them — the JVM and the
;; JVM-surface dialects through their :clj/:jank arms — and an
;; ex-info carrying the same fact where it does not (the CLJS
;; family), so the retry/fault logic never has to name a class its
;; seat cannot see. The 12-host matrix pass added these arms; the
;; JVM forms are byte-identical to what ran before it.

(defn- now-ms []
  #?(:cljs (js/Date.now)
     ;; the seats with no java.lang.System take Eve's portable clock
     ;; (eve.process/now-ms — the adapter clock eve.atom uses there)
     :lpy (proc/now-ms)
     :cljr (proc/now-ms)
     :clje (proc/now-ms)
     :default (System/currentTimeMillis)))

(defn- sleep-ms [ms]
  #?(:jank (proc/sleep-ms! ms)
     ;; jank has no Thread shim and claims :clj in reader
     ;; conditionals, so its arm must precede :clj (Eve's own process
     ;; completion sleeps on this seat — adapters/process/jank, the
     ;; same proc/sleep-ms! eve.atom calls there)
     :clj (Thread/sleep ms)
     :lpy (proc/sleep-ms! ms)
     ;; seats without a sleep spin against the wall-clock deadline
     ;; instead (await-unlocked! bounds the wait by now-ms either way)
     :default nil))

(defn- illegal-state [msg]
  #?(:lpy (IllegalStateException. msg)
     :jank (ex-info msg {:eve.stm/illegal-state true})
     :clj (IllegalStateException. msg)
     :cljr (System.InvalidOperationException. msg)
     :cljs (js/Error. msg)
     :default (ex-info msg {:eve.stm/illegal-state true})))

;; ---------------------------------------------------------------------------
;; attempt statistics (probes read these; the runner maintains them)

(defonce ^:private stats* (atom {:attempts 0 :retries 0 :commits 0 :retry-causes {}}))

(defn stats [] @stats*)

(defn reset-stats! [] (reset! stats* {:attempts 0 :retries 0 :commits 0 :retry-causes {}}) nil)

;; ---------------------------------------------------------------------------
;; the commit-point clock: one atom holding the last commit point.
;; It carries no ref's data; it is the ordering stock keeps as
;; LockingTransaction's global lastPoint, and the only state refs of
;; one program share.

(defonce ^:private commit-point (atom 0))

;; ---------------------------------------------------------------------------
;; disk-tier seating of the clock: when a program seats the clock in
;; an Eve atom -- a persistent atom every process taking part opens --
;; claims and reads go through that atom and the points are one
;; global order across processes. Unseated, the host atom above is
;; the clock, exactly as before.

(defonce ^:private clock-cell (atom nil))

(declare ensure-process-tag!)

(defn seat-clock!
  "Seat the commit-point clock in the Eve atom `a` (which holds a long,
   the last claimed commit point, or the clock record a seated commit
   writes: {:point :tx :aborted}, see claim-point!). Returns `a`."
  [a]
  (reset! clock-cell a)
  (ensure-process-tag!)
  a)

(defn- clock-map
  "The seated clock's value as its record: {:point the last claimed
   commit point, :tx {printed-attempt-id {:cp :writes {ref-sid final}}} the
   seated commits claimed and not yet finished, :aborted [attempt-id]
   the commits a waiter refused as dead holders'} -- a bare long (a
   clock no seated commit has claimed through) is the record with no
   commit in flight."
  [v]
  (if (map? v) v {:point (or v 0) :tx {} :aborted []}))

(defn- tx-key
  "an attempt's key in the clock record's :tx: its id printed (an id
   may be a vector, [tag n], and a network atom's map keys are strings,
   keywords, symbols or numbers)"
  [id]
  (pr-str id))

(defn- clock-now []
  (if-let [c @clock-cell]
    (let [v @c] (if (map? v) (:point v) v))
    @commit-point))

(defn- claim-point!
  "Claim the next commit point. A seated commit that installs into
   seated refs (writes: {ref-sid final}, non-empty) claims it in the
   clock RECORD, with its writes, in the same CAS -- unless a waiter
   has already refused it there as a dead lock holder's (:aborted),
   when it throws the retry signal (:lock-taken) and installs
   nothing. The clock is the one atom every seated party shares, so
   the claim and the refusal are ordered: a commit either claimed
   before any waiter gave up on it (its writes are then rolled
   forward by whoever takes its locks) or never claims at all."
  ([] (claim-point! nil nil))
  ([att writes]
   (if-let [c @clock-cell]
     (if (empty? writes)
       (let [v (swap! c (fn [v] (if (map? v) (update v :point inc) (inc v))))]
         (if (map? v) (:point v) v))
       (let [id (:id att)
             v (swap! c (fn [v] (let [m (clock-map v)]
                                  (if (some (fn [a] (= a id)) (:aborted m))
                                    m
                                    (let [cp (inc (:point m))]
                                      (-> m (assoc :point cp) (assoc-in [:tx (tx-key id)] {:cp cp :writes writes})))))))]
         (or (get-in (clock-map v) [:tx (tx-key id) :cp])
             (throw (retry-ex :lock-taken)))))
     (swap! commit-point inc))))

(defn- finish-claim!
  "The seated commit att's record dropped from the clock once its
   installs are done (a commit that dies before this leaves its record
   for the waiters that take its locks)"
  [att]
  (when-let [c @clock-cell]
    (swap! c (fn [v] (if (and (map? v) (contains? (:tx v) (tx-key (:id att))))
                       (update v :tx dissoc (tx-key (:id att)))
                       v)))))

(def basis-fault-limit
  "How many impossible-progress (basis-fault) failures one
   run-in-transaction invocation tolerates before faulting the
   transaction with an IllegalStateException. The number is stock's:
   LockingTransaction's RETRY_LIMIT is 10000. The SCOPE is
   deliberately narrower than a global attempt cap: only basis
   faults count toward it. Contention retries are not counted, are
   not reset by basis faults, and stay unbounded."
  10000)

(defn- beyond-clock?
  "True when a cell's point stands beyond the commit-point clock.
   This namespace's commit path cannot produce that state: commit!
   claims the next point from the clock and install! writes only
   claimed points, and the clock never decreases. A cell beyond the
   clock was moved by a writer outside the STM — the single-writer
   contract's violation signature."
  [cell]
  (> (:point cell) (clock-now)))

;; ---------------------------------------------------------------------------
;; cells: a ref's committed state {:value :point :version :history},
;; history a newest-first FLAT vector of [point value] pairs laid out
;; as [p1 v1 p2 v2 ...]. ENCODING (2026-11-08, STM standing lane):
;; the retained history used to be a vector of {:point :value} maps;
;; on the bb seat each retained map is its own published tree inside
;; the install CAS and cost ~8-10x the history-0 cell per commit
;; (bisect banks 1-2, docs/stm-standing/STATUS.md). One flat vector
;; publishes as one tree. Cells persisted by the old encoding are
;; NOT readable by this one -- seated worlds must be re-created.
;; The cell atom is
;; the sole atom of a fresh Eve domain minted for this ref alone
;; (eve.atom/atom-domain), seated by name via
;; lookup-or-create-mmap-atom! — the same seat cohost's Eve hosting
;; uses. Domain geometry is Eve's current one; its cost is measured
;; in the lane report (STATUS 4 of the cohost lane; this lane's
;; probe_domains): ~6.8 MB eager heap and ~10^2 ms per domain on
;; the JVM — the binding constraint on ref-heavy programs, named in
;; RESEARCH.md, not hidden here.

(defonce ^:private cell-seq (atom 0))

(defn- new-cell
  "Mint a ref's cell atom. Unseated: the sole atom of a fresh heap
   domain, named from this process's sequence. Seated (seat =
   {:domain-path :name}): the named atom of the persistent domain
   at that path -- created by whichever process asks first, opened
   by the rest (lookup-or-create is cross-process safe)."
  ([x] (new-cell x nil))
  ([x seat]
   (cond
     ;; a seat given as atoms (the network tier's: eve.net.cell over a
     ;; network atom) -- the cell is that atom, holding the initial cell
     ;; when it holds nothing yet (whichever peer asks first sets it)
     (:cell seat)
     (let [a (:cell seat)
           init {:value x :point 0 :version 0 :history []}]
       (swap! a (fn [c] (if (nil? c) init c)))
       a)
     seat
     (ea/lookup-or-create-mmap-atom!
      (ea/persistent-atom-domain (:domain-path seat)
                                 :durable? (:durable? seat true))
      (:name seat)
      {:value x :point 0 :version 0 :history []})
     :else
     (let [d (ea/atom-domain {})
           n (swap! cell-seq inc)]
       (ea/lookup-or-create-mmap-atom! d (str "eve.stm/ref" n)
                                       {:value x :point 0 :version 0 :history []})))))

(defn- lock-cell-for
  "The seated ref's commit lock atom: the cell's Eve meta-atom --
   the atom of the cell's domain registered as eve.meta/<name>,
   which is eve.atom/meta-atom's residence. Opened through
   lookup-or-create (meta-atom's own construction) so this file
   also loads on Eve trees that predate the meta-atom fn; where
   meta-atom exists, (ea/meta-atom cell) returns this same atom."
  [domain name]
  (ea/lookup-or-create-mmap-atom! domain (str "eve.meta/" name) nil))

(defn- cell-deref [r] @(:cell r))

(defn- cell-cas!
  "Value-equality CAS on the ref's Eve cell atom. NOTE the substrate
   fact: on the JVM seat MmapAtom implements clojure.lang.IAtom's
   swap/reset but NOT compareAndSet (the bb form has it; the :clj
   form omits it — eve/atom.cljc, MmapAtom deftype), so a portable
   value-CAS is an Eve-side BUILD row (RESEARCH.md §a). The spike
   composes it from the atom's own arbitration instead: swap! runs
   f under the domain's per-atom arbitration, so a swap whose f
   returns the CURRENT value unchanged when it no longer equals
   old installs nothing semantically — and the returned value
   tells us whether our new value won. Sound because installs are
   additionally serialized by the ref's commit lock (commit! holds
   it across validate+install): the only writers who can interleave
   are other lock-holders, and there are none mid-install. An
   out-of-band writer can still interleave — the single-writer
   contract's outside; worst case it is observed as a lost CAS and
   the install escalates to retry, as designed."
  [r old new]
  (let [res (swap! (:cell r) (fn [cur] (if (= cur old) new cur)))]
    (= res new)))

(defn cell-residence
  "Where a ref's cell lives: :eve-own-domain, always, in this
   namespace — the construction has no shared-domain fallback."
  [r]
  :eve-own-domain)

;; ---------------------------------------------------------------------------
;; refs

(defonce ^:private ref-seq (atom 0))

(defn ref-value? [x] (and (map? x) (= ::ref (:eve.stm/kind x))))

(defn make-ref
  "clojure.lang.Ref's constructor, this namespace's shape. opts:
   :meta, :validator, :min-history, :max-history, and :seat
   {:domain-path :name :durable?} -- the disk-tier seating -- or
   {:cell a :lock l :id name}, a seat given as atoms (the network tier's,
   NTM: eve.net.cell views of network atoms, every peer naming the
   same ones and making its refs in one order, the lock order). The
   disk-tier seating: the
   cell lives in the persistent domain at :domain-path under
   :name, and the ref's commit lock lives in the cell's Eve
   meta-atom. :durable? (default true) is the domain's own open
   opt: false gives the group-commit shape -- commits publish
   without a per-swap force and eve.atom/sync! is the caller's
   barrier (process-crash survival comes from the mapped pages
   either way; the force is for power loss). The cell — and
   its Eve domain — are minted immediately; creation is not
   transactional, as stock's is not."
  ([x] (make-ref x {}))
  ([x opts]
   (when (:seat opts) (ensure-process-tag!))
   (let [cell (new-cell x (:seat opts))]
     {:eve.stm/kind ::ref
      :seq (swap! ref-seq inc)
      ;; the seated ref's name across processes (the clock record's
      ;; key for its writes): the seat's :id, else its domain and name
      :sid (when-let [seat (:seat opts)]
             (or (:id seat)
                 (when (:domain-path seat) (str (:domain-path seat) "#" (:name seat)))))
      :cell cell
      ;; the disk-tier commit lock: the cell's Eve meta-atom, when
      ;; seated; nil (the host state atom's :lock serves) when not
      :lock-cell (when-let [seat (:seat opts)]
                   (or (:lock seat)
                       (lock-cell-for (ea/persistent-atom-domain
                                   (:domain-path (:seat opts))
                                   :durable? (:durable? (:seat opts) true))
                                  (:name (:seat opts)))))
      :state (atom {:validator (:validator opts)
                    :watches {}
                    :meta (:meta opts)
                    :min-history (or (:min-history opts) 0)
                    :max-history (or (:max-history opts) 10)
                    :lock nil})})))

(defn- value-at
  "The cell entry an attempt with read point rp sees: [point value],
   the newest entry with point <= rp — or ::too-short when the
   ref's retained history no longer reaches rp (the attempt must
   retry with a fresh point; stock faults the same way).
   The history is the flat [p1 v1 p2 v2 ...] vector: scan pairs
   newest-first for the first point <= rp."
  [cell rp]
  (if (<= (:point cell) rp)
    [(:point cell) (:value cell)]
    (let [h (:history cell)
          n (count h)]
      (loop [i 0]
        (cond (>= i n) ::too-short
              (<= (nth h i) rp) [(nth h i) (nth h (inc i))]
              :else (recur (+ i 2)))))))

;; ---------------------------------------------------------------------------
;; the attempt record: a per-scope local atom, dynamically bound.
;; {:id :rp (atom nil-or-long) :touched (atom {seq entry})
;;  :held-sends (atom [])}
;; entry: {:ref :base-point :base-value :ensured :actions []}

(def ^:dynamic *tx*
  "The running attempt's record on this thread, or nil."
  nil)

(defn in-transaction? [] (some? *tx*))

(defonce ^:private attempt-seq (atom 0))

;; ---------------------------------------------------------------------------
;; the process tag (disk-tier seating): when set, attempt ids are
;; [tag n] -- globally unique across the processes sharing a world,
;; so a seated lock's holder id never equals another process's
;; attempt id. Unset, ids are plain per-process longs, as before.

(defonce ^:private proc-tag (atom nil))

(defn seat-process-tag!
  "Give this process its attempt-id tag (claimed by the caller from
   a counter every process shares -- the demo claims it from an Eve
   atom in the clock domain). Returns the tag."
  [t]
  (reset! proc-tag t)
  t)

(defn- ensure-process-tag!
  "A seated world's attempt ids must be unique across its processes:
   a seated lock holds its holder's attempt id, and try-lock! takes a
   lock that already holds ITS OWN id as its own. Untagged, every
   process numbers its attempts 1, 2, … -- so a second process's
   attempt 1 finds the first process's attempt-1 lock 'already held'
   and walks into its commit section (measured on the disk tier and
   the network: JOURNAL-AND-NTM.md N6, the first run). Seating the
   clock or a ref therefore gives an untagged process a random tag;
   seat-process-tag! (a tag claimed from a shared counter, the ants
   world's) replaces it."
  []
  (when (nil? @proc-tag)
    (compare-and-set! proc-tag nil
                      (str "p" (now-ms) "-" (rand-int 2147483647) "-" (rand-int 2147483647)))))

(defn- new-attempt-id []
  (let [n (swap! attempt-seq inc)]
    (if-let [t @proc-tag]
      [t n]
      n)))

(defn- read-point!
  "The attempt's read point, fixed lazily at its first ref touch."
  [att]
  (or @(:rp att)
      (let [p (clock-now)]
        (reset! (:rp att) p)
        p)))

(def read-lock-wait-ms
  "How long a read performed WHILE HOLDING COMMIT LOCKS waits on a
   ref whose commit lock another attempt holds before giving its
   attempt up with the plain retry signal (contention: never counted,
   unbounded). The bound applies ONLY under commit locks (Agent 3's
   Q-STM-WAIT ruling): body-phase reads hold no commit locks, so
   their waits cannot form a cycle and are UNBOUNDED, as stock's
   read lock is. Under locks the bound turns a wait that cannot end
   — two committers whose validators each read a ref the other holds
   locked — into a retry. A commit holds its locks far shorter than
   this (defect F1)."
  100)

(def ^:private read-lock-spins
  ;; checks of a held lock before the wait backs off to 1 ms sleeps:
  ;; a fast commit section passes inside the spin; an Eve-cell one
  ;; (milliseconds) is waited out without starving the committer of
  ;; the CPU it needs to finish (measured in cohost, defect F1)
  1000)

(defn- lock-holder
  "The attempt id holding r's commit lock, or nil: the ref's Eve
   meta-atom when the ref is seated at the disk tier, else its host
   state atom (stock's residence)."
  [r]
  (if-let [lc (:lock-cell r)]
    @lc
    (:lock @(:state r))))

(defn- held-by-other
  "The id of the attempt holding r's commit lock when that is not
   att (att nil: any holder), else nil."
  [att r]
  (let [l (lock-holder r)]
    (when (and (some? l) (not= l (:id att))) l)))

(def ^:dynamic *seated-lock-stale-ms*
  "How long a waiter watches a seated commit lock held by ONE attempt
   before it takes the holder for dead (resolve-stale-lock!): the
   disk domain's own staleness for a dead worker's slot (30 s). A
   commit section holds its locks for milliseconds; a holder slower
   than this is refused (it retries) or, when it already claimed its
   commit point, has its writes rolled forward -- either way the
   transaction stays whole."
  30000)

(declare resolve-stale-lock!)

(defn- watch-holder
  "[seen since] after one more look at r's seated lock holder h at
   time t: the same holder keeps its first-seen time; after
   *seated-lock-stale-ms* of one holder its lock is resolved (and the
   watch restarts)"
  [r h t seen since]
  (cond (not= h seen) [h t]
        (and (some? h) (> (- t since) *seated-lock-stale-ms*)) (do (resolve-stale-lock! r h) [nil t])
        :else [seen since]))

(defn- await-unlocked!
  "Stock's read lock (Ref.lock.readLock, taken by
   LockingTransaction.doGet and by Ref.currentVal): do not read r's
   cell while another attempt holds r's commit lock. commit! holds its
   locks from before it claims its commit point until after its last
   install, so a read that passes this wait AFTER its read point was
   fixed sees every install of every commit whose point it can read.
   Without it (defect F1), an attempt whose read point equals a
   commit's point read that commit's installed refs new and its
   not-yet-installed refs old: a torn snapshot, which a read-only
   transaction returns (read-only refs are not validated — stock).
   The wait is UNBOUNDED in body phase and outside a transaction
   (att nil), as Ref.currentVal's read lock is: body-phase reads
   hold no commit locks, so they cannot form a cycle (Agent 3,
   Q-STM-WAIT). Only a read performed while the attempt HOLDS its
   commit locks (commit phase: the :locks-held flag commit! sets)
   is bounded by read-lock-wait-ms and gives up with the retry
   signal, cause :validator-bound. The wait spins read-lock-spins
   checks, then backs off in 1 ms sleeps. An unbounded wait on a
   seated lock that one holder keeps past *seated-lock-stale-ms*
   resolves it as a dead holder's (resolve-stale-lock!)."
  [att r]
  (when (held-by-other att r)
    (let [locks-held (boolean (and att @(:locks-held att)))
          deadline (when locks-held (+ (now-ms) read-lock-wait-ms))]
      (loop [n 0 seen nil since 0]
        (when-let [h (held-by-other att r)]
          (when (and deadline (> (now-ms) deadline))
            (throw (retry-ex :validator-bound)))
          (when (>= n read-lock-spins)
            (sleep-ms 1))
          (if (and (:lock-cell r) (not deadline))
            (let [[seen since] (watch-holder r h (now-ms) seen since)]
              (recur (inc n) seen since))
            (recur (inc n) seen since)))))))

(defn- touch!
  "Enroll ref r in the attempt: read its value as of the attempt's
   read point and record the base it stands at. The read point is
   fixed FIRST; then the read waits out another attempt's commit
   lock on r (await-unlocked!, defect F1)."
  [att r]
  (let [t @(:touched att)]
    (or (get t (:seq r))
        (let [rp (read-point! att)
              _ (await-unlocked! att r)
              cell (cell-deref r)
              va (value-at cell rp)]
          (when (= ::too-short va)
            ;; ::too-short against a cell within the clock is the
            ;; legal history-trim case: plain retry. Against a cell
            ;; beyond the clock the fresh point can never be
            ;; served: a basis fault.
            (throw (if (beyond-clock? cell) (basis-fault-ex) (retry-ex :history-trim))))
          (let [e {:ref r :base-point (first va) :base-value (second va)
                   :ensured false :actions []}]
            (swap! (:touched att) assoc (:seq r) e)
            e)))))

(defn- view-of
  "The attempt's current value of an entry: its base value (as of
   the read point) folded with its own actions, in order."
  [e]
  (reduce (fn [v [op a b]]
            (case op
              :set a
              :commute (apply a v b)))
          (:base-value e)
          (:actions e)))

(defn- record-action! [att r action]
  (touch! att r)
  (swap! (:touched att) update (:seq r)
         (fn [e] (update e :actions conj action)))
  (view-of (get @(:touched att) (:seq r))))

(defn- require-tx! []
  (when-not *tx*
    (throw (illegal-state "No transaction running")))
  *tx*)

;; ---------------------------------------------------------------------------
;; ref operations

(defn deref-ref
  "deref of a ref: inside a transaction, the attempt's view (the
   value as of its read point, folded with its own writes);
   outside, the latest committed value, read once no commit holds
   the ref's lock (Ref.currentVal's read lock: a reader that has
   seen one ref of a commit cannot then see another ref of that
   commit older — defect F1, outside a transaction)."
  [r]
  (if *tx*
    (view-of (touch! *tx* r))
    (do (await-unlocked! nil r)
        (:value (cell-deref r)))))

(defn ref-set*
  "ref-set: the attempt's value of r becomes v; the attempt's view of it."
  [r v]
  (record-action! (require-tx!) r [:set v]))

(defn alter*
  "alter: apply f to the attempt's view of r, record the result as a
   set. A ref altered in an attempt is validated at commit."
  [r f args]
  (let [att (require-tx!)
        e (touch! att r)
        v (apply f (view-of e) args)]
    (swap! (:touched att) update (:seq r)
           (fn [e] (update e :actions conj [:set v])))
    v))

(defn commute*
  "commute: record f to fold over the CURRENT committed value at
   commit time, in call order; the attempt's view applies it now,
   over its view. A commute-only ref is not validated at commit."
  [r f args]
  (record-action! (require-tx!) r [:commute f args]))

(defn ensure*
  "ensure (Ref.touch): enroll r in the attempt's validated set, so
   a concurrent commit to it retries this attempt — the write-skew
   guard."
  [r]
  (let [att (require-tx!)
        e (touch! att r)]
    (swap! (:touched att) assoc-in [(:seq r) :ensured] true)
    (view-of e)))

(defn ref-history-count [r] (quot (count (:history (cell-deref r))) 2))
(defn ref-min-history [r] (:min-history @(:state r)))
(defn ref-max-history [r] (:max-history @(:state r)))
(defn set-min-history! [r n] (swap! (:state r) assoc :min-history n) r)
(defn set-max-history! [r n] (swap! (:state r) assoc :max-history n) r)

;; watches and validators: the registry lives in the ref's own state
;; atom (non-transactional, as stock's is); the mechanics are the
;; trunk watch core in eve.atom — this layer keeps the storage and
;; the transactional scheduling (validators at commit, watches fired
;; once per written ref by run-in-transaction).

(defn add-watch* [r k f] (swap! (:state r) update :watches ea/watch-add k f) r)
(defn remove-watch* [r k] (swap! (:state r) update :watches ea/watch-remove k) r)
(defn get-watches [r] (:watches @(:state r)))
(defn set-validator* [r f]
  (when f
    (ea/validator-check! f (deref-ref r)))
  (swap! (:state r) assoc :validator f)
  nil)
(defn get-validator [r] (:validator @(:state r)))

(defn meta-of [r] (:meta @(:state r)))

(defn with-meta-ref [r m]
  (assoc r :state (atom (assoc @(:state r) :meta m))))

(defn alter-meta-ref [r f args]
  (let [s (swap! (:state r) (fn [s] (assoc s :meta (apply f (:meta s) args))))]
    (:meta s)))

;; ---------------------------------------------------------------------------
;; commit: per-ref locks + per-ref validation + per-ref CAS installs.
;; This section is where cross-domain atomicity would have to live
;; if it existed; it does not, here or in stock Clojure — the
;; composition below IS the commit semantics (RESEARCH.md §c).

(defn- written? [e] (boolean (some #(= :set (first %)) (:actions e))))

(defn- fold-actions
  "Fold an entry's actions over base: :set replaces, :commute applies."
  [base actions]
  (reduce (fn [v [op a b]]
            (case op
              :set a
              :commute (apply a v b)))
          base
          actions))

(defn- eve-value-cas!
  "Value-equality CAS composed from an Eve atom's own swap!, the
   composition cell-cas! uses: swap! runs f under the domain's
   per-atom arbitration, so an f that returns the current value
   unchanged when it no longer equals old installs nothing -- and
   the returned value tells us whether our new value won. Sound
   for the seated lock for the same reason it is sound for cells:
   the arbitration is the domain's, and it is cross-process."
  [a old new]
  (= new (swap! a (fn [cur] (if (= cur old) new cur)))))

(defn- try-lock!
  "CAS the ref's commit lock from free to this attempt's id.
   Unseated, the lock is a field of the ref's own state atom — host-atom CAS,
   never an Eve publish. Seated, the lock is the ref's Eve
   meta-atom, CASed the same way, so a lock held by another
   PROCESS excludes this one."
  [att r]
  (if-let [lc (:lock-cell r)]
    (or (= (:id att) @lc)
        (eve-value-cas! lc nil (:id att)))
    (let [st (:state r)]
      (loop []
        (let [s @st]
          (cond (nil? (:lock s)) (if (compare-and-set! st s (assoc s :lock (:id att)))
                                   true
                                   (recur))
                (= (:id att) (:lock s)) true
                :else false))))))

(defn- lock!
  "Take r's commit lock for att, waiting until it is free: spin
   read-lock-spins tries, then back off in 1 ms sleeps, as
   await-unlocked! does. UNBOUNDED, never a retry: commit! takes its
   lock set in one global order (ref :seq, creation order), and the
   only other wait made while holding commit locks is the bounded
   validator read (await-unlocked!), so a writer waiting here cannot
   be part of a cycle (Lane M's decision on the operator's word,
   after Agent 3's Q-STM-WAIT rule). Serializing at commit is what
   the commute case wants: never re-run the body for a lock alone.
   A seated lock try is a full Eve swap (the holder's commit
   section may be in another process), so seated tries back off
   1 ms from the first try instead of burning the spin. A seated lock
   one holder keeps past *seated-lock-stale-ms* is resolved as a dead
   holder's (resolve-stale-lock!: JOURNAL-AND-NTM.md N6)."
  [att r]
  (loop [n 0 seen nil since 0]
    (when-not (try-lock! att r)
      (when (or (:lock-cell r) (>= n read-lock-spins))
        (sleep-ms 1))
      (if (:lock-cell r)
        (let [[seen since] (watch-holder r (lock-holder r) (now-ms) seen since)]
          (recur (inc n) seen since))
        (recur (inc n) seen since)))))

(defn- unlock! [att r]
  (if-let [lc (:lock-cell r)]
    (swap! lc (fn [cur] (if (= cur (:id att)) nil cur)))
    (let [st (:state r)]
      (loop []
        (let [s @st]
          (when (= (:id att) (:lock s))
            (when-not (compare-and-set! st s (assoc s :lock nil))
              (recur)))))))
  nil)

(defn- trim-history
  "Bound a flat history vector ([p1 v1 p2 v2 ...], two elements per
   entry): never more than max-history entries, never fewer than
   min-history (stock's fault window lives between the two: a read
   point older than the oldest retained entry retries with a fresh
   point).

   The kept prefix is rebuilt as a FRESH vector, never a subvec:
   a subvec shares the untrimmed vector's backing storage, so the
   trimmed entries would stay reachable through the cell — on a GC
   host a small bounded over-retention, on a host without a GC a
   slab tree pinned forever per ref. A trim must RELEASE, not
   merely unlist (the cohost lane's reclaim probe caught the
   subvec shape retaining exactly one trimmed version)."
  [h mn mx]
  (let [keep (* 2 (max mn mx))]
    (if (> (count h) keep)
      (vec (take keep h))
      h)))

(defn- install!
  "Install one written/commuted entry under its lock: CAS the ref's
   cell from the state validation saw to the new cell at commit
   point cp. Returns [ref old-value final-value] for the watches.
   The CAS gives up after 100 failures and escalates to the retry
   signal (or the basis-fault signal against a beyond-clock cell)
   — the runner re-runs the body against a fresh read point."
  [att e cp final]
  (let [r (:ref e)]
    (loop [n 0]
      (let [cur (cell-deref r)
            new-cell {:value final
                      :point cp
                      :version (inc (:version cur))
                      :history (trim-history
                                (into [(:point cur) (:value cur)]
                                      (:history cur))
                                (ref-min-history r)
                                (ref-max-history r))}]
        (cond ;; a seated commit's write a waiter already rolled
              ;; forward (resolve-stale-lock!): installed at cp
              (and (:lock-cell r) (>= (:point cur) cp)) [r final final]
              (cell-cas! r cur new-cell) [r (:value cur) final]
              (< n 100) (recur (inc n))
              :else (throw (if (beyond-clock? cur) (basis-fault-ex) (retry-ex :install-cas))))))))

(defn- roll-forward!
  "A dead holder's claimed write of r installed at its point cp: the
   cell moved from whatever it holds below cp to final (nothing when
   it already stands at or past cp -- the holder, or another waiter,
   installed it)"
  [r cp final]
  (loop []
    (let [cur (cell-deref r)]
      (when (< (:point cur) cp)
        (when-not (cell-cas! r cur {:value final
                                    :point cp
                                    :version (inc (:version cur))
                                    :history (trim-history (into [(:point cur) (:value cur)] (:history cur))
                                                           (ref-min-history r) (ref-max-history r))})
          (recur))))))

(defn- resolve-stale-lock!
  "A seated lock held by attempt h past *seated-lock-stale-ms*: decide
   h in the clock record, then free the lock. If h claimed its commit
   point (its record is in the clock), it committed: its write of r is
   rolled forward. If not, it is refused there (:aborted) in the same
   CAS that read it, so its claim, should it still come, fails and it
   installs nothing (claim-point!). Either way the transaction stays
   whole, and the lock is CASed from h to free. With no seated clock
   there is nothing to decide against: the lock is left to its holder
   (the wait goes on, as before)."
  [r h]
  (when-let [c @clock-cell]
    (let [v (swap! c (fn [v] (let [m (clock-map v)]
                               (if (or (contains? (:tx m) (tx-key h)) (some (fn [a] (= a h)) (:aborted m)))
                                 m
                                 (assoc m :aborted (vec (take-last 256 (conj (vec (:aborted m)) h))))))))
          rec (get (:tx (clock-map v)) (tx-key h))]
      (when (and rec (:sid r) (contains? (:writes rec) (:sid r)))
        (roll-forward! r (:cp rec) (get (:writes rec) (:sid r))))
      (eve-value-cas! (:lock-cell r) h nil)
      (swap! stats* update :stale-locks-resolved (fnil inc 0)))))

(defn- commit!
  "Validate the attempt against the touched refs' own cells and
   install its writes, one CAS per ref, under the refs' own locks
   (lock! waits for a held lock; it never gives up). Throws the
   retry signal on a validation failure; returns the watch list
   [[ref old new] ...]."
  [att]
  (let [touched @(:touched att)
        entries (sort-by (fn [e] (:seq (:ref e))) (vals touched))
        installs (filter (fn [e] (seq (:actions e))) entries)
        ;; the lock set is installs UNION ensured: stock's ensure
        ;; write-locks the ref for the rest of the transaction, and
        ;; that lock is what closes the validate/install race for a
        ;; ref this attempt does not write. Locking only installs
        ;; left the race open in the cohost lane — invisible over
        ;; nanosecond host cells, a lost skew check over
        ;; millisecond Eve cells.
        lock-set (filter (fn [e] (or (seq (:actions e)) (:ensured e))) entries)
        locked (atom [])
        finals (atom {})
        claimed (atom false)]
    ;; the commit phase holds locks from here to the finally: reads
    ;; performed under them (a validator fn that derefs) are the
    ;; ONLY bounded read waits (Q-STM-WAIT)
    (reset! (:locks-held att) true)
    (try
      ;; (1) lock every ref we will install into or ensured, in
      ;; creation order (the one global order; lock! waits)
      (doseq [e lock-set]
        (lock! att (:ref e))
        (swap! locked conj (:ref e)))
      ;; (2) validate: every written or ensured ref must still
      ;; stand at the point the attempt read. Read-only refs and
      ;; commute-only refs are not validated (stock's answers).
      (doseq [e entries]
        (when (or (:ensured e) (written? e))
          (let [cur (cell-deref (:ref e))]
            (when (not= (:base-point e) (:point cur))
              (throw (if (beyond-clock? cur) (basis-fault-ex) (retry-ex :validation)))))))
      ;; (3) validators against final values (each install's final
      ;; folded once, under the locks: the cell cannot move under them)
      (reset! finals (into {} (map (fn [e] [(:seq (:ref e))
                                             (if (written? e)
                                               (fold-actions (:base-value e) (:actions e))
                                               (fold-actions (:value (cell-deref (:ref e))) (:actions e)))]))
                           installs))
      (doseq [e installs]
        (let [validator (:validator @(:state (:ref e)))]
          (when validator
            (ea/validator-check! validator (get @finals (:seq (:ref e)))))))
      ;; (4) claim the commit point -- only an attempt with installs
      ;; claims one: a read-only attempt must not advance the shared
      ;; clock (stock's lastPoint moves on committing writers only;
      ;; readers claiming points make the clock a contention hot
      ;; spot, spam the seated clock atom from every snapshot, and
      ;; break cross-process clock reproducibility -- the ants jank
      ;; seat's stage-(a) probe caught exactly that), (5) install
      ;; per ref
      ;; -- a seated commit claims with its seated writes (the clock
      ;; record a waiter decides a dead holder by)
      (let [writes (into {} (keep (fn [e] (when-let [sid (:sid (:ref e))]
                                            [sid (get @finals (:seq (:ref e)))])))
                         installs)
            cp (when (seq installs) (claim-point! att writes))
            _ (when (seq writes) (reset! claimed true))
            out (mapv (fn [e] (install! att e cp (get @finals (:seq (:ref e))))) installs)]
        (when @claimed (finish-claim! att))
        out)
      (finally
        (doseq [r @locked]
          (unlock! att r))
        (reset! (:locks-held att) false)))))

;; ---------------------------------------------------------------------------
;; the send seam: Eve has no agents; a dispatcher installed by
;; whatever agent/executor layer a program uses receives released
;; sends. Inside a transaction a send is held in the attempt record
;; and released by the successful attempt only, exactly once — a
;; retried attempt's record dies with it, and the re-run's sends are
;; recorded afresh.

(defonce ^:private send-dispatcher (atom nil))

(defn set-send-dispatcher!
  "Install the send dispatcher: a 1-arg fn receiving each released
   send. Until one is installed, released sends are dropped (and an
   in-transaction dispatch! is still held correctly — it dies with
   an aborting attempt and fires on the winning one)."
  [f]
  (reset! send-dispatcher f)
  nil)

(defn dispatch!
  "The STM half of the agent send seam: inside a transaction, hold
   msg for release at commit; outside, dispatch immediately."
  [msg]
  (if *tx*
    (do (swap! (:held-sends *tx*) conj msg) true)
    (do (when-let [d @send-dispatcher] (d msg)) false)))

(defn- release-sends! [att]
  (when-let [d @send-dispatcher]
    (doseq [msg @(:held-sends att)]
      (d msg)))
  nil)

;; ---------------------------------------------------------------------------
;; interruption: the runner's cooperative checkpoint. JVM seat: the
;; thread's own interrupt flag, peeked (never cleared by the check).

(defn- interrupted-now? []
  #?(:jank false
     :clj (.isInterrupted (Thread/currentThread))
     ;; single-threaded seats have no flag to peek: the checkpoint is
     ;; the attempt boundary itself (RESEARCH.md section b)
     :default false))

(defn- interrupted-ex []
  #?(:jank (ex-info "eve.stm: transaction interrupted"
                    {:eve.stm/interrupted true})
     :clj (InterruptedException. "eve.stm: transaction interrupted")
     :lpy (InterruptedException. "eve.stm: transaction interrupted")
     :default (ex-info "eve.stm: transaction interrupted"
                       {:eve.stm/interrupted true})))

(defn- interrupted-ex? [e]
  #?(:jank (boolean (:eve.stm/interrupted (ex-data (signal-of e))))
     :clj (instance? InterruptedException e)
     :lpy (instance? InterruptedException e)
     :default (boolean (:eve.stm/interrupted (ex-data (signal-of e))))))

(defn run-in-transaction
  "clojure.lang.LockingTransaction.runInTransaction, this
   namespace's shape: run f in an attempt; on the retry signal,
   re-run against a fresh read point; on the thread's interrupt
   flag, abandon with InterruptedException (checked once per
   attempt — the cooperative checkpoint). A nested call joins the
   running attempt, as stock's does. Validators run at commit;
   watches fire once per written ref after the winning installs,
   before the attempt's held sends are released.

   Retries are unbounded for contention. Basis faults are counted
   per invocation; at basis-fault-limit the invocation throws an
   IllegalStateException instead of retrying."
  [f]
  (if *tx*
    (f)
    (loop [basis-faults 0]
      (when (interrupted-now?)
        (throw (interrupted-ex)))
      (swap! stats* update :attempts inc)
      (let [att {:id (new-attempt-id)
                 :rp (atom nil)
                 :touched (atom {})
                 :held-sends (atom [])
                 ;; Q-STM-WAIT: true only while commit! holds this
                 ;; attempt's commit locks; gates the read-wait bound
                 :locks-held (atom false)}
            outcome (binding [*tx* att]
                      (try
                        (let [v (f)
                              watches (commit! att)]
                          {:value v :watches watches})
                        (catch #?(:clj Throwable
                                  :cljr System.Exception
                                  :cljs :default
                                  ;; basilisp's catch names a host class
                                  :lpy python/Exception
                                  :default Throwable)
                               e {:error e})))]
        (if-let [e (:error outcome)]
          (cond (basis-fault-ex? e)
                (if (>= basis-faults basis-fault-limit)
                  (throw (illegal-state "Transaction failed after reaching retry limit"))
                  (do (swap! stats* update :retries inc)
                      (recur (inc basis-faults))))
                (retry-ex? e) (do (swap! stats* (fn [s]
                                                  (-> s
                                                      (update :retries inc)
                                                      (update-in [:retry-causes (or (:eve.stm/retry-cause (ex-data (signal-of e))) :unspecified)]
                                                                 (fnil inc 0)))))
                                  (recur basis-faults))
                (interrupted-ex? e) (throw e)
                :else (throw e))
          (do (swap! stats* update :commits inc)
              (doseq [[r old new] (:watches outcome)]
                (ea/fire-watches! (:watches @(:state r)) r old new))
              (release-sends! att)
              (:value outcome)))))))

(defmacro dosync
  "dosync, the layer's shape: run body in a transaction."
  [& body]
  `(run-in-transaction (fn [] ~@body)))

(defmacro sync
  "sync: the flags (:release-pending-sends) are not modeled —
   pending sends here are the agent seam's, released at commit;
   named as a distance in RESEARCH.md."
  [_flags & body]
  `(run-in-transaction (fn [] ~@body)))
