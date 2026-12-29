(ns witchy.db.migration
  (:require
   #?(:cljs [applied-science.js-interop :as j])
   [honey.sql :as sql]
   [promesa.core :as p]
   [witchy.db.internal :as internal :refer [witchy-internal-schema]]
   [witchy.db.shared :refer [format-sql]]
   [witchy.db.transforms :as transforms]))

(def ^:private log-error #? (:cljs js/console.error
                             :clj println))

(def ^:private format-obj #? (:cljs clj->js
                              :clj identity))

(def ^:private persistent-pragmas
  #{:journal_mode})

(defn- execute-logging [{:keys [execute]} sql]
  (-> (execute sql)
      (p/catch
       (fn [e]
         (log-error "[migration] executing: " (format-obj sql))
         (log-error "            sql:\n"
                    (first (format-sql (assoc sql :pretty true))))
         (p/rejected e)))))

(defn- format-create-table [[table-name table]]
  {:create-table [table-name :if-not-exists]
   :with-columns (concat
                  (:columns table)
                  (when-let [primary-key (:primary-key table)]
                    ; NOTE: If primary-key is not seq? then it was just
                    ; extracted from a column by our transform code
                    ; (extract-primary-key)
                    (when (sequential? primary-key)
                      [[(into [:primary-key] primary-key)]]))
                  (when-let [unique (:unique table)]
                    [(map
                      #(into [:unique nil] %)
                      unique)]))})

(defn- perform-create-table [cmds table-spec]
  (let [sql (format-create-table table-spec)]
    (execute-logging cmds sql)))

(defn- format-create-index [table-name index-name columns]
  {:create-index (-> [[index-name :if-not-exists]]
                     (conj (concat [table-name] columns)))})

(defn- perform-create-index [cmds table-name index-name columns]
  (let [sql (format-create-index table-name index-name columns)]
    (execute-logging cmds sql)))

(defn- perform-create-trigger [cmds [trigger-name spec]]
  (let [sql (assoc spec :create-trigger [trigger-name :if-not-exists])]
    (execute-logging cmds sql)))

(defn- perform-pragma [{:keys [execute] :as _cmds} k v]
  (execute {:raw (str "PRAGMA "
                      (cond-> k
                        (keyword? k)
                        (name))
                      " = "
                      (cond-> v
                        (keyword? v)
                        (name)))}))

(defn- perform-creates [cmds schema]
  (p/do
    (p/doseq [spec (:tables schema)]
      (perform-create-table cmds spec)
      (let [[table-name table-spec] spec]
        (p/doseq [[index-name & columns] (:indexes table-spec)]
          (perform-create-index cmds table-name index-name columns))))

    (p/doseq [spec (:triggers schema)]
      (perform-create-trigger cmds spec))))

(defn- select-added-keys
  [old new]
  (reduce
   dissoc
   new
   (keys old)))

(defn- build-column-migration-queries [table-id old-table new-table]
  (let [old-column-names (into #{} (map first) (:columns old-table))
        new-column-names (into #{} (map first) (:columns new-table))]
    (concat
     (for [column (:columns new-table)
           :when (not (contains? old-column-names (first column)))]
       {:alter-table table-id
        :add-column column})
     (for [[column-name] (:columns old-table)
           :when (not (contains? new-column-names column-name))]
       {:alter-table table-id
        :drop-column column-name}))))

(defn- index-by-first
  "Map each [id & spec] entry by its id, keeping the whole entry as the value"
  [entries]
  (into {} (map (juxt first identity)) entries))

(defn- build-index-migrations
  "Diff a surviving table's :indexes (seq of [index-name & columns]) by name.
   Changed indexes are dropped, then re-created with the new columns."
  [table-id old-table new-table]
  (let [old-indexes (index-by-first (:indexes old-table))
        new-indexes (index-by-first (:indexes new-table))]
    {:drops (for [[index-name index] old-indexes
                  :when (not= index (get new-indexes index-name))]
              {:drop-index [index-name :if-exists]})
     :creates (for [[index-name [_ & columns :as index]] new-indexes
                    :when (not= index (get old-indexes index-name))]
                (format-create-index table-id index-name columns))}))

(defn- detect-unsupported-migrations
  "Changes to an existing table that we see but don't migrate"
  [table-id old-table new-table]
  (let [old-columns (index-by-first (:columns old-table))]
    (concat
     (for [[column-name :as new-column] (:columns new-table)
           :let [old-column (get old-columns column-name)]
           :when (and old-column (not= old-column new-column))]
       {:message "Changing a column isn't supported"
        :table table-id :column column-name :old old-column :new new-column})

     ; Every other key we don't migrate (eg :unique). :transforms only
     ; exist at runtime; they aren't stored with the old schema
     (for [k (into #{} (mapcat keys) [old-table new-table])
           :when (not (#{:columns :indexes :transforms} k))
           :let [old-value (get old-table k)
                 new-value (get new-table k)]
           :when (and (not= old-value new-value)
                      ; A non-seq :primary-key was extracted from a column
                      ; (see extract-primary-key), so a change there comes
                      ; from a column change, which is handled (or flagged)
                      ; above
                      (not (and (= :primary-key k)
                                (not (sequential? old-value))
                                (not (sequential? new-value)))))]
       {:message (str "Changing " k " on an existing table isn't supported")
        :table table-id :key k :old old-value :new new-value}))))

(defn- select-changed-triggers
  "Triggers in both schemas whose spec changed"
  [old-triggers new-triggers]
  (into {}
        (filter (fn [[trigger-id new-trigger]]
                  (when-let [old-trigger (get old-triggers trigger-id)]
                    (not= old-trigger new-trigger))))
        new-triggers))

(defn select-migrations [old-schema new-schema]
  (let [old-tables (:tables old-schema)
        new-tables (:tables new-schema)
        added-tables (select-added-keys old-tables new-tables)
        old-triggers (:triggers old-schema)
        new-triggers (:triggers new-schema)
        changed-triggers (select-changed-triggers old-triggers new-triggers)
        ; NOTE: Changed triggers get dropped, then re-created with the new spec
        dropped-trigger-ids (concat (keys (select-added-keys new-triggers old-triggers))
                                    (keys changed-triggers))
        triggers-to-create (merge (select-added-keys old-triggers new-triggers)
                                  changed-triggers)
        dropped-table-ids (->> (keys old-tables)
                               (remove (partial contains? new-tables)))
        ; [table-id old-table new-table] for tables in both schemas
        shared-tables (for [[table-id new-table] new-tables
                            :let [old-table (get old-tables table-id)]
                            :when old-table]
                        [table-id old-table new-table])
        column-queries (mapcat (partial apply build-column-migration-queries) shared-tables)
        index-changes (map (partial apply build-index-migrations) shared-tables)
        errors (mapcat (partial apply detect-unsupported-migrations) shared-tables)
        creates (merge
                 (when (seq added-tables) {:tables added-tables})
                 (when (seq triggers-to-create) {:triggers triggers-to-create}))
        ; NOTE: Drop triggers before their tables (DROP TABLE takes its
        ; triggers with it); :if-exists in case one is gone anyway.
        ; Drop indexes before column changes (SQLite won't drop an indexed
        ; column), and create them after (they may use newly-added columns).
        ; Indexes on added/dropped tables go with their table.
        queries (concat (map (fn [trigger-id]
                               {:drop-trigger [trigger-id :if-exists]})
                             dropped-trigger-ids)
                        (mapcat :drops index-changes)
                        (map (fn [table-id]
                               {:drop-table table-id})
                             dropped-table-ids)
                        column-queries
                        (mapcat :creates index-changes))]
    (merge
     (when creates {:creates creates})
     (when (seq queries) {:queries queries})
     (when (seq errors) {:errors errors}))))

(defn- perform-migration [{:keys [query] :as cmds} new-schema]
  (p/let [old-schema-rows (query {:select [:value]
                                  :from internal/data-table-name
                                  :where [:= :id "current-schema"]})
          transit (transforms/from-column-type :transit)
          ->clj (partial transforms/db->clj transit)
          old-schema (-> (last (ffirst old-schema-rows))
                         (->clj))
          {:keys [creates queries errors]} (select-migrations old-schema new-schema)]
    (when (seq errors)
      (throw (ex-info (str "Unsupported schema migration:\n"
                           (->> errors
                                (map #(str " - " (:table %) ": " (:message %)
                                           (when-let [column (:column %)]
                                             (str " (" column ")"))))
                                (interpose "\n")
                                (apply str)))
                      {:errors errors})))
    ; NOTE: Queries first, so drops free up names (of triggers, indexes)
    ; before the creates (which use IF NOT EXISTS) reuse them
    (p/doseq [migration queries]
      (execute-logging cmds migration))
    (when (seq creates)
      (perform-creates cmds creates))))

(defn- serializable-schema
  "The expanded schema's :transforms hold transformer instances, which
   transit can't write. Column specs already carry the storage type."
  [schema]
  (update schema :tables
          (fn [tables]
            (into {}
                  (map (fn [[table-id table]]
                         [table-id (dissoc table :transforms)]))
                  tables))))

(defn- write-new-schema [{:keys [execute]} new-schema]
  (let [transit (transforms/from-column-type :transit)]
    (execute
     {:replace-into internal/data-table-name
      :values [{:id "current-schema"
                :value (transforms/clj->db transit
                                           (serializable-schema new-schema))}]})))

(defn perform [cmds initial-version schema {:keys [update-version?]}]
  (p/let [new-version
          (cond
            (= (:version schema) initial-version)
            nil

            ; Initial setup
            (= 0 initial-version)
            (p/do!
              ; EG: {:journal_mode :wal}
             (p/doseq [[k v] (select-keys (:pragma schema) persistent-pragmas)]
               (perform-pragma cmds k v))

             (perform-creates cmds witchy-internal-schema)
             (perform-creates cmds schema)

             ; We migrated directly to the schema's version
             (:version schema))

            :else
            (p/do
              (println "Migrate from " initial-version " -> " (:tables schema))
              (perform-migration cmds schema)))]

    ; Always run per-connection pragmas
    (p/doseq [[k v] (:pragma schema)]
      (when-not (contains? persistent-pragmas k)
        (perform-pragma cmds k v)))

    (if new-version
      (p/do
        (when update-version?
          (write-new-schema cmds schema)
          (perform-pragma cmds :user_version new-version))
        (println "Migrated from " initial-version " -> " (:version schema))
        new-version)
      (println "DB up-to-date!"))))

(defn- auto-optimize [db {:keys [execute]}]
  ; Optimize (with ANALYZE) all tables:
  (-> (p/do
        (execute db {:raw "PRAGMA optimize = 0x10002"}))
      (p/catch
       (fn [e]
         (log-error "[migration] auto-optimize failed: " e)))))

(defn auto-migrate
  ([opts]
   (let [{:keys [db schema] :as commands} @internal/state]
     (auto-migrate db commands schema opts)))
  ([db commands schema {:keys [initial-version]}]
   (-> (p/let [db-value db
               {:keys [query execute]} commands
               use-pragma-version? (nil? initial-version)
               initial-version (or initial-version
                                   (p/let [[result] (query db-value {:raw "PRAGMA user_version"})
                                           {initial-version :user_version} #?(:cljs (j/lookup result)
                                                                              :clj result)]
                                     initial-version))]
         (perform
          {:query (partial query db-value)
           :execute (partial execute db-value)}
          initial-version
          schema
          {:update-version? use-pragma-version?})

         (when-not (false? (get-in schema [:opts :optimize?]))
           (auto-optimize db-value commands)
           ; return nil to avoid waiting on this
           nil)

         db-value)
       (p/catch (fn [e]
                  (log-error "[migration] FAILED to setup db: " e)
                  (p/rejected e))))))

#_:clj-kondo/ignore
(comment
  (honey.sql/format
   (format-create-table
    (nth (seq schema/current-tables) 2))))
