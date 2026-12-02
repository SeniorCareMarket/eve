(require '[eve.atom :as a])
(let [base (first *command-line-args*)
      dom (a/persistent-atom-domain base :jlog-slots 16 :coalesc-descriptors 256 :capacities {6 65536})
      x (a/lookup-or-create-mmap-atom! dom "fixture/a" {:n 1 :tags [:x :y]})
      y (a/lookup-or-create-mmap-atom! dom "fixture/b" [1 2 3])]
  (swap! x update :n inc)
  (println "slots" (a/-atom-slot-idx x) (a/-atom-slot-idx y) "values" (a/eve->clj @x) (a/eve->clj @y))
  (a/close-atom-domain! dom)
  (shutdown-agents))
