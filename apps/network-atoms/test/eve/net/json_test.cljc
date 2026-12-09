(ns eve.net.json-test
  "eve.net.json: the broker's small JSON bodies, portable. The reader is total — read-str-or-nil answers nil for text
   that is not JSON, so eve.net catches nothing (adapters/README.md, \"eve is portable\") — and strict about the grammar."
  (:require [clojure.test :refer [deftest is testing]]
            [eve.encoding :as e]
            [eve.net.json :as j]
            [eve.process :as proc]))

(deftest reads-json
  (is (= {"a" 1 "b" [true false nil "xé\n"] "c" {"d" -25.0}}
         (j/read-str "{\"a\":1,\"b\":[true,false,null,\"x\\u00e9\\n\"],\"c\":{\"d\":-2.5e1}}")))
  (is (= [] (j/read-str "[]")))
  (is (= {} (j/read-str "{}")))
  (is (= 42 (j/read-str "  42 ")))
  (is (= [1 [2 3] {}] (j/read-str "[1,[2,3],{}]"))))

(deftest malformed-is-nil
  (testing "every truncation, a bad escape, trailing text, unquoted keys and trailing commas answer nil"
    (doseq [t ["" "{" "{\"a\"" "{\"a\":" "{\"a\":1" "[1,2" "tru" "nul" "\"abc" "\"\\u12\"" "{\"a\":1}x" "{a:1}" "-"
               "[1,]" "{\"a\":1,}"]]
      (is (nil? (j/read-str-or-nil t)) t))))

(deftest read-str-throws-on-malformed
  ;; the message's start: glojure's ex-message appends its stack to the message
  (is (= "json: malformed text"
         (let [m (try (j/read-str "{") nil (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e (ex-message e)))]
           (subs m 0 (min (count m) 20))))))

(deftest round-trips
  (is (= {"k" [1 "two" nil true] "m" {"n" 2}} (j/read-str (j/write-str {:k [1 "two" nil true] :m {:n 2}})))))

(deftest text-past-the-bmp
  (testing "a \\u surrogate-pair escape reads as ONE code point on every host (a JVM or JavaScript string holds it as
            two units, a Python or clojerl string as one character), and such a string round-trips"
    (let [clef (e/code-points->string [0x1D11E])
          mixed (e/code-points->string [0x78 0xE9 0x1D11E 0x2713])]
      (is (= clef (j/read-str "\"\\ud834\\udd1e\"")))
      (is (= mixed (j/read-str (j/write-str mixed))))
      (is (= {"k" [mixed]} (j/read-str (j/write-str {"k" [mixed]}))))
      (is (= [0xD834 0xDD1E] (e/utf16-units clef)) "utf16-units answers UTF-16 on every host"))))

;; ── the presign answer (U2-codec, 2026-12-09): a CPU profile of a live mirror click put 8.2 s of 45 s in this reader,
;; parsing the broker's /presign answers — maps of 32 to 100 hex keys to URLs. The reader walks the text by index (no
;; vector of the whole text's units, no seq a character); its output is held identical here.

(def ^:private HEX "0123456789abcdef")
(defn- hex-of
  "n hex digits, distinct for each i below 65,536: i's four digits, then a filler that varies with i"
  [i n]
  (apply str (map (fn [k] (nth HEX (if (< k 4) (mod (quot i (nth [4096 256 16 1] k)) 16) (mod (+ (* i 7) (* k 13)) 16))))
                  (range n))))

(def ^:private presign
  ;; 100 entries: a 32-hex address → a presigned GET URL (~330 characters), as the broker answers a read batch
  (into {} (map (fn [i]
                  (let [k (hex-of i 32)]
                    [k (str "https://t3.storage.dev/eve-db2-clojurians-mirror/" k
                            "?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=tid_" (hex-of (inc i) 20)
                            "%2F20261209%2Fauto%2Fs3%2Faws4_request&X-Amz-Date=20261209T170000Z&X-Amz-Expires=900"
                            "&X-Amz-SignedHeaders=host&X-Amz-Signature=" (hex-of (+ i 3) 64))]))
                (range 100))))

(def ^:private presign-text (j/write-str {"urls" presign "expires_in" 900}))

(deftest the-texts-round-trip
  (testing "every value these tests read, written and read back as itself"
    (doseq [v [{"a" 1 "b" [true false nil "xé\n"] "c" {"d" -25.0}} [] {} 42 [1 [2 3] {}]
               {"k" [1 "two" nil true] "m" {"n" 2}} "tab\tquote\"back\\slash\u0001end" -0.5 12345678901234
               {"urls" presign "expires_in" 900}]]
      (is (= v (j/read-str (j/write-str v))) (pr-str v))))
  (testing "a double past a long's range is written (the JVM's writer threw on (long 1.5e300)) and read back near
            itself: past 10^22 the reader's mantissa · 10^E is not the nearest double (JVM and JavaScript alike)"
    (let [r (j/read-str (j/write-str 1.5e300))]
      (is (let [d (- 1.0 (/ r 1.5e300))] (< (* d d) 1.0e-28)) (pr-str r))))
  (testing "a presign answer of 100 entries reads as the map it was written from"
    (is (= {"urls" presign "expires_in" 900} (j/read-str presign-text)))
    (is (= 100 (count (get (j/read-str presign-text) "urls"))))))

(deftest a-presign-answers-price
  ;; three rounds of 100 reads: the first pays the host's warm-up, the last is the steady price
  (doseq [round [1 2 3]]
    (let [t0 (proc/now-ms)
          r (reduce (fn [_ _] (j/read-str presign-text)) nil (range 100))
          t1 (proc/now-ms)]
      (println (str "json_test: round " round ", 100 reads of a 100-entry presign answer (" (count presign-text)
                    " characters): " (- t1 t0) " ms"))
      (is (= 100 (count (get r "urls")))))))
