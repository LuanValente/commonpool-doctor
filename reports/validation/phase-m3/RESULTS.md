# Validação phase-m3 — Fases 0 e 1 (harness Spring Boot + MDC)

Harness **fora** dos módulos publicados (não entra em nenhum jar). App Spring Boot 3.4.0
executável (fat jar), Java 21 Temurin, cliente de carga próprio, 3 `jcmd Thread.print`
durante a carga, shutdown limpo via `/admin/exit` para o hook gravar o JFR.
Cada cenário gera `agent.jfr`, dumps, `requests.csv`, `report.txt`, `report.json`,
`report-requests.txt`, `gate.txt`/`gate.exit` e `schema.txt` (`SCHEMA_VALID` em todos).

Respostas esperadas ficam em `expected/scenarios.json`, separadas dos artefatos
(`artifacts/`, ignorado no git) para a avaliação cega da Fase 5.

## Como rodar

```powershell
pwsh -File reports/validation/phase-m3/scripts/run-scenario.ps1 -Name a-ratelimit -Kind ratelimit -N 56 -BlockMs 4000 -Requests 1 -Sequential -Port 18082 -Propagate mdc
```

Parâmetros: `-Kind sleep|ratelimit|http|socket|lock|cpu|none`, `-N`, `-BlockMs`,
`-Requests`, `-Concurrency`, `-Sequential`, `-DumpAtSeconds`, `-IdleWaitSeconds`,
`-ExtraAgentArgs`, `-NoAgent`, `-Propagate off|mdc|otel|all`.
O app ganhou `taskLogs` (default `false`): logar dentro da task criava contenção no
logback que aparecia como bloqueio no cenário CPU-only (achado da Fase 0).

## Fase 0 — baseline (agente 0.3.0-SNAPSHOT corrigido, harness final)

| cenário | esperado | L1 (contexto) | L2 (sem contexto) | internos (ms) | não atribuídos (ms) | starvation | gate |
|---|---|---|---|---|---|---|---|
| a-ratelimit (n=56, 4s) | RateLimitHandler sleep no commonPool | 50 (201950 ms; 1 endpoint `GET /orders/repair`, 1 request) | 0 | 381 (41876) | 115 (252575) | BLOCKED_ALL 32824 ms peakQueued=10 | FAIL 50 |
| b-socket (n=56, 4s) | socket read bloqueante no commonPool | 56 (197913 ms; 49 em `doBlocking:158` + 7 em `:154`) | 0 | 426 (44524) | 293 (546970) | SATURATED 8756 ms peakQueued=0 | FAIL 56 |
| c-lock (n=14, 30s) | JavaMonitorEnter em LockScenario.enter | 7 (211712 ms) | 0 | 363 (39739) | 105 (265288) | BLOCKED_ALL 30814 ms peakQueued=5 | FAIL 7 |
| d-cpu (n=56, 4s) | controle negativo CPU-only | 0 | 0 | 343 (40087) | 97 (217189) | SATURATED 8725 ms peakQueued=0 | PASS |
| e-idle (30s) | controle negativo ocioso | 0 | 0 | 325 (35568) | 100 (162805) | — | PASS |

Todos os JSONs validam contra `report-schema-v1.json`. Nenhum número foi inventado:
os valores saem de `report.json`/`report.txt` dos artefatos.

### Achados da Fase 0

1. **Spring Boot fat jar invisível no premain**: o agente resolvia SLF4J/OTel só pelo
   system classloader (`ClassLoader.getSystemClassLoader()`). No fat jar as classes do
   app ficam em `BOOT-INF/lib` no `LaunchedClassLoader`, então o agente logava
   `propagate degradado para off (provedor ausente)` e nenhum worker recebia MDC
   (`LOAD_MDC ok=7 empty=49`). Corrigido na Fase 1 (abaixo).
2. **Log dentro da task poluía o controle CPU-only**: o `log.info` do harness dentro do
   `parallelStream` gerava contenção no appender do logback (`ThreadPark` em
   `OutputStreamAppender.writeBytes`, 2 eventos) e derrubava `d-cpu` no gate. O harness
   passou a ter `taskLogs=false` por padrão; `d-cpu` volta a 0 eventos e gate PASS.
3. **Bucket "internos do agente" é dominado pelo sleep do próprio sampler**: no ocioso
   são 325 eventos `jdk.ThreadSleep` da thread `commonpool-doctor-sampler`
   (`StarvationSampler.sleepQuietly` ← `loop`) a cada 100 ms — não é contenção ao emitir
   `CpDTaskExec` como o texto do relatório sugere. Contabilizado fora do gate, mas a
   descrição do RESUMO/observação precisa ser corrigida (Fase 4/6).
4. **Help-join no chamador vira não atribuído**: quando o `parallelStream` executa parte
   das tasks na própria thread do request (help-join), esses bloqueios ficam fora de
   qualquer `CpDTaskExec` e caem em `unattributed.outside-task` (ex.: 6 eventos de
   `RateLimitHandler.waitUntilReset` na thread Tomcat em a-ratelimit). Limitação real
   de atribuição, a documentar.
