(ns fleur.export-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.api :as api]
            [fleur.export :as export]
            [fleur.history :as hist]
            [fleur.results :as results]
            [fleur.staging :as stg])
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
    (is (= {:file db :rows {} :problems []} (export/export! wd [a] db)))
    (testing "the run"
      (is (= [["succeeded" "read-qc.cwl" nil 1]]
             (q db "SELECT status, replace(document, rtrim(document, replace(document, '/', '')), ''),
                           resumed_from, started_at < ended_at FROM run")))
      (is (= [["sampleA"]] (q db "SELECT json_extract(inputs, '$.samples[0].id') FROM run"))))
    (testing "the versions that made it"
      (is (= [[hist/fleur-version 64 1]]
             (q db "SELECT fleur_version, length(workflow_hash), workflow_modified IS NOT NULL OR workflow_commit IS NULL FROM run"))))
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

(deftest cleaned-tasks-test
  (testing "exporting a run again after its tasks were cleaned loses nothing"
    (let [wd (temp-dir)
          db (str wd "/r.db")
          dir (str wd "/ab/1")
          rec (record-run! wd "r" {}
                           [[11 "task-start" {:workdir dir :step "x" :path ["x"] :attempt 1
                                              :inputs [{:param "f" :class "File" :path "/var/lib/cwl/inputs/0/a.txt"}]}]
                            [12 "task-outputs" {:workdir dir :outputs [{:param "o" :class "File" :path "/data/o.txt" :size 3}]}]
                            [12 "task-done" {:workdir dir :exit 0 :success? true}]
                            [13 "run-summary" {:status "succeeded"}]])
          rows #(vector (q db "SELECT * FROM run") (q db "SELECT * FROM task") (q db "SELECT * FROM task_file ORDER BY direction"))]
      (io/make-parents (io/file dir "x"))
      (hist/write-edn! (io/file dir ".task.edn")
                       {:argv ["cat" "a"] :resources {:cores 2 :ram 512} :inputs {:f {:class "File" :path "/data/a.txt" :size 5}}
                        :container {:image "busybox" :path-map {"/data/a.txt" "/var/lib/cwl/inputs/0/a.txt"}}})
      (export/export! wd [rec] db)
      (let [before (rows)]
        (is (= [["[\"cat\",\"a\"]" "busybox" 2.0 512.0]] (q db "SELECT command, image, cores, ram_mib FROM task")))
        (is (= [["/data/a.txt" 5] ["/data/o.txt" 3]] (q db "SELECT path, size FROM task_file ORDER BY direction")))
        (io/delete-file (io/file dir ".task.edn"))
        (export/export! wd [rec] db)
        (is (= before (rows)))))))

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

;;; ---------------------------------------------------------------------------
;;; Results
;;; ---------------------------------------------------------------------------

(defn- put! [dir name text]
  (let [f (io/file dir name)] (io/make-parents f) (spit f text) (str f)))

(defn- finished-run!
  "A run of `document` with `outputs` {output [file ...]}, as they are now."
  [wd id document outputs]
  (record-run! wd id {:status :succeeded :document document}
               [[11 "run-outputs" {:outputs (update-vals outputs
                                                         (fn [files]
                                                           (mapv (fn [f] {:class "File" :path f :basename (.getName (io/file f))
                                                                          :checksum (stg/sha1-checksum f)})
                                                                 files)))}]
                [12 "run-summary" {:status "succeeded"}]]))

(def ^:private mapping
  "tables:
  typing:
    output: summary
    key: [sample]
    missing: [NA, '-']
    columns:
      sample: text
      st: {type: text, from: sequence_type}
      bases: {type: integer, from: length}
      gc: real
")

(defn- problem [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))

(deftest mapping-test
  (let [d (temp-dir)
        read* #(results/read-mapping (put! d "m.yml" %))
        problem* #(problem (fn [] (read* %)))]
    (is (= [{:name "typing" :output "summary" :key ["sample"] :missing #{"NA" "-"}
             :columns [{:name "sample" :type "text" :from "sample"} {:name "st" :type "text" :from "sequence_type"}
                       {:name "bases" :type "integer" :from "length"} {:name "gc" :type "real" :from "gc"}]}]
           (:tables (read* mapping))))
    (is (= "/a/b.c.export.yml" (str (results/mapping-file "/a/b.c.cwl#main"))))
    (testing "mistakes are named"
      (doseq [[text expected]
              {"" "needs tables"
               "tables: [" "m.yml"
               "tables: {a: 1}" "a needs an output and columns"
               "tables: {a: {output: x}}" "a needs columns"
               "tables: {a: {columns: {b: text}}}" "a needs an output"
               "tables: {a: {outputs: x, columns: {b: text}}}" "\"outputs\" (did you mean output?)"
               "tables: {a: {output: x, columns: {b: string}}}" "a.b needs a type: text, integer or real, not \"string\""
               "tables: {a: {output: x, columns: {b: {typ: text}}}}" "(did you mean type?)"
               "tables: {a: {output: x, key: sampel, columns: {sample: text}}}" "\"sampel\" is not one of its columns (did you mean sample?)"
               "tables: {a: {output: x, columns: {b: text, B: text}}}" "two columns called b"
               "tables: {a: {output: x, columns: {run_id: text}}}" "a.run_id: Fleur has a column"
               "tables: {SQLite_a: {output: x, columns: {b: text}}}" "\"SQLite_a\" needs another name"
               "tables: {'a; b': {output: x, columns: {'c\"d': text}}}" "table \"a; b\" needs a name of letters"}]
        (is (str/includes? (str (problem* text)) expected) text)))))

(deftest results-test
  (let [wd (temp-dir)
        db (str wd "/r.db")
        doc (put! wd "w/typing.cwl" "class: Workflow\n")
        _ (put! wd "w/typing.export.yml" mapping)
        table (fn [name & rows] (put! wd name (apply str "sample\tsequence_type\tlength\tgc\textra\n" (map #(str % "\n") rows))))
        a (finished-run! wd "a" doc {:summary [(table "a/s.tsv" "k1\t11\t5683051\t57.02\tz" "k\"2\"\tNA\t\t-\tz")]})
        b (finished-run! wd "b" doc {:summary [(table "b/s.tsv" "k3\t258\t10\t1e1\t")
                                               (put! wd "b/t.csv" "gc,length,sequence_type,sample\n2,3,4,\"x,y\"\n")]})
        rows #(q db "SELECT run_id, file_position, row_no, sample, st, bases, gc FROM typing ORDER BY run_id, file_position, row_no")
        all [["a" 1 1 "k1" "11" 5683051 57.02] ["a" 1 2 "k\"2\"" nil nil nil]
             ["b" 1 1 "k3" "258" 10 10.0] ["b" 2 1 "x,y" "4" 3 2.0]]
        export! (fn [recs & opts] (dissoc (apply export/export! wd recs db opts) :file))]
    (testing "the mapping beside the workflow is used; types, renamed columns, missing values, several files"
      (is (= {:rows {"typing" 4} :problems []} (export! [a b])))
      (is (= all (rows)))
      (is (= [["a" "typing" "summary" 2] ["b" "typing" "summary" 2]]
             (q db "SELECT * FROM result_load ORDER BY run_id"))))
    (testing "exporting again duplicates nothing"
      (export! [a b])
      (is (= all (rows))))
    (testing "results stay when their files are gone or have changed; the run is still exported"
      (io/delete-file (str wd "/a/s.tsv"))
      (table "b/s.tsv" "k3\t999\t10\t1\t")
      (let [{:keys [problems]} (export! [a b])]
        (is (= ["run_a" "run_b"] (map first problems)))
        (is (str/includes? (second (first problems)) "no longer there"))
        (is (str/includes? (second (second problems)) "changed since the run")))
      (is (= all (rows)))
      (is (= [[2]] (q db "SELECT count(*) FROM run"))))
    (testing "another version of the workflow may have more columns"
      (put! wd "w/typing.export.yml" (str mapping "      extra: text\n"))
      (let [c (finished-run! wd "c" doc {:summary [(table "c/s.tsv" "k4\t1\t1\t1\tnew")]})]
        (is (= {:rows {"typing" 1} :problems []} (export! [c])))
        (is (= [["a" nil] ["a" nil] ["b" nil] ["b" nil] ["c" "new"]] (q db "SELECT run_id, extra FROM typing ORDER BY run_id")))
        (testing "but not a column of another type"
          (put! wd "w/typing.export.yml" (str/replace mapping "bases: {type: integer" "bases: {type: text"))
          (is (str/includes? (second (first (:problems (export! [c])))) "typing.bases is integer in the database, not text"))
          (is (= [[5]] (q db "SELECT count(*) FROM typing"))))))
    (testing "a table can't take the name of one of ours"
      (put! wd "w/typing.export.yml" (str/replace mapping "typing:" "Task:"))
      (is (str/includes? (second (first (:problems (export! [(finished-run! wd "d" doc {:summary [(table "d/s.tsv")]})]))))
                         "something else called Task")))
    (testing "another mapping can be given"
      (let [m (put! wd "other.yml" "tables: {only_ids: {output: summary, columns: {id: {type: text, from: sample}}}}")
            e (finished-run! wd "e" doc {:summary [(table "e/s.tsv" "z\t1\t1\t1\t")]})]
        (is (= {:rows {"only_ids" 1} :problems []} (export! [e] :mapping m)))
        (testing "and what an earlier one gave is replaced"
          (put! wd "w/typing.export.yml" mapping)
          (export! [e])
          (is (= [[0]] (q db "SELECT count(*) FROM only_ids")))
          (is (= [["typing" 1]] (q db "SELECT table_name, rows FROM result_load WHERE run_id = 'e'"))))))
    (testing "a file that was overwritten is read from the task that made it"
      (let [dir (str wd "/ab/1")
            kept (table "ab/1/out/s.tsv" "q\t7\t1\t1\t")
            sum (stg/sha1-checksum kept)
            published (table "out/s.tsv" "other\t0\t0\t0\t")
            rec (record-run! wd "f" {:document doc :status :succeeded}
                             [[11 "task-start" {:workdir dir :step "x" :path ["x"] :attempt 1}]
                              [12 "task-outputs" {:workdir dir :outputs [{:param "o" :class "File" :path kept :checksum sum}]}]
                              [13 "run-outputs" {:outputs {:summary {:class "File" :path published :checksum sum}}}]
                              [14 "run-summary" {:status "succeeded"}]])]
        (is (= {:rows {"typing" 1} :problems []} (export! [rec])))
        (is (= [["q" "7"]] (q db "SELECT sample, st FROM typing WHERE run_id = 'f'")))))
    (testing "a run without outputs, or a workflow without a mapping, has no results: no problem"
      (is (= {:rows {} :problems []}
             (export! [(record-run! wd "g" {:document doc :status :failed} [[11 "run-summary" {:status "failed"}]])
                       (finished-run! wd "h" (put! wd "w/plain.cwl" "") {:summary [(table "h/s.tsv")]})]))))
    (testing "a table without rows is recorded as such"
      (is (= {:rows {"typing" 0} :problems []} (export! [(finished-run! wd "i" doc {:summary [(table "i/s.tsv")]})])))
      (is (= [[0]] (q db "SELECT rows FROM result_load WHERE run_id = 'i'"))))))

(deftest unusable-results-test
  (let [wd (temp-dir)
        doc (put! wd "w.cwl" "")
        _ (put! wd "w.export.yml" mapping)
        problem-with (fn [text & [output]]
                       (let [rec (finished-run! wd "x" doc {(or output :summary) [(put! wd "s.tsv" text)]})]
                         (second (first (:problems (export/export! wd [rec] (str wd "/r.db")))))))
        header "sample\tsequence_type\tlength\tgc\n"]
    (doseq [[text expected]
            {(str header "a\t1\t5.5\t1\n") "line 2, length: \"5.5\" is not an integer"
             (str header "a\t1\t1\tn/a\n") "line 2, gc: \"n/a\" is not a number"
             (str header "a\t1\t1\tNaN\n") "\"NaN\" is not a number"
             (str header "a\t1\t1\t5d\n") "\"5d\" is not a number"
             (str header "a\t1\t1\n") "line 2 has 3 cells, the header 4"
             (str header "a\t1\t1\t1\nb\t1\t1\t1\na\t1\t1\t1\n") "s.tsv line 4: a is on"
             (str header "NA\t1\t1\t1\n") "the key of typing (sample) is empty"
             "sample\tsequence_typ\tlength\tgc\n" "no column \"sequence_type\" (did you mean sequence_typ?)"
             "sample\tgc\tsequence_type\tlength\tgc\n" "2 columns \"gc\""
             "" "no column \"sample\""}]
      (is (str/includes? (str (problem-with text)) expected) text))
    (is (str/includes? (problem-with header :sumary) "the workflow has no output \"summary\" (did you mean sumary?)"))
    (is (= [[1]] (q (str wd "/r.db") "SELECT count(*) FROM run")) "the run itself is exported")))
