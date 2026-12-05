(ns eve.dom.core
  "eve.dom's guest side, written once: the proxy's op queue and frames, its ops (get / set / call / new / global /
   release / has / keys / delete / alloc), what it learns (void methods, method properties, created types), the
   callback registry, values over eve.dom.codec, and the animation-frame queue. A host's skin turns its own
   language's property reads, writes and calls on a page object into these ops: the browser's is ES6 Proxy traps
   (adapters/dom/browser, eve.dom.proxy), ValueScript's its JS object model's open-ended class
   (adapters/dom/vs, then vs.dom).

   A page object is an integer handle (1 the page's window, 2 its document); a guest value standing for one is the
   skin's proxy, whose META is {:h handle :kind 0 object / 1 function :type (volatile constructor name) :shadow
   (volatile: properties written since the last frame) :ex (volatile: the guest's own properties)}.

   Writes, and calls the core knows answer nothing, are queued and go in one frame with the next op that needs an
   answer, or when the queue is flushed (the skin's microtask, the end of a callback or an animation frame). A guest
   function crosses only where the page calls it later (listeners, on* properties, observers, timers, animation
   frames, promise reactions); anywhere else it is refused (ex-data {:eve.dom/refused :sync-callback}).

   THE HOST (attach!'s map; every key a fn):
     :send          frame bytes -> reply bytes (the round trip; blocks)
     :defer         f -> nil, f run soon after the current task ON THIS THREAD (the flush's microtask; a thread
                    with no task loop of its own runs f at once)
     :thread        [] -> a key for the calling thread (optional; default one thread): each thread a guest of its
                    own — its queue, frames and handle range (THE GUESTS below)
     :proxy         [h kind type] -> the guest value for handle h (the skin keeps one per live handle)
     :meta-of       x -> x's META when x is a proxy, else nil
     :undefined     [] -> the host's undefined (nil where it has none)
     :undefined?    x -> is x the host's undefined
     :array?        x -> is x a host array          :array-items  x -> its elements, a seqable
     :make-array    v -> a host array of vector v
     :object?       x -> is x plain data with string keys (a host's plain object)
     :object-items  x -> its [key value] pairs       :make-object  v -> a host object of [k v] pairs vector v
     :error         [name msg] -> the host error to throw for a page-side error
     :describe      x -> a short description for a refusal
     :call          [f args] -> f called as the page calls it, args a vector (optional; default apply: every
                    ClojureScript fn is a JavaScript fn, which takes any argument count — a host whose fns are
                    arity-strict, ValueScript, calls with the leading arguments f takes)"
  (:require [eve.dom.codec :as c]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------------------------------------------
;; state: the page's, shared by every guest thread (atoms), and THE GUESTS
;;
;; THE GUESTS: a guest is one thread's queue and transport — the op being written, the ops queued, the frame they go
;; in, the handles it allocates, the releases it carries. Each thread that makes ops has its own (keyed by the host's
;; :thread, one when the host has none), so two threads' ops never share a frame: a frame is written, sent and
;; answered by the thread that made its ops, and the page runs each frame whole. What the page knows is shared — the
;; callbacks (a page event runs the callback whichever thread it reaches), the learned voids, methods and object
;; types, the animation frames, the window and document. A plain host has one thread and one guest: as before.
;; MEASURED before (VS's reagami_counter on the browser mesh: its renderer thread re-rendering while the main thread
;; ran the click's d3 chain): the two threads wrote one queue, sent the same frame twice, and the page answered
;; `transition not found`; the click counted nothing.

(defonce ^:private st
  {:host (atom nil) :limit (atom c/SLOT) :kind (atom nil)
   :void (atom #{}) :known (atom #{}) :objs (atom {})
   :cbs (atom {}) :cb-gen (atom {}) :cb-ids (atom {}) :next-cb (atom 0) :gen (atom 0)
   :win (atom nil) :doc (atom nil)
   :raf (atom []) :raf-next (atom 0) :raf-scheduled (atom false)
   :stats (atom {:sync 0 :frames 0 :ops 0 :page-errors 0})
   :guests (atom {})})

(defn- new-guest []
  {:q (volatile! nil) :qn (volatile! 0) :mark (volatile! 4) :flush-scheduled (volatile! false)
   :rel (volatile! #{}) :shadowed (volatile! []) :range-next (volatile! 0) :range-end (volatile! 0)
   :last-undef (volatile! false)})

(defn- guest
  "The calling thread's guest (made at its first op)."
  []
  (let [t (get @(:host st) :thread)
        k (when t (t))]
    (or (get @(:guests st) k)
        (do (swap! (:guests st) (fn [gs] (if (contains? gs k) gs (assoc gs k (new-guest)))))
            (get @(:guests st) k)))))

(defn- host [k] (or (get @(:host st) k) (throw (ex-info (str "eve.dom: no host " k " (eve.dom.core/attach! not called)") {}))))
(defn- h1 [k a] ((host k) a))
(defn- bump! [k n] (swap! (:stats st) update k + n))

(defn meta-of [x] (when (some? x) (h1 :meta-of x)))
(defn proxy? "Is x a proxy for a page object?" [x] (some? (meta-of x)))
(defn handle-of [x] (some-> (meta-of x) :h))
(defn type-of "The constructor name of the page object behind proxy x (as last reported)." [x] (some-> (meta-of x) :type deref))
(defn stats "Counts so far: :sync (round trips that waited), :frames, :ops, :page-errors (queued ops failed on the page)." [] @(:stats st))

(defn- refused [why msg data]
  (ex-info (str "eve.dom: " msg) (merge {:eve.dom/refused why} data)))

(defn new-meta [h kind ty] {:h h :kind kind :type (volatile! ty) :shadow (volatile! nil) :ex (volatile! nil)})

;; ---------------------------------------------------------------------------------------------------------------
;; the queue and the transport

(defn- q [g]
  (or @(:q g)
      (let [w (c/writer 8192)]
        (c/u32! w 0)
        (vreset! (:q g) w)
        w)))

(defn- clear-q! [g]
  (c/seek! (q g) 4)
  (vreset! (:qn g) 0)
  (doseq [m @(:shadowed g)] (vreset! (:shadow m) nil))
  (vreset! (:shadowed g) []))

(declare read-value)

(defn- send-frame!
  "Send the queue as one frame; answers a reader over the reply, after its error count."
  [g]
  (let [w (q g) n @(:qn g)]
    (c/patch-u32! w 0 n)
    (bump! :frames 1)
    (bump! :ops n)
    (let [reply (h1 :send (c/bytes w))]
      (clear-q! g)
      (let [r (c/reader reply)
            errors (c/r-u32 r)]
        (when (pos? errors) (bump! :page-errors errors))
        r))))

(defn- write-release! [g w]
  (let [rel @(:rel g)]
    (when (seq rel)
      (c/u8! w c/OP-RELEASE)
      (c/u32! w (count rel))
      (doseq [h rel] (c/i32! w h))
      (vreset! (:rel g) #{})
      (vswap! (:qn g) inc))))

(defn- flush-guest! [g]
  (vreset! (:flush-scheduled g) false)
  (when (pos? @(:qn g)) (send-frame! g))
  nil)

(defn flush!
  "Send what this thread has queued now (nothing answers)."
  []
  (flush-guest! (guest)))

(defn- begin-op!
  "Start an op in this thread's queue: its guest and the writer. Until the op is ended (queued or answered), abort-op!
   takes it back out."
  [op]
  (let [g (guest)
        w (q g)]
    (when (and (zero? @(:qn g)) (seq @(:rel g))) (write-release! g w))
    (vreset! (:mark g) (c/pos w))
    (c/u8! w op)
    [g w]))

(defn- abort-op!
  "Take the op being written back out of guest g's queue (a value in it was refused); rethrow e."
  [g e]
  (c/seek! (q g) @(:mark g))
  (throw e))

(defn- end-queued-op! [g]
  (vswap! (:qn g) inc)
  (when (> (c/pos (q g)) (- @(:limit st) 4096)) (flush-guest! g))
  (when-not @(:flush-scheduled g)
    (vreset! (:flush-scheduled g) true)
    (h1 :defer flush!)))

(defn- answer!
  "Send guest g's queue with the op just written (the one that answers); its value, or throw the page's error."
  [g]
  (vswap! (:qn g) inc)
  (bump! :sync 1)
  (vreset! (:last-undef g) false)
  (read-value (send-frame! g) true))

;; ---------------------------------------------------------------------------------------------------------------
;; callbacks

(def callback-methods
  #{"addEventListener" "removeEventListener" "requestAnimationFrame" "requestIdleCallback" "then" "catch" "finally"
    "setTimeout" "setInterval" "queueMicrotask" "requestVideoFrameCallback"})

(defn- callback-id [f]
  (let [id (or (get @(:cb-ids st) f)
               (let [id (swap! (:next-cb st) inc)]
                 (swap! (:cb-ids st) assoc f id)
                 id))
        gen (swap! (:gen st) inc)]
    (swap! (:cbs st) assoc id f)
    (swap! (:cb-gen st) assoc id gen)
    [id gen]))

;; ---------------------------------------------------------------------------------------------------------------
;; values

(defn- write-value
  "Write guest value v for the page. ok? says whether a function may cross here (as a callback)."
  [w v ok? where]
  (cond
    (h1 :undefined? v) (c/u8! w c/T-UNDEF)
    (nil? v) (c/u8! w c/T-NULL)
    (true? v) (c/u8! w c/T-TRUE)
    (false? v) (c/u8! w c/T-FALSE)
    ;; a page number is a double: a host's exact ones (a VS ratio, 745/2 from Clojure's /) cross as their double.
    ;; MEASURED before (VS's inspect/dashboard.vs on eve.dom): `ClassCastException 745/2` at the frame's f64
    (number? v) (do (c/u8! w c/T-NUM) (c/f64! w (double v)))
    (string? v) (do (c/u8! w c/T-STR) (c/str! w v))
    :else
    (if-let [m (meta-of v)]
      (do (c/u8! w c/T-HANDLE) (c/i32! w (:h m)) (c/u8! w (:kind m)) (c/str! w @(:type m)))
      (cond
        (h1 :array? v) (let [xs (vec (h1 :array-items v))]
                         (c/u8! w c/T-ARRAY)
                         (c/u32! w (count xs))
                         (doseq [x xs] (write-value w x ok? where)))
        (fn? v) (if ok?
                  (let [[id gen] (callback-id v)]
                    (c/u8! w c/T-CALLBACK) (c/i32! w id) (c/f64! w gen))
                  (throw (refused :sync-callback
                                  (str "a function passed to " where
                                       " would be called synchronously by the page, which cannot call into a worker")
                                  {:where where})))
        (h1 :object? v) (let [kvs (vec (h1 :object-items v))]
                          (c/u8! w c/T-OBJECT)
                          (c/u32! w (count kvs))
                          (doseq [[k x] kvs] (c/str! w (if (keyword? k) (name k) (str k))) (write-value w x ok? where)))
        (keyword? v) (do (c/u8! w c/T-STR) (c/str! w (name v)))
        :else (throw (refused :not-data (str "a value the page cannot receive, passed to " where ": " (h1 :describe v))
                              {:where where}))))))

(defn- write-args [w args ok? where]
  (let [args (vec args)]
    (c/u32! w (count args))
    (doseq [a args] (write-value w a ok? where))))

(declare proxy-for)

(defn read-value
  "A page value from reader r. top? marks a reply's answer (a function property read answers ::method)."
  [r top?]
  (let [t (c/r-u8 r)]
    (case (int t)
      0 (do (when top? (vreset! (:last-undef (guest)) true)) ((host :undefined)))
      1 nil
      2 false
      3 true
      4 (c/r-f64 r)
      5 (c/r-str r)
      6 (let [h (c/r-i32 r) kind (c/r-u8 r) ty (c/r-str r)] (proxy-for h kind ty))
      7 (let [n (c/r-u32 r)] (h1 :make-array (vec (repeatedly n #(read-value r false)))))
      8 (let [n (c/r-u32 r)] (h1 :make-object (vec (repeatedly n (fn [] (let [k (c/r-str r)] [k (read-value r false)]))))))
      9 (let [nm (c/r-str r) msg (c/r-str r)] (throw ((host :error) nm msg)))
      11 ::method
      (throw (ex-info (str "eve.dom: unexpected value tag " t (when top? " in a reply")) {:tag t})))))

;; ---------------------------------------------------------------------------------------------------------------
;; ops

(defn op-get [m k]
  (let [[g w] (begin-op! c/OP-GET)]
    (c/i32! w (:h m)) (c/str! w k)
    (answer! g)))

(defn op-set! [m k v]
  (let [[g w] (begin-op! c/OP-SET)]
    (c/i32! w (:h m)) (c/str! w k)
    (try (write-value w v (str/starts-with? k "on") (str "the property " k))
         (catch #?(:clj Throwable :cljs :default :default :default) e (abort-op! g e)))
    (end-queued-op! g)
    (when (nil? @(:shadow m))
      (vreset! (:shadow m) {})
      (vswap! (:shadowed g) conj m))
    (vswap! (:shadow m) assoc k v)
    v))

(defn shadowed
  "[true v] when property k of m was written since the last frame (its value, without a round trip), else nil."
  [m k]
  (let [s @(:shadow m)] (when (and s (contains? s k)) [true (get s k)])))

(defn op-has? [m k]
  (let [[g w] (begin-op! c/OP-HAS)]
    (c/i32! w (:h m)) (c/str! w k)
    (answer! g)))

(defn op-delete! [m k]
  (let [[g w] (begin-op! c/OP-DEL)]
    (c/i32! w (:h m)) (c/str! w k)
    (end-queued-op! g)
    true))

(defn op-keys [m]
  (let [[g w] (begin-op! c/OP-KEYS)]
    (c/i32! w (:h m))
    (answer! g)))

(defn op-apply [m this-arg args]
  (let [[g w] (begin-op! c/OP-APPLY)]
    (c/i32! w (:h m))
    (try (write-value w this-arg false "a page function's this")
         (write-args w args false (str "the page function " @(:type m)))
         (catch #?(:clj Throwable :cljs :default :default :default) e (abort-op! g e)))
    (answer! g)))

(defn op-new [m args]
  (let [[g w] (begin-op! c/OP-NEW)]
    (c/i32! w (:h m))
    (try (write-args w args (boolean (re-find #"Observer$" @(:type m))) (str "new " @(:type m)))
         (catch #?(:clj Throwable :cljs :default :default :default) e (abort-op! g e)))
    (answer! g)))

(def void-learning
  #"(Element|Document|DocumentFragment|^Text|^Comment|CSSStyleDeclaration|DOMTokenList|CanvasRenderingContext2D|Event|^Window|^Storage|^History)$")

(def ^:private returns-arg {"appendChild" 0 "insertBefore" 0 "replaceChild" 1 "removeChild" 0})

(def ^:private created
  #{"createElement" "createElementNS" "createTextNode" "createComment" "createDocumentFragment" "cloneNode"})

(def ^:private tag-types
  {"canvas" "HTMLCanvasElement" "div" "HTMLDivElement" "span" "HTMLSpanElement" "input" "HTMLInputElement"
   "button" "HTMLButtonElement" "a" "HTMLAnchorElement" "p" "HTMLParagraphElement" "img" "HTMLImageElement"
   "ul" "HTMLUListElement" "li" "HTMLLIElement" "form" "HTMLFormElement" "textarea" "HTMLTextAreaElement"
   "select" "HTMLSelectElement" "option" "HTMLOptionElement" "label" "HTMLLabelElement" "style" "HTMLStyleElement"
   "script" "HTMLScriptElement" "table" "HTMLTableElement" "template" "HTMLTemplateElement"})

(defn- created-type [m k args]
  (case k
    "createElement" (get tag-types (str/lower-case (str (first args))) "HTMLElement")
    "createElementNS" (if (= "http://www.w3.org/2000/svg" (first args)) "SVGElement" "Element")
    "createTextNode" "Text"
    "createComment" "Comment"
    "createDocumentFragment" "DocumentFragment"
    "cloneNode" @(:type m)))

(defn- next-handle!
  "A page handle from this thread's range (each guest allocates its own from the page)."
  []
  (let [g (guest)]
    (when (>= @(:range-next g) @(:range-end g))
      (let [[g w] (begin-op! c/OP-ALLOC)]
        (c/u32! w 256)
        (let [base (long (answer! g))]
          (vreset! (:range-next g) base)
          (vreset! (:range-end g) (+ base 256)))))
    (let [h @(:range-next g)]
      (vswap! (:range-next g) inc)
      h)))

(defn- void-key [m k] (str @(:type m) "|" k))

;; THE PIPELINED CALL: a call of a method that answered a page object (not a DOM node: those answer null too —
;; querySelector) is queued under a handle the guest allocates (OP-CALLAS, as createElement's), its proxy given the type
;; the first answer named — so a chain of such calls (d3's select … transition … duration … attr) crosses in ONE frame
;; and the page runs it in one task. Keyed by type, method and argument count (d3's attr with one argument reads,
;; with two answers the transition). MEASURED before (VS's reagami_counter, whose d3 lives on the page): transition and
;; duration were round trips 5-10 ms apart, the page's animation frame between them started the transition, and d3
;; threw `too late; already running` — the click's handler stopped before its confetti
(def ^:private node-type
  #"(Element|Document|DocumentFragment|^Text|^Comment|^CDATASection|^Window|NodeList|HTMLCollection|^Attr)$")

(defn- objs-key [m k args] (str @(:type m) "|" k "|" (count args)))

(defn known-method? "Was property k of m's type read as a method before?" [m k] (contains? @(:known st) (void-key m k)))

(defn call-method
  "Call method k of the page object behind META m, with args (a seqable). Answers the call's value."
  [m k args]
  (let [args (vec args)
        ok? (contains? callback-methods k)
        where (str @(:type m) "." k)]
    (cond
      (and (contains? created k) (or (= k "cloneNode") (= 2 (:h m)) (re-find #"Document$" @(:type m))))
      (let [rh (next-handle!)
            ty (created-type m k args)
            [g w] (begin-op! c/OP-CALLAS)]
        (c/i32! w rh) (c/i32! w (:h m)) (c/str! w k)
        (try (write-args w args false where) (catch #?(:clj Throwable :cljs :default :default :default) e (abort-op! g e)))
        (end-queued-op! g)
        (proxy-for rh 0 ty))

      (contains? returns-arg k)
      (let [[g w] (begin-op! c/OP-CALLQ)]
        (c/i32! w (:h m)) (c/str! w k)
        (try (write-args w args false where) (catch #?(:clj Throwable :cljs :default :default :default) e (abort-op! g e)))
        (end-queued-op! g)
        (nth args (get returns-arg k)))

      (contains? @(:objs st) (objs-key m k args))
      (let [rh (next-handle!)
            ty (get @(:objs st) (objs-key m k args))
            [g w] (begin-op! c/OP-CALLAS)]
        (c/i32! w rh) (c/i32! w (:h m)) (c/str! w k)
        (try (write-args w args ok? where) (catch #?(:clj Throwable :cljs :default :default :default) e (abort-op! g e)))
        (end-queued-op! g)
        (proxy-for rh 0 ty))

      (contains? @(:void st) (void-key m k))
      (let [[g w] (begin-op! c/OP-CALLQ)]
        (c/i32! w (:h m)) (c/str! w k)
        (try (write-args w args ok? where) (catch #?(:clj Throwable :cljs :default :default :default) e (abort-op! g e)))
        (end-queued-op! g)
        ((host :undefined)))

      :else
      (let [[g w] (begin-op! c/OP-CALL)]
        (c/i32! w (:h m)) (c/str! w k)
        (try (write-args w args ok? where) (catch #?(:clj Throwable :cljs :default :default :default) e (abort-op! g e)))
        (let [v (answer! g)]
          ;; the reply's tag, not the host's value: a host with no undefined (VS) learns the same voids
          (when (and @(:last-undef g) (re-find void-learning @(:type m)))
            (swap! (:void st) conj (void-key m k)))
          (when-let [vm (meta-of v)]
            (when (and (= 0 (:kind vm)) (seq @(:type vm)) (not (re-find node-type @(:type vm))))
              (swap! (:objs st) assoc (objs-key m k args) @(:type vm))))
          v)))))

(defn get-prop
  "Property k of the page object behind META m: the value written since the last frame, else the page's (one round
   trip); a function-valued property answers ::method (the skin answers its method function, called by name on m),
   learned so the next read of k on m's type does not cross."
  [m k]
  (if-let [[_ v] (shadowed m k)]
    v
    (if (known-method? m k)
      ::method
      (let [v (op-get m k)]
        (when (= v ::method) (swap! (:known st) conj (void-key m k)))
        v))))

;; ---------------------------------------------------------------------------------------------------------------
;; handles

(defn proxy-for
  "The guest value for page handle h (the skin's, one per live handle); its type updated when the page names it."
  [h kind ty]
  (let [rel (:rel (guest))] (when (contains? @rel h) (vswap! rel disj h)))
  (let [p ((host :proxy) h kind ty)
        m (meta-of p)]
    (when (and m (seq ty) (not= ty @(:type m)) (not= h 1)) (vreset! (:type m) ty))
    p))

(defn released!
  "The skin let go of handle h's proxy (collected): the page forgets h with the next frame."
  [h]
  (when (> h 2) (vswap! (:rel (guest)) conj h))
  nil)

;; ---------------------------------------------------------------------------------------------------------------
;; animation frames: the guest's own queue, one page request however many callbacks wait

(defn- take-all!
  "Atom a's value, a left empty (e) in the same commit."
  [a e]
  (loop []
    (let [v @a]
      (if (compare-and-set! a v e) v (recur)))))

(defn- raf-tick [ts]
  (reset! (:raf-scheduled st) false)
  (let [cbs (take-all! (:raf st) [])]
    (doseq [e cbs]
      (when-not @(:cancelled e)
        (try ((:f e) ts)
             (catch #?(:clj Throwable :cljs :default :default :default) err
               (println "eve.dom: an animation frame callback threw:" (str err)))))))
  (flush!))

(defn request-animation-frame
  "Run f at the page's next animation frame."
  [f]
  (let [id (swap! (:raf-next st) inc)]
    (swap! (:raf st) conj {:id id :f f :cancelled (volatile! false)})
    (when (compare-and-set! (:raf-scheduled st) false true)
      (let [m (meta-of @(:win st))
            [g w] (begin-op! c/OP-CALLQ)]
        (c/i32! w (:h m)) (c/str! w "requestAnimationFrame") (write-args w [raf-tick] true "requestAnimationFrame")
        (end-queued-op! g)))
    id))

(defn cancel-animation-frame [id]
  (doseq [e @(:raf st)] (when (= id (:id e)) (vreset! (:cancelled e) true))))

;; ---------------------------------------------------------------------------------------------------------------
;; page messages: a callback to run (its arguments' bytes), or one the page has let go

(defn run-callback!
  "Run callback id with the arguments encoded in host bytes args (the page's stub's frame), then flush."
  [id args]
  (when-let [f (get @(:cbs st) id)]
    (let [r (c/reader args)
          n (c/r-u32 r)
          xs (vec (repeatedly n #(read-value r false)))]
      (try ((or (get @(:host st) :call) apply) f xs)
           (catch #?(:clj Throwable :cljs :default :default :default) e
             (println "eve.dom: a callback threw:" (str e))))
      (flush!)))
  nil)

(defn callback-released!
  "The page let callback id's stub go, at generation gen: forget it unless it has crossed again since."
  [id gen]
  (when (= gen (get @(:cb-gen st) id))
    (swap! (:cbs st) dissoc id)
    (swap! (:cb-gen st) dissoc id))
  nil)

;; ---------------------------------------------------------------------------------------------------------------
;; attach

(defn attach!
  "Use host (THE HOST above) whose request frames may be up to limit bytes; kind names its transport."
  [hst limit kind]
  (reset! (:host st) hst)
  (reset! (:limit st) limit)
  (reset! (:kind st) kind)
  (when-not @(:win st)
    (reset! (:win st) (proxy-for 1 0 "Window"))
    (reset! (:doc st) (proxy-for 2 0 "HTMLDocument")))
  nil)

(defn transport-kind [] @(:kind st))

(defn page-global
  "The page's own global k (window's: (page-global \"Map\") is the page's Map constructor)."
  [k]
  (let [[g w] (begin-op! c/OP-GLOBAL)]
    (c/str! w k)
    (answer! g)))

(defn window [] @(:win st))
(defn document [] @(:doc st))