5. **SATURATED com `peakQueued=0`**: `b-socket` e `d-cpu` reportam episódio
   `SATURATED` (~8,7 s, `peakQueued=0`), inclusive no CPU-only sem bloqueio. A regra
   atual do sampler gera episódio sem sentido para CPU-bound; alvo de recalibração
   da Fase 6 (e candidato a falso positivo do critério).
6. **Classificação de bloqueio do socket**: com o cenário final, 49 eventos aparecem em
   `doBlocking:158` (leitura do socket) e 7 em `:154` (conexão/escrita); ambos são L1
   legítimos no mesmo endpoint.

## Fase 1 — Spring/MDC no fat jar

Correção no agente: resolução **lazy** de SLF4J/OTel pelo classloader da aplicação
(`AppClassResolver`: loader cacheado → system → TCCL; a primeira captura acontece na
thread do request, cujo TCCL é o `LaunchedClassLoader`, e o loader fica cacheado para o
apply no worker). `BoundaryCapture` e `AppContextAttacher` não resolvem mais nada no
premain/constructor.

Verificação (mesmos comandos do harness):

| teste | resultado |
|---|---|
| a-ratelimit reexecutado | `LOAD_MDC ok=56 empty=0 mismatch=0 afterJoinMismatch=0`; sem mensagem de degradação no `app.err`; L1=50 com endpoint `GET /orders/repair` e 1 request; gate FAIL 50 `[50 sem contexto]` |
| f-mdc-seq (4 requests sequenciais, requestIds distintos) | `ok=56 empty=0 mismatch=0 afterJoinMismatch=0`; 50 L1 (50831 ms); `requestsAffected=4`; gate FAIL 50 |
| g-mdc-overlap (4 requests, concorrência 2) | `ok=56 empty=0 mismatch=0 afterJoinMismatch=0`; 44 L1 (44910 ms); `requestsAffected=4`; gate FAIL 44 |
| e-idle | 0 bloqueios, gate PASS; sem vazamento de MDC nas threads ociosas |
| d-cpu | 0 bloqueios, gate PASS |

Overhead (CPU-only, n=56, 4 s, 1 request, `d-cpu` vs `h-overhead-noagent`):

| métrica | sem agente | com agente | delta |
|---|---|---|---|
| wallMs | 32318 | 32432 | +0,35% |
| p95 latência request | 32290 | 32408 | +0,37% |
| startup Spring Boot | 3,997 s | 4,187 s | +0,19 s |

(`LOAD_MDC` sem agente foi `ok=8 empty=48`, esperado: sem propagação.)

## Limitações observadas (para as próximas fases)

- Eventos de help-join na thread chamadora ficam em `unattributed.outside-task`.
- Bucket interno contém o sleep periódico do sampler; texto atual do relatório é enganoso.
- Episódios `SATURATED` com `peakQueued=0` em cenários sem starvation real (CPU e socket).
- OTel ainda não validado (Fase 2); `propagate=otel` não foi exercitado aqui.


## Fase 2 - OpenTelemetry real em dual-agent

Ambiente: `opentelemetry-javaagent` 2.34.0 (`reports/validation/phase-m3/otel/`, ignorado no git),
harness com `io.opentelemetry:opentelemetry-api:1.69.1` no classpath do app (necessário para
`Span.current()` do app enxergar o contexto; sem a API no app, o OTel agent sombreia a API e a
sonda vê `parent=null`). Exporter `logging` (sem rede), cenário `ratelimit` n=14 block=1000/500,
1 request sequencial.

| cenário | ordem | LOAD_OTEL | LOAD_MDC | L1 (ms) | internos | não atribuídos | traceId no request | gate |
|---|---|---|---|---|---|---|---|---|
| p2-otel-only (controle, sem doctor) | — | ok=14 empty=0 | ok=1 empty=13 | — | — | — | — | — |
| p2-doctor-otel | doctor primeiro | ok=14 empty=0 | ok=2 empty=12 | 12 (12229) | 221 | 74 | `fb195a26...` | FAIL 12 |
| p2-otel-doctor | OTel primeiro | ok=14 empty=0 | ok=2 empty=12 | 12 (12213) | 127 | 41 | `5122537d...` | FAIL 12 |
| p2-all-doctor-otel (`propagate=all`, 500ms) | doctor primeiro | ok=14 empty=0 | ok=14 empty=0 | 12 (6142) | 163 | 74 | `1aec2561...` | FAIL 12 |
| p2-all-otel-doctor (`propagate=all`, 500ms) | OTel primeiro | ok=14 empty=0 | ok=14 empty=0 | 12 (6244) | 104 | 34 | `74f32261...` | FAIL 12 |
| p2-idle-dual (10s, `propagate=all`) | doctor primeiro | — | — | 0 | 312 | 383 | — | PASS |

Todos os `report.json` validam contra `report-schema-v1.json`; `app.err` sem
`NoClassDefFoundError`/`UnsupportedOperationException` nas execuções finais. O
`report-requests.json` (CLI `report --requests --format json`) mostra `requestId`, `traceId`,
`endpoint` e `blockedMs`.

### Achados e correções da Fase 2

