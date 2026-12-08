(ns eve.process
  "eve's process primitives (HOST-CONTRACT §5) on jolt: adapters/process/java's forms over jolt's java.lang, but a
   thread's identity is Chez Scheme's get-thread-id (a fixnum, unique among the process's threads), where
   (.getId (Thread/currentThread)) is two by-name interop calls, ~90 ns, several per atom read. The clock, sleep, a
   periodic timer, a hook at normal exit, files' existence, their exclusive creation and directories, and standard
   input's lines are the java adapter's."
  (:refer-clojure :exclude [read-line])
  (:require [jolt.scheme :as scheme]))

;; the wall clock in ms since the epoch, as System/currentTimeMillis answers it, read through Chez's current-time:
;; jolt resolves a by-name static call (its class and member looked up by string) on every call, ~3% of an atom swap
;; on jolt (the flush throttle and each worker slot's heartbeat check read the clock)
(def ^:private chez-now-ms
  (scheme/eval-string
   "(lambda () (let ((t (current-time 'time-utc))) (+ (* (time-second t) 1000) (div (time-nanosecond t) 1000000))))"))

(defn now-ms []
  (chez-now-ms))

(defn env-setting
  "A setting from the environment (NAME) or the host's system property (prop), else nil (a host with neither
   answers nil)."
  [name prop]
  (or (System/getenv name) (System/getProperty prop)))

(def ^:private chez-thread-id (scheme/eval-string "(lambda () (get-thread-id))"))

(defn thread-id
  "The identity a pinned epoch is kept under (threads share a worker slot)."
  []
  (chez-thread-id))

(defn sleep-ms!
  "Block this thread for about ms milliseconds."
  [ms]
  (Thread/sleep (long ms)))

(defn start-timer!
  "Call f every period-ms until stop-timer!. Returns the host's handle."
  [period-ms f]
  (let [t (Thread. ^Runnable
                  (fn []
                    (loop []
                      (when (try (Thread/sleep (long period-ms))
                                 true
                                 (catch InterruptedException _ false))
                        (f)
                        (recur)))))]
    (.setDaemon t true)
    (.setName t "eve-heartbeat")
    (.start t)
    t))

(defn stop-timer! [h]
  (when h
    (.interrupt ^Thread h)))

(defn on-process-exit!
  "Run f when the process exits normally."
  [f]
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable f)))

(defn file-exists? [path]
  (.exists (java.io.File. ^String path)))

(defn file-size
  "The size in bytes of the file at path, or nil when there is none."
  [path]
  (let [f (java.io.File. ^String path)] (when (.exists f) (.length f))))

(defn rename-file!
  "Rename the file at from to to (replacing a file at to): one step on the host's filesystem; a failure throws."
  [from to]
  (when-not (.renameTo (java.io.File. ^String from) (java.io.File. ^String to))
    (throw (ex-info (str "eve.process: rename " from " -> " to " failed") {:from from :to to})))
  nil)

(defn create-exclusive!
  "Create the file at path, empty, if no file is there — one atomic step
   against every other process: true for the process that created it, false
   when it already existed (an mmap domain's creator is the one that gets true)."
  [path]
  (.createNewFile (java.io.File. ^String path)))

(defn ensure-parent-dir!
  "Create the directory a domain's files live in (the default domain's ./eve/)."
  [base-path]
  (let [root-file (str base-path ".root")]
    (when-let [dir (.getParentFile (java.io.File. ^String root-file))]
      (when-not (.exists dir) (.mkdirs dir)))))

(def ^:private rng (delay (java.security.SecureRandom.)))

(defn identity-hash
  "An object's identity hash: equal for one object, whatever its own equality
   or hash (a host object may answer none) — what eve's reference table keys
   by (FORMAT-DECISIONS.md §9)."
  [x]
  (System/identityHashCode x))

(defn random-bytes
  "n bytes from the operating system's entropy (java.security.SecureRandom), as a vector of 0..255 — the one crypto
   input no portable code can supply (eve.crypto/random-bytes)"
  [n]
  (let [a (byte-array n)]
    (.nextBytes ^java.security.SecureRandom @rng a)
    (mapv (fn [b] (bit-and b 255)) a)))

(defn read-line
  "the next line of the process's standard input, its line end dropped; nil at the end of the input. Blocking"
  []
  (clojure.core/read-line))
