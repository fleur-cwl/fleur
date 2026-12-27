(ns fleur.yaml
  "CWL files as plain data, not preprocessed. They are YAML 1.2, which cwljava
   reads with snakeyaml-engine. clj-yaml (YAML 1.1) rejects some that are fine,
   such as `{type: File?, doc: x}`."
  (:require [flatland.ordered.map :refer [ordered-map]])
  (:import [org.snakeyaml.engine.v2.api Load LoadSettings]))

(defn parse-cwl
  "The CWL document (YAML or JSON) in the string `s`: maps are in the order of
   the text, with keyword keys. Throws if it is not valid."
  [^String s]
  (letfn [(convert [v]
            (cond
              (instance? java.util.Map v) (into (ordered-map)
                                                (map (fn [[k x]] [(if (string? k) (keyword k) k) (convert x)])) v)
              (instance? java.util.List v) (mapv convert v)
              (instance? Integer v) (long v)
              :else v))]
    (convert (.loadFromString (Load. (.build (LoadSettings/builder))) s))))