1. **Doctor primeiro (FIELD) quebrava o OTel**: o OTel adiciona virtual fields em
   `ForkJoinTask` (e outras classes do JDK) por retransformação; o campo `$cpd$ctx` do modo
   FIELD fazia o lote de 17 classes falhar com `UnsupportedOperationException: attempted to
   change the schema (add/remove fields)`, deixando `Servlet5Singletons` sem classe e a
   resposta HTTP vazia (200, corpo vazio). Controle isolou: `enabled=false` e `mode=map`
   funcionavam; só FIELD quebrava. Correção (D-19): em `mode=auto`, a presença de outro
   `-javaagent` força MAP. Verificado nas duas ordens, com `mode=MAP` no banner.
2. **API OTel 1.69.1 sem `Span.getAttribute`**: o `OtelHandles.resolve` desligava os
   handles completos em `NoSuchMethodException` e o `traceId` saía `null`. Correção (D-20):
   `traceId`/`spanId`/`context` sempre resolvidos; endpoint por atributo do span é opcional.
   Endpoint segue disponível via MDC quando o app publica (harness publica `endpoint`), ou
   via atributo em APIs antigas do OTel.
3. **API OTel no classpath do app**: sem `opentelemetry-api` no app, `Span.current()` do
   app não vê o contexto (o OTel agent só expõe a API sombreada para instrumentação);
   adicionada ao harness. O agente commonpool-doctor continua sem dependência de compilação
   de OTel.
4. **Ordem dos agentes**: após a correção, as duas ordens funcionam e ambas resultam em
   `mode=MAP` com OTel. `WAIT`: `-OtelFirst` também aciona o aviso de "outro javaagent"
   porque a detecção é genérica (qualquer outro `-javaagent`), não específica de OTel.

Classificação do critério "funciona com OpenTelemetry real": **atende** após as correções
(propagação de contexto para todos os 14 workers, `traceId`/`spanId` no evento e no JSON,
atribuição L1 com endpoint, sem erros de classloading, sem rede), com a ressalva de que o
modo FIELD não é usado quando há outro javaagent e de que endpoint por atributo de span
depende da API antiga do OTel (MDC continua sendo o caminho principal para endpoint).

## Fase 3 - replay falso do caso Jenkins (plugin-health-scoring#939)

Cenário: `jenkins-infra/plugin-health-scoring#939` recriado no harness (fora dos módulos
publicados) como replay falso: `ProbeEngine.run` submete o sweep ao
`ForkJoinPool.commonPool` via `parallel()` e cada tarefa bloqueia em
`GitHubRateLimitHandler.WAIT.onError` (`Thread.sleep` até o reset da quota). É o
recorte "parallel() + GitHubRateLimitHandler.WAIT" do issue; o outro braço (JGit /
`CompletableFuture.get` em `ProbeContext.cloneRepository`) não foi reproduzido.

Comando: runner `-Name j-jenkins -Kind jenkins -N 56 -BlockMs 4000 -Requests 1
-Sequential -Propagate mdc` (novo endpoint `GET /probes/run`).

Resultado (artefatos em `artifacts/j-jenkins/`):

| métrica | valor |
|---|---|
| wall da requisição | 32421 ms (1 request; 56 tarefas × 4 s, parallelism 7) |
| LOAD_MDC | ok=56 empty=0 mismatch=0 afterJoinMismatch=0 |
| L1 (contexto) | 49 eventos / 197943 ms, endpoint `GET /probes/run` |
| L2 / sem contexto | 0 |
| top stack | `GitHubRateLimitHandler$Wait.onError(GitHubRateLimitHandler$Wait.java:20)` |
| chamado por | `ProbeEngine.runOn(ProbeEngine.java:27)` ← `ProbeEngine.lambda$run$0` |
| starvation | BLOCKED_ALL 32874 ms, peakQueued=11, parallelism=7 |
| internos / não atribuídos | 397 (43886 ms) / 124 (253438 ms) |
| gate | FAIL 49 (limite 0) |
| JSON schema | SCHEMA_VALID |
| tempo do CLI `report` | ~319 ms |

O relatório aponta diretamente o endpoint, a assinatura do bloqueio e o chamador
(`ProbeEngine.runOn`), além do episódio BLOCKED_ALL de ponta a ponta do sweep. Os 7
bloqueios que executam por help-join na thread do request (56 tarefas - 49 em workers)
caem em `unattributed.outside-task` — mesma limitação de atribuição já registrada na
Fase 0 (o total de eventos não atribuídos inclui esses sleeps de ~4 s).

Resposta esperada do cenário (para a avaliação cega da Fase 5) adicionada a
`expected/scenarios.json` sob `j-jenkins`, fora dos artefatos.


## Fase 4 - contenção interna do agente (isolamento)

Objetivo: separar no bucket AGENT-INTERNAL o que é o sleep do próprio `StarvationSampler`, o
sleep do thread de dump periódico e a contenção real ao emitir `CpDTaskExec`, e confirmar que
esse bucket fica fora do gate e não infla L1/L2.

Método: runner com `-ExtraAgentArgs` (anexado após `starvation.minDuration=500ms`), em dois
blocos: idle de 10 s (dump em t=5) e `ratelimit` curto (`n=56`, `block=500`, 1 request
sequencial, dump em t=3), porta 18090. Todos os `report.json` validam contra
`report-schema-v1.json`.

