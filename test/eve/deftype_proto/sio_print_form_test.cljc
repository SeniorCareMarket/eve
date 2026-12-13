(ns eve.deftype-proto.sio-print-form-test
  "print-method-form: the print-method defmethod is always emitted; the
   print-dup one only where the host has print-dup (the JVM). ClojureDart
   takes the :cljd false arm (cljd.core has no resolve/print-dup): the
   compiled-cljd gate compiling eve.deftype-proto.sio is its test there."
  (:require [clojure.test :refer [deftest is]]
            [eve.deftype-proto.sio :as sio]))

(defn- defmethod-names [form]
  (->> (tree-seq coll? seq form)
       (filter #(and (seq? %) (symbol? (first %)) (= "defmethod" (name (first %)))))
       (map (comp symbol name second))
       set))

(deftest print-method-form-emits-host-surface
  (let [names (defmethod-names (sio/print-method-form 'T 'pf))]
    (is (contains? names 'print-method))
    #?(:clj (is (contains? names 'print-dup)))))

(deftest print-method-form-nil-without-print-fn
  (is (nil? (sio/print-method-form 'T nil))))
