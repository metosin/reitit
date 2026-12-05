(ns reitit.pedestal-test
  (:require [clojure.test :refer [deftest is testing]]
            [io.pedestal.http]
            [io.pedestal.test]
            [reitit.http :as http]
            [reitit.http.interceptors.exception :as exception]
            [reitit.pedestal :as pedestal]))

(deftest signatures-test
  (is (= #{{:arity 0, :variadic? false}} (#'pedestal/signatures (fn []))))
  (is (= #{{:arity 1, :variadic? false}} (#'pedestal/signatures (fn [_]))))
  (is (= #{{:arity 0, :variadic? false}
           {:arity 1, :variadic? false}
           {:arity 2, :variadic? false}}
         (#'pedestal/signatures (fn ([]) ([_]) ([_ _])))))
  (testing "variadic fns report their required arity"
    (is (= #{{:arity 0, :variadic? true}} (#'pedestal/signatures (fn [& _]))))
    (is (= #{{:arity 1, :variadic? true}} (#'pedestal/signatures (fn [_ & _]))))
    (is (= #{{:arity 1, :variadic? false}
             {:arity 2, :variadic? true}}
           (#'pedestal/signatures (fn ([_]) ([_ _ & _]))))))
  (testing ":arglists metadata is preferred over reflection"
    (is (= #{{:arity 2, :variadic? false}}
           (#'pedestal/signatures (with-meta (fn [& _]) {:arglists '([_ _])}))))
    (is (= #{{:arity 0, :variadic? false}
             {:arity 1, :variadic? false}}
           (#'pedestal/signatures (with-meta (fn [& _]) {:arglists '([] [_])}))))))

(deftest accepts-arity?-test
  (testing "fixed arities"
    (is (#'pedestal/accepts-arity? (fn [_ _]) 2))
    (is (not (#'pedestal/accepts-arity? (fn [_]) 2)))
    (is (not (#'pedestal/accepts-arity? (fn [_ _ _]) 2))))
  (testing "variadic arities accept their required arity or more"
    (is (#'pedestal/accepts-arity? (fn [& _]) 2))
    (is (#'pedestal/accepts-arity? (fn [_ & _]) 2))
    (is (not (#'pedestal/accepts-arity? (fn [_ _ _ & _]) 2))))
  (testing ":arglists metadata is preferred over reflection"
    (is (#'pedestal/accepts-arity? (with-meta (fn [& _]) {:arglists '([_ _])}) 2))
    (is (#'pedestal/accepts-arity? (with-meta (fn [& _]) {:arglists '([_ & _])}) 2))
    (is (not (#'pedestal/accepts-arity? (with-meta (fn [& _]) {:arglists '([_])}) 2)))))

(deftest interceptor-test
  (testing "without :enter, :leave or :error are stripped"
    (is (nil? (pedestal/->interceptor {:name ::kikka}))))
  (testing ":error arities are wrapped"
    (let [has-2-arity-error? (fn [interceptor]
                               (-> interceptor
                                   (pedestal/->interceptor)
                                   (:error)
                                   (#'pedestal/accepts-arity? 2)))]
      (is (has-2-arity-error? {:error (fn [_])}))
      (is (has-2-arity-error? {:error (fn [_ _])}))
      (is (has-2-arity-error? {:error (fn [_ _ _])}))
      (is (has-2-arity-error? {:error (fn ([_]) ([_ _]))})))))

(deftest replace-pedestal-router-test
  (let [router (pedestal/routing-interceptor
                (http/router ["/ok" (fn [_] {:status 200, :body "ok"})]))
        pedestal-router {:name :io.pedestal.http.route/router}
        interceptors (fn [service-map] (:io.pedestal.http/interceptors service-map))]
    (testing "replaces Pedestal's router even when it isn't the last interceptor (#680)"
      (is (= [{:name ::before} router {:name ::after}]
             (interceptors
              (pedestal/replace-pedestal-router
               {:io.pedestal.http/interceptors [{:name ::before} pedestal-router {:name ::after}]}
               router)))))
    (testing "leaves no Pedestal router in the default interceptors, and keeps the others"
      (let [defaults (-> {:io.pedestal.http/request-logger nil
                          :io.pedestal.http/routes []}
                         (io.pedestal.http/default-interceptors))
            replaced (pedestal/replace-pedestal-router defaults router)]
        (is (not-any? #(= :io.pedestal.http.route/router (:name %)) (interceptors replaced)))
        (is (= 1 (count (filter #(identical? router %) (interceptors replaced)))))
        (is (= (count (interceptors defaults)) (count (interceptors replaced))))))
    (testing "adds the router to the end when there is no Pedestal router"
      (is (= [{:name ::first} {:name ::last} router]
             (interceptors
              (pedestal/replace-pedestal-router
               {:io.pedestal.http/interceptors [{:name ::first} {:name ::last}]}
               router)))))))

(deftest replace-last-interceptor-test
  (testing "still replaces the last interceptor, as before"
    (let [router (pedestal/routing-interceptor
                  (http/router ["/ok" (fn [_] {:status 200, :body "ok"})]))]
      (is (= [{:name ::first} router]
             (:io.pedestal.http/interceptors
              (pedestal/replace-last-interceptor
               {:io.pedestal.http/interceptors [{:name ::first} {:name ::last}]}
               router)))))))

(deftest pedestal-e2e-test
  (let [router (pedestal/routing-interceptor
                (http/router
                 [""
                  {:interceptors [{:name :nop} (exception/exception-interceptor)]}
                  ["/ok" (fn [_] {:status 200, :body "ok"})]
                  ["/fail" (fn [_] (throw (ex-info "kosh" {})))]]))
        service (-> {:io.pedestal.http/request-logger nil
                     :io.pedestal.http/routes []}
                    (io.pedestal.http/default-interceptors)
                    (pedestal/replace-pedestal-router router)
                    (io.pedestal.http/create-servlet)
                    (:io.pedestal.http/service-fn))]
    (is (= "ok" (:body (io.pedestal.test/response-for service :get "/ok"))))
    (is (= 500 (:status (io.pedestal.test/response-for service :get "/fail"))))))

(deftest pedestal-inject-router-test
  (let [check-router (fn [r] (when-not (:reitit.core/router r)
                               (throw (ex-info "Missing :reitit.core/router!" {}))))
        interceptor {:name ::needs-router
                     :enter (fn [{:as context :keys [request]}]
                              (check-router request)
                              context)}
        router (pedestal/routing-interceptor
                (http/router
                 [""
                  ["/ok" (fn [r] (check-router r) {:status 200, :body "ok"})]])
                nil
                {:interceptors [interceptor]})
        service (-> {:io.pedestal.http/request-logger nil
                     :io.pedestal.http/routes []}
                    (io.pedestal.http/default-interceptors)
                    (pedestal/replace-pedestal-router router)
                    (io.pedestal.http/create-servlet)
                    (:io.pedestal.http/service-fn))]
    (is (= "ok" (:body (io.pedestal.test/response-for service :get "/ok"))))
    (is (= "Not Found" (:body (io.pedestal.test/response-for service :get "/not-existing"))))))