### Idle 10 s (sem requisições ao pool)

| variante | L1 | internos (ms) | não atribuídos (ms) | episódios | gate |
|---|---|---|---|---|---|
| padrão (`eventMode=sample`) | 0 | 151 (16396) | 43 (60483) | 0 | PASS |
| `task.eventMode=all` | 0 | 138 (14942) | 41 (58156) | 0 | PASS |
| `task.eventMode=off` | 0 | 139 (15059) | 44 (60795) | 0 | PASS |
| `starvation.enabled=false` | 0 | 0 (0) | 45 (61432) | 0 | PASS |
| `starvation.enabled=false,task.eventMode=off` | 0 | 0 (0) | 47 (61038) | 0 | PASS |
| `jfr.dumpPeriod=4s` | 0 | 155 (32696) | 45 (60433) | 0 | PASS |

### Ratelimit curto (`n=56`, `block=500 ms`, 1 request)

| variante | wall (ms) | L1 (ms) | internos (ms) | não atribuídos | episódios | gate |
|---|---|---|---|---|---|---|
| padrão | 4305 | 49 (25166) | 110 (11648) | 43 | 1 BLOCKED_ALL | FAIL 49 |
| `task.eventMode=all` | 4235 | 49 (25210) | 96 (10378) | 39 | 1 BLOCKED_ALL | FAIL 49 |
| `task.eventMode=off` | 4230 | 0 (0) | 97 (10548) | 91 | 1 BLOCKED_ALL | PASS 0 |
| `starvation.enabled=false` | 4490 | 48 (24670) | 6 (234) | 40 | 0 | FAIL 48 |

### Achados

1. **Sleep do sampler domina o bucket interno.** Em idle padrão, 151 dos 151 eventos
   internos são `jdk.ThreadSleep` na thread `commonpool-doctor-sampler`
   (`Thread.sleep <- StarvationSampler.sleepQuietly <- StarvationSampler.loop`), ~100 ms cada
   com o intervalo de 100 ms do runner. No ratelimit padrão, 104/11648 ms dos 110/11648 ms são
   sampler e 6/169 ms são `JavaMonitorWait` em `TaskListenerImpl.emit`. Variar
   `task.eventMode` (sample/all/off) não remove esse sleep: o volume acompanha a duração da
   janela, não a emissão de tarefas.
2. **Contenção real de emissão é pequena e visível sem sampler.** Com
   `starvation.enabled=false` o idle zera os internos; no ratelimit aparecem 6
   `JavaMonitorWait` de ~39 ms (234 ms no total) em `TaskListenerImpl.emit` chamado por
   `Bridge.exit` (contenção no commit do evento JFR sob concorrência). Fica fora do gate e
   não altera a atribuição L1 (48 eventos nesta execução; a variação 48/49 entre execuções
   vem de help-join/timing, não do sampler).
3. **Dump periódico cria sleeps internos.** `jfr.dumpPeriod=4s` cria a thread
   `commonpool-doctor-dump`, cujos sleeps de ~4 s entram no bucket interno (4 eventos /
   16153 ms extras; total 155 / 32696 ms). Sem erro de dump, sem impacto em L1 (0 em idle),
   mas o relatório passa a contabilizar o dump como evento interno.
4. **`task.eventMode=off` zera a atribuição.** Sem `CpDTaskExec` não há spans de tarefa:
   L1=0, tudo vira não atribuído (91 eventos) e o gate (blockedEvents=0) retorna PASS mesmo
   com bloqueio real; a detecção independente de starvation continua apontando 1
   BLOCKED_ALL (4795 ms, peakQueued=15). Portanto `off` não serve para atribuição — apenas
   diagnóstico/controle.
5. **Texto do CLI corrigido.** A observação passou de
   "(ex.: contenção ao emitir CpDTaskExec)" para "(threads do próprio agente, ex.: sleep do
   StarvationSampler ou contenção ao emitir CpDTaskExec)" (e o comentário no código
   correspondente). JSON/schema não mudaram; testes do CLI passam.


## Fase 5 - comparação cega: CLI vs JFR (proxy de JMC) vs thread dump

Pacotes cegos em `artifacts/phase5/packages/case-01..06` (ignorados no git), gerados por
`scripts/phase5_package.py` a partir de execuções novas com nomes neutros. Cada pacote
contém apenas `recording.jfr`, três `thread-dump-*.txt` e um README genérico; nenhum log,
relatório ou resposta. O mapeamento pacote → cenário fica separado em
`expected/phase5-key.json`. `scripts/phase5_eval.py` lê só os pacotes (não lê
`expected/`) e grava `artifacts/phase5/answers.json`; `scripts/phase5_score.py` compara
com `expected/scenarios.json` e grava `artifacts/phase5/scored.json`. Todos os seis
`report.json` validam contra o schema.

Mapeamento usado (guardado fora dos pacotes): case-01=j-jenkins, case-02=d-cpu,
case-03=b-socket, case-04=e-idle, case-05=a-ratelimit, case-06=c-lock.

