(ns reitit.pedestal-test
  (:require [clojure.test :refer [deftest is testing]]
            [io.pedestal.connector :as conn]
            [io.pedestal.connector.jdk-httpserver :as jdk-httpserver]
            [io.pedestal.connector.test :as connector.test]
            [reitit.http :as http]
            [reitit.http.interceptors.exception :as exception]
            [reitit.pedestal :as pedestal]))

(deftest arities-test
  (is (= #{0} (#'pedestal/arities (fn []))))
  (is (= #{1} (#'pedestal/arities (fn [_]))))
  (is (= #{0 1 2} (#'pedestal/arities (fn ([]) ([_]) ([_ _]))))))

(deftest interceptor-test
  (testing "without :enter, :leave or :error are stripped"
    (is (nil? (pedestal/->interceptor {:name ::kikka}))))
  (testing ":error arities are wrapped"
    (let [has-2-arity-error? (fn [interceptor]
                               (-> interceptor
                                   (pedestal/->interceptor)
                                   (:error)
                                   (#'pedestal/arities)
                                   (contains? 2)))]
      (is (has-2-arity-error? {:error (fn [_])}))
      (is (has-2-arity-error? {:error (fn [_ _])}))
      (is (has-2-arity-error? {:error (fn [_ _ _])}))
      (is (has-2-arity-error? {:error (fn ([_]) ([_ _]))})))))

(deftest replace-pedestal-router-test
  (let [router (pedestal/routing-interceptor
                (http/router ["/ok" (fn [_] {:status 200, :body "ok"})]))
        pedestal-router {:name :io.pedestal.http.route/router}]
    (doseq [[map-type k] [["service map" :io.pedestal.http/interceptors]
                          ["connector map" :interceptors]]]
      (testing map-type
        (testing "replaces Pedestal's router even when it isn't the last interceptor (#680)"
          (is (= [{:name ::before} router {:name ::after}]
                 (k (pedestal/replace-pedestal-router
                     {k [{:name ::before} pedestal-router {:name ::after}]}
                     router)))))
        (testing "adds the router to the end when there is no Pedestal router"
          (is (= [{:name ::first} {:name ::last} router]
                 (k (pedestal/replace-pedestal-router
                     {k [{:name ::first} {:name ::last}]}
                     router)))))))
    (testing "leaves no Pedestal router in a connector map's interceptors, and keeps the others"
      (let [defaults (-> (conn/default-connector-map 8080)
                         (conn/with-default-interceptors)
                         (conn/with-routes #{["/x" :get (fn [_] {:status 200}) :route-name ::x]}))
            replaced (pedestal/replace-pedestal-router defaults router)]
        (is (some #(= :io.pedestal.http.route/router (:name %)) (:interceptors defaults)))
        (is (not-any? #(= :io.pedestal.http.route/router (:name %)) (:interceptors replaced)))
        (is (= 1 (count (filter #(identical? router %) (:interceptors replaced)))))
        (is (= (count (:interceptors defaults)) (count (:interceptors replaced))))))))

(deftest replace-last-interceptor-test
  (testing "still replaces the last interceptor, as before"
    (let [router (pedestal/routing-interceptor
                  (http/router ["/ok" (fn [_] {:status 200, :body "ok"})]))]
      (doseq [k [:io.pedestal.http/interceptors :interceptors]]
        (is (= [{:name ::first} router]
               (k (pedestal/replace-last-interceptor
                   {k [{:name ::first} {:name ::last}]}
                   router))))))))

(defn- connector
  "A connector for the router, with Pedestal's default interceptors; it is
  never started: the tests send requests with `response-for`."
  [router]
  (-> (conn/default-connector-map 8080)
      (conn/with-default-interceptors)
      (pedestal/replace-pedestal-router router)
      (jdk-httpserver/create-connector nil)))

(deftest pedestal-e2e-test
  (let [router (pedestal/routing-interceptor
                (http/router
                 [""
                  {:interceptors [{:name :nop} (exception/exception-interceptor)]}
                  ["/ok" (fn [_] {:status 200, :body "ok"})]
                  ["/fail" (fn [_] (throw (ex-info "kosh" {})))]]))
        connector (connector router)]
    (is (= "ok" (:body (connector.test/response-for connector :get "/ok"))))
    (is (= 500 (:status (connector.test/response-for connector :get "/fail"))))))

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
        connector (connector router)]
    (is (= "ok" (:body (connector.test/response-for connector :get "/ok"))))
    (is (= "Not Found" (:body (connector.test/response-for connector :get "/not-existing"))))))
