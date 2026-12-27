(ns fleur.store-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.cache :as cache]
            [fleur.command-line-tool :as clt]
            [fleur.engine :as engine]
            [fleur.location :as loc]
            [fleur.memory-store :as mem]
            [fleur.process :as process]
            [fleur.staging :as stg]
            [fleur.store :as store]
            [fleur.task :as task])
  (:import [java.nio.file Files LinkOption]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir []
  (str (.toRealPath (Files/createTempDirectory "fleur-store" (make-array FileAttribute 0))
                    (make-array LinkOption 0))))

(defn- put! [dir name text]
  (let [f (io/file dir name)] (io/make-parents f) (spit f text) (str f)))

(defn- link! [at target]
  (Files/createSymbolicLink (.toPath (io/file at)) (.toPath (io/file target)) (make-array FileAttribute 0))
  (str at))

(defn- file [path] {:class "File" :path path :location (loc/path->location path) :basename (store/basename path)})

(defn- tree
  "{relative-path text} of the files under `ref`."
  [ref]
  (into (sorted-map)
        (letfn [(walk [prefix ref]
                  (mapcat #(let [c (store/child ref %)]
                             (if (store/dir? c) (walk (str prefix % "/") c) [[(str prefix %) (store/read-text c)]]))
                          (store/children ref)))]
          (walk "" ref))))

(deftest both-stores-behave-alike
  (mem/with-store {}
    (fn [_]
      (doseq [root [(str (temp-dir) "/root") "mem://bucket/root"]]
        (testing root
          (let [src (temp-dir)]
            (put! src "a.txt" "A")
            (put! src "sub/b c.txt" "BB")
            (store/copy! src root)
            (is (= {"a.txt" "A" "sub/b c.txt" "BB"} (tree root)))
            (is (= ["a.txt" "sub"] (store/children root)))
            (is (= {:kind :file :size 2} (select-keys (store/stat (store/child root "sub/b c.txt")) [:kind :size])))
            (is (= {:kind :dir} (store/stat (store/child root "sub"))))
            (is (nil? (store/stat (store/child root "nope"))))
            (is (= "sub" (store/basename (store/child root "sub"))))
            (is (= root (store/parent (store/child root "sub"))))
            (testing "a copy replaces what was there"
              (store/copy! (put! src "new" "N") (store/child root "sub"))
              (is (= {"a.txt" "A" "sub" "N"} (tree root))))
            (testing "and back"
              (let [back (str (temp-dir) "/back")]
                (store/copy! root back)
                (is (= (tree root) (tree back)))))
            (testing "to another place in the same store"
              (store/copy! root (str root "2"))
              (is (= (tree root) (tree (str root "2")))))))))))

(deftest refs-without-a-store
  (is (store/supported? "/a"))
  (is (not (store/supported? "s3://b/k")))
  (is (thrown-with-msg? Exception #"cannot use s3://b/k: Fleur only reads and writes local files"
                        (store/stat "s3://b/k"))))