**Ressalva de ferramenta**: JMC GUI não está instalado nesta máquina (`jmc` ausente do
PATH e de `Program Files`). A coluna "JFR manual" é um proxy: extração via
`jfr print` do JDK sobre o mesmo recording (eventos JDK de bloqueio ≥ 10 ms em workers
do commonPool, ignorando espera ociosa `awaitWork`), sem usar os eventos custom
`CpDTaskExec`. Não é um humano usando JMC nem mede tempo de investigação humana; o
script foi escrito conhecendo o formato das pilhas, então a acurácia do proxy é
otimista. A coluna "thread dump" é um parser dos três dumps do pacote. Os tempos de
execução dos scripts (CLI ~0,5–1,2 s; JFR ~0,5–1,0 s; parser de dump ~0,05–0,08 s) não
são comparáveis a tempo humano e não são usados como prova de velocidade.

### Resultado por cenário

| pacote | cenário | CLI | JFR manual (proxy) | thread dump |
|---|---|---|---|---|
| case-01 | j-jenkins | OK | falta endpoint | falta endpoint |
| case-02 | d-cpu | OK | OK | OK |
| case-03 | b-socket | falta causa raiz (primitivo socket) | falta endpoint | falta endpoint |
| case-04 | e-idle | OK | OK | OK |
| case-05 | a-ratelimit | OK | falta endpoint | falta endpoint |
| case-06 | c-lock | OK | falta endpoint | falta endpoint |

### Acertos por campo (6 cenários)

| método | causa raiz | chamador | endpoint | workers bloqueados | veredito (gate) |
|---|---|---|---|---|---|
| CLI | 5/6 | 6/6 | 6/6 | 6/6 | 6/6 |
| JFR manual (proxy) | 6/6 | 6/6 | 2/6 | 6/6 | 6/6 |
| thread dump | 6/6 | 6/6 | 2/6 | 6/6 | 6/6 |

O 2/6 de endpoint em JFR/dump são só os dois negativos (onde `-` é a resposta certa):
nos quatro positivos ambos acertam 0/4, enquanto o CLI acerta 4/4
(`GET /orders/repair` ou `GET /probes/run`).

### Onde o CLI ganha (mensurável)

1. **Atribuição a endpoint**: 4/4 positivos contra 0/4 de JFR manual e thread dump, via
   contexto MDC/tarefa; os negativos ficam `-`.
2. **Quantificação por stack**: `blockedMs` e número de eventos por endpoint/stack
   (ex.: case-05 193828 ms / 48 eventos; case-06 211668 ms / 7 eventos; case-01 197963 ms
   / 49 eventos; case-03 197994 ms / 56 eventos). O JFR manual chega a valores equivalentes
   (diferença ≤ 1 ms nos positivos) somando eventos JDK, mas sem endpoint/request; thread
   dump não tem duração nem contagem (só instantâneos).
3. **Contexto de request e starvation**: `requestsAffected`, episódios de starvation e
   `gate` com código de saída em um comando; JFR/dump exigem correlação manual/script.

### Onde o CLI perde (registrado honestamente)

1. **b-socket (case-03): primitivo de bloqueio omitido.** O stack do CLI é
   `RepairController.doBlocking(RepairController.java:230)`; os frames JDK
   (`SocketInputStream.read`) são filtrados, então o relatório não distingue leitura de
   socket de outras chamadas em `doBlocking` sem o código-fonte. JFR manual e thread dump
   mostram `SocketInputStream.read / RepairController.doBlocking` e acertam a causa raiz.
   O CLI ainda aponta o chamador (`doBlocking`) e o endpoint, mas perde o primitivo.
2. **Help-join fora do nível 1.** No case-05 (a-ratelimit) o CLI atribui 48 eventos
   (193828 ms) ao endpoint e deixa 8 eventos de `RateLimitHandler.waitUntilReset` (~32 s)
   em `unattributed.outside-task` (thread do request); no case-01 (j-jenkins) são 49 L1 e
   7 `GitHubRateLimitHandler$Wait.onError` no não atribuído. O thread dump mostra a thread
   `http-nio-*` bloqueada no mesmo método; o CLI lista o stack no bucket não atribuído,
   mas não o atribui ao endpoint/request. Isso também explica a variação 48–50 eventos
   entre execuções do mesmo cenário.
3. **Starvation com falso positivo/classificação errada.** case-02 (d-cpu) gera episódio
   `SATURATED` com `peakQueued=0` (sem bloqueio, gate PASS); case-03 (b-socket), com 7/7
   workers bloqueados em socket, gera `SATURATED peakQueued=0` em vez de `BLOCKED_ALL`.
   JFR manual e thread dump classificam corretamente como sem bloqueio / todos os workers
   presos. Alvo da recalibração da Fase 6.

### Conclusão da Fase 5

O CLI ganha em atribuição a endpoint (4/4 vs 0/4), quantificação exata por stack e
veredito de gate em um comando — algo que JMC/JFR manual e thread dump não entregam
sozinhos. Perde em detalhe do primitivo JDK quando o bloqueio não tem método de aplicação
no topo (socket), em atribuição de help-join e na regra de starvation (falso positivo em
CPU e SATURATED em socket). A comparação com JMC é um proxy via `jfr` CLI, não a GUI
real; portanto o critério "vence JMC + thread dump em algo mensurável" fica **atendido
apenas parcialmente**: vitória clara em endpoint/quantificação/automação contra o
recording e os dumps, sem alegação de vitória em tempo humano nem contra a análise
automática do JMC (não executada).


