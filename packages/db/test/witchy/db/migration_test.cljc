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
            {:tables {:witches {:columns [[:id :string :primary-key]]}}})))))

