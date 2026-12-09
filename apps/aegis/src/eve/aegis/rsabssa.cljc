(ns eve.aegis.rsabssa
  "RSA blind signatures in portable cljc (aegis's clear evaluation): RFC 9474's RSABSSA and the
   partially-blind extension of draft-irtf-cfrg-partially-blind-rsa-02 (RSAPBSSA), both over SHA-384, MGF1-SHA384 and
   a 48-byte salt (the RSABSSA-SHA384-PSS variants; sLen 0 for the PSSZERO ones), held to the RFC's four vectors and
   the draft's four by eve/test/eve/aegis/rsabssa_test.cljc. Every modular operation goes through an `arith` map
   {:modpow :modmul :modinv} — the crypto feature's (eve.crypto, a host's native big integers) by default, or
   eve.net.portable-crypto's portable rows — so one code path is measured on both.

   Keys: pk {:n :e}, sk {:n :e :d} (:p :q when the partially-blind DeriveKeyPair needs phi), every value big-endian
   bytes (eve.bin binaries, eve.net.bytes); n's length is the modulus length. Messages, salts and signatures are
   binaries. The portable rows (eve.net.bignum) compute over vectors of 0..255 and meet the binaries at
   portable-arith's edge (eve.crypto-io), as eve.crypto's portable adapter does.

   THE PROTOCOL (RFC 9474 §4; the draft adds `info`):
     (prepare-identity msg) / (prepare-randomize msg prefix32)    input_msg
     (blind pk input-msg {:salt :r [:info]})  → {:blinded-msg :inv}  the client blinds the PSS encoding under r
     (blind-sign sk blinded-msg [info])        → blind-sig           the issuer signs with d (d' for info)
     (finalize pk input-msg blind-sig inv [info]) → sig             the client unblinds and verifies, or throws
     (verify pk input-msg sig [info])          → boolean             any checker, with the issuer's public key
   The partially-blind rows take `info` (public metadata): the message is prefixed \"msg\" ‖ len(info) ‖ info and
   the exponent is DerivePublicKey's e' (§4.6: HKDF-SHA384 over n and info). The salt and r are INPUTS (fresh random
   bytes from the caller: a compiled program has no entropy source); r must be in [1, n) and coprime to n.

   EMSA-PSS is RFC 8017 §9.1 with emBits = bit_len(n) − 1 (the RSASSA-PSS convention the vectors follow)."
  (:refer-clojure :exclude [ints])
  (:require [eve.crypto :as crypto]
            [eve.crypto-io :as io]
            [eve.net.bignum :as bn]
            [eve.bin]
            [eve.net.bytes :as b]))

(def HLEN 48)
(def SALT-LEN 48)

(defn- ints "binary x's bytes as a vector of 0..255 (the portable rows' input)" [x] (io/ints x "rsabssa"))
(defn- bin "an answer of the portable rows as a binary (nil as nil)" [v] (io/out v))

(defn adapter-arith "the crypto feature's big-integer rows (a function: clojerl compiles a def's value as a literal)" []
  {:modpow crypto/modpow :modmul crypto/modmul :modinv crypto/modinv})

(defn- over-binaries "{:modpow :modmul :modinv} over vectors (eve.net.bignum's) as rows over binaries" [rows]
  {:modpow (fn [base exp n] (bin ((:modpow rows) (ints base) (ints exp) (ints n))))
   :modmul (fn [a c n] (bin ((:modmul rows) (ints a) (ints c) (ints n))))
   :modinv (fn [a n] (bin ((:modinv rows) (ints a) (ints n))))})

(defn portable-arith
  "eve.net.bignum's rows over binaries — with n, its Montgomery context computed once for every call under n
   (bn/cached-arith)"
  ([] (over-binaries {:modpow bn/modpow :modmul bn/modmul :modinv bn/modinv}))
  ([n] (over-binaries (bn/cached-arith (ints n)))))

(defn- refuse [msg data] (throw (ex-info (str "rsabssa: " msg) data)))

(defn sha384 [bs] (crypto/sha384 bs))

(def ^:private NONE (b/zeros 0))
(defn- byte1 "the one-byte binary of x" [x] (b/generate 1 (fn [_] x)))
(defn- xor-each "binary x with every byte XOR k" [x k] (b/generate (b/bcount x) (fn [i] (bit-xor (b/ubyte x i) k))))
(defn- xor-bytes "a XOR c, byte by byte (equal lengths)" [a c] (b/generate (b/bcount a) (fn [i] (bit-xor (b/ubyte a i) (b/ubyte c i)))))