## Fase 6 - recalibração do starvation com confirmação por eventos

**Decisão D-22 (candidato vs confirmado).** O sampler do agente não vê eventos JFR em
tempo de execução e a invariante só permite transformar `ForkJoinTask`; ele continua
emitindo o episódio como **candidato**. A confirmação é feita pelo CLI sobre os eventos
de bloqueio JFR já gravados: um episódio só é **confirmado** quando pelo menos
`parallelism - 1` workers distintos do `ForkJoinPool.commonPool` (com `parallelism >= 2`)
têm evento de bloqueio não ocioso (`awaitWork` excluído) cujo intervalo se sobrepõe à
janela do episódio. Eventos de qualquer camada contam (L1, L2 ou não atribuído): a
confirmação olha o fato de o worker estar bloqueado, não a atribuição. Candidato
continua visível no texto/JSON, mas não conta como confirmado. O gate não mudou:
`blockedEvents` continua L1+L2, internos do agente ficam fora e starvation não entra no
gate.

**JSON aditivo (schemaVersion continua `1`):** `summary.starvationConfirmed`,
`summary.starvationCandidates`; em cada item de `episodes`: `confirmed` (boolean),
`blockedWorkers` (inteiro), `requiredBlockedWorkers` (inteiro).
`report-schema-v1.json` atualizado; todos os relatórios validam (`SCHEMA_VALID`).
`--explain` (já existente) agora também imprime a regra de starvation e uma linha por
episódio com a classificação e os workers bloqueados. Exemplos de texto:
`Episodios de starvation ... 1 (BLOCKED_ALL 0, SATURATED 1; confirmados 1, candidatos 0)`
e `... workersBloqueados=7/6 confirmado` / `... candidato (nao confirmado)`.

### Reanálise dos recordings da Fase 5 (mesmos `agent.jfr`)

| caso | cenário | episódio (kind do sampler) | workers bloqueados / mínimo | status | gate |
|---|---|---|---|---|---|
| case-01 | j-jenkins | BLOCKED_ALL 32874 ms | 7/6 | confirmado | FAIL 49 |
| case-02 | d-cpu | SATURATED 8745 ms peakQueued=0 | 0/6 | candidato | PASS 0 |
| case-03 | b-socket | SATURATED 8751 ms peakQueued=0 | 7/6 | confirmado | FAIL 56 |
| case-04 | e-idle | - | - | - | PASS 0 |
| case-05 | a-ratelimit | BLOCKED_ALL 32855 ms | 7/6 | confirmado | FAIL 48 |
| case-06 | c-lock | BLOCKED_ALL 30814 ms | 7/6 | confirmado | FAIL 7 |

O falso positivo de CPU (case-02) deixa de ser episódio confirmado (vira candidato, ainda
visível); o caso de socket (case-03), que antes parecia SATURATED sem sentido, agora fica
confirmado com 7/6 workers bloqueados. O campo `kind` continua sendo o rótulo bruto do
sampler (não é reescrito); a evidência de todos os workers presos aparece em
`blockedWorkers`/`requiredBlockedWorkers` e no texto (`workersBloqueados=7/6`).

### Execução viva de verificação

`p6-socket-short` (`-Kind socket -N 14 -BlockMs 1000`, artefato ignorado): `APP_EXIT=0`,
`GATE_EXIT=1`, `SCHEMA_VALID`, 19 eventos L1, 1 episódio SATURATED candidato
(`blockedWorkers=5`, `required=6`, porque só 5 dos 7 workers estavam bloqueados na
janela - abaixo do limiar `parallelism-1`). Mostra o limite honesto da regra: bloqueio
parcial forte (5/7) fica como candidato.

### Regressões preservadas

- Testes `agent` + `cli` passam (17 testes no CLI, incluindo o novo
  `StarvationConfirmationTest` com casos sintéticos confirmado/candidato).
- Fixtures antigos: `reports/m2/jdk21-temurin-attach/app.jfr` = 7 L1, 0 L2, 47 internos,
  1 request; `reports/real-world/stress-map3.jfr` = 80 L1, 0 L2, 318 internos,
  16 requests (6 episódios do sampler ficam candidatos com 5/6 workers, abaixo do limiar
  `parallelism-1`); `reports/m1/jdk21-temurin/app.jfr` = 7 L1, 0 L2, 6 internos.
- Gate inalterado nos casos da Fase 5: case-01 FAIL (49), case-02 PASS (0),
  case-03 FAIL (56), case-04 PASS (0), case-05 FAIL (48), case-06 FAIL (7).
- Controle CPU-only (d-cpu/case-02) segue PASS com 0 eventos L1/L2 e agora apenas como
  candidato de starvation (0/6 workers bloqueados).


## Lote 1 - correções recomendadas, reanálise e teste vivo

