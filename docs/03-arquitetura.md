# 03 · Arquitetura

## 1. Visão de módulos

```
commonpool-doctor/                (multi-módulo Maven ou Gradle)
├── bootstrap/            → jar minúsculo, SEM dependências, vai para o Bootstrap ClassLoader
│     TraceSnapshot, Bridge, Sentinel
├── agent/                → agente Java (premain + agentmain), shaded/relocado
│     Premain, Transformer, FieldAdvice / MapAdvice, Integrations (MDC/OTel), Sampler, JfrConfig
├── cli/                  → report / gate / merge (sem agente, só lê JFR)
├── junit/                → extensão JUnit 5 (M2)
└── demo/                 → app com endpoints que bloqueiam (e que não bloqueiam) para M1
```

Artefatos publicados:

| Artefato | Conteúdo | Quem usa |
|---|---|---|
| `commonpool-doctor-agent` | agente + bootstrap embutido (extraído em runtime) + Byte Buddy relocado | JVM em produção (`-javaagent`) |
| `commonpool-doctor-cli` | CLI `report`, `gate`, `merge` | CI, análise de incidente |
| `commonpool-doctor-bootstrap` | só as classes de bootstrap | classpath do agente; nunca no app |
| `commonpool-doctor-junit` | extensão de teste | testes (M2) |

## 2. Layout de ClassLoaders (o desenho que evita NoClassDefFoundError)

```
┌──────────────────────────── Bootstrap ClassLoader (C++) ─────────────────────────────┐
│  java.util.concurrent.ForkJoinTask  ──(bytecode instrumentado, advice inlined)──┐    │
│        │ getfield/putfield do campo $cpd$ctx (tipo: Object)                     │    │
│        ▼                                                                         │    │
│  [Bridge]  ── estático, tipos JDK apenas (Object, String, ThreadLocal, Supplier,  │    │
│              Function, AutoCloseable). Campos volatile preenchidos depois.       │    │
│  [TraceSnapshot] ── record final, 4 Strings + Object (contexto OTel opaco).       │    │
│  [Sentinel.EMPTY] ── objeto único que significa "capturado, sem request".         │    │
└───────────────────────────────────▲──────────────────────────────────────────────┘    │
                                    │ (appendToBootstrapClassLoaderSearch: jar como     │
                                    │  arquivo real; lookup do tipo: bootstrap)          │
┌────────────────────────── System / App ClassLoader ───────────────────────────────┐   │
│  commonpool-doctor-agent (Byte Buddy relocado, integrações, sampler, JFR)            │   │
│    └─ preenche Bridge.boundaryCapture   = Supplier<Object> (lê MDC → OTel → snapshot)│
│    └─ preenche Bridge.appContextAttacher = Function<Object, AutoCloseable>            │
│  SLF4J MDC / OTel API (opcionais, carregados via reflexão pelo agente)               │
│  Aplicação                                                                            │
└───────────────────────────────────────────────────────────────────────────────────────┘
```

**Regras do bridge (bootstrap):**
- Não importa nada fora de `java.base`. Nenhum tipo do agente, de OTel, de SLF4J.
- `TraceSnapshot` é uma classe/record final com `String requestId, traceId, spanId, endpoint` e `Object otelContext` (opaco, só preenchido quando a propagação OTel está ligada). Imutável.
- Todo método do bridge é `public static`, roda em `try/catch (Throwable)` e tem guarda de reentrância (`GUARD`).
- O bridge é carregado pelo bootstrap **antes** de o `ForkJoinTask` instrumentado executar; a resolução dos métodos do bridge acontece na primeira execução do advice, por isso o jar precisa já estar no bootstrap nesse momento.

**Regras do agente (app classloader):**
- O agente nunca é referenciado pelo bytecode do `ForkJoinTask`. Ele apenas preenche `volatile`s do bridge (via `MethodHandles`/reflexão em tempo de inicialização).
- O agente é responsável por capturar/restaurar MDC/OTel — por isso a integração vive aqui, não no bootstrap.
- O agente embute o jar do bootstrap como recurso e o extrai para um arquivo temporário (ou usa `bootstrapJar=` explícito) e chama `appendToBootstrapClassLoaderSearch`. O arquivo extraído é **um jar real** (não pode ser diretório).