;; ── HMAC / HKDF over SHA-384 (RFC 2104, RFC 5869; block size 128)

(defn hmac-sha384 [key msg]
  (let [key (if (> (b/bcount key) 128) (sha384 key) key)
        key (b/join [key (b/zeros (- 128 (b/bcount key)))])]
    (sha384 (b/join [(xor-each key 0x5c) (sha384 (b/join [(xor-each key 0x36) msg]))]))))

(defn hkdf-sha384 "RFC 5869 extract-and-expand: L bytes" [ikm salt info L]
  (let [prk (hmac-sha384 salt ikm)
        n (quot (+ L HLEN -1) HLEN)]
    (loop [i 1 t NONE okm []]
      (if (> i n) (b/slice (b/join okm) 0 L)
          (let [t (hmac-sha384 prk (b/join [t info (byte1 i)]))]
            (recur (inc i) t (conj okm t)))))))

;; ── EMSA-PSS (RFC 8017 §9.1) with SHA-384 and MGF1-SHA384

(defn mgf1 [seed len]
  (loop [c 0 t [] got 0]
    (if (>= got len) (b/slice (b/join t) 0 len)
        (let [h (sha384 (b/join [seed (b/u32be c)]))] (recur (inc c) (conj t h) (+ got (b/bcount h)))))))

(defn- bit-len "the bit length of big-endian bytes" [bs] (bn/bit-length (bn/from-bytes-be (ints bs))))

(defn- pow2 [k] (nth [1 2 4 8 16 32 64 128 256] k))

(def ^:private ZERO8 (b/zeros 8))
(def ^:private ONE (byte1 1))
(def ^:private BC (byte1 0xbc))

(defn- clear-top "binary x with the top `clear` bits of its first byte cleared" [x clear]
  (b/generate (b/bcount x) (fn [i] (if (zero? i) (mod (b/ubyte x 0) (pow2 (- 8 clear))) (b/ubyte x i)))))

(defn emsa-pss-encode "EM of emBits bits for the message under the salt (sLen = (count salt))" [msg em-bits salt]
  (let [m-hash (sha384 msg)
        s-len (b/bcount salt)
        em-len (quot (+ em-bits 7) 8)
        _ (when (< em-len (+ HLEN s-len 2)) (refuse "encoding error" {:em-len em-len}))
        h (sha384 (b/join [ZERO8 m-hash salt]))
        db (b/join [(b/zeros (- em-len s-len HLEN 2)) ONE salt])
        db-mask (mgf1 h (- em-len HLEN 1))
        masked (clear-top (xor-bytes db db-mask) (- (* 8 em-len) em-bits))]
    (b/join [masked h BC])))

(defn emsa-pss-verify "RFC 8017 §9.1.2: is EM a PSS encoding of the message with an sLen-byte salt" [msg em em-bits s-len]
  (let [m-hash (sha384 msg)
        em-len (quot (+ em-bits 7) 8)]
    (and (= (b/bcount em) em-len)
         (>= em-len (+ HLEN s-len 2))
         (= 0xbc (b/ubyte em (dec em-len)))
         (let [masked (b/slice em 0 (- em-len HLEN 1))
               h (b/slice em (- em-len HLEN 1) (- em-len 1))
               clear (- (* 8 em-len) em-bits)]
           (and (zero? (quot (b/ubyte masked 0) (pow2 (- 8 clear))))
                (let [db (clear-top (xor-bytes masked (mgf1 h (- em-len HLEN 1))) clear)
                      ps-len (- em-len HLEN s-len 2)]
                  (and (b/all-zero? (b/slice db 0 ps-len))
                       (= 1 (b/ubyte db ps-len))
                       (= h (sha384 (b/join [ZERO8 m-hash (b/slice db (inc ps-len) (b/bcount db))]))))))))))

;; ── the partially-blind draft's key derivation (§4.6, §4.7)

(defn derive-public-key "(n, e') for the public metadata (draft §4.6)" [{:keys [n]} info]
  (let [modulus-len (b/bcount n)
        lambda-len (quot modulus-len 2)
        ikm (b/join [(b/utf8 "key") info (b/zeros 1)])
        expanded (hkdf-sha384 ikm n (b/utf8 "PBRSA") (+ lambda-len 16))]
    ;; e' is the first lambda-len bytes, its top two bits cleared and made odd
    {:n n :e (b/generate lambda-len (fn [i] (let [x (b/ubyte expanded i)
                                                  x (if (zero? i) (mod x 64) x)]
                                              (if (and (= i (dec lambda-len)) (even? x)) (inc x) x))))}))

