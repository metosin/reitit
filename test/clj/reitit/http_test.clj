(ns reitit.http-test
  "just Clojure before Sieppari is ported into cljs"
  (:require [clojure.core.async :as a]
            [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [reitit.core :as r]
            [reitit.http :as http]
            [reitit.interceptor :as interceptor]
            [reitit.interceptor.sieppari :as sieppari]
            [reitit.ring :as ring])
  (:import (clojure.lang ExceptionInfo)))

(defn interceptor [name]
  {:enter (fn [ctx] (update-in ctx [:request ::i] (fnil conj []) name))})

(defn handler [{::keys [i]}]
  {:status 200 :body (conj i :ok)})

(deftest http-router-test

  (testing "http-handler"
    (let [api-interceptor (interceptor :api)
          router (http/router
                  ["/api" {:interceptors [api-interceptor]}
                   ["/all" handler]
                   ["/get" {:get handler}]
                   ["/users" {:interceptors [[interceptor :users]]
                              :get handler
                              :post {:handler handler
                                     :interceptors [[interceptor :post]]}
                              :handler handler}]])
          app (http/ring-handler router nil {:executor sieppari/executor})]

      (testing "router can be extracted"
        (is (= (r/routes router)
               (r/routes (http/get-router app)))))

      (testing "not found"
        (is (= nil (app {:uri "/favicon.ico"}))))

      (testing "catch all handler"
        (is (= {:status 200, :body [:api :ok]}
               (app {:uri "/api/all" :request-method :get}))))

      (testing "just get handler"
        (is (= {:status 200, :body [:api :ok]}
               (app {:uri "/api/get" :request-method :get})))
        (is (= nil (app {:uri "/api/get" :request-method :post}))))

      (testing "expanded method handler"
        (is (= {:status 200, :body [:api :users :ok]}
               (app {:uri "/api/users" :request-method :get}))))

      (testing "method handler with middleware"
        (is (= {:status 200, :body [:api :users :post :ok]}
               (app {:uri "/api/users" :request-method :post}))))

      (testing "fallback handler"
        (is (= {:status 200, :body [:api :users :ok]}
               (app {:uri "/api/users" :request-method :put}))))

      (testing "3-arity"
        (let [result (atom nil)
              respond (partial reset! result), raise ::not-called]
          (app {:uri "/api/users" :request-method :post} respond raise)
          (is (= {:status 200, :body [:api :users :post :ok]}
                 @result))))))

  (testing "named routes"
    (let [router (http/router
                  [["/api"
                    ["/all" {:handler handler :name ::all}]
                    ["/get" {:get {:handler handler :name ::HIDDEN}
                             :name ::get}]
                    ["/users" {:get handler
                               :post handler
                               :handler handler
                               :name ::users}]]])
          app (http/ring-handler router nil {:executor sieppari/executor})]

      (testing "router can be extracted"
        (is (= (r/routes router)
               (r/routes (http/get-router app)))))

      (testing "only top-level route names are matched"
        (is (= [::all ::get ::users]
               (r/route-names router))))

      (testing "all named routes can be matched"
        (doseq [name (r/route-names router)]
          (is (= name (-> (r/match-by-name router name) :data :name)))))))

  (testing "path prefixed routes"
    (let [router (http/router
                   [["/all" {:handler handler}]
                    ["/get" {:get {:handler handler}}]
                    ["/users" {:get handler}]]
                   {:path "/api"})
          app (http/ring-handler router nil {:executor sieppari/executor})]

      (testing "router can be extracted"
        (is (= (r/routes router)
               (r/routes (http/get-router app)))))

      (testing "handler resolved original router routes"
        (doseq [router-path (mapv first (r/routes router))]
          (is (= 200
                 (:status (app {:uri router-path :request-method :get})))))))))

(def enforce-roles-interceptor
  {:enter (fn [{{::keys [roles] :as request} :request :as ctx}]
            (let [required (some-> request (http/get-match) :data ::roles)]
              (if (and (seq required) (not (set/intersection required roles)))
                (-> ctx
                    (assoc :response {:status 403, :body "forbidden"})
                    (assoc :queue nil))
                ctx)))})

(deftest enforcing-data-rules-at-runtime-test
  (let [handler (constantly {:status 200, :body "ok"})
        app (http/ring-handler
             (http/router
              [["/api"
                ["/ping" handler]
                ["/admin" {::roles #{:admin}}
                 ["/ping" handler]]]]
              {:data {:interceptors [enforce-roles-interceptor]}})
             nil {:executor sieppari/executor})]

    (testing "public handler"
      (is (= {:status 200, :body "ok"}
             (app {:uri "/api/ping" :request-method :get}))))

    (testing "runtime-enforced handler"
      (testing "without needed roles"
        (is (= {:status 403 :body "forbidden"}
               (app {:uri "/api/admin/ping"
                     :request-method :get}))))
      (testing "with needed roles"
        (is (= {:status 200, :body "ok"}
               (app {:uri "/api/admin/ping"
                     :request-method :get
                     ::roles #{:admin}})))))))

(deftest default-handler-test
  (let [response {:status 200, :body "ok"}
        router (http/router
                [["/ping" {:get (constantly response)}]
                 ["/pong" (constantly nil)]])
        app (http/ring-handler router nil {:executor sieppari/executor})]

    (testing "match"
      (is (= response (app {:request-method :get, :uri "/ping"}))))

    (testing "no match"
      (testing "with defaults"
        (testing "route doesn't match yields nil"
          (is (= nil (app {:request-method :get, :uri "/"}))))
        (testing "method doesn't match yields nil"
          (is (= nil (app {:request-method :post, :uri "/ping"}))))
        (testing "handler rejects yields nil"
          (is (= nil (app {:request-method :get, :uri "/pong"})))))

      (testing "with default http responses"
        (let [app (http/ring-handler
                   router
                   (ring/create-default-handler)
                   {:executor sieppari/executor})]
          (testing "route doesn't match yields 404"
            (is (= 404 (:status (app {:request-method :get, :uri "/"})))))
          (testing "method doesn't match yields 405"
            (is (= 405 (:status (app {:request-method :post, :uri "/ping"})))))
          (testing "handler rejects yields nil"
            (is (= 406 (:status (app {:request-method :get, :uri "/pong"})))))))

      (testing "with custom http responses"
        (let [app (http/ring-handler
                   router
                   (ring/create-default-handler
                    {:not-found (constantly {:status -404})
                     :method-not-allowed (constantly {:status -405})
                     :not-acceptable (constantly {:status -406})})
                   {:executor sieppari/executor})]
          (testing "route doesn't match"
            (is (= -404 (:status (app {:request-method :get, :uri "/"})))))
          (testing "method doesn't match"
            (is (= -405 (:status (app {:request-method :post, :uri "/ping"})))))
          (testing "handler rejects"
            (is (= -406 (:status (app {:request-method :get, :uri "/pong"}))))))))))

(deftest deprecated-default-options-handler-test
  (testing "Assertion fails when using deprecated options-handler"
    (is (thrown? ExceptionInfo (ring/router [] {::ring/default-options-handler (fn [_])})))))

(deftest router-arguments-test
  (let [h (constantly {:status 200, :body "ok"})
        opts {:executor sieppari/executor}
        request {:request-method :get, :uri "/ping"}
        invalid-router (fn [f]
                         (try (f) nil (catch ExceptionInfo e (-> e ex-data :type))))]

    (testing "http router works"
      (is (= {:status 200, :body "ok"}
             ((http/ring-handler (http/router ["/ping" {:get h}]) opts) request)))
      (is (= ::http/router (:name (http/routing-interceptor (http/router ["/ping" {:get h}]) nil opts))))
      (is (ifn? (http/ring-handler (r/router []) opts))))

    (testing "interceptor map as the default-handler works"
      (is (= {:status 404}
             ((http/ring-handler (http/router ["/ping" {:get h}])
                                 {:enter #(assoc % :response {:status 404})}
                                 opts)
              {:request-method :get, :uri "/not-found"}))))

    (testing "ring-handler with other routers throws"
      (doseq [router [(r/router ["/ping" {:get h}])
                      (r/router ["/ping" {:handler h}])
                      (ring/router ["/ping" {:get h}])]]
        (is (thrown-with-msg?
             ExceptionInfo
             #"ring-handler expects a router created with reitit.http/router. The route \"/ping\""
             (http/ring-handler router opts)))
        (is (= ::ring/invalid-router (invalid-router #(http/ring-handler router opts)))))
      (is (thrown-with-msg?
           ExceptionInfo
           #"ring-handler expects a router created with reitit.http/router, got: "
           (http/ring-handler ["/ping" {:get h}] opts))))

    (testing "reitit.ring/ring-handler with http router throws"
      (is (= ::ring/invalid-router (invalid-router #(ring/ring-handler (http/router ["/ping" {:get h}]))))))

    (testing "routing-interceptor with other routers throws"
      (doseq [router [(r/router ["/ping" {:get h}])
                      (r/router ["/ping" {:handler h}])
                      (ring/router ["/ping" {:get h}])]]
        (is (thrown-with-msg?
             ExceptionInfo
             #"routing-interceptor expects a router created with reitit.http/router. The route \"/ping\""
             (http/routing-interceptor router nil opts)))
        (is (= ::ring/invalid-router (invalid-router #(http/routing-interceptor router nil opts)))))
      (is (thrown-with-msg?
           ExceptionInfo
           #"routing-interceptor expects a router created with reitit.http/router, got: "
           (http/routing-interceptor ["/ping" {:get h}] nil opts))))))

(deftest default-options-handler-test
  (let [response {:status 200, :body "ok"}]

    (testing "with defaults"
      (let [app (http/ring-handler
                 (http/router
                  [["/get" {:get (constantly response)
                            :post (constantly response)}]
                   ["/options" {:options (constantly response)}]
                   ["/any" (constantly response)]])
                 {:executor sieppari/executor})]

        (testing "endpoint with a non-options handler"
          (is (= response (app {:request-method :get, :uri "/get"})))
          (is (= {:status 200, :body "", :headers {"Allow" "GET,POST,OPTIONS"}}
                 (app {:request-method :options, :uri "/get"}))))

        (testing "endpoint with a options handler"
          (is (= response (app {:request-method :options, :uri "/options"}))))

        (testing "endpoint with top-level handler"
          (is (= response (app {:request-method :get, :uri "/any"})))
          (is (= response (app {:request-method :options, :uri "/any"}))))))

    (testing "disabled via options"
      (let [app (http/ring-handler
                 (http/router
                  [["/get" {:get (constantly response)}]
                   ["/options" {:options (constantly response)}]
                   ["/any" (constantly response)]]
                  {::http/default-options-endpoint nil})
                 {:executor sieppari/executor})]

        (testing "endpoint with a non-options handler"
          (is (= response (app {:request-method :get, :uri "/get"})))
          (is (= nil (app {:request-method :options, :uri "/get"}))))

        (testing "endpoint with a options handler"
          (is (= response (app {:request-method :options, :uri "/options"}))))

        (testing "endpoint with top-level handler"
          (is (= response (app {:request-method :get, :uri "/any"})))
          (is (= response (app {:request-method :options, :uri "/any"}))))))))

(deftest async-http-test
  (let [promise #(let [value (atom ::nil)]
                   (fn
                     ([] @value)
                     ([x]
                      (reset! value x))))
        response {:status 200, :body "ok"}
        router (http/router
                [["/ping" {:get (fn [_] response)}]
                 ["/pong" (fn [_] nil)]])
        app (http/ring-handler router nil {:executor sieppari/executor})]

    (testing "match"
      (let [respond (promise)
            raise (promise)]
        (app {:request-method :get, :uri "/ping"} respond raise)
        (is (= response (respond)))
        (is (= ::nil (raise)))))

    (testing "no match"

      (testing "with defaults"
        (testing "route doesn't match"
          (let [respond (promise)
                raise (promise)]
            (app {:request-method :get, :uri "/"} respond raise)
            (is (= nil (respond)))
            (is (= ::nil (raise)))))
        (testing "method doesn't match"
          (let [respond (promise)
                raise (promise)]
            (app {:request-method :post, :uri "/ping"} respond raise)
            (is (= nil (respond)))
            (is (= ::nil (raise)))))
        (testing "handler rejects"
          (let [respond (promise)
                raise (promise)]
            (app {:request-method :get, :uri "/pong"} respond raise)
            (is (= nil (respond)))
            (is (= ::nil (raise))))))

      (testing "with default http responses"

        (let [app (http/ring-handler router (ring/create-default-handler) {:executor sieppari/executor})]
          (testing "route doesn't match"
            (let [respond (promise)
                  raise (promise)]
              (app {:request-method :get, :uri "/"} respond raise)
              (is (= 404 (:status (respond))))
              (is (= ::nil (raise)))))
          (testing "method doesn't match"
            (let [respond (promise)
                  raise (promise)]
              (app {:request-method :post, :uri "/ping"} respond raise)
              (is (= 405 (:status (respond))))
              (is (= ::nil (raise)))))
          (testing "if handler rejects"
            (let [respond (promise)
                  raise (promise)]
              (app {:request-method :get, :uri "/pong"} respond raise)
              (is (= 406 (:status (respond))))
              (is (= ::nil (raise))))))))))

(deftest core-async-test
  (testing "works if registered"
    (require '[sieppari.async.core-async])
    (let [response {:status 200, :body "ok"}
          app (http/ring-handler
               (http/router
                ["/ping" {:get {:interceptors [{:enter #(a/go %)}]
                                :handler (fn [_] (a/go response))}}])
               (ring/create-default-handler)
               {:executor sieppari/executor})
          respond (promise)]
      (app {:request-method :get, :uri "/ping"} respond ::irrelevant)
      (is (= response (deref respond 100 ::timeout))))))

(defrecord MyAsyncContext [])

(deftest unknown-async-test
  (testing "works if registered"
    (let [response {:status 200, :body "ok"}
          app (http/ring-handler
               (http/router
                ["/ping" {:get {:interceptors [{:enter map->MyAsyncContext}]
                                :handler (fn [_] response)}}])
               (ring/create-default-handler)
               {:executor sieppari/executor})
          respond (promise)
          raise (promise)]
      (app {:request-method :get, :uri "/ping"} respond raise)
      (let [raised (deref raise 100 ::timeout)]
        (is (instance? ExceptionInfo raised))))))

(deftest interceptor-transform-test
  (let [interceptor (fn [name] {:name name
                                :enter (fn [ctx]
                                         (update-in ctx [:request ::i] (fnil conj []) name))})
        handler (fn [{::keys [i]}] {:status 200 :body (conj i :ok)})
        request {:uri "/api/avaruus" :request-method :get}
        create (fn [options]
                 (http/ring-handler
                  (http/router
                   ["/api" {:interceptors [(interceptor :olipa)]}
                    ["/avaruus" {:interceptors [(interceptor :kerran)]
                                 :get {:handler handler
                                       :interceptors [(interceptor :avaruus)]}}]]
                   options)
                  nil
                  {:executor sieppari/executor}))]

    (testing "by default, all middleware are applied in order"
      (let [app (create nil)]
        (is (= {:status 200, :body [:olipa :kerran :avaruus :ok]}
               (app request)))))

    (testing "middleware can be re-ordered"
      (let [app (create {::interceptor/transform (partial sort-by :name)})]
        (is (= {:status 200, :body [:avaruus :kerran :olipa :ok]}
               (app request)))))

    (testing "adding debug middleware between middleware"
      (let [app (create {::interceptor/transform #(interleave % (repeat (interceptor "debug")))})]
        (is (= {:status 200, :body [:olipa "debug" :kerran "debug" :avaruus "debug" :ok]}
               (app request)))))))

(deftest resource-handler-test
  (let [redirect (fn [uri] {:status 302, :body "", :headers {"Location" uri}})
        request (fn [uri] {:uri uri, :request-method :get})]
    (testing "inside a router"

      (testing "from root"
        (let [app (http/ring-handler
                   (http/router
                    ["/*" (ring/create-resource-handler)])
                   (ring/create-default-handler)
                   {:executor sieppari/executor})]
          (testing test
            (testing "different file-types"
              (let [response (app (request "/hello.json"))]
                (is (= "application/json" (get-in response [:headers "Content-Type"])))
                (is (get-in response [:headers "Last-Modified"]))
                (is (= "{\"hello\": \"file\"}" (slurp (:body response)))))
              (let [response (app (request "/hello.xml"))]
                (is (= "text/xml" (get-in response [:headers "Content-Type"])))
                (is (get-in response [:headers "Last-Modified"]))
                (is (= "<xml><hello>file</hello></xml>\n" (slurp (:body response))))))

            (testing "index-files"
              (let [response (app (request "/docs"))]
                (is (= (redirect "/docs/") response)))
              (let [response (app (request "/docs/"))]
                (is (= 200 (:status response)))))

            (testing "not found"
              (let [response (app (request "/not-found"))]
                (is (= 404 (:status response)))))

            (testing "3-arity"
              (let [result (atom nil)
                    respond (partial reset! result)
                    raise ::not-called]
                (app (request "/hello.xml") respond raise)
                (is (= "text/xml" (get-in @result [:headers "Content-Type"])))
                (is (get-in @result [:headers "Last-Modified"]))
                (is (= "<xml><hello>file</hello></xml>\n" (slurp (:body @result)))))))))

      (testing "from path"
        (let [app (http/ring-handler
                   (http/router
                    ["/files/*" (ring/create-resource-handler)])
                   (ring/create-default-handler)
                   {:executor sieppari/executor})
              request #(request (str "/files" %))
              redirect #(redirect (str "/files" %))]
          (testing test
            (testing "different file-types"
              (let [response (app (request "/hello.json"))]
                (is (= "application/json" (get-in response [:headers "Content-Type"])))
                (is (get-in response [:headers "Last-Modified"]))
                (is (= "{\"hello\": \"file\"}" (slurp (:body response)))))
              (let [response (app (request "/hello.xml"))]
                (is (= "text/xml" (get-in response [:headers "Content-Type"])))
                (is (get-in response [:headers "Last-Modified"]))
                (is (= "<xml><hello>file</hello></xml>\n" (slurp (:body response))))))

            (testing "index-files"
              (let [response (app (request "/docs"))]
                (is (= (redirect "/docs/") response)))
              (let [response (app (request "/docs/"))]
                (is (= 200 (:status response)))))

            (testing "not found"
              (let [response (app (request "/not-found"))]
                (is (= 404 (:status response)))))

            (testing "3-arity"
              (let [result (atom nil)
                    respond (partial reset! result)
                    raise ::not-called]
                (app (request "/hello.xml") respond raise)
                (is (= "text/xml" (get-in @result [:headers "Content-Type"])))
                (is (get-in @result [:headers "Last-Modified"]))
                (is (= "<xml><hello>file</hello></xml>\n" (slurp (:body @result))))))))))

    (testing "outside a router"

      (testing "from root"
        (let [app (http/ring-handler
                   (http/router [])
                   (ring/routes
                    (ring/create-resource-handler {:path "/"})
                    (ring/create-default-handler))
                   {:executor sieppari/executor})]
          (testing test
            (testing "different file-types"
              (let [response (app (request "/hello.json"))]
                (is (= "application/json" (get-in response [:headers "Content-Type"])))
                (is (get-in response [:headers "Last-Modified"]))
                (is (= "{\"hello\": \"file\"}" (slurp (:body response)))))
              (let [response (app (request "/hello.xml"))]
                (is (= "text/xml" (get-in response [:headers "Content-Type"])))
                (is (get-in response [:headers "Last-Modified"]))
                (is (= "<xml><hello>file</hello></xml>\n" (slurp (:body response))))))

            (testing "index-files"
              (let [response (app (request "/docs"))]
                (is (= (redirect "/docs/") response)))
              (let [response (app (request "/docs/"))]
                (is (= 200 (:status response)))))

            (testing "not found"
              (let [response (app (request "/not-found"))]
                (is (= 404 (:status response)))))

            (testing "3-arity"
              (let [result (atom nil)
                    respond (partial reset! result)
                    raise ::not-called]
                (app (request "/hello.xml") respond raise)
                (is (= "text/xml" (get-in @result [:headers "Content-Type"])))
                (is (get-in @result [:headers "Last-Modified"]))
                (is (= "<xml><hello>file</hello></xml>\n" (slurp (:body @result)))))))))

      (testing "from path"
        (let [app (http/ring-handler
                   (http/router [])
                   (ring/routes
                    (ring/create-resource-handler {:path "/files"})
                    (ring/create-default-handler))
                   {:executor sieppari/executor})
              request #(request (str "/files" %))
              redirect #(redirect (str "/files" %))]
          (testing test
            (testing "different file-types"
              (let [response (app (request "/hello.json"))]
                (is (= "application/json" (get-in response [:headers "Content-Type"])))
                (is (get-in response [:headers "Last-Modified"]))
                (is (= "{\"hello\": \"file\"}" (slurp (:body response)))))
              (let [response (app (request "/hello.xml"))]
                (is (= "text/xml" (get-in response [:headers "Content-Type"])))
                (is (get-in response [:headers "Last-Modified"]))
                (is (= "<xml><hello>file</hello></xml>\n" (slurp (:body response))))))

            (testing "index-files"
              (let [response (app (request "/docs"))]
                (is (= (redirect "/docs/") response)))
              (let [response (app (request "/docs/"))]
                (is (= 200 (:status response)))))

            (testing "not found"
              (let [response (app (request "/not-found"))]
                (is (= 404 (:status response))))
              (let [response (app {:uri "/XXXXX/hello.json" :request-method :get})]
                (is (= 404 (:status response)))))

            (testing "3-arity"
              (let [result (atom nil)
                    respond (partial reset! result)
                    raise ::not-called]
                (app (request "/hello.xml") respond raise)
                (is (= "text/xml" (get-in @result [:headers "Content-Type"])))
                (is (get-in @result [:headers "Last-Modified"]))
                (is (= "<xml><hello>file</hello></xml>\n" (slurp (:body @result))))))))))))

(deftest execution-times-test
  (let [times (atom {})
        response {:status 200, :body "pong"}
        interceptor (fn [x] {:enter (fn [ctx] (swap! times update-in [:enter x] (fnil inc 0)) ctx)
                             :leave (fn [ctx] (swap! times update-in [:leave x] (fnil inc 0)) ctx)})
        app (http/ring-handler
             (http/router
              ["/api"
               {:interceptors [(interceptor :api)]}
               ["/ping"
                {:interceptors [(interceptor :ping)]
                 :get {:interceptors [(interceptor :get)]
                       :handler (fn [_] response)}}]])
             (ring/routes
              (ring/create-default-handler)
              {:data {:interceptors [(interceptor :router)]}})
             {:executor sieppari/executor
              :interceptors [(interceptor :top)]})]
    (is (= response (app {:request-method :get, :uri "/api/ping"})))
    (is (= {:enter {:top 1, :api 1, :ping 1, :get 1}
            :leave {:get 1, :ping 1, :api 1, :top 1}}
           @times))))

(deftest router-available-in-default-branch
  (testing "1-arity"
    ((http/ring-handler
      (http/router [])
      (fn [{::r/keys [router]}]
        (is router))
      {:executor sieppari/executor})
     {}))
  (testing "3-arity"
    ((http/ring-handler
      (http/router [])
      (fn [{::r/keys [router]}]
        (is router))
      {:executor sieppari/executor})
     {} ::respond ::raise)))
