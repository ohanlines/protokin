(ns protokin.app.interceptors
  (:require
   [charred.api :as json]
   [clojure.string :as str]
   [clojure.tools.logging :as log]
   [io.pedestal.http.body-params :as body-params]
   [io.pedestal.interceptor :refer [interceptor]]
   [io.pedestal.interceptor.chain :as chain]
   [protokin.app.registry :as registry]))

(defn json-response
  [status body]
  {:status  status
   :headers {"Content-Type" "application/json; charset=utf-8"}
   :body    (json/write-json-str body)})

(def error-boundary
  "Catches any unhandled exception in the webhook chain, logs it, and ALWAYS returns
   HTTP 200 to Telegram so malformed updates never trigger webhook retry storms."
  (interceptor
   {:name  ::error-boundary
    :error (fn [context ex]
             (log/error ex "Unhandled webhook error"
                        {:update-id (get-in context [:request :json-params :update_id])})
             (-> context
                 (dissoc :io.pedestal.interceptor.chain/error)
                 (assoc :response (json-response 200 {:ok true :handled false}))))}))

(defn- get-header
  [headers target-lower]
  (or (get headers target-lower)
      (some (fn [[k v]]
              (when (= target-lower (str/lower-case (name k)))
                v))
            headers)))

(defn verify-secret
  "Validates X-Telegram-Bot-Api-Secret-Token against WEBHOOK_SECRET."
  [webhook-secret]
  (interceptor
   {:name  ::verify-secret
    :enter (fn [context]
             (let [provided (get-header (get-in context [:request :headers])
                                        "x-telegram-bot-api-secret-token")]
               (if (and (seq webhook-secret) (= webhook-secret provided))
                 context
                 (-> context
                     (assoc :response (json-response 401 {:error "unauthorized"}))
                     chain/terminate))))}))

(def json-body-params
  "Normalizes :content-type from headers if absent, then parses JSON into :json-params with keyword keys."
  (let [bp (body-params/body-params
            (body-params/default-parser-map :json-options {:key-fn keyword}))]
    (interceptor
     {:name  ::json-body-params
      :enter (fn [context]
               (let [req  (:request context)
                     ct   (or (:content-type req)
                              (get-header (:headers req) "content-type"))
                     ctx' (if ct
                            (assoc-in context [:request :content-type] ct)
                            context)]
                 ((:enter bp) ctx')))})))

(defn resolve-tenant
  "Extracts Telegram message metadata and resolves the sender's Registry record:
   :registered? (has a row), :approved? (owner ticked it) and :spreadsheet-id."
  [reg]
  (interceptor
   {:name  ::resolve-tenant
    :enter (fn [context]
             (let [update         (get-in context [:request :json-params])
                   msg            (or (:message update) (:edited_message update))
                   from           (:from msg)
                   chat           (:chat msg)
                   user-id        (:id from)
                   user           (when (and user-id (= "private" (:type chat)))
                                    (registry/lookup-user reg user-id))
                   approved?      (boolean (:approved? user))
                   spreadsheet-id (when approved? (:spreadsheet-id user))]
               (assoc context :protokin/update
                      {:update-id      (:update_id update)
                       :message-id     (:message_id msg)
                       :chat-id        (:id chat)
                       :chat-type      (:type chat)
                       :user-id        user-id
                       :username       (:username from)
                       :first-name     (:first_name from)
                       :text           (:text msg)
                       :registered?    (some? user)
                       :approved?      approved?
                       :spreadsheet-id spreadsheet-id})))}))