Implementa as decisões D-23..D-28 do `DECISOES.md` (todas aditivas no JSON v1,
`schemaVersion` continua `1`): `primitiveFrame`; gravação de `CpDTaskExec` em
help-join (qualquer thread que execute `doExec`, com `poolKind=0` quando o pool é
nulo); limiar de starvation calibrado
(`max(1, min(parallelism-1, ceil(2*parallelism/3)))` + `blockedRatio`); divisão do
bucket AGENT-INTERNAL em ocioso vs contenção real; gate fail-safe com
`task.eventMode=off` e clamp/aviso de `task.minDuration`; e correção da corrida de
shutdown do JFR (`setDumpOnExit` removido, ver D-28).

Testes: `mvnw -q test -pl agent,cli -am` passa — 21 testes no CLI (5 `MainM2Test`,
3 `MainTest`, 9 `NoContextAttributionTest`, 4 `StarvationConfirmationTest`) e 10 no
agente (9 `ConfigTest`, 1 `TaskListenerImplTest`).

### Reanálise dos recordings existentes com o CLI novo

Os `agent.jfr` da Fase 5 e das regressões foram gravados com o agente anterior; a
reanálise com o CLI novo mostra apenas o que é decidido no CLI (primitivo, divisão do
bucket interno, limiar/razão de starvation, gate). Artefatos em
`artifacts/lote1-reanalysis/` (ignorados); todos `SCHEMA_VALID`.

| caso | L1 | internos (ocioso + contenção) | starvation (workers/mínimo, razão) | gate |
|---|---|---|---|---|
| case-01 (j-jenkins) | 49 | 367 = 361 (39567 ms) + 6 (144 ms) | BLOCKED_ALL 7/5, 1.00 confirmado | FAIL 49 |
| case-02 (d-cpu) | 0 | 347 = 346 (38784 ms) + 1 (39 ms) | SATURATED 0/5, 0.00 candidato | PASS 0 |
| case-03 (b-socket) | 56 | 376 = 370 (39695 ms) + 6 (207 ms) | SATURATED 7/5, 1.00 confirmado | FAIL 56 |
| case-04 (e-idle) | 0 | 325 = 324 (35510 ms) + 1 (85 ms) | sem episódio | PASS 0 |
| case-05 (a-ratelimit) | 48 | 354 = 354 (38894 ms) + 0 (0 ms) | BLOCKED_ALL 7/5, 1.00 confirmado | FAIL 48 |
| case-06 (c-lock) | 7 | 347 = 341 (37444 ms) + 6 (848 ms) | BLOCKED_ALL 7/5, 1.00 confirmado | FAIL 7 |
| p6-socket-short | 19 | 100 = 94 (10252 ms) + 6 (621 ms) | SATURATED 5/5, 0.71 confirmado | FAIL 19 |
| stress-map3 | 80 | 318 = 314 (16168 ms) + 4 (79 ms) | 6× BLOCKED_ALL 5/5, 0.71 confirmado | FAIL 80 |
| m1 | 7 | 6 = 0 + 6 (155 ms) | sem episódio | FAIL 7 |
| m2-attach | 7 | 47 = 41 (4385 ms) + 6 (123 ms) | sem episódio | FAIL 7 |

`primitiveFrame` preserva o bloqueio real atrás do frame de aplicação: case-03 e
p6-socket-short mostram `java.net.Socket$SocketInputStream.read`; case-01 mostra
`java.lang.Thread.afterSleep` (JDK 21). A divisão do bucket confirma D-21: quase todo
o volume interno é sleep periódico do sampler/dump; contenção real é ~4-6 eventos
(39-848 ms). O limiar calibrado confirma bloqueio parcial forte (5/7 em
p6-socket-short/stress-map3) e mantém o falso positivo de CPU como candidato (0/5).

### Execuções vivas com agente + CLI finais

Artefatos em `artifacts/lote1-*` (ignorados); todos `APP_EXIT=0`, `SCHEMA_VALID`.

| cenário | configuração | L1 | gate | internos (ocioso + contenção) | starvation | observação |
|---|---|---|---|---|---|---|
| lote1-jenkins | `-Kind jenkins -N 56 -BlockMs 4000 -Requests 1 -Sequential -Propagate mdc` | 56 | FAIL 56 | 368 = 364 (40642 ms) + 4 (975 ms) | BLOCKED_ALL 7/5 confirmado | help-join: 56/56 em `GET /probes/run` (antes 49 L1 + 7 fora da tarefa) |
| lote1-socket-short | `-Kind socket -N 14 -BlockMs 1000 -Propagate mdc` | 23 | FAIL 23 | 112 = 106 (11545 ms) + 6 (199 ms) | SATURATED 7/5 confirmado | primitivo `SocketInputStream.read` em 14 eventos |
| lote1-minduration | ratelimit curto + `task.minDuration=5000ms` | 15 | FAIL 15 | 138 = 132 (14905 ms) + 6 (328 ms) | BLOCKED_ALL 7/5 confirmado | aviso em stderr e clamp para 10 ms; tarefas < 5 s continuam atribuídas |
| lote1-eventmode-off | ratelimit curto + `task.eventMode=off` | 0 | FAIL (degradado) | 108 = 108 (11751 ms) + 0 (0 ms) | BLOCKED_ALL 7/5 confirmado | 53 eventos sem tarefa; gate falha com motivo explícito em vez de PASS 0 |

