#!/usr/bin/env bash
# Integracao de starvation (D-33/D-37): agente real + kill abrupto, sem shutdown limpo.
# Cenarios:
#  - sleep: parallel() + Thread.sleep longo -> confirmado BLOCKED_ALL.
#  - nativeio: parallel() + socket read bloqueante (RUNNABLE, topo nativo) -> confirmado;
#    regressao da limitacao observada no run1 (I/O nativo fora de blockedSamples).
#  - cpu-then-nativeio: fase CPU longa (consome a sondagem inicial) e depois socket no
#    mesmo periodo de pool cheio -> confirmado (sondagem periodica, nao one-shot).
#  - cpu-full: parallel() em CPU pura -> nenhum episodio, gate PASS.
#  - selector: parallel() bloqueado em Selector.select -> confirmado (WEPoll/EPoll/KQueue).
# Valida campos aditivos, confirmacao por sampler, kind BLOCKED_ALL e gate padrao.
set -euo pipefail

if [ "$#" -lt 1 ]; then
  echo "usage: $0 <jdk-home> [out-dir]" >&2
  exit 2
fi
JDK_HOME="$1"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
OUT_DIR="${2:-${TMPDIR:-/tmp}/cpd-starvation-integration}"
mkdir -p "$OUT_DIR/classes"

JAVA="$JDK_HOME/bin/java"
JAVAC="$JDK_HOME/bin/javac"
if [ ! -x "$JAVA" ] || [ ! -x "$JAVAC" ]; then
  echo "JDK not found or incomplete: $JDK_HOME" >&2
  exit 3
fi

MVN="${MVN:-./mvnw}"
if [ ! -f "$MVN" ]; then MVN="mvn"; fi
if [ "${SKIP_BUILD:-false}" != "true" ]; then
  JAVA_HOME="$JDK_HOME" "$MVN" -q -B -DskipTests package
fi

PROJECT_VERSION="$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' "$ROOT/pom.xml" | head -1 | tr -d '\r')"
AGENT_JAR="$ROOT/agent/target/commonpool-doctor-agent-$PROJECT_VERSION.jar"
CLI_JAR="$ROOT/cli/target/commonpool-doctor-cli-$PROJECT_VERSION.jar"
[ -f "$AGENT_JAR" ] || { echo "FAIL: agent jar ausente: $AGENT_JAR" >&2; exit 4; }
[ -f "$CLI_JAR" ] || { echo "FAIL: cli jar ausente: $CLI_JAR" >&2; exit 4; }

if command -v cygpath >/dev/null 2>&1; then
  SEP=';'
  CLI_CP="$(cygpath -w "$CLI_JAR")"
  AGENT_CP="$(cygpath -w "$AGENT_JAR")"
  winpath() { cygpath -w "$1"; }
else
  SEP=':'
  CLI_CP="$CLI_JAR"
  AGENT_CP="$AGENT_JAR"
  winpath() { printf '%s' "$1"; }
fi

fail() { echo "FAIL: $*" >&2; exit 1; }

# Encerra o app: kill -9 pelo PID MSYS; no Windows, se falhar, usa o WinPID real
# (/proc/<pid>/winpid) para o taskkill — nunca passar o PID MSYS ao taskkill.
kill_app() {
  local pid="$1"
  if kill -9 "$pid" 2>/dev/null; then
    return 0
  fi
  if [ -r "/proc/$pid/winpid" ] && command -v taskkill >/dev/null 2>&1; then
    taskkill //F //PID "$(cat "/proc/$pid/winpid")" >/dev/null 2>&1 || true
  fi
  return 0
}

wait_marker() {
  local marker="$1" file="$2" pid="$3"
  local tries=0
  while [ "$tries" -lt 100 ]; do
    if grep -q "^$marker" "$file" 2>/dev/null; then
      return 0
    fi
    if ! kill -0 "$pid" 2>/dev/null; then
      return 1
    fi
    sleep 0.2
    tries=$((tries + 1))
  done
  return 1
}

cat > "$OUT_DIR/StarvationApp.java" <<'JAVA'
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/** Dispara parallel() no commonPool com sleep longo (sem retorno). */
public class StarvationApp {
    static final AtomicBoolean STARTED = new AtomicBoolean();

    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "app-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.schedule(() -> {
            long sum = IntStream.range(0, n).parallel().mapToLong(i -> {
                if (STARTED.compareAndSet(false, true)) {
                    System.out.println("BLOCKING");
                    System.out.flush();
                }
                try {
                    Thread.sleep(60000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return i;
            }).sum();
            System.out.println("sum=" + sum);
        }, 200, TimeUnit.MILLISECONDS);
        System.out.println("READY");
        System.out.flush();
        Thread.sleep(60000L);
    }
}
JAVA

