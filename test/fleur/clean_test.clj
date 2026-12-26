(ns fleur.clean-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.clean :as clean]
            [fleur.history :as hist]
            [fleur.process :as process]
            [fleur.trace :as trace]
            [fleur.report :as report]
            [fleur.workdir :as wd])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- tool [script]
  {:class "CommandLineTool"
   :baseCommand ["sh" "-c" script "sh"]
   :inputs {:f {:type "File" :inputBinding {:position 1}}}
   :outputs {:o {:type "File" :outputBinding {:glob "o.txt"}}}})

(defn- pipeline
  "Two steps; `b` runs the shell script `b-script` on the output of `a`."
  [b-script]
  {:class "Workflow"
   :inputs {:f {:type "File"}}
   :outputs {:o {:type "File" :outputSource "b/o"}}
   :steps {:a {:in {:f {:source "f"}} :out [:o] :run (tool "cat \"$1\" > o.txt; echo a >> o.txt")}
           :b {:in {:f {:source "a/o"}} :out [:o] :run (tool b-script)}}})

(def ^:private copy "cat \"$1\" > o.txt; echo b >> o.txt")

(defn- file [path] {:class "File" :path (str path)})

(defn- run!!
  "Run and return [run record, output path or nil]."
  [w doc f & {:as opts}]
  (let [out (try (get-in (process/run doc {:f (file f)} (merge {:workdir (str w)} opts)) [:boundOutputs :o :path])
                 (catch Exception _ nil))]
    [(last (hist/list-runs w)) out]))

(defn- setup []
  (let [w (io/file (wd/create-temp-workdir)) f (io/file w "in.txt")]
    (spit f "x\n")
    [w f]))