(deftest copy-keeps-its-source
  (let [d (temp-dir)
        x (put! d "data/x.txt" "precious")]
    (testing "onto itself, also by way of a link"
      (link! (io/file d "alias") (io/file d "data"))
      (store/copy! x x)
      (store/copy! x (str d "/alias/x.txt"))
      (is (= "precious" (slurp x))))
    (testing "through a link to the destination"
      (store/copy! (link! (io/file d "l.txt") x) x)
      (is (= "precious" (slurp x))))
    (testing "one inside the other is an error that changes nothing"
      (put! d "data/data/y.txt" "also")
      (let [before (tree (str d "/data"))]
        (is (thrown-with-msg? Exception #"inside the other" (store/copy! (str d "/data/data") (str d "/data"))))
        (is (thrown-with-msg? Exception #"inside the other" (store/copy! (str d "/data") (str d "/data/data/copy"))))
        (is (= before (tree (str d "/data"))))))
    (testing "a link at the destination is replaced, not followed"
      (let [other (put! d "other.txt" "other")
            at (link! (io/file d "at.txt") other)]
        (store/copy! x at)
        (is (= "precious" (slurp at)))
        (is (= "other" (slurp other)))))))

(deftest publishing-over-inputs
  (testing "an input passed through, already in the outdir, is kept"
    (let [d (temp-dir) x (put! d "x.txt" "precious")
          out (engine/publish-outputs {:o (file x)} d "/nowhere")]
      (is (= x (get-in out [:o :path])))
      (is (= "precious" (slurp x)))))
  (testing "also when another output of the same name comes first"
    (let [d (temp-dir) w (temp-dir)
          x (put! d "x.txt" "precious")
          made (put! w "x.txt" "made")
          out (engine/publish-outputs (array-map :a (file made) :b [(file x)]) d w)]
      (is (= "precious" (slurp x) (slurp (get-in out [:b 0 :path]))))
      (is (= (str d "/2/x.txt") (get-in out [:a :path])))
      (is (= "made" (slurp (get-in out [:a :path]))))))
  (testing "end to end"
    (let [d (temp-dir) x (put! d "x.txt" "precious")
          tool {:class "ExpressionTool" :requirements {:InlineJavascriptRequirement {}}
                :inputs {:x {:type "File"}} :outputs {:o {:type "File"}}
                :expression "${ return {o: inputs.x}; }"}]
      (process/run tool {:x {:class "File" :path x}} {:outdir d :workdir (str (temp-dir) "/work")})
      (is (= "precious" (slurp x))))))

(deftest unusable-directories
  (doseq [k [:outdir :workdir]]
    (let [d (temp-dir) ran (io/file d "ran")
          tool {:class "CommandLineTool" :baseCommand ["touch" (str ran)] :inputs {} :outputs {}}
          e (try (process/run tool {} (merge {:workdir (str d "/work")} {k "s3://bucket/x"})) (catch Exception e e))]
      (is (= :location (:fleur/error (ex-data e))) k)
      (is (str/includes? (str (ex-message e)) (str "--" (name k) " s3://bucket/x")))
      (is (not (.exists ran)) "nothing ran"))))

;;; ---------------------------------------------------------------------------
;;; What goes through the store, with files that aren't local
;;; ---------------------------------------------------------------------------

(def ^:private out "mem://bucket/work/ab/cd/out")

(def ^:private made
  {(str out "/a.bam") "bam" (str out "/a.bam.bai") "index" (str out "/b.bam") "bam2" (str out "/b.bam.bai") "index2"
   (str out "/.hidden.bam") "no" (str out "/n.txt") "42\n" (str out "/dir/deep/x.txt") "x"})

(def ^:private tool
  {:requirements {:InlineJavascriptRequirement {}}
   :outputs {:bams {:type {:type "array" :items "File"} :secondaryFiles [{:pattern ".bai" :required true}]
                    :outputBinding {:glob "*.bam"}}
             :n {:type "int" :outputBinding {:glob "n.txt" :loadContents true :outputEval "$(parseInt(self[0].contents))"}}
             :dir {:type "Directory" :outputBinding {:glob "dir" :loadListing "deep_listing"}}
             :deep {:type "File" :outputBinding {:glob "dir/*/x.txt"}}
             :none {:type ["null" "File"] :outputBinding {:glob "*.vcf"}}}})

(deftest outputs-in-another-store
  (mem/with-store made
    (fn [s]
      (let [o (:boundOutputs (clt/bind-outputs tool {:runtime {:outdir out} :inputs {}}))]
        (testing "are found and described without a path, or a download for a checksum"
          (is (= [{:class "File" :basename "a.bam" :nameroot "a" :nameext ".bam" :size 3 :location (str out "/a.bam")
                   :secondaryFiles [{:class "File" :basename "a.bam.bai" :nameroot "a.bam" :nameext ".bai" :size 5
                                     :location (str out "/a.bam.bai")}]}]
                 (take 1 (:bams o))))
          (is (= ["a.bam" "b.bam"] (map :basename (:bams o))))
          (is (= 42 (:n o)))
          (is (= [(str out "/dir/deep/x.txt")] (map :location (get-in o [:dir :listing 0 :listing]))))
          (is (= (str out "/dir/deep/x.txt") (get-in o [:deep :location])))
          (is (nil? (:none o)))
          (is (= [[:open (str out "/n.txt")]] (filter #(= :open (first %)) @(:calls s)))))
        (testing "cwl.output.json"
          (swap! (:files s) assoc (str out "/cwl.output.json")
                 (.getBytes "{\"f\": {\"class\": \"File\", \"path\": \"n.txt\"}, \"g\": {\"class\": \"File\", \"path\": \"/c/dir/deep/x.txt\"}}"))
          (let [j (:boundOutputs (clt/bind-outputs tool {:runtime {:outdir out} :container-outdir "/c"}))]
            (is (= [(str out "/n.txt") 3] ((juxt :location :size) (:f j))))
            (is (= (str out "/dir/deep/x.txt") (get-in j [:g :location])))))
        (testing "in a manifest"
          (is (= {:param "deep" :class "File" :path (str out "/dir/deep/x.txt") :size 1}
                 (first (task/file-manifest {:deep (:deep o)})))))
        (testing "published to a local directory"
          (let [d (temp-dir)
                p (stg/finalize-output (engine/publish-outputs o d "/nowhere"))]
            (is (= {"a.bam" "bam" "a.bam.bai" "index" "b.bam" "bam2" "b.bam.bai" "index2"
                    "dir/deep/x.txt" "x" "x.txt" "x"}
                   (tree d)))
            (is (= (str d "/a.bam") (get-in p [:bams 0 :path])))
            (is (str/starts-with? (get-in p [:bams 0 :checksum]) "sha1$"))
            (is (= [(str d "/dir/deep/x.txt")] (map :path (get-in p [:dir :listing 0 :listing]))))))))))

(deftest publishing-to-another-store
  (mem/with-store {}
    (fn [s]
      (let [w (temp-dir)
            x (assoc (file (put! w "x.txt" "X")) :secondaryFiles [(file (put! w "x.txt.idx" "I"))])
            p (stg/finalize-output (engine/publish-outputs {:x x :again [(file (put! w "2/x.txt" "other"))]}
                                                           "mem://bucket/results/" w))]
        (is (= "X" (mem/text s "mem://bucket/results/x.txt")))
        (is (= "I" (mem/text s "mem://bucket/results/x.txt.idx")))
        (is (= "other" (mem/text s "mem://bucket/results/2/x.txt")))
        (is (= {:class "File" :basename "x.txt" :location "mem://bucket/results/x.txt" :size 1}
               (dissoc (:x p) :secondaryFiles)))))))

(deftest resuming-with-another-store
  (mem/with-store made
    (fn [s]
      (let [w (temp-dir)
            dir (str w "/ab/cd")
            t {:cache-key (apply str (repeat 64 "a")) :dir dir :label "t" :success-codes [0]}
            o (:boundOutputs (clt/bind-outputs tool {:runtime {:outdir out} :inputs {}}))]
        (put! dir ".exitcode" "0\n")
        (is (some? (cache/record! w "run1" t o 0)))
        (is (= o (:outputs (cache/lookup w "run1" (:cache-key t)))))
        (testing "a changed output is noticed, though its size is the same"
          (swap! (:files s) assoc (str out "/a.bam.bai") (.getBytes "INDEX"))
          (is (nil? (cache/lookup w "run1" (:cache-key t)))))
        (testing "as is a missing one"
          (swap! (:files s) dissoc (str out "/a.bam.bai"))
          (is (nil? (cache/lookup w "run1" (:cache-key t)))))
        (testing "and a store that is no longer there"
          (store/register! "mem" nil)
          (is (nil? (cache/lookup w "run1" (:cache-key t)))))))))