cat > "$OUT_DIR/NativeIoApp.java" <<'JAVA'
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/** Dispara parallel() no commonPool com leitura bloqueante de socket (RUNNABLE nativo). */
public class NativeIoApp {
    static final AtomicBoolean STARTED = new AtomicBoolean();

    static void readBlocking(Socket s) {
        try {
            s.getInputStream().read();
        } catch (Exception ignored) {
            // socket fechado no fim
        }
    }

    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        ServerSocket server = new ServerSocket(0, n * 2, InetAddress.getLoopbackAddress());
        List<Socket> held = new ArrayList<>();
        Thread acceptor = new Thread(() -> {
            try {
                while (true) {
                    held.add(server.accept()); // nunca escreve: o cliente fica preso no read
                }
            } catch (Exception ignored) {
                // servidor fechado
            }
        }, "app-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
        int port = server.getLocalPort();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "app-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.schedule(() -> {
            long sum = IntStream.range(0, n).parallel().mapToLong(i -> {
                if (STARTED.compareAndSet(false, true)) {
                    System.out.println("BLOCKING");
                    System.out.flush();
                }
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
                    readBlocking(s);
                } catch (Exception ignored) {
                    // fim
                }
                return i;
            }).sum();
            System.out.println("sum=" + sum);
        }, 200, TimeUnit.MILLISECONDS);
        System.out.println("READY");
        System.out.flush();
        Thread.sleep(60000L);
    }
}
JAVA

cat > "$OUT_DIR/CpuThenIoApp.java" <<'JAVA'
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/** CPU longa no commonPool e depois I/O nativo no mesmo periodo de pool cheio. */
public class CpuThenIoApp {
    static final AtomicBoolean STARTED = new AtomicBoolean();

    static void cpuBurn(long millis) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        long x = 1;
        while (System.nanoTime() < end) {
            for (int i = 0; i < 100000; i++) {
                x = x * 31 + 17;
            }
            if (x == 0) {
                System.out.println(x);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        ServerSocket server = new ServerSocket(0, n * 2, InetAddress.getLoopbackAddress());
        List<Socket> held = new ArrayList<>();
        Thread acceptor = new Thread(() -> {
            try {
                while (true) {
                    held.add(server.accept()); // nunca escreve
                }
            } catch (Exception ignored) {
                // servidor fechado
            }
        }, "app-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
        int port = server.getLocalPort();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "app-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.schedule(() -> {
            long sum = IntStream.range(0, n).parallel().mapToLong(i -> {
                cpuBurn(1600L);
                if (STARTED.compareAndSet(false, true)) {
                    System.out.println("BLOCKING");
                    System.out.flush();
                }
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
                    s.getInputStream().read();
                } catch (Exception ignored) {
                    // fim
                }
                return i;
            }).sum();
            System.out.println("sum=" + sum);
        }, 200, TimeUnit.MILLISECONDS);
        System.out.println("READY");
        System.out.flush();
        Thread.sleep(60000L);
    }
}
JAVA

cat > "$OUT_DIR/CpuFullApp.java" <<'JAVA'
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/** parallel() em CPU pura: saturacao sem bloqueio; nao deve gerar episodio. */
public class CpuFullApp {
    static final AtomicBoolean STARTED = new AtomicBoolean();

    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "app-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.schedule(() -> {
            long sum = IntStream.range(0, n).parallel().mapToLong(i -> {
                if (STARTED.compareAndSet(false, true)) {
                    System.out.println("BLOCKING");
                    System.out.flush();
                }
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                long x = 1;
                while (System.nanoTime() < end) {
                    for (int k = 0; k < 100000; k++) {
                        x = x * 31 + 17;
                    }
                    if (x == 0) {
                        System.out.println(x);
                    }
                }
                return i;
            }).sum();
            System.out.println("sum=" + sum);
        }, 200, TimeUnit.MILLISECONDS);
        System.out.println("READY");
        System.out.flush();
        Thread.sleep(60000L);
    }
}
JAVA