## 3. Decisões de arquitetura (ADRs resumidos)

| # | Decisão | Motivo | Alternativa descartada |
|---|---|---|---|
| D1 | Agente Java com `-javaagent`; Attach API suportado em modo degradado | único lugar onde todos os `fork`/`doExec` passam; attach é uso real | instrumentação via API da lib (muda código, não cobre libs) |
| D2 | **Injeção de campo** em `ForkJoinTask` quando a classe é definida pela primeira vez; **mapa fraco** quando já carregada | campo = 1 `getfield`/`putfield`, sem contenção, sem vazamento; mapa = único caminho em retransformação | usar sempre mapa (contenção em milhões de forks) ou sempre campo (impossível em attach) |
| D3 | Bridge bootstrap com tipos JDK; integrações no app loader | evita `NoClassDefFoundError`/`IllegalAccessError` no boot | ByteBuddy `Advice` chamando classes do agente (falha) |
| D4 | Eventos próprios em **JFR** + leitura por `jdk.jfr.consumer` | zero backend, custo baixo quando desligado, arquivo portável, ferramentas existentes (JMC, jfrq, jafar) leem | OTLP/Prometheus (vira APM), logs (caros), arquivo binário próprio (reinventar JFR) |
| D5 | Byte Buddy para o advice / ASM para o caminho de campo | `Advice` inlined é simples e rápido; para o campo e o transformer cru, ASM/ByteBuddy `DynamicType` dão controle do `classBeingRedefined` | ASM puro em tudo (mais código, mais risco de verifier) ou ByteBuddy AgentBuilder (não decide field vs map por `classBeingRedefined` com facilidade) |
| D6 | Snapshot imutável compartilhado por referência; `EMPTY` vs `null` | alocação só na raiz; herança O(1); `EMPTY` evita recapturar em tarefas sem request | copiar mapa MDC no fork (caro), `ThreadLocal` herdável (o commonPool não herda) |
| D7 | Atribuição só com **overlap temporal** thread+tarefa | nunca culpar o request errado; é a promessa central | atribuir pelo último request visto no worker (chute) |
| D8 | MDC/OTel **off por padrão**; propagação é opt-in | custo e risco de reentrância; atribuição não precisa mutar MDC | aplicar sempre (quebra logs de tarefas sem contexto e custa caro) |
| D9 | Baseline JDK 17 (LTS); testar 21, 25, 26 | `RecordingStream`/`FlightRecorder` API exigem 14+; 17 é o LTS adotado | JDK 11 (sem `jdk.jfr.consumer` moderno) |
| D10 | Sem relocação do bootstrap jar; agente inteiro com shading | conflito de versão de Byte Buddy é o risco clássico de agente | dependências normais no classpath do app |

## 4. Modos de operação

```
modo FIELD (preferido)                 modo MAP (degradado)
─────────────────────────────────      ────────────────────────────────────────────
- javaagent premain                    - Agente anexado via Attach API (ou
- ForkJoinTask ainda não carregada       ForkJoinTask já carregada no premain)
- field $cpd$ctx injetado no             - impossível adicionar campo (JVM proíbe)
  carregamento (classBeingRedefined      - contexto em TaskContextMap:
  == null)                                 identidade + WeakReference + ReferenceQueue
- fork: 1 getfield + 1 putfield          - fork: lookup/publish no mapa (com contenção
- doExec: 1 getfield                        por listra; pior sob milhões de forks)
- reinitialize: 1 putfield = null        - doExec/reinitialize: lookup/remove
- custo ~0, sem vazamento                - custo maior; vazamento evitado por WeakRef + limpeza
```

