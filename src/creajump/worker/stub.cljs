(ns creajump.worker.stub
  "The Worker's way to the site's Durable Object: one Object, named
   \"site\", reached through the `SITE` binding. Arguments and answers
   cross as transit text and come back as Clojure data."
  (:require [worker-event-sourcing.store :as store]))

(defn- site
  [^js env]
  (let [^js sites (.-SITE env)]
    (.get sites (.idFromName sites "site"))))

(defn ask
  "A promise of what the Object's method `method` answered."
  [env method argument]
  (.then (.ask (site env) method (store/encode argument)) store/decode))

(defn execute
  "A promise of the decision on `command`: `{:events [...]}` or
   `{:error sentence}`."
  [env command]
  (.then (.execute (site env) (store/encode command)) store/decode))