cat > "$OUT_DIR/SelectorApp.java" <<'JAVA'
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SelectionKey;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/** parallel() bloqueado em Selector.select (WEPoll.wait / EPoll.wait / KQueue.poll). */
public class SelectorApp {
    static final AtomicBoolean STARTED = new AtomicBoolean();

    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "app-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.schedule(() -> {
            long sum = IntStream.range(0, n).parallel().mapToLong(i -> {
                if (STARTED.compareAndSet(false, true)) {
                    System.out.println("BLOCKING");
                    System.out.flush();
                }
                try (Selector sel = Selector.open();
                     ServerSocketChannel ssc = ServerSocketChannel.open()) {
                    ssc.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
                    ssc.configureBlocking(false); // exigido por register antes do select
                    ssc.register(sel, SelectionKey.OP_ACCEPT);
                    sel.select(60000L); // ninguem conecta: fica no poll/wait nativo
                } catch (Exception ignored) {
                    // fim
                }
                return i;
            }).sum();
            System.out.println("sum=" + sum);
        }, 200, TimeUnit.MILLISECONDS);
        System.out.println("READY");
        System.out.flush();
        Thread.sleep(60000L);
    }
}
JAVA
"$JAVAC" -d "$OUT_DIR/classes" "$OUT_DIR/StarvationApp.java" "$OUT_DIR/NativeIoApp.java" \
  "$OUT_DIR/CpuThenIoApp.java" "$OUT_DIR/CpuFullApp.java" "$OUT_DIR/SelectorApp.java"

run_scenario() {
  local name="$1" main_class="$2" expect="$3" stack_pattern="${4:-}"
  local dir="$OUT_DIR/$name"
  mkdir -p "$dir"
  rm -f "$dir/agent.jfr" "$dir/agent.jfr.tmp" "$dir/report.json" "$dir/report.txt" \
        "$dir/gate-default.txt" "$dir/gate-allow.txt" "$dir/gate-default.err" "$dir/gate-allow.err" \
        "$dir/app.out" "$dir/app.err"
  local dir_win classpath jfr_win
  dir_win="$(winpath "$dir")"
  classpath="$CLI_CP${SEP}$AGENT_CP"
  jfr_win="$dir_win/agent.jfr"

  # parallelism fixo: o teste nao pode depender dos vCPUs do host/runner (2 vCPUs
  # dariam parallelism=1 e o sampler fica desligado; hosts grandes exigiriam mais workers).
  "$JAVA" -Xmx256m -Djava.util.concurrent.ForkJoinPool.common.parallelism=4 \
    "-javaagent:$AGENT_CP=jfr.file=$jfr_win,jfr.dumpPeriod=200ms,starvation.interval=100ms,starvation.minDuration=400ms,starvation.maxEventInterval=400ms" \
    -cp "$(winpath "$OUT_DIR/classes")" "$main_class" 8 > "$dir/app.out" 2> "$dir/app.err" &
  local app_pid=$!

  wait_marker READY "$dir/app.out" "$app_pid" || {
    kill_app "$app_pid"
    wait "$app_pid" 2>/dev/null || true
    fail "$name: app nao iniciou (READY ausente); stderr=$(cat "$dir/app.err" 2>/dev/null || true)"
  }
  # O app imprime BLOCKING dentro do lambda, quando o trabalho bloqueante realmente comeca.
  wait_marker BLOCKING "$dir/app.out" "$app_pid" || {
    kill_app "$app_pid"
    wait "$app_pid" 2>/dev/null || true
    fail "$name: app nao entrou no bloqueio (BLOCKING ausente); stderr=$(cat "$dir/app.err" 2>/dev/null || true)"
  }
  # Episodio ativo por ~3 s (minDuration 400ms, intervalo 100ms, dump 200ms).
  sleep 3
  kill_app "$app_pid"
  wait "$app_pid" 2>/dev/null || true

  local tries=0
  while [ "$tries" -lt 50 ] && [ ! -s "$dir/agent.jfr" ]; do
    sleep 0.1
    tries=$((tries + 1))
  done
  [ -s "$dir/agent.jfr" ] || fail "$name: agent.jfr vazio/ausente"

  "$JAVA" -cp "$classpath" dev.commonpooldoctor.cli.Main report "$jfr_win" --requests -o "$dir_win/report.txt"
  "$JAVA" -cp "$classpath" dev.commonpooldoctor.cli.Main report "$jfr_win" --requests --format json -o "$dir_win/report.json"

  set +e
  "$JAVA" -cp "$classpath" dev.commonpooldoctor.cli.Main gate "$jfr_win" > "$dir/gate-default.txt" 2> "$dir/gate-default.err"
  local gate_default=$?
  "$JAVA" -cp "$classpath" dev.commonpooldoctor.cli.Main gate "$jfr_win" --allow-starvation > "$dir/gate-allow.txt" 2> "$dir/gate-allow.err"
  local gate_allow=$?
  set -e

  if [ "$expect" = "cpu" ]; then
    grep -q '"starvationEpisodes": 0' "$dir/report.json" || fail "$name: CPU pura nao deveria gerar episodio"
    grep -q '"starvationConfirmed": 0' "$dir/report.json" || fail "$name: starvationConfirmed != 0"
    grep -q '"starvationCandidates": 0' "$dir/report.json" || fail "$name: starvationCandidates != 0"
    [ "$gate_default" -eq 0 ] || {
      cat "$dir/gate-default.err" >&2 || true
      fail "$name: gate padrao deveria passar (exit 0) em CPU pura, veio $gate_default"
    }
    grep -q 'gate: PASS' "$dir/gate-default.txt" || fail "$name: gate padrao sem gate: PASS"
    [ "$gate_allow" -eq 0 ] || fail "$name: gate --allow-starvation deveria passar (exit 0), veio $gate_allow"
    echo "OK: [$name] CPU pura sem episodio, gate padrao PASS (rc 0)"
    return 0
  fi

  grep -q '"starvationConfirmed": 1' "$dir/report.json" || fail "$name: starvationConfirmed != 1"
  grep -q '"starvationCandidates": 0' "$dir/report.json" || fail "$name: starvationCandidates != 0"
  grep -q '"confirmationSource": "sampler"' "$dir/report.json" || fail "$name: confirmationSource != sampler"
  grep -q '"kind": "BLOCKED_ALL"' "$dir/report.json" || fail "$name: kind esperado BLOCKED_ALL"
  grep -qE '"samples": [1-9][0-9]*' "$dir/report.json" || fail "$name: samples == 0"
  grep -qE '"blockedSamples": [1-9][0-9]*' "$dir/report.json" || fail "$name: blockedSamples == 0"
  # blockedStacks e uma string JSON com linhas separadas por \n: casa em qualquer posicao
  # (a ordem das pilhas nao e deterministica) e exige o frame de bloqueio esperado.
  grep -qE "$stack_pattern" "$dir/report.json" || {
    grep -o '"blockedStacks": "[^"]*"' "$dir/report.json" >&2 || true
    fail "$name: blockedStacks sem o padrao esperado ($stack_pattern)"
  }
  grep -q '"requestContext": "none"' "$dir/report.json" || fail "$name: requestContext esperado none"
  grep -q 'fonte=sampler' "$dir/report.txt" || fail "$name: texto sem fonte=sampler"
  [ "$gate_default" -eq 1 ] || {
    cat "$dir/gate-default.err" >&2 || true
    fail "$name: gate padrao deveria falhar (exit 1), veio $gate_default"
  }
  grep -q 'FAIL  starvationConfirmed:' "$dir/gate-default.txt" || fail "$name: gate padrao sem linha starvationConfirmed"
  grep -q 'gate: FAIL' "$dir/gate-default.txt" || fail "$name: gate padrao sem gate: FAIL"
  [ "$gate_allow" -eq 0 ] || fail "$name: gate --allow-starvation deveria passar (exit 0), veio $gate_allow"
  grep -q 'commonpool-doctor report' "$dir/gate-allow.txt" || fail "$name: --allow-starvation nao voltou ao comportamento antigo"

  echo "OK: [$name] starvation confirmada, kind BLOCKED_ALL, gate padrao FAIL (rc 1), --allow-starvation PASS (rc 0)"
}

