(ns witchy.db.migration-test
  (:require [clojure.test :refer [deftest is testing]]
            [witchy.db.migration :refer [select-migrations]]))

(deftest select-migrations-test
  (testing "Select new tables, triggers"
    (is (= {:creates
            {:tables
             {:palismans
              {:columns [[:id :string :primary-key]]}}}}

           (let [tables-before {:witches {:columns [[:id :string :primary-key]
                                                    [:pal-id :string]]}}]
             (select-migrations
              {:tables tables-before}
              {:tables (merge
                        tables-before
                        {:palismans
                         {:columns [[:id :string :primary-key]]}})})))))

  (testing "Drop old tables, triggers"
    (is (= {:queries
            [{:drop-table :palismans}]}

           (let [tables-before {:witches {:columns [[:id :string :primary-key]
                                                    [:pal-id :string]]}
                                :palismans {:columns [:id :string :primary-key]}}]
             (select-migrations
              {:tables tables-before}
              {:tables (dissoc tables-before :palismans)})))))

  (testing "Add columns"
    (is (= {:queries
            [{:alter-table :witches
              :add-column [:pal-id :string]}]}

           (select-migrations
            {:tables {:witches {:columns [[:id :string :primary-key]]}}}
            {:tables {:witches {:columns [[:id :string :primary-key]
                                          [:pal-id :string]]}}}))))

  (testing "Drop columns"
    (is (= {:queries
            [{:alter-table :witches
              :drop-column :pal-id}]}

           (select-migrations
            {:tables {:witches {:columns [[:id :string :primary-key]
                                          [:pal-id :string]]}}}
            {:tables {:witches {:columns [[:id :string :primary-key]]}}}))))

  (testing "Add, change and remove indexes"
    (is (= {:queries [{:drop-index [:by-changed :if-exists]}
                      {:drop-index [:by-removed :if-exists]}
                      {:alter-table :witches
                       :drop-column :old}
                      {:create-index [[:by-changed :if-not-exists]
                                      [:witches :name :coven]]}
                      {:create-index [[:by-added :if-not-exists]
                                      [:witches :coven]]}]}
           (select-migrations
            {:tables {:witches {:columns [[:id :string :primary-key]
                                          [:name :string]
                                          [:coven :string]
                                          [:old :string]]
                                :indexes [[:by-changed :name]
                                          [:by-removed :old]
                                          [:by-same :name]]}}}
            {:tables {:witches {:columns [[:id :string :primary-key]
                                          [:name :string]
                                          [:coven :string]]
                                :indexes [[:by-changed :name :coven]
                                          [:by-same :name]
                                          [:by-added :coven]]}}}))
        "Index drops precede column drops; creates come last"))

  (testing "Change and remove triggers"
    (is (= {:queries [{:drop-trigger [:removed :if-exists]}
                      {:drop-trigger [:changed :if-exists]}]
            :creates {:triggers {:changed {:after :update}}}}
           (select-migrations
            {:triggers {:changed {:after :insert}
                        :removed {:after :insert}
                        :same {:after :insert}}}
            {:triggers {:changed {:after :update}
                        :same {:after :insert}}}))
        "Changed and removed triggers"))

  (testing "Reject changes we don't migrate"
    (is (= [{:table :witches :column :pal-id}]
           (->> (select-migrations
                 {:tables {:witches {:columns [[:id :string :primary-key] [:pal-id :string]]}}}
                 {:tables {:witches {:columns [[:id :string :primary-key] [:pal-id :integer]]}}})
                :errors
                (map #(select-keys % [:table :column]))))
        "Changed column")

    (is (= [{:table :witches :key :unique}]
           (->> (select-migrations
                 {:tables {:witches {:columns [[:id :string :primary-key]
                                               [:name :string]]}}}
                 {:tables {:witches {:columns [[:id :string :primary-key]
                                               [:name :string]]
                                     :unique [[:name]]}}})
                :errors
                (map #(select-keys % [:table :key]))))
        "Changed table-level key")))
