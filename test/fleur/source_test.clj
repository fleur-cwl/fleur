(ns fleur.source-test
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [fleur.history :as hist]
            [fleur.process :as process]
            [fleur.remote :as remote]
            [fleur.source :as source]))

(defn- temp-dir []
  (str (.toRealPath (java.nio.file.Files/createTempDirectory "fleur-source" (make-array java.nio.file.attribute.FileAttribute 0))
                    (make-array java.nio.file.LinkOption 0))))

(defn- put! [dir name text]
  (let [f (io/file dir name)] (io/make-parents f) (spit f text) (str f)))

(deftest find-source-test
  (let [d (temp-dir)
        wf (put! d "wf.cwl" "class: Workflow\nsteps:\n  one: {run: tools/a.cwl}\n  sub: {run: sub.cwl}\n  inline: {run: {class: ExpressionTool}}\n")
        sub (put! d "sub.cwl" "class: Workflow\nsteps:\n  - {id: two, run: tools/a.cwl}\n")
        a (put! d "tools/a.cwl" "class: CommandLineTool\n")]
    (testing "steps as a map and as a list, scatter indices ignored"
      (is (= {:workflow wf :step {:run "tools/a.cwl"} :run a} (source/find-source wf ["one"] d)))
      (is (= {:workflow sub :step {:id "two" :run "tools/a.cwl"} :run a}
             (source/find-source wf ["sub" 3 "two" 0] d))))
    (testing "an inline tool is given as is"
      (is (= {:class "ExpressionTool"} (:run (source/find-source wf ["inline"] d)))))
    (testing "a tool run on its own"
      (is (= {:run a} (source/find-source a [] d))))
    (testing "a reference is a URI: it may have escapes"
      (let [t (put! d "my tool.cwl" "class: CommandLineTool\n")
            w (put! d "esc.cwl" "class: Workflow\nsteps:\n  one: {run: my%20tool.cwl}\n")]
        (is (= t (:run (source/find-source w ["one"] d))))))
    (testing "an edited file is read again"
      (put! d "tools/b.cwl" "class: CommandLineTool\n")
      (put! d "wf.cwl" "class: Workflow\nsteps:\n  one: {run: tools/b.cwl}\n")
      (.setLastModified (io/file wf) (+ 5000 (System/currentTimeMillis)))
      (is (= "tools/b.cwl" (get-in (source/find-source wf ["one"] d) [:step :run]))))
    (testing "what cannot be found is nil"
      (is (nil? (source/find-source wf ["nope"] d)))
      (is (nil? (source/find-source wf ["one" "deeper"] d)))
      (is (nil? (source/find-source (str d "/gone.cwl") ["one"] d)))
      (is (nil? (source/find-source nil ["one"] d))))))

(deftest graph-and-remote-test
  (let [d (temp-dir)
        g (put! d "g.cwl" "$graph:\n- {id: main, class: Workflow, steps: {one: {run: '#tool'}}}\n- {id: tool, class: CommandLineTool, baseCommand: x}\n")]
    (testing "$graph documents"
      (is (= {:workflow g :step {:run "#tool"} :run (str g "#tool")} (source/find-source g ["one"] d)))
      (is (= {:workflow (str g "#main") :step {:run "#tool"} :run (str g "#tool")}
             (source/find-source (str g "#main") ["one"] d))))
    (testing "tools by URL come from the downloaded copy, with their relative references"
      (let [url "https://example.org/tools/wf.cwl"
            local (fn [u] (remote/cache-file (remote/cache-dir d) u))
            wf (put! d "r.cwl" (str "class: Workflow\nsteps:\n  far: {run: '" url "'}\n"))]
        (is (nil? (source/find-source wf ["far" "in"] d)) "not downloaded")
        (put! (.getParent (local url)) "wf.cwl" "class: Workflow\nsteps:\n  in: {run: t.cwl}\n")
        (put! (.getParent (local "https://example.org/tools/t.cwl")) "t.cwl" "class: CommandLineTool\n")
        (let [src (source/find-source wf ["far" "in"] d)]
          (is (= {:workflow url :step {:run "t.cwl"} :run "https://example.org/tools/t.cwl"} src))
          (is (= (str (local "https://example.org/tools/t.cwl")) (:run-file (meta src)))))))))