# sleep: parallel()+Thread.sleep; bloqueio em andamento com tarefa parcial.
run_scenario sleep StarvationApp confirmed 'commonPool-worker-[0-9]+\|java\.lang\.Thread\.sleep'
grep -qE '"partialTasks": [1-9]' "$OUT_DIR/sleep/report.json" || fail "sleep: partialTasks == 0"
# nativeio: parallel()+socket read em RUNNABLE nativo; regressao da limitacao do run1.
run_scenario nativeio NativeIoApp confirmed 'commonPool-worker-[0-9]+\|[^"]*(socketRead|SocketDispatcher\.read|read0)'
# cpu-then-nativeio: CPU longa consome a sondagem inicial; I/O nativo depois no mesmo pool cheio.
run_scenario cpu-then-nativeio CpuThenIoApp confirmed 'commonPool-worker-[0-9]+\|[^"]*(socketRead|SocketDispatcher\.read|read0)'
# selector: Selector.select bloqueado (WEPoll no Windows, EPoll no Linux, KQueue.poll no macOS).
run_scenario selector SelectorApp confirmed 'commonPool-worker-[0-9]+\|sun\.nio\.ch\.(WEPoll|EPoll|KQueue)\.(wait|poll)'
# cpu-full: CPU pura nao gera episodio nem confirma starvation.
run_scenario cpu-full CpuFullApp cpu

echo "OK: integracao starvation (sleep + nativeio + cpu-then-nativeio + selector + cpu-full, kill abrupto) validada em $OUT_DIR"
grep -E 'starvationEpisodes|starvationConfirmed|partialTasks|confirmationSource' "$OUT_DIR/sleep/report.json" | head -3 || true
cat "$OUT_DIR/sleep/gate-default.txt"
cat "$OUT_DIR/nativeio/gate-default.txt"