O modo é decidido **por transformação**, não por configuração: no `ClassFileTransformer`, `classBeingRedefined == null` ⇒ a classe está sendo definida agora, então o campo pode ser adicionado (FIELD). Se a classe já está carregada, só corpo de método muda (MAP). Se a transformação de campo falhar por qualquer motivo, o transformer cai para o advice MAP (nunca deixa uma classe com advice FIELD sem o campo). O modo ativo é registrado:

- no banner do agente (uma linha em stderr/stdout, só com `-Dcommonpool.doctor.verbose=true`? default: log via JUL em INFO **uma vez**);
- no evento JFR `CpDAgentInfo` (modo, versão, JDK, thresholds, features) para o relatório exibir.

## 5. Fluxo de dados

```
[request thread]                                    [worker do commonPool]
  stream terminal op
    └─ ForkJoinTask.fork() ──advice──► Bridge.currentForFork()
                                         │ CURRENT (TL) vazio?
                                         │  → boundaryCapture.get()  (MDC/OTel → Snapshot S)
                                         │  → senão EMPTY
                                         ▼
                                 task.$cpd$ctx = S (ou EMPTY, se primeiro)
    └─ (work-stealing) ──────────────────────────────► ForkJoinTask.doExec()
                                                          ├─ Bridge.enter(task.$cpd$ctx)
                                                          │    prev = CURRENT.get()
                                                          │    CURRENT.set(S)
                                                          │    [se propagate] applyAppContext(S) → scope
                                                          ├─ exec()  ← app roda; fork() filhos herdam S via CURRENT
                                                          │    └─ bloqueia? ── evento JFR do JDK (ThreadPark/SocketRead/…)
                                                          └─ finally: Bridge.exit(prev, scope)
                                                               CURRENT.set(prev); scope.close()
    └─ fork() dos filhos: $cpd$ctx = S (referência, sem leitura de MDC)
```

Depois, **offline** (CLI) ou no `observe` (M3):

```
JFR (um arquivo)                             commonpool-doctor-cli
─────────────────────────────                ─────────────────────────────────────────────
jdk.ThreadPark / SocketRead / FileRead /    1. indexa intervalos de tarefa por thread (pilha)
JavaMonitorEnter / ThreadSleep / …          2. casa cada evento de bloqueio com o intervalo
jdk.ExecutionSample (opcional, p/ stack)       mais interno que o contém (thread + tempo)
CpDTaskExec      (tarefa: begin/end,       3. descarta intervalos sem worker do pool
                  snapshot, classe, pool)   4. agrega por (endpoint, stack-assinatura)
CpDStarvation    (episódio: active, queued, steal, parallelism — emitido pelo sampler)
CpDAgentInfo     (config + modo)
CpDBlock         (reservado: modo hook, M3 — emitido pelo agente quando o
                  método bloqueante retorna; no M1 o bloqueio vem só do JFR do JDK)
```

> **Por que o join temporal no CLI e não no agente?** O agente só grava os **intervalos de execução de tarefa** (o JFR não tem isso) e a configuração; os eventos de bloqueio são os do próprio JFR do JDK. Toda a correlação é determinística e offline, o que mantém o caminho quente mínimo e permite reanalisar o mesmo dump com versões novas do CLI. No `observe` (M3), o mesmo algoritmo roda sobre `RecordingStream`.

## 6. Configuração (superfície pública)

Precedência: argumentos do agente (`-javaagent:...jar=chave=valor,chave=valor`) > system properties `-Dcommonpool.doctor.*` > defaults.

