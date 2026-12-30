(ns witchy.db.clj-kondo-hooks
  (:require
   [clj-kondo.hooks-api :as api]))

(defn with-transaction [{:keys [node]}]
  (let [[tx & body] (rest (:children node))]
    {:node (if (api/vector-node? tx)
             (api/list-node
              (list* (api/token-node 'fn) tx body))
             (api/list-node
              (list* (api/token-node 'let)
                     (api/vector-node [tx tx])
                     (api/list-node [(api/token-node 'nil?) tx])
                     body)))}))