(defn- key-of [path] (second (re-find #"/([0-9a-f]{2}/[0-9a-f]{30})/" (str path))))

(defn- of-run [p rec] (first (filter #(= (:run-id rec) (:run-id (:run %))) (:runs p))))

(deftest results-are-kept-test
  (let [[w f] (setup)
        [r1 out] (run!! w (pipeline copy) f)]
    (testing "intermediate files go, results in the work directory stay"
      (let [p (clean/plan w {:refs [(:name r1)]})]
        (is (= 1 (count (:delete p))))
        (is (not (contains? (:delete p) (key-of out))))
        (is (= {:tasks 2 :delete 1 :shared 0 :results 1} (select-keys (of-run p r1) [:tasks :delete :shared :results])))
        (is (pos? (:bytes p)))
        (is (str/includes? (clean/describe p) "keeps 1 with its results"))))
    (testing "unless asked for"
      (is (contains? (:delete (clean/plan w {:refs [(:name r1)] :results? true})) (key-of out))))
    (testing "without a choice nothing is chosen"
      (is (empty? (:delete (clean/plan w {})))))))

(deftest published-results-test
  (let [[w f] (setup)
        [r1 out] (run!! w (pipeline copy) f :outdir (str (io/file w "published")))
        p (clean/plan w {:refs [(:name r1)]})]
    (is (nil? (key-of out)) "published outside the task directories")
    (is (= 2 (count (:delete p))))
    (testing "a published result is a hard link, so deleting its copy here frees nothing"
      (let [before (:bytes p)]
        (io/delete-file out)
        (is (= (+ before 6) (:bytes (clean/plan w {:refs [(:name r1)]}))))))))

(deftest result-behind-a-link-test
  (testing "a result that is a link into another task's directory keeps that too"
    (let [[w f] (setup)
          [r1 _] (run!! w (pipeline "ln -s \"$1\" o.txt") f)]
      (is (= :succeeded (:status r1)))
      (is (empty? (:delete (clean/plan w {:refs [(:name r1)]})))))))

(deftest shared-tasks-test
  (let [[w f] (setup)
        [r1 _] (run!! w (pipeline copy) f)
        [r2 _] (run!! w (pipeline "cat \"$1\" \"$1\" > o.txt") f :resume true)]
    (is (= {:executed 1 :cached 1} (select-keys (:tasks r2) [:executed :cached])))
    (testing "a task reused by a run that stays is kept"
      (is (= {:tasks 2 :delete 1 :shared 1 :results 0}
             (select-keys (of-run (clean/plan w {:refs [(:name r1)] :results? true}) r1)
                          [:tasks :delete :shared :results]))))
    (testing "cleaning both leaves only results"
      (is (= 1 (count (:delete (clean/plan w {:keep-last 0}))))))
    (testing "the last run is kept"
      (let [p (clean/plan w {:keep-last 1 :results? true})]
        (is (= [true false] (map :chosen? (:runs p))))
        (is (= 1 (count (:delete p))))))))

(deftest input-from-another-run-test
  (testing "a run started on another's output, also through a link, keeps it"
    (let [[w f] (setup)
          [r1 out] (run!! w (pipeline copy) f)
          link (io/file w "link.txt")
          _ (Files/createSymbolicLink (.toPath link) (.toPath (io/file out)) (make-array FileAttribute 0))
          _ (run!! w (pipeline copy) link)
          p (clean/plan w {:refs [(:name r1)] :results? true})]
      (is (not (contains? (:delete p) (key-of out)))))))

(deftest unfinished-runs-test
  (let [[w f] (setup)
        [r1 _] (run!! w (pipeline copy) f)
        [r2 _] (run!! w (pipeline "exit 3") f)
        mark! (fn [r & kvs] (hist/write-edn! (io/file (hist/run-dir w (:run-id r)) "run.edn") (apply assoc r kvs)))
        chosen (fn [opts] (map :chosen? (:runs (clean/plan w opts))))]
    (testing "a failed run holds no results"
      (is (= :failed (:status r2)))
      (is (= 2 (count (:delete (clean/plan w {:refs [(:name r2)]}))))))
    (mark! r2 :status :running :end nil :resumed-from {:run-id (:run-id r1)})
    (testing "a run that may be going is never chosen by age or number, nor the one it resumes"
      (is (= [false false] (chosen {:keep-last 0})))
      (is (thrown-with-msg? Exception #"needed by a run" (chosen {:refs [(:name r1)]}))))
    (testing "but one that was killed can be named"
      (is (= [false true] (chosen {:refs [(:name r2)]})))
      (is (str/includes? (clean/describe (clean/plan w {:refs [(:name r2)]})) "MAY STILL BE RUNNING")))
    (is (thrown-with-msg? Exception #"no run \"nope\"" (chosen {:refs ["nope"]})))))

(deftest age-test
  (let [[w f] (setup)
        [r1 _] (run!! w (pipeline copy) f)
        at #(+ (:end r1) (* 1000 %))
        n #(count (filter :chosen? (:runs (clean/plan w %))))]
    (is (= 0 (n {:older-than 60 :now (at 59)})))
    (is (= 1 (n {:older-than 60 :now (at 61)})))
    (is (= 0 (n {:older-than 60 :keep-last 1 :now (at 61)})) "old, but the last run")))

(deftest moved-work-directory-test
  (let [[w f] (setup)
        [r1 _] (run!! w (pipeline copy) f)
        w2 (io/file (str w "-moved"))
        before (:delete (clean/plan w {:refs [(:name r1)]}))]
    (is (.renameTo w w2))
    (is (= before (:delete (clean/plan w2 {:refs [(:name r1)]}))))))

;;; ---------------------------------------------------------------------------
;;; Deleting
;;; ---------------------------------------------------------------------------

(defn- clean!! [w opts] (clean/clean! w (clean/plan w opts) opts))

(defn- exists? [w k] (.exists (io/file w k)))

(deftest clean-test
  (let [[w f] (setup)
        [r1 out] (run!! w (pipeline copy) f)
        opts {:refs [(:name r1)]}
        [gone] (seq (:delete (clean/plan w opts)))]
    (is (= {:deleted 1 :kept 0 :failed []} (clean!! w opts)))
    (is (not (exists? w gone)))
    (is (= "x\na\nb\n" (slurp out)) "the result is still there")
    (is (= "x\n" (slurp f)) "and the input")
    (testing "the run can still be looked at"
      (let [rec (hist/find-run w (:name r1))]
        (is (= [:succeeded true] [(:status rec) (some? (:cleaned rec))]))
        (is (= 3 (count (str/split-lines (trace/run-tsv w rec {})))))
        (is (.exists (io/file (report/write! w rec (str (io/file w "r.html"))))))))
    (testing "cleaning again finds nothing"
      (is (= {:deleted 0 :kept 0 :failed []} (clean!! w opts))))
    (testing "a resumed run does the deleted task again, and reuses the one left"
      (let [[r2 out2] (run!! w (pipeline copy) f :resume true)]
        (is (= :succeeded (:status r2)))
        (is (= "x\na\nb\n" (slurp out2)))))
    (testing "its results can be deleted later"
      (run!! w (pipeline copy) f)
      (clean!! w {:keep-last 1 :results? true})
      (is (not (.exists (io/file out)))))))

(deftest shared-tasks-survive-test
  (let [[w f] (setup)
        [r1 _] (run!! w (pipeline copy) f)
        [r2 out2] (run!! w (pipeline "cat \"$1\" \"$1\" > o.txt") f :resume true)]
    (clean!! w {:refs [(:name r1)] :results? true})
    (testing "the run that stays can be resumed in full"
      (let [[r3 out3] (run!! w (pipeline "cat \"$1\" \"$1\" > o.txt") f :resume (:name r2))]
        (is (= {:executed 0 :cached 2} (select-keys (:tasks r3) [:executed :cached])))
        (is (= out2 out3))))))

(deftest awkward-files-test
  (let [[w f] (setup)
        outside (doto (io/file w "outside") .mkdirs)
        _ (spit (io/file outside "precious") "keep me")
        [r1 _] (run!! w (pipeline (str "ln -s " outside " link; mkdir ro; touch ro/x; chmod 555 ro; " copy)) f)
        opts {:refs [(:name r1)] :results? true}]
    (is (= {:deleted 2 :kept 0 :failed []} (clean!! w opts)) "read-only directories too")
    (is (= "keep me" (slurp (io/file outside "precious"))) "links are not followed")))

(deftest started-meanwhile-test
  (testing "a run that reused a task after the plan was made keeps it"
    (let [[w f] (setup)
          [r1 _] (run!! w (pipeline copy) f)
          opts {:refs [(:name r1)] :results? true}
          p (clean/plan w opts)
          _ (run!! w (pipeline "exit 3") f :resume true)]
      (is (= {:deleted 1 :kept 1 :failed []} (clean/clean! w p opts)))))
  (testing "a run still going that resumed from it stops the cleaning"
    (let [[w f] (setup)
          [r1 _] (run!! w (pipeline copy) f)
          opts {:refs [(:name r1)] :results? true}
          p (clean/plan w opts)]
      (hist/start-run! w {:run-id "0b" :resumed-from {:run-id (:run-id r1)}})
      (is (thrown-with-msg? Exception #"needed by a run" (clean/clean! w p opts)))
      (is (every? #(exists? w %) (:delete p))))))
