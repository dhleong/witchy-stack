(ns witchy.db.core
  (:require
   [promesa.core :as p]
   [witchy.db.observation :as observation :refer [notify-table-updated]]
   [witchy.db.internal :refer [state]]
   [witchy.db.setup :as setup]
   [witchy.db.shared :as shared]
   [witchy.db.types :refer [->Transaction]])
  #?(:cljs (:require-macros [witchy.db.core])
     :clj (:import
           [witchy.db.types Transaction])))

(defonce ^:private ^:dynamic *notify-transaction?* false)

(def ^:private log-error #? (:cljs js/console.error
                             :clj println))

(defn- wrap-db-fn
  "Wraps a driver fn. The result accepts `[db-value statement]` or
   `[db-value statement tx]`; the driver is called with its 3-arity
   `(f db sql args)` when tx is nil, else `(f db tx sql args)`."
  [f]
  (fn perform-db-fn
    ([db-value statement]
     (perform-db-fn db-value statement nil))
    ([db-value statement tx-value]
     (let [[query args] (shared/format-sql statement)]
       (-> (if (nil? tx-value)
             (f db-value query args)
             (f db-value tx-value query args))
           (p/catch (fn [e]
                      (log-error "[db] ERROR performing (" f ") statement:\n " query)
                      (log-error "[db] ->" e)
                      (p/rejected e))))))))

(defn init!
  "Initialize the database. `impl` is a map containing:

   - `:db` The driver's database handle (may be a promise)
   - `:execute` and `:query` Driver fns `(fn [db sql args])`. To
     support transactions they must also provide the arity
     `(fn [db tx sql args])`, where `tx` is the handle that
     `:transaction` passed to its callback.
   - `:transaction` (optional) `(fn [db f])`. Must call
     `(f tx)` (which returns a promise) inside an exclusive transaction
     on the resolved `db`; eg for expo-sqlite:
     `(fn [^js db f] (.withExclusiveTransactionAsync db f))`. Required to use
     [[with-transaction]] and [[with-transaction*]].
   - `:format-opts` Options for formatting SQL"
  ([impl] (init! impl nil))
  ([{:keys [db execute query transaction format-opts]} schema]
   {:pre [(and db execute query)]}
   (reset! state {:db db
                  :format-opts format-opts
                  :transaction transaction
                  :execute (wrap-db-fn execute)
                  :query (wrap-db-fn query)})
   (when schema
     (swap! state setup/setup schema))))

(defn- maybe-notify-tables [tables]
  (when-not *notify-transaction?*
    (binding [*notify-transaction?* true]
      (doseq [table tables]
        (notify-table-updated table)))))

(defn- tx-value [tx]
  (when tx
    (.-tx-value ^Transaction tx)))

(defn- notify-or-defer [tx statement]
  (let [tables (observation/tables-updated-by-query statement)]
    (if tx
      (swap! (.-pending-tables ^Transaction tx) into tables)
      (maybe-notify-tables tables))))

(defn execute
  ([statement] (execute nil statement))
  ([tx statement]
   (let [{f :execute db :db} @state]
     (p/do
       (f db statement (tx-value tx))
       (notify-or-defer tx statement)))))

(def ^:private mutating-statement #{:delete-from :insert-into :update})

(defn query
  ([statement] (query nil statement))
  ([tx statement]
   (let [{f :query db :db} @state]
     (p/let [result (f db statement (tx-value tx))]
       (when (some statement mutating-statement)
         (notify-or-defer tx statement))
       result))))

(defn query-first
  ([statement] (query-first nil statement))
  ([tx statement]
   (p/let [result-set (query tx statement)]
     (first result-set))))

(defn with-transaction*
  "Runs `(f tx)` inside a new transaction, where `tx` can be passed to
   `execute`, `query`, etc. Always returns a promise. Table update
   notifications for statements run with `tx` are delivered once, after the
   transaction commits, and dropped if the promise returned by `f` rejects.

   Requires `:transaction` to have been provided to [[init!]]."
  [f]
  (if-let [transaction (:transaction @state)]
    (p/let [db (:db @state)
            !pending (atom #{})
            result (transaction
                    db
                    (fn [tx-value]
                      (f (->Transaction tx-value !pending))))]
      (maybe-notify-tables @!pending)
      result)
    (p/rejected
     (ex-info "with-transaction requires :transaction to be provided to init!"
              {}))))

(defmacro with-transaction
  "Two forms:

   - `(with-transaction [tx] body...)` always starts a new transaction,
     binding it to `tx`. Nesting this form is unsupported.
   - `(with-transaction tx body...)` where `tx` is a symbol: if `tx` is
     non-nil, runs `body` joining that transaction; otherwise starts a new one.

   `body` runs as if wrapped in `p/do`: forms are sequenced, each awaited,
   and the result is a promise of the last form's value. Synchronous throws
   in `body` become rejections."
  {:arglists '([[tx] & body] [tx & body])}
  [tx & body]
  (if (vector? tx)
    `(with-transaction* (fn ~tx (p/do ~@body)))
    `(let [f# (fn [~tx] (p/do ~@body))]
       (if (nil? ~tx)
         (with-transaction* f#)
         (f# ~tx)))))
