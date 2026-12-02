(ns eve.gc
  "eve's GC hook (feature gc, adapters/README.md) on a JavaScript host: FinalizationRegistry (Node, browsers; nbb,
   scittle, cherry, squint run on them). The registry runs a release after its object is collected.

   token answers a fresh object; whatever holds it (eve.view's read cell) is collected with it, and release runs then.
   release must not reach the token's holder (the registry holds the release strongly).")

(def ^:private registry
  (when (exists? js/FinalizationRegistry)
    (js/FinalizationRegistry. (fn [release] (release)))))

(defn available?
  "Can this host's GC run an action when an object is collected?"
  []
  (some? registry))

(defn sweep!
  "Nothing to sweep: the registry runs its releases itself."
  []
  nil)

(defn token
  "A fresh object whose collection runs (release); nil where the host has no hook."
  [release]
  (when registry
    (let [t #js {}]
      (.register registry t release)
      t)))

(def ^:private host-gc
  ;; the engine's collector, when it can be reached: a global gc (node --expose-gc), else V8's flag set at run time and
  ;; the function read from a fresh context (Node); nil in a browser or where neither works. Found on first use only.
  (delay (or (when (exists? js/gc) js/gc)
             (try (let [req (if (exists? js/require) js/require (js/eval "require"))
                        v8 (req "v8")
                        vm (req "vm")]
                    (.setFlagsFromString v8 "--expose_gc")
                    (.runInNewContext vm "gc"))
                  (catch :default _ nil)))))

(defn can-collect?
  "Can a caller force a collection here (tests)? The registry runs its releases between jobs, never inside the
   caller's: a test yields to the event loop to see them."
  []
  (and (some? registry) (fn? @host-gc)))

(defn collect!
  "A full collection, when the engine's collector can be reached (tests)."
  []
  (when-let [g @host-gc] (g))
  nil)