| Chave | Default | Descrição |
|---|---|---|
| `enabled` | `true` | desliga tudo (útil para testar custo) |
| `mode` | `auto` | `auto` (FIELD se possível), `field`, `map` (força degradado; útil para testes) |
| `jfr.file` | `commonpool-doctor.jfr` | arquivo de saída (relativo ao diretório da JVM) |
| `jfr.maxSize` | `256MiB` | tamanho máximo do chunk/gravação |
| `jfr.maxAge` | `6h` (produção) / `30m` (default de dev) | retenção de dados |
| `block.threshold` | `10ms` | duração mínima de um evento de bloqueio do JDK para ser considerado |
| `pool.scope` | `common` | `common` (só commonPool) ou `all` (qualquer ForkJoinPool) |
| `propagate` | `off` | `off`, `mdc`, `otel`, `all` — aplica MDC/OTel no worker (ver doc 05 §5) |
| `propagate.clearOnEmpty` | `true` | em `propagate`, limpa MDC/OTel do worker para tarefas EMPTY |
| `mdc.requestId` | `requestId` | chave MDC (suporta lista separada por vírgula, primeira não-nula vence) |
| `mdc.traceId` | `traceId` | idem |
| `mdc.spanId` | `spanId` | idem |
| `mdc.endpoint` | `endpoint,http.route,uri` | idem |
| `otel.enabled` | `auto` | `auto` detecta `io.opentelemetry.context.Context` no app loader |
| `otel.endpointAttributes` | `http.route,url.path,http.target` | atributos do span para endpoint |
| `task.events` | `true` | emite `CpDTaskExec` (necessário para atribuição) |
| `task.eventMode` | `sample` | `sample` (tarefas com duração ≥ N ms ou com bloqueio; ver doc 06 §4), `all` (debug), `off` |
| `task.minDuration` | `0ms` (com `sample`: `block.threshold`) | idem |
| `starvation.enabled` | `true` | sampler do pool (M2) |
| `starvation.interval` | `250ms` | período de amostragem |
| `verbose` | `false` | banner/log de diagnóstico do agente em JUL |
| `bootstrapJar` | (embutido) | caminho de um bootstrap jar externo (resolver classpath/empacotamento) |

> As chaves finais precisam de congelamento na v0.1; qualquer mudança depois é breaking (documentar no README).

## 7. Dependências e build

- **bootstrap:** nenhuma. `--release 17`. Sem `module-info` (é carregado pelo bootstrap sem módulo nomeado; não deve declarar `module-info.class`).
- **agent:** Byte Buddy (`byte-buddy`, `byte-buddy-agent` só para testes), JUL (JDK). Shading + relocation de Byte Buddy (ex.: `dev.commonpooldoctor.shaded.net.bytebuddy`). Sem OTel/SLF4J/Reactor/Micrometer no POM em compile scope. `META-INF/MANIFEST.MF`: `Premain-Class`, `Agent-Class`, `Can-Retransform-Classes: true`, `Can-Redefine-Classes: false`.
- **cli:** só `jdk.jfr` + `java.base`. Sem dependências (JSON escrito à mão; leitura com `jdk.jfr.consumer.RecordingFile`).
- **testes:** JUnit 5, AssertJ (opcional), JMH (`jmh-core`), `byte-buddy-agent` para o harness de attach.

## 8. Threading e ciclo de vida do agente

- **premain:** registra o transformer **antes** de tocar em `ForkJoinTask`; anexa o bootstrap jar; instala listener de transformação; inicializa bridge e integrações (se as classes já estiverem disponíveis no app loader); configura a gravação JFR (via `jdk.jfr.FlightRecorder` API de controle — `jdk.management.jfr.FlightRecorderMXBean` ou opções de startup); inicia o sampler (se ligado) em uma thread daemon **própria** (`commonpool-doctor-sampler`, fora de qualquer ForkJoinPool).
- **agentmain:** mesmo caminho, mas com transformer MAP; retransforma `ForkJoinTask` se carregada; se não estiver carregada, ainda pode usar FIELD.
- **Integrações tardias:** OTel/SLF4J podem ser carregados depois do premain. A captura na borda é uma `Supplier` registrada que, na primeira chamada, resolve os provedores via reflexão (com `Class.forName(name, false, loader)` e cache) — nunca no caminho quente se já resolvido; se ausente, devolve `EMPTY` sem custo. A resolução é feita fora do hook (premain tenta; `onError` do ClassFileTransformer ou um listener de carga de classes do Byte Buddy tenta de novo) para não carregar classes dentro do hook.
- **Shutdown:** hook de shutdown (ou `jdk.Shutdown`?) para fechar a gravação JFR e o sampler; nunca bloquear o shutdown. O arquivo JFR é finalizado pelo próprio JFR.
