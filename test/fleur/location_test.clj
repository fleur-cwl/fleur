(ns fleur.location-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.location :as loc]
            [fleur.process :as process])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest schemes
  (is (= ["s3" "https" "file" "file" "file"]
         (map loc/scheme ["s3://b/k" "HTTPS://x.org/a" "file:///a" "file:/a" "File:///a"])))
  (doseq [path ["/a/b" "a.txt" "A:B" "_:123" "dir/x://y" "" nil]]
    (is (nil? (loc/scheme path)) (pr-str path))
    (is (loc/local? path)))
  (is (loc/local? "file:///a"))
  (is (not (loc/local? "s3://b/k"))))

(deftest paths-and-locations
  (testing "a location is a URI; a path is taken as it is"
    (is (= "/a b/c#d" (loc/location->path "file:///a%20b/c%23d")))
    (is (= "/a b" (loc/location->path "file:///a b")) "not quite a URI")
    (is (= "/a+b" (loc/location->path "file:/a+b")))
    (is (= "a b" (loc/location->path "a%20b")))
    (is (= "a%20b" (loc/as-path "a%20b")))
    (is (= "/a b" (loc/as-path "file:///a%20b"))))
  (testing "there and back"
    (doseq [p ["/a b/c#d" "/100%41/x" "/é/?" "/a+b"]]
      (is (= p (loc/location->path (loc/path->location p))))))
  (testing "File objects"
    (is (= "/a%20b" (loc/object-path {:class "File" :path "/a%20b" :location "file:///other"})))
    (is (= "/a b" (loc/object-path {:class "File" :location "file:///a%20b"})))
    (is (nil? (loc/object-path {:class "File" :contents "x"})))
    (is (nil? (loc/object-path {:class "File" :location "s3://b/k"}))))
  (testing "a step's run keeps its fragment"
    (is (= "/my dir/t.cwl#main" (loc/run-ref->path "file:///my%20dir/t.cwl#main")))
    (is (= "t.cwl" (loc/run-ref->path "t.cwl")))))

(deftest only-local-files
  (let [e (try (loc/location->path "s3://b/k") (catch Exception e e))]
    (is (= {:fleur/error :location :location "s3://b/k" :scheme "s3"} (ex-data e)))
    (is (str/includes? (ex-message e) "s3://b/k")))
  (is (= [["samples[1].r1" "s3://b/2"] ["ref.secondaryFiles[0]" "gs://b/i"]]
         (loc/unreadable {:samples [{:r1 {:class "File" :path "/a"}}
                                    {:r1 {:class "File" :location "s3://b/2"}}]
                          :ref {:class "File" :path "/r"
                                :secondaryFiles [{:class "File" :location "gs://b/i"}]}
                          :n 3 :url "s3://just/a/string"})))
  (is (nil? (loc/check-readable! {:x {:class "File" :location "a.txt"}}))))

(defn- temp-dir []
  (str (.toRealPath (Files/createTempDirectory "fleur-loc" (make-array FileAttribute 0))
                    (make-array java.nio.file.LinkOption 0))))

(defn- put! [& path+text]
  (let [f (apply io/file (butlast path+text))]
    (io/make-parents f)
    (spit f (last path+text))
    (str f)))

(def ^:private cat-tool
  "cwlVersion: v1.2\nclass: CommandLineTool\nbaseCommand: cat\ninputs: {x: {type: File, inputBinding: {position: 1}}}\noutputs: {out: {type: stdout}}\nstdout: 'o ut%20.txt'\n")

(deftest awkward-directories
  (testing "a workflow of several files, in a directory whose name needs escaping"
    (let [d (str (temp-dir) "/my dir 100%41")
          _ (put! d "tools" "cat.cwl" cat-tool)
          wf (put! d "wf.cwl" "cwlVersion: v1.2\nclass: Workflow\ninputs: {x: File}\noutputs: {out: {type: File, outputSource: one/out}}\nsteps: {one: {run: tools/cat.cwl, in: {x: x}, out: [out]}}\n")
          _ (put! d "in put#1.txt" "hi\n")
          run #(:out (:boundOutputs (process/run-file wf {:x {:class "File" :location "in%20put%231.txt"}}
                                                      {:job-basedir d :workdir (str d "/work") :outdir (str d "/res ults") :resume %})))
          out (run nil)]
      (is (= "hi\n" (slurp (:path out))))
      (is (= (str d "/res ults/o ut%20.txt") (:path out)))
      (is (= (:path out) (loc/location->path (:location out))) "the location is a proper URI")
      (is (= (:path out) (:path (run true))) "also when resumed")
      (testing "the recorded inputs name the same file from anywhere"
        (let [f (first (filter #(= "inputs.json" (.getName ^java.io.File %))
                               (file-seq (io/file d "work" ".fleur" "runs"))))]
          (is (= (str d "/in put#1.txt")
                 (loc/location->path (get-in (json/read-str (slurp f)) ["x" "location"])))))))))

(deftest remote-inputs
  (let [d (temp-dir)
        tool (put! d "cat.cwl" cat-tool)
        e (try (process/run-file tool {:x {:class "File" :location "s3://bucket/reads.fq"}} {:workdir (str d "/work")})
               (catch Exception e e))]
    (is (= :location (:fleur/error (ex-data e))))
    (is (str/includes? (ex-message e) "input x: s3://bucket/reads.fq"))
    (is (not (.exists (io/file d "work"))) "nothing was started")))
