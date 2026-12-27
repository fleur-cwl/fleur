(ns fleur.store
  "Where task data is kept: a small protocol for the files and directories that
   tasks read and write, so that they can live somewhere other than a file
   system that Fleur can see (S3, say) later. For now there is one store, the
   local file system.

   A **ref** names a file or directory in a store: a path for a local one, a
   URI (`s3://bucket/key`) otherwise. The functions here pick the store by the
   ref's scheme (see `register!`).

   What goes through here: finding and describing a task's outputs
   (`fleur.command-line-tool/bind-outputs`), checking recorded outputs for
   `--resume` (`fleur.cache`), and publishing into `--outdir`
   (`fleur.engine/publish-outputs`). What does not: the scripts and logs in a
   task's directory, the run history, config and CWL documents, which are
   Fleur's own and local; and inputs, which tools open by path."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.location :as loc])
  (:import [java.io File InputStream]
           [java.nio.file CopyOption Files LinkOption Path]
           [java.nio.file.attribute BasicFileAttributes FileAttribute]))

(defprotocol Store
  (-stat [store ref]
    "What is at `ref`: nil if nothing is, else a map of `:kind` (`:file`, `:dir`
     or `:other`) and for a file its `:size` and whatever changes when its
     contents do (`:mtime`, an `:etag`). A store that knows a file's CWL
     checksum without reading it adds `:checksum`.")
  (-children [store ref]
    "The names (not refs) of what is directly in the directory `ref`, in any
     order.")
  (-open [store ref] "An InputStream of the file `ref`.")
  (-fetch! [store ref path] "Copy the file `ref` to the local `path` (nothing is there).")
  (-put! [store path ref] "Copy the local file `path` to `ref` (nothing is there).")
  (-make-dir! [store ref]
    "Create the directory `ref` and its parents. Nothing to do in a store
     without real directories.")
  (-delete! [store ref]
    "Delete the file or directory tree `ref`, if it exists. Links are deleted,
     never followed."))

;;; ---------------------------------------------------------------------------
;;; The local file system
;;; ---------------------------------------------------------------------------

(def ^:private no-options (make-array CopyOption 0))
(def ^:private no-links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- ->path ^Path [p] (.toPath (io/file p)))

(defn- symlink? [p] (Files/isSymbolicLink (->path p)))

(defn- delete-tree! [^File f]
  (when (and (.isDirectory f) (not (symlink? f)))
    (run! delete-tree! (.listFiles f)))
  (.delete f))

(deftype LocalStore []
  Store
  (-stat [_ ref]
    (when-let [^BasicFileAttributes a
               (try (Files/readAttributes (->path ref) BasicFileAttributes
                                          ^"[Ljava.nio.file.LinkOption;" (make-array LinkOption 0))
                    (catch java.io.IOException _ nil)
                    (catch java.nio.file.InvalidPathException _ nil))]
      (cond
        (.isDirectory a)   {:kind :dir}
        (.isRegularFile a) {:kind :file :size (.size a) :mtime (.toMillis (.lastModifiedTime a))}
        :else              {:kind :other})))
  (-children [_ ref] (vec (.list (io/file ref))))
  (-open [_ ref] (io/input-stream (io/file ref)))
  (-fetch! [_ ref path] (Files/copy (->path ref) (->path path) ^"[Ljava.nio.file.CopyOption;" no-options))
  (-put! [_ path ref] (Files/copy (->path path) (->path ref) ^"[Ljava.nio.file.CopyOption;" no-options))
  (-make-dir! [_ ref] (.mkdirs (io/file ref)))
  (-delete! [_ ref] (delete-tree! (io/file ref))))

;;; ---------------------------------------------------------------------------
;;; Refs
;;; ---------------------------------------------------------------------------

(defonce ^:private stores (atom {"file" (->LocalStore)}))

(defn register!
  "Use `store` for refs with the URI scheme `scheme` (such as \"s3\"), or none
   if it is nil."
  [scheme store]
  (if store
    (swap! stores assoc scheme store)
    (swap! stores dissoc scheme))
  nil)

(defn supported?
  "Whether there is a store for `ref`."
  [ref]
  (contains? @stores (or (loc/scheme ref) "file")))

(defn- store-of [ref]
  (or (get @stores (or (loc/scheme ref) "file"))
      (throw (ex-info (str "cannot use " ref ": Fleur only reads and writes local files, not "
                           (loc/scheme ref) ":// locations.")
                      {:fleur/error :location :location ref :scheme (loc/scheme ref)}))))

(defn child
  "The ref of `rel` (a name or relative path; \"\" = the directory itself) in the
   directory `ref`."
  [ref rel]
  (if (loc/local? ref)
    (.getPath (io/file ref rel))
    (str/replace (str (str/replace ref #"/+$" "") "/" (str/replace rel #"^(\./)+" "")) #"/+$" "")))

(defn basename
  "The last part of a ref."
  [ref]
  (.getName (io/file ref)))

(defn parent
  "The ref of the directory that `ref` is in."
  [ref]
  (if (loc/local? ref)
    (.getParent (io/file ref))
    (subs ref 0 (str/last-index-of ref "/"))))

(defn absolute
  "`ref`, with a local path made absolute."
  [ref]
  (if (loc/local? (str ref))
    (.getPath (.getAbsoluteFile (io/file (loc/as-path (str ref)))))
    (str/replace (str ref) #"/+$" "")))

(defn object-ref
  "The ref of a File or Directory object: its local path, else its `:location`.
   nil for a literal."
  [obj]
  (or (loc/object-path obj) (:location obj)))

(defn object-at
  "The File or Directory object `obj` with the `:location` of `ref`, and its
   `:path` if it is local."
  [obj ref]
  (if (loc/local? ref)
    (assoc obj :path ref :location (loc/path->location ref))
    (assoc (dissoc obj :path) :location ref)))

;;; ---------------------------------------------------------------------------
;;; Operations
;;; ---------------------------------------------------------------------------

(defn stat
  "What is at `ref`, or nil (see `-stat`)."
  [ref]
  (-stat (store-of ref) ref))

(defn exists? [ref] (some? (stat ref)))
(defn dir? [ref] (= :dir (:kind (stat ref))))
(defn file? [ref] (= :file (:kind (stat ref))))

(defn children
  "The names in the directory `ref`, sorted."
  [ref]
  (sort (-children (store-of ref) ref)))

(defn open
  "An InputStream of the file `ref`."
  ^InputStream [ref]
  (-open (store-of ref) ref))

(defn read-text
  "The whole of the (small) UTF-8 file `ref`."
  [ref]
  (with-open [in (open ref)] (slurp in :encoding "UTF-8")))

(defn- entry
  "The real path of the directory entry `p`: links in its parents resolved, but
   not `p` itself. nil if its parent doesn't exist."
  ^Path [p]
  (let [f (.getAbsoluteFile (io/file p))
        dir (some-> (.getParentFile f) .toPath)]
    (when (and dir (Files/exists dir (make-array LinkOption 0)))
      (.resolve (.toRealPath dir (make-array LinkOption 0)) (.getName f)))))

(defn real
  "A name for the directory entry `ref` that is the same however it was reached
   (through links in its parent directories, say)."
  [ref]
  (or (when (loc/local? ref) (some-> (entry ref) str)) ref))

(defn- overlap
  "How the local `src` and `dest` overlap, so that replacing `dest` would
   destroy `src`: `:same`, `:inside` (one is in the other), or nil."
  [src dest]
  (when-let [to (when (or (Files/exists (->path dest) no-links) ; nothing to replace
                          (.isDirectory (io/file src)))         ; but dest may be in src
                  (entry dest))]
    (let [real (.toRealPath (->path src) (make-array LinkOption 0))]
      (cond
        (or (= to (entry src)) (= to real)) :same
        ;; a link at `dest` is only a link: replacing it touches nothing else
        (and (.startsWith real to) (not (symlink? dest))) :inside
        (and (.startsWith to real) (Files/isDirectory real (make-array LinkOption 0))) :inside))))

(defn- under? [path dir]
  (and dir (str/starts-with? path (str dir "/"))))

(defn- copy-file! [src dest link-under]
  (let [src-local? (loc/local? src)
        dest-local? (loc/local? dest)]
    (cond
      (and src-local? dest-local? (under? src link-under) (not (symlink? src))
           (try (Files/createLink (->path dest) (->path src)) true
                (catch Exception _ false)))
      nil

      src-local?  (-put! (store-of dest) src dest)
      dest-local? (-fetch! (store-of src) src dest)

      :else ; from one remote place to another, by way of a temporary file
      (let [dir (Files/createTempDirectory "fleur-copy" (make-array FileAttribute 0))
            tmp (str (.resolve dir "file"))]
        (try
          (-fetch! (store-of src) src tmp)
          (-put! (store-of dest) tmp dest)
          (finally (delete-tree! (.toFile dir))))))
    nil))

(defn copy!
  "Copy the file or directory tree `src` to `dest`, replacing what is there.
   Local files under the directory `:link-under` are hard-linked when possible.
   If `dest` already is `src`, nothing is done; if one is inside the other, that
   is an error, as replacing `dest` would destroy `src`."
  ([src dest] (copy! src dest nil))
  ([src dest {:keys [link-under]}]
   (case (if (and (loc/local? src) (loc/local? dest))
           (overlap src dest)
           (when (= src dest) :same))
     :same nil
     :inside (throw (ex-info (str "cannot copy " src " to " dest ": one is inside the other")
                             {:src src :dest dest}))
     (do
       (-delete! (store-of dest) dest)
       (-make-dir! (store-of dest) (parent dest))
       ((fn walk [src dest]
          (if (dir? src)
            (do (-make-dir! (store-of dest) dest)
                (doseq [n (children src)] (walk (child src n) (child dest n))))
            (copy-file! src dest link-under)))
        src dest)))
   nil))

(defn make-dir!
  "Create the directory `ref` and its parents."
  [ref]
  (-make-dir! (store-of ref) ref)
  nil)
