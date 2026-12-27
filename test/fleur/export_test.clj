(ns fleur.export-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.api :as api]
            [fleur.export :as export]
            [fleur.history :as hist])
  (:import [java.sql ResultSet]
           [org.sqlite JDBC]))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory "fleur-export" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- connect [db] (.connect (JDBC.) (str "jdbc:sqlite:" db) (java.util.Properties.)))

(defn- sql! [db q] (with-open [c (connect db), s (.createStatement c)] (.executeUpdate s q)))

(defn- q
  "The rows of query `sql` as vectors."
  [db sql]
  (with-open [c (connect db), s (.createStatement c), ^ResultSet r (.executeQuery s sql)]
    (let [n (.getColumnCount (.getMetaData r))]
      (loop [rows []]
        (if (.next r)
          (recur (conj rows (mapv #(.getObject r (int (inc %))) (range n))))
          rows)))))

(defn- record-run!
  "A run as its record and `events` ([seconds event data] ...) would leave it."
  [workdir id rec events]
  (let [dir (hist/run-dir workdir id)
        rec (merge {:run-id id :name (str "run_" id) :status :running :start 10000} rec)]
    (.mkdirs dir)
    (hist/write-edn! (io/file dir "run.edn") rec)
    (spit (io/file dir "events.jsonl")
          (apply str (map-indexed (fn [i [t e d]]
                                    (str (json/write-str {:seq (inc i) :t (* 1000 t) :event e :data d}) "\n"))
                                  (cons [10 "run-start" {:run-id id :name (:name rec) :workdir workdir :executor "local"}]
                                        events))))
    rec))

(deftest real-run-test
  (let [wd (temp-dir)
        db (str wd "/db/runs.db")
        h (api/run! "workflows/read-qc/read-qc.cwl"
                    ["--samples" "workflows/test-data/short-reads/samplesheet.csv"]
                    {:workdir wd :no-config true :outdir (str wd "/results")})
        _ (api/result h 120000)
        h2 (api/rerun! h)
        _ (api/result h2 120000)
        [a b :as recs] (hist/list-runs wd)
        in-run #(str " run_id = '" (:run-id %) "' ")]
    (is (= db (export/export! wd [a] db)))
    (testing "the run"
      (is (= [["succeeded" "read-qc.cwl" nil 1]]
             (q db "SELECT status, replace(document, rtrim(document, replace(document, '/', '')), ''),
                           resumed_from, started_at < ended_at FROM run")))
      (is (= [["sampleA"]] (q db "SELECT json_extract(inputs, '$.samples[0].id') FROM run"))))
    (testing "its tasks"
      (is (= [["report" 1] ["stats" 4]] (q db "SELECT step, count(*) FROM task GROUP BY step ORDER BY step")))
      (is (= [[5]] (q db "SELECT count(*) FROM task WHERE status = 'succeeded' AND exit_code = 0 AND attempt = 1
                          AND submitted_at <= started_at AND started_at <= ended_at
                          AND json_array_length(command) > 1 AND workdir IS NOT NULL"))))
    (testing "which task made what a task read"
      (is (= [["report" "stats" 4]]
             (q db "SELECT t.step, f.step, count(*) FROM task_dependency d
                    JOIN task t ON t.run_id = d.run_id AND t.task_no = d.task_no
                    JOIN task f ON f.run_id = d.run_id AND f.task_no = d.from_task_no GROUP BY 1, 2"))))
    (testing "which task made each published output"
      (is (= [["report" "report" 1] ["sample_stats" "stats" 4]]
             (q db (str "SELECT o.param, t.step, count(*) FROM run_output_task o JOIN task t USING (run_id, task_no)
                         WHERE o.path LIKE '" wd "/results/%' GROUP BY 1, 2 ORDER BY 1")))))
    (testing "exporting again changes nothing, and other runs are added"
      (export/export! wd recs db)
      (export/export! wd recs db)
      (is (= [[2]] (q db "SELECT count(*) FROM run")))
      (is (= [[5]] (q db (str "SELECT count(*) FROM task WHERE" (in-run a)))))
      (is (= [[(:run-id a)]] (q db (str "SELECT resumed_from FROM run WHERE" (in-run b))))))
    (testing "cached tasks have no times, and the work dirs of those they reuse"
      (is (= [["cached" 5]] (q db (str "SELECT status, count(*) FROM task WHERE submitted_at IS NULL AND" (in-run b)
                                       "GROUP BY status"))))
      (is (= [[5]] (q db "SELECT count(*) FROM task a JOIN task b USING (workdir) WHERE a.run_id < b.run_id"))))
    (testing "the runs that used a file"
      (is (= [[2]] (q db "SELECT count(DISTINCT run_id) FROM task_file WHERE direction = 'input'
                          AND name = 'sampleA_R1.fastq.gz'"))))))

(deftest unusual-runs-test
  (let [wd (temp-dir)
        db (str wd "/runs.db")
        task (fn [n] (str wd "/ab/" n))
        killed (record-run! wd "killed" {}
                            [[11 "task-start" {:workdir (task 1) :step "s/0/x" :path ["s" 0 "x"] :tag "it's" :attempt 1}]
                             [12 "task-running" {:workdir (task 1)}]
                             [13 "task-done" {:workdir (task 1) :exit 137 :success? false :reason "oom"}]
                             [13 "task-retry" {:workdir (task 1) :reason "oom"}]
                             [13 "task-start" {:workdir (task 2) :step "s/0/x" :path ["s" 0 "x"] :attempt 2}]])
        failed (record-run! wd "failed" {:status :failed :end 13000 :error "x failed"}
                            [[11 "task-start" {:workdir (task 3) :step "x" :path ["x"] :attempt 1}]
                             [12 "tool-failed" {:workdir (task 3) :step "x" :exit 3}]
                             [13 "run-summary" {:status "failed" :error "x failed"}]])
        empty-run (record-run! wd "empty" {} [])]
    (export/export! wd [killed failed empty-run] db)
    (testing "a run that was killed"
      (is (= [["stopped" "1970-01-01T00:00:10.000Z" nil]]
             (q db "SELECT status, started_at, ended_at FROM run WHERE run_id = 'killed'")))
      (is (= [[1 "s/x" "s/0/x" "it's" "retried" 137 "oom" 1] [2 "s/x" "s/0/x" nil "stopped" nil nil 2]]
             (q db "SELECT task_no, step, path, tag, status, exit_code, reason, attempt FROM task
                    WHERE run_id = 'killed' ORDER BY task_no"))))
    (testing "a run that is going on"
      (spit (io/file (hist/run-dir wd "killed") "control.json") "{}")
      (export/export! wd [killed] db)
      (is (= [["running" "submitted"]]
             (q db "SELECT r.status, t.status FROM run r JOIN task t USING (run_id) WHERE run_id = 'killed' AND task_no = 2"))))
    (testing "a run that failed"
      (is (= [["failed" "x failed" "failed" 3]]
             (q db "SELECT r.status, r.error, t.status, t.exit_code FROM run r JOIN task t USING (run_id)
                    WHERE run_id = 'failed'"))))
    (testing "if one run can't be exported, none is, and no database is left"
      (.delete (hist/events-file wd "empty"))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no recorded events"
                            (export/export! wd [failed empty-run] (str wd "/new.db"))))
      (is (not (.exists (io/file wd "new.db")))))))

(deftest container-paths-in-old-runs-test
  (testing "inputs recorded by their paths in the container are given their real ones"
    (let [wd (temp-dir)
          dir (str wd "/ab/1")
          rec (record-run! wd "old" {}
                           [[11 "task-start" {:workdir dir :step "x" :path ["x"] :attempt 1
                                              :inputs [{:param "f" :class "File" :path "/var/lib/cwl/inputs/0/a.txt"}
                                                       {:param "g" :class "File" :path "/data/b.txt" :size 7}
                                                       {:param "h" :class "File" :path "/var/spool/cwl/c.txt"}]}]])]
      (io/make-parents (io/file dir "x"))
      (hist/write-edn! (io/file dir ".task.edn")
                       {:argv ["cat" "a"] :inputs {:f {:class "File" :path "/data/a.txt" :size 5 :checksum "sha1$1"}}
                        :container {:image "busybox" :path-map {"/data/a.txt" "/var/lib/cwl/inputs/0/a.txt"}}})
      (export/export! wd [rec] (str wd "/r.db"))
      (is (= [["f" "/data/a.txt" "a.txt" 5 "sha1$1"] ["g" "/data/b.txt" "b.txt" 7 nil]
              ["h" "/var/spool/cwl/c.txt" "c.txt" nil nil]]
             (q (str wd "/r.db") "SELECT param, path, name, size, checksum FROM task_file ORDER BY position")))
      (is (= [["busybox" "[\"cat\",\"a\"]"]] (q (str wd "/r.db") "SELECT image, command FROM task"))))))

(deftest other-databases-test
  (let [wd (temp-dir)
        rec (record-run! wd "r" {} [])
        refused #(try (export/export! wd [rec] (str wd "/" %)) nil (catch clojure.lang.ExceptionInfo e (ex-message e)))]
    (sql! (str wd "/other.db") "CREATE TABLE run (x)")
    (is (str/includes? (refused "other.db") "Fleur didn't make"))
    (export/export! wd [rec] (str wd "/old.db"))
    (sql! (str wd "/old.db") "PRAGMA user_version = 999")
    (is (str/includes? (refused "old.db") "another version"))
    (spit (str wd "/text.db") "not a database, but long enough to be read as one")
    (is (str/includes? (refused "text.db") "not a database"))
    (is (= [[1]] (q (str wd "/old.db") "SELECT count(*) FROM run")) "left as they were")))

(deftest at-the-same-time-test
  (let [wd (temp-dir)
        recs (mapv #(record-run! wd (str "r" %) {} []) (range 8))]
    (run! deref (mapv #(future (export/export! wd [%] (str wd "/runs.db"))) recs))
    (is (= [[8]] (q (str wd "/runs.db") "SELECT count(*) FROM run")))))