(deftest definition-test
  (let [make (fn [d]
               (put! d "flow/wf.cwl" (str "class: Workflow\nsteps:\n  one: {run: ../tools/a.cwl, in: {run: x}}\n"
                                          "  two: {run: 'https://example.org/b.cwl'}\n  three: {run: '#local'}\n"))
               (put! d "tools/a.cwl" (str "class: CommandLineTool\nrequirements: {$import: req.yml}\ninputs:\n"
                                          "  script: {type: File, default: {class: File, location: my%20script.py}}\n"
                                          "  lib: {type: Directory, default: {class: Directory, location: lib}}\n"
                                          "  x: {type: File, default: {class: File, location: $(inputs.y)}}\n"))
               (put! d "tools/req.yml" "class: InlineJavascriptRequirement\nexpressionLib: [{$include: lib.js}]\n")
               (put! d "tools/lib.js" "1")
               (put! d "tools/my script.py" "2")
               (put! d "tools/lib/deep/x.txt" "3")
               (put! d "tools/unused.cwl" "class: CommandLineTool\n")
               (str (io/file d "flow/wf.cwl")))
        d (temp-dir)
        wf (make d)
        version #(source/definition wf)
        v (version)]
    (testing "everything the workflow is made of counts"
      (is (= 6 (:files v)))
      (is (re-matches #"[0-9a-f]{64}" (:hash v))))
    (testing "the same workflow elsewhere is the same version"
      (is (= (:hash v) (:hash (source/definition (make (temp-dir)))))))
    (testing "a change to any of its files is another version, one to other files is not"
      (doseq [f ["flow/wf.cwl" "tools/a.cwl" "tools/req.yml" "tools/lib.js" "tools/my script.py" "tools/lib/deep/x.txt"]]
        (let [f (io/file d f) text (slurp f)]
          (spit f (str text "\n#\n"))
          (is (not= (:hash v) (:hash (version))) (str f))
          (spit f text)))
      (put! d "tools/unused.cwl" "changed")
      (is (= (:hash v) (:hash (version)))))
    (testing "the process that a fragment names is part of it"
      (is (not= (:hash v) (:hash (source/definition (str wf "#main"))))))
    (testing "YAML 1.2 that isn't YAML 1.1"
      (put! d "flow12.cwl" "class: Workflow\ninputs:\n  a: {type: File?, doc: x}\nsteps:\n  one: {run: tools/b.cwl}\n")
      (put! d "tools/b.cwl" "class: CommandLineTool\n")
      (is (= 2 (:files (source/definition (str d "/flow12.cwl")))))
      (is (= (str d "/tools/b.cwl") (:run (source/find-source (str d "/flow12.cwl") ["one"] d)))))
    (testing "no version rather than an incomplete one"
      (put! d "broken.cwl" "class: [")
      (is (nil? (source/definition (put! d "uses-broken.cwl" "class: Workflow\nsteps: {a: {run: broken.cwl}}\n")))))
    (testing "documents that can't be read, and circular references"
      (is (nil? (source/definition (str d "/none.cwl"))))
      (is (= 1 (:files (source/definition (put! d "loop.cwl" "class: Workflow\nsteps: {a: {run: loop.cwl}}\n"))))))
    (when (zero? (:exit (sh/sh "git" "--version")))
      (testing "in git: the commit, and whether anything of the workflow differs from it"
        (let [git! (fn [& args]
                     (let [r (apply sh/sh "git" "-C" d "-c" "user.name=t" "-c" "user.email=t@example.org" args)]
                       (is (zero? (:exit r)) (:err r))
                       (str/trim (:out r))))]
          (is (nil? (:commit v)))
          (git! "init" "-q")
          (git! "add" ".")
          (git! "commit" "-q" "-m" "x")
          (is (= {:commit (git! "rev-parse" "HEAD") :modified? false} (select-keys (version) [:commit :modified?])))
          (is (= (:hash v) (:hash (version))))
          (put! d "tools/unused.cwl" "changed again")
          (is (false? (:modified? (version))))
          (put! d "tools/lib.js" "changed")
          (is (true? (:modified? (version)))))))))

(deftest recorded-definition-test
  (let [d (temp-dir)
        doc (put! d "t.cwl" "cwlVersion: v1.2\nclass: ExpressionTool\nrequirements: {InlineJavascriptRequirement: {}}\ninputs: {}\noutputs: {x: int}\nexpression: '${return {x: 1};}'\n")]
    (process/run-file doc {} {:workdir d :document doc})
    (let [rec (last (hist/list-runs d))]
      (is (= hist/fleur-version (:fleur-version rec)))
      (is (= (source/definition doc) (:definition rec))))))