A execução `lote1-eventmode-off` inicialmente produziu `agent.jfr` com 0 bytes
(`Missing chunkfile when writing recording`), o mesmo defeito já presente em
`p2-debug`. Corrigido em D-28 (remoção de `setDumpOnExit(true)`); a repetição gravou
256 884 bytes sem erros de chunk, e os demais cenários vivos também não mostraram o
erro. A falha foi real e intermitente: sem o fix, um shutdown podia perder o recording
inteiro.

**Limitação residual (não corrigida nesta rodada, registrada para decisão futura):**
quando a contenção de `TaskListenerImpl.emit` ocorre na thread chamadora (help-join),
a pilha tem frames do agente no topo mas também um frame de aplicação abaixo
(`RepairController.repair`); pela regra atual (`agentInternal` só quando não há
frame de aplicação), 1 evento de ~33 ms foi atribuído L1 e contou no gate em
`lote1-socket-short` e `lote1-minduration`. É o custo do próprio agente medido como
bloqueio da requisição; a regra atual foi mantida porque há teste sintético
(`recordToolThenAppDump`) que fixava esse comportamento de propósito — **resolvido no Lote 2 (D-29)**.

## Lote 2 - contenção do agente na thread chamadora (D-29)

Revisão da limitação residual do Lote 1: um evento agora é AGENT-INTERNAL
quando o primeiro frame não-JDK da pilha pertence a
`dev.commonpooldoctor.agent.*`/`dev.commonpooldoctor.bootstrap.*`, mesmo
com frames de aplicação abaixo (caso do help-join que chama o agente e espera
o `emit`). O sleep periódico (`sleepQuietly`/`dumpLoop`) continua em
`agentInternalIdle`; o resto vai para `agentInternalContention`. Sem mudança de
schema (`schemaVersion` continua `1`).

Testes: `./mvnw -B verify` (JDK 21 Temurin) BUILD SUCCESS — 32 testes
(bootstrap 8, agent 10 = 9 `ConfigTest` + 1 `TaskListenerImplTest`, cli 22 =
5 `MainM2Test` + 3 `MainTest` + 10 `NoContextAttributionTest` +
4 `StarvationConfirmationTest`, junit 2). `NoContextAttributionTest` separa
(a) contenção na thread chamadora com frame de app abaixo → interno, gate PASS
e (b) bloqueio de app com frame de app no topo → L2 com `topFrame` da app.

### Reanálise dos recordings do Lote 1 com o CLI novo

`reanalyze-lote1.ps1` (os 10 casos da tabela anterior) ficou idêntico ao Lote 1;
os casos afetados são os artefatos vivos `lote1-*`:

| caso | L1 antes | L1 depois | internos (ocioso + contenção) | gate |
|---|---|---|---|---|
| lote1-socket-short | 23 | 22 | 113 = 106 (11545 ms) + 7 (232 ms) | FAIL 22 |
| lote1-minduration | 15 | 14 | 139 = 132 (14905 ms) + 7 (381 ms) | FAIL 14 |
| lote1-jenkins | 56 | 56 | 369 = 364 (40642 ms) + 5 (1225 ms) | FAIL 56 |
| lote1-eventmode-off | 0 | 0 | 108 = 108 (11751 ms) + 0 (0 ms) | FAIL (degradado, 53 sem tarefa) |

Reanálise dos 10 casos do Lote 1: m1 7 L1 / 6 internos, m2-attach 7 / 47,
stress-map3 80 / 318, case-01 49 / 367, case-02 0 / 347, case-03 56 / 376,
case-04 0 / 325, case-05 48 / 354, case-06 7 / 347, p6-socket-short 19 / 100 —
todos com a mesma divisão ocioso+contenção do Lote 1 e `SCHEMA_VALID`.

### Execuções vivas novas (agente + CLI recompilados, JDK 21 Temurin)

Artefatos em `artifacts/lote1-*` (ignorados); todos com encerramento normal,
`SCHEMA_VALID`, gate `FAIL` pelos bloqueios reais.

| cenário | configuração | L1 | gate | internos (ocioso + contenção) | starvation | observação |
|---|---|---|---|---|---|---|
| lote1-socket-short | `-Kind socket -N 14 -BlockMs 1000 -Propagate mdc` | 21 | FAIL 21 | 122 = 115 (12674 ms) + 7 (210 ms) | SATURATED 7/5 confirmado | primitivo `SocketInputStream.read` em 14 eventos; `agent.jfr` 362 847 bytes |
| lote1-minduration | ratelimit curto + `task.minDuration=5000ms` | 14 | FAIL 14 | 110 = 103 (11165 ms) + 7 (244 ms) | BLOCKED_ALL 7/5 confirmado | primitivo `Thread.afterSleep`; `agent.jfr` 349 278 bytes |

Os números variam entre execuções (quantidade de eventos de contenção do
`emit` depende do timing); a contenção do agente não entra mais em L1/gate.
Limitações residuais: a contenção interna não é atribuída a request/tarefa
(fica fora do gate por definição); a passagem real no JMC GUI e a validação
held-out do limiar de starvation continuam no backlog P1.
