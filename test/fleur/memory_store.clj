(ns fleur.memory-store
  "A store (`fleur.store`) in memory, for `mem://` refs. Like S3, it has no
   directories, only keys with slashes in them; files have an etag rather than
   a modification time; and nothing in it can be opened by path. It shows that
   the code that goes through `fleur.store` doesn't assume local files."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [fleur.store :as store])
  (:import [java.io ByteArrayInputStream]
           [java.nio.file Files]))

(defn- under [files ref] (filter #(str/starts-with? % (str ref "/")) (keys files)))

;; files: ref -> bytes; calls: the operations asked for, as [op ref]
(defrecord MemoryStore [files calls]
  store/Store
  (-stat [_ ref]
    (swap! calls conj [:stat ref])
    (if-let [^bytes b (get @files ref)]
      {:kind :file :size (alength b) :etag (Integer/toHexString (java.util.Arrays/hashCode b))}
      (when (seq (under @files ref)) {:kind :dir})))
  (-children [_ ref]
    (distinct (map #(first (str/split (subs % (inc (count ref))) #"/")) (under @files ref))))
  (-open [_ ref]
    (swap! calls conj [:open ref])
    (ByteArrayInputStream. (get @files ref)))
  (-fetch! [_ ref path] (io/copy ^bytes (get @files ref) (io/file path)))
  (-put! [_ path ref] (swap! files assoc ref (Files/readAllBytes (.toPath (io/file path)))))
  (-make-dir! [_ _] nil)
  (-delete! [_ ref] (swap! files #(apply dissoc % ref (under % ref)))))

(defn text [store ref] (some-> ^bytes (get @(:files store) ref) (String. "UTF-8")))

(defn with-store
  "Call `f` with a memory store holding `files` ({ref text})."
  [files f]
  (let [s (->MemoryStore (atom (update-vals files #(.getBytes ^String % "UTF-8"))) (atom []))]
    (store/register! "mem" s)
    (try (f s) (finally (store/register! "mem" nil)))))