(defn derive-key-pair "(sk', pk') for the public metadata (draft §4.7): d' = e'^-1 mod phi, phi = (p−1)(q−1)" [{:keys [n p q] :as sk} info arith]
  (let [{e' :e} (derive-public-key sk info)
        one [1]
        phi (bn/mul (bn/sub (bn/from-bytes-be (ints p)) one) (bn/sub (bn/from-bytes-be (ints q)) one))
        phi-bytes (bin (bn/to-bytes-be phi (b/bcount n)))
        d' ((:modinv arith) e' phi-bytes)]
    (when-not d' (refuse "key derivation: e' has no inverse mod phi" {}))
    {:sk (assoc sk :e e' :d d') :pk {:n n :e e'}}))

;; ── the protocol

(defn prepare-identity [msg] msg)
(defn prepare-randomize "RFC 9474 §4.1: 32 random bytes before the message" [msg prefix32]
  (when-not (= 32 (b/bcount prefix32)) (refuse "the prefix is 32 bytes" {:count (b/bcount prefix32)}))
  (b/join [prefix32 msg]))

(defn- msg-prime "the draft's §4.2 step 1: \"msg\" ‖ len(info) as 4 bytes ‖ info ‖ msg" [msg info]
  (b/join [(b/utf8 "msg") (b/u32be (b/bcount info)) info msg]))

(defn- effective "the (pk, message) a row actually signs: the metadata-derived exponent and prefixed message when info is given"
  [pk msg info]
  (if (nil? info) [pk msg] [(derive-public-key pk info) (msg-prime msg info)]))

(defn blind
  "the blinded message and the inverse of the blind (RFC 9474 §4.2; the draft's §4.2 with :info). opts: :salt (48 bytes,
   or an empty binary for PSSZERO), :r (random bytes, 1 ≤ r < n, coprime to n), :info (public metadata, partially-blind),
   :arith (default adapter-arith)"
  [pk msg {:keys [salt r info arith] :or {arith (adapter-arith)}}]
  (let [[pk' msg'] (effective pk msg info)
        {:keys [n e]} pk'
        em (emsa-pss-encode msg' (dec (bit-len n)) salt)
        _ (when (nil? ((:modinv arith) em n)) (refuse "invalid input: the encoded message is not coprime with n" {}))
        inv ((:modinv arith) r n)
        _ (when (nil? inv) (refuse "blinding error: r has no inverse mod n" {}))
        x ((:modpow arith) r e n)
        z ((:modmul arith) em x n)]
    {:blinded-msg z :inv inv :encoded-msg em}))

(defn blind-sign
  "the blind signature (RFC 9474 §4.3): blinded^d mod n, checked against the public key; with info, under the
   metadata-derived key (draft §4.3)"
  ([sk blinded-msg] (blind-sign sk blinded-msg nil (adapter-arith)))
  ([sk blinded-msg info arith]
   (let [sk' (if (nil? info) sk (:sk (derive-key-pair sk info arith)))
         {:keys [n d e]} sk'
         _ (when-not (= (b/bcount blinded-msg) (b/bcount n)) (refuse "unexpected input size" {:count (b/bcount blinded-msg)}))
         s ((:modpow arith) blinded-msg d n)
         m' ((:modpow arith) s e n)]
     (when-not (= m' blinded-msg) (refuse "signing failure" {}))
     s)))

(defn verify
  "RSASSA-PSS-VERIFY of the (prepared) message under the issuer's public key (RFC 9474 §4.5); with info, under the
   metadata-derived exponent over the prefixed message (draft §4.5)"
  ([pk msg sig] (verify pk msg sig nil (adapter-arith) SALT-LEN))
  ([pk msg sig info arith s-len]
   (let [[pk' msg'] (effective pk msg info)
         {:keys [n e]} pk']
     (and (= (b/bcount sig) (b/bcount n))
          (let [m ((:modpow arith) sig e n)]
            (emsa-pss-verify msg' m (dec (bit-len n)) s-len))))))

(defn finalize
  "the signature (RFC 9474 §4.4): the blind signature unblinded with inv and verified, else an ex-info"
  ([pk msg blind-sig inv] (finalize pk msg blind-sig inv nil (adapter-arith) SALT-LEN))
  ([pk msg blind-sig inv info arith s-len]
   (let [{:keys [n]} pk
         _ (when-not (= (b/bcount blind-sig) (b/bcount n)) (refuse "unexpected input size" {:count (b/bcount blind-sig)}))
         sig ((:modmul arith) blind-sig inv n)]
     (when-not (verify pk msg sig info arith s-len) (refuse "invalid signature" {}))
     sig)))
