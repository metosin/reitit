(ns reitit.pedestal
  (:require [io.pedestal.http :as http]
            [io.pedestal.interceptor :as interceptor]
            [io.pedestal.interceptor.chain :as chain]
            [reitit.exception :as ex]
            [reitit.http]
            [reitit.interceptor])
  (:import (java.lang.reflect Method)))

;; TODO: variadic
(defn- arities [f]
  (->> (class f)
       .getDeclaredMethods
       (filter (fn [^Method m] (= "invoke" (.getName m))))
       (map #(alength (.getParameterTypes ^Method %)))
       (set)))

(defn- error-without-arity-2? [{error-fn :error}]
  (and error-fn (not (contains? (arities error-fn) 2))))

(defn- error-arity-2->1 [error]
  (fn [context ex]
    (let [{ex :error :as context} (error (assoc context :error ex))]
      (if ex
        (-> context
            (assoc ::chain/error ex)
            (dissoc :error))
        context))))

(defn- wrap-error-arity-2->1 [interceptor]
  (update interceptor :error error-arity-2->1))

(defn ->interceptor [interceptor]
  (cond
    (interceptor/interceptor? interceptor)
    interceptor
    (->> (select-keys interceptor [:enter :leave :error]) (vals) (keep identity) (seq))
    (interceptor/interceptor
     (if (error-without-arity-2? interceptor)
       (wrap-error-arity-2->1 interceptor)
       interceptor))))

;;
;; Public API
;;

(def pedestal-executor
  (reify
    reitit.interceptor/Executor
    (queue [_ interceptors]
      (->> interceptors
           (map (fn [{::interceptor/keys [handler] :as interceptor}]
                  (or handler interceptor)))
           (keep ->interceptor)))
    (execute [_ _ _]
      (ex/unsupported-protocol-method! 'reitit.interceptor/execute))
    (execute [_ _ _ _ _]
      (ex/unsupported-protocol-method! 'reitit.interceptor/execute))
    (enqueue [_ context interceptors]
      (chain/enqueue context interceptors))))

(defn routing-interceptor
  ([router]
   (routing-interceptor router nil))
  ([router default-handler]
   (routing-interceptor router default-handler nil))
  ([router default-handler {:keys [interceptors]}]
   (interceptor/interceptor
    (reitit.http/routing-interceptor
     router
     default-handler
     {:executor pedestal-executor
      :interceptors interceptors}))))

(defn replace-last-interceptor [service-map interceptor]
  (-> service-map
      (update ::http/interceptors pop)
      (update ::http/interceptors conj interceptor)))

(defn replace-pedestal-router
  "Replaces Pedestal's router interceptor (`:io.pedestal.http.route/router`)
  in the `service-map` with `interceptor`, keeping the interceptors around it,
  like `path-params-decoder`, which Pedestal puts after its router. Without a
  Pedestal router, adds `interceptor` to the end."
  [service-map interceptor]
  (update service-map ::http/interceptors
          (fn [interceptors]
            (let [interceptors (vec interceptors)
                  router-index (first (keep-indexed
                                       (fn [i {:keys [name]}]
                                         (when (= :io.pedestal.http.route/router name) i))
                                       interceptors))]
              (if router-index
                (assoc interceptors router-index interceptor)
                (conj interceptors interceptor))))))
