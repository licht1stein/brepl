(ns brepl-socket-test
  "Isolated socket coverage. Run without project dependencies:
   cd /tmp && bb --config /dev/null --classpath <repo>/test -e
   \"(require 'brepl-socket-test) (clojure.test/run-tests 'brepl-socket-test)\""
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [bencode.core :as bencode]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.walk :as walk])
  (:import [java.io PushbackInputStream]
           [java.net InetSocketAddress StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels ServerSocketChannel]))

(def ^:private repo-root
  (str (fs/parent (fs/parent (fs/absolutize *file*)))))
(def ^:private script (str (fs/path repo-root "brepl")))
(def ^:private bb (str (fs/which "bb")))

;; Load the self-contained distribution, not src/brepl.clj (which needs parmezan).
;; load-file does not trigger the script's babashka.file entry-point guard.
(use-fixtures :once (fn [f] (load-file script) (f)))

(defn- brepl-var [name]
  (or (ns-resolve 'brepl name)
      (throw (ex-info (str "Bundled brepl is missing " name "; regenerate it before running these tests")
                      {:var name}))))

(defn- call-brepl [name & args]
  (apply (brepl-var name) args))

(defn- with-temp-dir [f]
  ;; /tmp keeps macOS UNIX socket paths below its short pathname limit.
  (let [dir (fs/create-temp-dir {:dir "/tmp" :prefix "brepl-socket-"})]
    (try (f (str dir)) (finally (fs/delete-tree dir)))))

(defn- run-cli [dir env & args]
  (apply process/shell
         {:dir dir :out :string :err :string :in "" :continue true :timeout 5000
          ;; Do not inherit a developer's endpoint selection.
          :env (merge (apply dissoc (into {} (System/getenv))
                             ["BREPL_SOCKET" "BREPL_HOST" "BREPL_PORT" "BABASHKA_CLASSPATH"])
                      env)}
         bb "--config" "/dev/null" "--classpath" "" script (map str args)))

(defn- output [result] (str (:out result) (:err result)))

(defn- with-endpoint-stubs [env replacements f]
  (with-redefs-fn
    (merge {(brepl-var 'get-env-var) #(get env %)}
           (into {} (map (fn [[name impl]] [(brepl-var name) impl]) replacements)))
    f))

(deftest endpoint-precedence-test
  (let [path "/tmp/brepl-explicit.sock"
        env-path "/tmp/brepl-environment.sock"
        forbidden (fn [& _] (throw (ex-info "Socket selection touched TCP resolution" {})))]
    (testing "explicit socket wins over every environment TCP setting and socket"
      (with-endpoint-stubs {"BREPL_SOCKET" env-path "BREPL_HOST" "invalid.invalid"
                            "BREPL_PORT" "not-a-port"}
        {'resolve-host forbidden 'resolve-port forbidden}
        #(is (= {:socket path}
                (call-brepl 'resolve-endpoint {:socket path} "nested/code.clj")))))
    (testing "environment socket works without explicit host (CLI must not inject a default)"
      (is (not (contains? (:h @(brepl-var 'cli-spec)) :default)))
      (with-endpoint-stubs {"BREPL_SOCKET" env-path "BREPL_PORT" "not-a-port"}
        {'resolve-host forbidden 'resolve-port forbidden}
        #(is (= {:socket env-path} (call-brepl 'resolve-endpoint {} nil)))))
    (testing "either explicit TCP flag overrides environment socket"
      (doseq [opts [{:h "127.0.0.1"} {:p 45678} {:h "127.0.0.1" :p 45678}]]
        (let [calls (atom [])]
          (with-endpoint-stubs {"BREPL_SOCKET" env-path}
            {'resolve-host (fn [host] (swap! calls conj [:host host]) "tcp-host")
             'resolve-port (fn [port file] (swap! calls conj [:port port file]) 45678)}
            #(do (is (= {:host "tcp-host" :port 45678}
                        (call-brepl 'resolve-endpoint opts "project/file.clj")))
                 (is (= [[:host (:h opts)] [:port (:p opts) "project/file.clj"]] @calls)))))))
    (testing "TCP defaults still resolve when no socket is selected"
      (with-endpoint-stubs {}
        {'resolve-port (fn [port file] (is (nil? port)) (is (nil? file)) 7888)}
        #(is (= {:host "localhost" :port 7888} (call-brepl 'resolve-endpoint {} nil)))))))

(deftest endpoint-conflicts-test
  (doseq [opts [{:socket "/tmp/a.sock" :h "localhost"}
               {:socket "/tmp/a.sock" :p 7888}
               {:socket "/tmp/a.sock" :h "localhost" :p 7888}]]
    (testing (str "explicit socket conflicts with explicit TCP: " opts)
      (with-endpoint-stubs {}
        {'resolve-port (fn [& _] (throw (ex-info "Should reject before port discovery" {})))}
        #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?i)(socket.*(-h|-p)|(-h|-p).*socket)"
                               (call-brepl 'resolve-endpoint opts nil)))))))

(deftest socket-bypasses-port-discovery-test
  (let [forbidden (fn [& _] (throw (ex-info "Unexpected TCP port lookup" {})))]
    (with-endpoint-stubs {"BREPL_SOCKET" "/tmp/only-socket.sock" "BREPL_PORT" "broken"}
      {'read-nrepl-port forbidden 'find-nrepl-port-in-parents forbidden}
      #(with-redefs-fn {(ns-resolve 'brepl.lib.discovery 'discover-nrepl-port) forbidden}
         (fn []
           (doseq [file [nil "nested/file.clj"]]
             (is (= {:socket "/tmp/only-socket.sock"}
                    (call-brepl 'resolve-endpoint {} file)))))))))

(defn- decode [value]
  (walk/postwalk #(if (bytes? %) (String. ^bytes % "UTF-8") %) value))

(defn- with-fake-server
  "One local connection, real bencode, matching IDs, and separate value/done frames.
   Closing the listener/channel and cancelling the worker bounds failed tests."
  [transport f]
  (with-temp-dir
    (fn [dir]
      (with-open [listener (if (= transport :unix)
                            (ServerSocketChannel/open StandardProtocolFamily/UNIX)
                            (ServerSocketChannel/open))]
        (let [path (str dir "/nrepl.sock")
              address (if (= transport :unix)
                        (UnixDomainSocketAddress/of path)
                        (InetSocketAddress. "127.0.0.1" 0))
              _ (.bind listener address)
              endpoint (if (= transport :unix)
                         {:socket path}
                         {:host "127.0.0.1" :port (.getPort (.getLocalAddress listener))})
              accepted (atom nil)
              request (promise)
              worker (future
                       (try
                         (with-open [channel (.accept listener)]
                           (reset! accepted channel)
                           (let [in (PushbackInputStream. (Channels/newInputStream channel))
                                 out (Channels/newOutputStream channel)
                                 message (decode (bencode/read-bencode in))
                                 id (get message "id")]
                             (deliver request message)
                             (bencode/write-bencode out {"id" id "value" "42"})
                             (.flush out)
                             (bencode/write-bencode out {"id" id "status" ["done"]})
                             (.flush out)))
                         (catch Exception e (deliver request e))))]
          (try
            (f endpoint request dir)
            (let [finished (deref worker 2000 ::timeout)]
              (is (not= ::timeout finished) "Fake server completed its response"))
            (finally
              (.close listener)
              (when-let [channel @accepted] (.close channel))
              (future-cancel worker))))))))

(defn- received [request]
  (let [message (deref request 2000 ::timeout)]
    (is (map? message) (str "Expected a bencode request, got " message))
    (when (map? message) message)))

(def ^:private unix-support
  (delay
    (try
      (with-temp-dir
        (fn [dir]
          (with-open [listener (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
            (.bind listener (UnixDomainSocketAddress/of (str dir "/probe.sock"))))))
      {:available? true}
      (catch UnsupportedOperationException e {:reason (.getMessage e)})
      (catch java.net.SocketException e
        ;; Only skip actual platform/sandbox restrictions, not arbitrary bind failures.
        (if (re-find #"(?i)(not permitted|permission denied|not supported|unsupported)" (.getMessage e))
          {:reason (.getMessage e)}
          (throw e))))))

(defn- with-unix [f]
  (if (:available? @unix-support)
    (f)
    (binding [*out* *err*]
      (println "SKIP UNIX socket integration (bind unavailable):" (:reason @unix-support)))))

(deftest socket-client-signatures-test
  (with-unix
    (fn []
      (testing "send-eval-message retains four arguments; opts socket ignores host/port"
        (with-fake-server :unix
          (fn [endpoint request _]
            (let [responses (call-brepl 'send-eval-message "invalid.invalid" nil "(+ 40 2)" endpoint)
                  message (received request)]
              (is (= "eval" (get message "op")))
              (is (= "(+ 40 2)" (get message "code")))
              (is (seq (get message "id")))
              (is (= ["42" nil] (map #(get % "value") (decode responses))))))))
      (testing "send-raw-message retains four arguments and preserves a caller ID"
        (with-fake-server :unix
          (fn [endpoint request _]
            (let [responses (call-brepl 'send-raw-message "invalid.invalid" nil
                                        "{\"op\" \"describe\" \"id\" \"caller-id\"}" endpoint)]
              (is (= {"op" "describe" "id" "caller-id"} (received request)))
              (is (= ["done"] (get (last (decode responses)) "status"))))))))))

(deftest socket-cli-eval-test
  (with-unix
    (fn []
      (doseq [source [:flag :environment]]
        (testing (str "eval over " source ", despite invalid port files/environment")
          (with-fake-server :unix
            (fn [{:keys [socket]} request dir]
              (spit (str dir "/.nrepl-port") "not-a-port")
              (let [env (cond-> {"BREPL_PORT" "also-not-a-port" "BREPL_HOST" "invalid.invalid"}
                          (= source :environment) (assoc "BREPL_SOCKET" socket))
                    args (concat (when (= source :flag) ["--socket" socket]) ["-e" "(+ 40 2)"])
                    result (apply run-cli dir env args)
                    message (received request)]
                (is (= 0 (:exit result)) (output result))
                (is (= "42\n" (:out result)))
                (is (= "eval" (get message "op")))
                (is (= "(+ 40 2)" (get message "code")))))))))))

(deftest socket-cli-file-and-raw-test
  (with-unix
    (fn []
      (testing "-f sends load-file evaluation over a relative socket path"
        (with-fake-server :unix
          (fn [_ request dir]
            (let [file (str dir "/example.clj")]
              (spit file "(+ 40 2)")
              (spit (str dir "/.nrepl-port") "broken")
              (let [result (run-cli dir {"BREPL_PORT" "broken"} "--socket" "nrepl.sock" "-f" file)
                    message (received request)]
                (is (= 0 (:exit result)) (output result))
                (is (= "42\n" (:out result)))
                (is (= "eval" (get message "op")))
                (is (= (str "(load-file " (pr-str file) ")") (get message "code"))))))))
      (testing "-m transmits a raw message and generates an ID"
        (with-fake-server :unix
          (fn [{:keys [socket]} request dir]
            (let [result (run-cli dir {"BREPL_SOCKET" socket} "-m" "{\"op\" \"describe\"}")
                  message (received request)]
              (is (= 0 (:exit result)) (output result))
              (is (str/includes? (:out result) "42"))
              (is (= "describe" (get message "op")))
              (is (seq (get message "id"))))))))))

(deftest socket-cli-errors-test
  (with-temp-dir
    (fn [dir]
      (doseq [tcp-args [["-h" "localhost"] ["-p" "7888"]]]
        (testing (str "CLI rejects explicit socket/TCP conflict " tcp-args)
          (let [result (apply run-cli dir {} (concat ["--socket" "missing.sock"] tcp-args ["-e" "42"]))]
            (is (= 1 (:exit result)) (output result))
            (is (re-find #"(?i)(cannot|conflict|combine)" (output result)))
            (is (str/includes? (output result) "--socket")))))
      (doseq [path ["missing.sock" "regular-file"]]
        (testing (str "socket connection failure is actionable: " path)
          (spit (str dir "/regular-file") "not a socket")
          (let [result (run-cli dir {"BREPL_PORT" "broken"} "--socket" path "-e" "42")]
            (is (= 1 (:exit result)) (output result))
            (is (str/includes? (output result) path))
            (is (not (str/includes? (output result) "NumberFormatException")))))))))

(defn- with-tcp [f]
  ;; Probe independently of brepl: some sandboxes allow bind but deny connect.
  (with-open [listener (ServerSocketChannel/open)]
    (.bind listener (InetSocketAddress. "127.0.0.1" 0))
    (let [port (.getPort (.getLocalAddress listener))
          probe (process/shell
                  {:dir "/tmp" :out :string :err :string :continue true :timeout 5000}
                  bb "--config" "/dev/null" "--classpath" "" "-e"
                  (str "(with-open [s (java.net.Socket. \"127.0.0.1\" " port ")] nil)"))]
      (if (and (not= 0 (:exit probe))
               (re-find #"(?i)(Operation not permitted|Permission denied)" (output probe)))
        (binding [*out* *err*]
          (println "SKIP TCP integration (independent connect probe denied by sandbox)"))
        (do (is (= 0 (:exit probe)) (output probe))
            (f))))))

(deftest tcp-regression-and-environment-override-test
  (with-tcp
    (fn []
      (testing "explicit -p still uses TCP even with BREPL_SOCKET set"
        (with-fake-server :tcp
          (fn [{:keys [port]} request dir]
            (let [result (run-cli dir {"BREPL_SOCKET" (str dir "/missing.sock")
                                      "BREPL_HOST" "127.0.0.1"}
                                  "-p" port "-e" "(+ 40 2)")]
              (is (= 0 (:exit result)) (output result))
              (is (= "42\n" (:out result)))
              (is (= "(+ 40 2)" (get (received request) "code")))))))
      (testing "explicit -h overrides environment socket while BREPL_PORT supplies TCP port"
        (with-fake-server :tcp
          (fn [{:keys [port]} request dir]
            (let [result (run-cli dir {"BREPL_SOCKET" (str dir "/missing.sock")
                                      "BREPL_PORT" (str port)}
                                  "-h" "127.0.0.1" "-e" "42")]
              (is (= 0 (:exit result)) (output result))
              (is (= "42\n" (:out result)))
              (is (= "eval" (get (received request) "op"))))))))))

(deftest hook-environment-socket-selection-test
  (with-temp-dir
    (fn [dir]
      (let [file (str dir "/hook.clj")
            socket (str dir "/hook.sock")
            calls (atom [])
            finish (fn [& _] (throw (ex-info "Hook completed" {::completed true})))
            forbidden (fn [& _] (throw (ex-info "Hook attempted TCP discovery" {})))
            eval-file (fn [host port path opts]
                        (swap! calls conj [host port path opts])
                        {:has-error? false :processed {:out [] :values ["42"]}})]
        (spit file "(+ 40 2)")
        (doseq [handler ['handle-eval 'handle-eca-eval]]
          (testing (str handler " uses BREPL_SOCKET without a TCP endpoint")
            (reset! calls [])
            (with-endpoint-stubs {"BREPL_SOCKET" socket "BREPL_PORT" "broken"}
              {'resolve-port forbidden 'resolve-host forbidden
               'eval-file eval-file 'balance-file! (constantly nil)
               'parse-hook-input (constantly {:session_id "socket-unit-test"})
               'get-eca-post-tool-input (constantly [file {}])
               'allow-hook finish 'eca-allow finish}
              #(with-redefs-fn
                 {(ns-resolve 'brepl.lib.file-tracker 'detect-changes) (constantly [file])
                  (ns-resolve 'brepl.lib.file-tracker 'snapshot!) (fn [& _])
                  (ns-resolve 'brepl.lib.discovery 'discover-nrepl-port) forbidden}
                 (fn []
                   (let [completion (try (call-brepl handler []) nil
                                         (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                     (is (= {::completed true} completion))
                     (is (= [[nil nil file {:socket socket :hook true}]] @calls))))))))))))

(defn- stop-hooks-var [name]
  (or (ns-resolve 'brepl.lib.stop-hooks name)
      (throw (ex-info (str "Missing stop-hooks var " name) {}))))

(deftest stop-hook-socket-and-unavailable-server-test
  (let [socket "/tmp/stop-hook.sock"
        forbidden (fn [& _] (throw (ex-info "Stop hook attempted TCP discovery" {})))
        requests (atom [])]
    (doseq [[label evaluation expected]
            [["successful evaluation"
              {:has-error? false :processed {:out ["hello"] :values ["42"]}}
              {:success? true :output "hello\n42" :error nil}]
             ["structured unavailable socket (no TCP-specific error text)"
              {:has-error? true :connection-error? true
               :processed {:ex "No such file or directory"}}
              {:success? false :output "" :no-server? true}]
             ["ordinary evaluation failure is not an unavailable server"
              {:has-error? true :processed {:ex "ArithmeticException"}}
              {:success? false :output "" :error "ArithmeticException"}]]]
      (testing label
        (reset! requests [])
        (with-bindings {(stop-hooks-var '*resolve-socket-fn*) (constantly socket)
                        (stop-hooks-var '*resolve-port-fn*) forbidden
                        (stop-hooks-var '*resolve-host-fn*) forbidden
                        (stop-hooks-var '*nrepl-eval-fn*)
                        (fn [host port code opts]
                          (swap! requests conj [host port code opts])
                          evaluation)}
          (let [result ((stop-hooks-var 'execute-repl-hook)
                        {:code '(+ 40 2) :timeout 2 :required? true})]
            (is (= expected (select-keys result (keys expected))))
            (is (= [[nil nil "(+ 40 2)" {:hook true :socket socket}]] @requests))
            (if (:connection-error? evaluation)
              (is (str/includes? (:error result) "nREPL server is not running"))
              (is (not (:no-server? result))))))))))

(deftest connection-closes-on-response-errors-test
  (let [closed? (atom false)]
    (with-redefs-fn
      {(brepl-var 'open-connection)
       (fn [& _]
         {:connection (reify java.io.Closeable (close [_] (reset! closed? true)))
          :in (PushbackInputStream. (java.io.ByteArrayInputStream. (byte-array 0)))
          :out (java.io.ByteArrayOutputStream.)})}
      (fn []
        (is (thrown? Exception
                     (call-brepl 'send-eval-message nil nil "42" {:socket "/tmp/mock.sock"})))
        (is @closed? "Transport closes even when reading a response fails")))))

(deftest hook-evaluation-structured-connection-error-test
  (let [socket "/tmp/unavailable-hook.sock"]
    (with-redefs-fn
      {(brepl-var 'open-connection)
       (fn [host port opts]
         (is (nil? host))
         (is (nil? port))
         (is (= socket (:socket opts)))
         (throw (java.io.IOException. "No such file or directory")))}
      (fn []
        (let [result (call-brepl 'eval-expression nil nil "42" {:socket socket :hook true})]
          (is (true? (:has-error? result)))
          (is (true? (:connection-error? result)))
          (is (str/includes? (get-in result [:processed :ex]) socket))
          (is (str/includes? (get-in result [:processed :ex]) "No such file or directory")))))))
