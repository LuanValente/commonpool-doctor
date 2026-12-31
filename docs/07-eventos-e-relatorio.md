# 07 · Eventos JFR, relatório e gate (o "como exatamente", parte 4)

## 1. Eventos JFR (contrato de dados — versão 1)

Prefixo `CpD`, categoria `commonpooldoctor`. Nomes de campo em camelCase; **não renomear** sem subir `schemaVersion`. Unidades explícitas no nome do campo.

### 1.1 `CpDTaskExec` — intervalo de execução de uma tarefa em worker

| Campo | Tipo | Descrição |
|---|---|---|
| `taskClass` | String | nome da classe da tarefa (ex.: `java.util.stream.ReduceOps$3ReducingSink`, `com.acme.Foo$1`) |
| `poolKind` | int | 0 = commonPool, 1 = outro ForkJoinPool, 2 = thread chamadora (não emitido hoje) |
| `startEpochMillis` | long | início do `doExec` (epoch ms) — **use este campo**, não o timestamp do evento |
| `durationNanos` | long | duração do `doExec` |
| `requestId` | String (nullable) | snapshot |
| `traceId` | String (nullable) | snapshot |
| `spanId` | String (nullable) | snapshot |
| `endpoint` | String (nullable) | snapshot |
| `sample` | boolean | true = emitido por amostragem (`mode=sample`); false = `mode=all` |

Thread do evento (`eventThread`): a thread que executou o `doExec` (worker). O consumo no CLI: `event.getThread().getJavaName()/getId()`.

Nota D-24: o listener não filtra worker — o bridge chama `enter`/`exit` para toda tarefa rastreada, inclusive help-join/invoke direto no caller, que sai com `poolKind=0` (o CLI decide o escopo pelo nome da thread do evento de bloqueio). Com `CpDTaskStart` habilitado, `CpDTaskExec` é emitido para toda tarefa rastreada (mesmo em `sample`/abaixo de `task.minDuration`), para o pareamento exato start↔exec.

#### 1.1.1 `CpDTaskStart` — início de execução de uma tarefa em worker (aditivo, D-33)

Emitido no `enter` do `doExec` (pelo mesmo listener), com os campos de identificação/snapshot do `CpDTaskExec` — sem duração:

| Campo | Tipo | Descrição |
|---|---|---|
| `taskClass` | String | nome da classe da tarefa |
| `poolKind` | int | 0 = commonPool, 1 = outro ForkJoinPool, 2 = thread chamadora (não emitido hoje) |
| `startEpochMillis` | long | início do `doExec` (epoch ms) — pareia com o `CpDTaskExec` de mesma thread e mesmo `startEpochMillis` |
| `requestId` / `traceId` / `spanId` / `endpoint` | String (nullable) | snapshot |

- Habilitado na gravação do agente por padrão. Para garantir o pareamento exato, quando ele está habilitado o `CpDTaskExec` é emitido para **toda** tarefa rastreada (inclusive `durNs < task.minDuration`); o `sample` do `CpDTaskExec` continua indicando a origem.
- Um `CpDTaskStart` sem `CpDTaskExec` correspondente (JVM morta ou gravação encerrada no meio do `doExec`) vira **tarefa parcial**: `endMs` = fim da gravação, `partial=true` (não há campo no evento; o CLI infere pelo pareamento). No resumo: `partialTasks`; no texto: `parcial(is) CpDTaskStart` e observação. Participa do join L2, da janela de tarefas e da atribuição de bloqueios.

### 1.2 `CpDStarvation` — episódio do commonPool

| Campo | Tipo | Descrição |
|---|---|---|
| `startEpochMillis` | long | início do episódio |
| `durationMillis` | long | duração |
| `kind` | int | 0 = BLOCKED_ALL, 1 = SATURATED |
| `peakQueued` | int | pico de queuedTask + queuedSubmission |
| `parallelism` | int | parallelism do commonPool |
| `poolSize` | int | poolSize no pico |
| `activeAtPeak` | int | activeThreadCount no pico |
| `runningAtPeak` | int | runningThreadCount no pico |
| `stealDelta` | long | delta de stealCount no episódio |
| `partial` | boolean | true = emitido no meio do episódio (`maxEventInterval` / dump periódico com o episódio ainda em curso) |
| `samples` | int | amostras do sampler durante o episódio (aditivo, D-33) |
| `blockedSamples` | int | amostras com pelo menos `requiredBlockedWorkers` workers distintos bloqueados (`WAITING`/`TIMED_WAITING`/`BLOCKED` ou `RUNNABLE` com topo nativo de E/S) |
| `blockedThreadCount` | int | pico de workers distintos do commonPool bloqueados (`WAITING`/`TIMED_WAITING`/`BLOCKED`, fora de `awaitWork`/espera interna do pool, **ou** `RUNNABLE` com topo nativo de E/S bloqueante — D-37) |
| `requiredBlockedWorkers` | int | `max(1, min(parallelism-1, ceil(2*parallelism/3)))` (aritmética `long`); valor emitido é informativo — o CLI recalcula o mínimo a partir de `parallelism` e ignora o do evento |
| `blockedStacks` | String | até 5 linhas `worker|frame <- frame <- ...` (assinatura: até 6 frames/320 chars, sem frames de infraestrutura do pool); vazio se nenhuma amostra bloqueada. Separado por `\n` (JFR não suporta campos `String[]`) |

Contadores malformados (negativos ou `blockedSamples > samples`) são normalizados pelo CLI (0/clamp), nunca confirmam (fonte `none`, `blockedWorkers=0`, `ratio=0`, `requestContext=none`) e contaminam episódios parciais fundidos via flag `malformed`.

### 1.3 `CpDAgentInfo` — emitido uma vez no start (e uma vez no shutdown)

| Campo | Tipo | Descrição |
|---|---|---|
| `version` | String | versão do agente |
| `mode` | String | `FIELD`, `MAP`, `NONE` |
| `jdk` | String | `java.version` + `java.vm.version` |
| `propagate` | String | `off`/`mdc`/`otel`/`all` |
| `blockThresholdMs` | long | `block.threshold` |
| `taskMinDurationMs` | long | `task.minDuration` |
| `taskEventMode` | String | `sample`/`all`/`off` |
| `poolScope` | String | `common`/`all` |
| `starvation` | boolean | sampler ligado |
| `jfrFile` | String | caminho da gravação |
| `jfrMaxSize` | String | ex.: `256MiB` |
| `jfrMaxAge` | String | ex.: `30m` |
| `detectMode` | String | `jfr` (M1) — reservado `hook` (M3) |

### 1.4 `CpDBlock` — reservado (modo hook, M3)

`taskClass`, `poolKind`, `method`, `durationMs`, `startEpochMillis`, `requestId`, `traceId`, `spanId`, `endpoint`. O CLI aceita dumps que contenham `CpDBlock` e os une aos eventos JDK, deduplicando por `(threadId, start`) com tolerância de 1 ms (vence o de maior duração).

### 1.5 Eventos do JDK habilitados na gravação do agente

`jdk.ThreadPark`, `jdk.JavaMonitorEnter`, `jdk.JavaMonitorWait`, `jdk.ThreadSleep`, `jdk.SocketRead`, `jdk.SocketWrite`, `jdk.FileRead`, `jdk.FileWrite` — todos com `#threshold` = `block.threshold` (quando a JDK honrar; o CLI reaplica o threshold no join). Além deles, a gravação do agente habilita os eventos próprios `CpDTaskStart`, `CpDTaskExec` e `CpDStarvation` sem threshold. Eventos do usuário (outra gravação) não são alterados. O CLI aceita **qualquer** número de arquivos JFR ( nossos + do usuário) e usa o que encontrar.

### 1.6 Gravação

- Nome: `commonpool-doctor`. Criada via `jdk.jfr.FlightRecorder` (API de controle): `Recording r = new Recording(); r.setName(...); r.setDestination(path); r.setToDisk(true); r.setMaxSize(...); r.setMaxAge(...);` habilitar eventos; `r.start()`. Encerrar no shutdown hook com `r.stop(); r.close();` (o destino é escrito pelo JFR).
- Se `jfr.file` já existir, o JFR sobrescreve ao iniciar (documentar). Rotação: o JFR cuida por `maxSize`/`maxAge`.
- `jfr.dumpPeriod` (ex.: `200ms` em teste; default 1m): thread própria grava o dump em `.tmp` e renomeia atomicamente, para que um kill abrupto preserve um JFR legível com os eventos parciais (tarefas em andamento, episódio em curso). O agente não usa `setDumpOnExit` (D-28).
- Se o usuário já roda `-XX:StartFlightRecording`, as duas gravações coexistem; o relatório pode receber os dois arquivos.
- Em `observe` (M3): `RecordingStream` sobre o arquivo ou stream contínuo; o mesmo join roda em janela deslizante.

## 2. CLI

Nome do comando: `commonpool-doctor` (jar executável `commonpool-doctor-cli.jar`, ou `java -jar`). Sem subcomando = `report`.

```
commonpool-doctor [report] <arquivo.jfr>... [opções]
commonpool-doctor gate <arquivo.jfr>... --fail-over <regra> [--fail-over <regra>...] [opções]
commonpool-doctor merge <arquivo.jfr>... -o <saida.jfr>
commonpool-doctor version
```

### 2.1 Opções de `report` / `gate`

| Opção | Default | Descrição |
|---|---|---|
| `--format text\|json` | `text` | formato de saída |
| `-o, --output <arquivo>` | stdout | grava a saída |
| `--top <N>` | `5` | N de stacks por endpoint |
| `--endpoint <substr>` | (todos) | filtra endpoint (case-insensitive, contém) |
| `--min-blocked-ms <N>` | `0` | ignora eventos de bloqueio com duração < N ms (além do threshold do agente) |
| `--requests` | off | inclui tabela por requestId |
| `--block-threshold <ms>` | `10` | usado se o dump não tiver `CpDAgentInfo` |
| `--pool-scope common\|all` | do agente (`common`) | sobrescreve o filtro de pool |
| `--explain` | off | imprime as regras de atribuição e por que eventos foram descartados |
| `--fail-over <regra>` (só `gate`) | — | ver §2.4 (repetível) |
| `--allow-starvation` (só `gate`) | off | remove a regra padrão `starvationConfirmed=0` (opt-out explícito; D-33) |
| `--no-stacks` | off | omite stacks (saída compacta) |
| `--max-stack-frames <N>` | `12` | frames por stack no texto (JSON sempre completo? não: aplica também, com `framesOmitted`) |

### 2.2 Saída texto (seções, nesta ordem)

1. **Cabeçalho:** arquivos lidos, data de geração, **janela da gravação** (primeiro/último evento JFR, todos os tipos) e **janela de tarefas** (min/max `startEpochMillis` de `CpDTaskExec`/`CpDTaskStart`, com contagem de parciais), `CpDAgentInfo` (versão, modo, JDK, thresholds, propagate, starvation). A janela da gravação é a referência de tempo; a janela de tarefas pode ser bem menor (ex.: app ocioso) e não é usada sozinha para confirmar starvation.
2. **Resumo:**
   ```
   Endpoints com bloqueio no pool ........ 2
   Eventos com contexto .................. 12
   Eventos sem contexto (tarefa+stack) ... 25
   Eventos internos do agente ............ 8 (fora do gate)
     internos ociosos (sleep periodico) .. 8 / 1.600 ms
     internos contencao real ............. 0 / 0 ms
   Eventos de bloqueio (>= 10 ms) ........ 37
   Eventos de bloqueio vistos (total) .... 48 (com contexto 12 + sem contexto 25 + internos do agente 8 + nao atribuidos 3)
   Eventos no escopo do pool ............. 40 / 5.100 ms
     descartados no escopo: abaixo do limite 0, ocisos 12, fora de tarefa 0, sem snapshot 0
     fora do escopo: nao-worker 1014, pool-out-of-scope 0
   Thread-time bloqueado (contexto) ...... 4.812 ms (soma das duracoes)
   Thread-time bloqueado (sem contexto) .. 1.900 ms (soma das duracoes)
   Thread-time bloqueado (agente) ........ 1.600 ms (soma das duracoes)
   Bloqueio por request (p95 / p99) ...... 612 ms / 1.240 ms (contexto apenas)
   Requests afetados ..................... 14
   Episodios de starvation ............... 2 (BLOCKED_ALL 1, SATURATED 1; confirmados 1, candidatos 1)
   Tarefas parciais (em andamento) ....... 8
   Contexto de request nos bloqueios ..... present
   Eventos sem contexto de request ....... 0 / 0 ms (nao inventa request/endpoint)
   Nao atribuido ......................... 3 eventos / 96 ms
   parallelism do commonPool ............. 3 (poolSize na inicializacao: 3)
   ```
3. **Por endpoint** (`top` stacks na coluna? não: tabela + subseções):
   ```
   ENDPOINT            EVENTOS  BLOQUEADO  p95/EVENTO  MÁX/REQUEST  REQUESTS  TOP STACK
   GET /search               29    4.203ms      181 ms      1.240ms        8  SearchService.remote (SearchService.java:88)
   GET /catalog               8      609 ms       96 ms        609ms        6  CatalogDao.load (CatalogDao.java:141)
   ```
4. **Top stacks por endpoint** (N): contagem, ms totais, frames (`classe.metodo(arquivo:linha)`, 12 primeiros; frames JDK/reflexão no meio são colapsados em `...`; `--no-stacks` omite).
5. **Episódios de starvation:** início (hora local ISO), duração, tipo, pico de fila, parallelism/poolSize, `partial`, `workersBloqueados=workersEfetivos/requiredBlockedWorkers (razao blockedRatio)` — **workers efetivos** = pico de workers bloqueados do sampler (`blockedThreadCount`) quando `confirmationSource=sampler`, senão `blockedWorkers` (workers JFR reais distintos); `blockedRatio` usa os efetivos; `samples=blockedSamples/samples pico=blockedThreadCount fonte=confirmationSource`; no JSON, `jfrSimultaneousWorkers`/`jfrSimultaneousMs` = pico simultâneo e maior trecho contínuo (ms) com ≥ `requiredBlockedWorkers` workers bloqueados ao mesmo tempo segundo eventos JFR reais (D-38); depois vêm `confirmado`/`candidato` e `sem-contexto-de-request` quando confirmado sem contexto; endpoints envolvidos + blockedMs e **"primeiro bloqueio do episódio"** quando houver (o que abriu o buraco: endpoint, requestId, stack, duração).
6. **Requests afetados** (`--requests`): requestId, traceId, endpoint, blockedMs, nº eventos, primeiro stack (1 linha).
7. **Não atribuído:** eventos de worker do escopo fora de tarefa: total, ms, top stacks e a razão agregada (`fora-de-tarefa`); `unattributedEvents == discarded.outsideTask`. Tarefa sem snapshot **não** vira não atribuído: vira nível 2 (`<sem-contexto>`), com endpoint `<sem-contexto>`, tarefa+stack e confiança média; por isso `discarded.noSnapshot` é reservado e sempre `0`. Bloqueios em threads não-worker do pool não entram aqui (ficam em `discarded["non-worker-thread"]`).
8. **Observações:** avisos automáticos — `mode=MAP (attach)*; `task.eventMode=all*`; `parallelism=1`; `propagate=off`; `sem CpDAgentInfo (dump sem agente)`; eventos internos do agente; eventos sem contexto (`<sem-contexto>`); tarefas parciais (`N tarefa(s) em andamento no fim da gravacao (CpDTaskStart sem CpDTaskExec) tratada(s) como parcial(is) ate o fim da gravacao`); bloqueios sem contexto de request (total/ms, `nao inventa request e nao conta em requestsAffected`). Os avisos de amostragem de `CpDTaskExec` (`amostragem de CpDTaskExec pode omitir tarefas < X ms`, `task.minDuration > block.threshold`, `task.eventMode=off` com eventos sem tarefa) só aparecem **sem** `CpDTaskStart`, porque com `CpDTaskStart` o `CpDTaskExec` é emitido para toda tarefa rastreada; nesse caso aparece `CpDTaskStart presente: CpDTaskExec emitido para toda tarefa rastreada e tarefas sem exec viraram parciais`. `--explain` imprime as regras de atribuição, a regra de confirmação (sampler ≥ 80% das amostras + workers mínimos; rede de segurança `jfr-simultaneous` com ≥ required workers simultâneos por ≥ 500 ms quando as amostras não confirmam; fallback `jfr-overlap` só sem amostras; sintéticos só após confirmação sampler; malformados nunca confirmam), a distinção `blockedWorkers` real x efetivo e o motivo de cada descarte.

### 2.3 JSON (schema v1, resumido)

```json
{
  "schemaVersion": "1",
  "tool": { "name": "commonpool-doctor", "version": "0.1.0" },
  "generatedAt": "2026-12-29T15:04:11Z",
  "files": ["app.jfr"],
  "agent": { "mode": "FIELD", "jdk": "21.0.5+11", "propagate": "off", "blockThresholdMs": 10, "poolScope": "common" },
  "window": { "start": "2026-12-29T14:31:00Z", "end": "2026-12-29T15:02:44Z" },
  "recordingWindow": { "startMs": 1798554671000, "endMs": 1798556688000 },
  "taskWindow": { "startMs": 1798554671000, "endMs": 1798556691000 },
  "summary": {
    "endpointsWithBlocking": 2, "blockEvents": 37, "blockedMs": 4812,
    "noContextEvents": 25, "noContextBlockedMs": 1900,
    "agentInternalEvents": 8, "agentInternalBlockedMs": 1600,
    "totalBlockEvents": 48, "inScopeBlockEvents": 52, "inScopeBlockedMs": 7008,
    "blockedMsPerRequestP95": 612, "blockedMsPerRequestP99": 1240, "requestsAffected": 14,
    "starvationEpisodes": 2, "starvationConfirmed": 1, "starvationCandidates": 1,
    "partialTasks": 8, "noRequestContextEvents": 0, "noRequestContextBlockedMs": 0,
    "requestContext": "present",
    "unattributedEvents": 3, "unattributedMs": 96,
    "parallelism": 3, "poolSize": 3
  },
  "discarded": { "belowThreshold": 0, "poolOutOfScope": 0, "outsideTask": 0, "noSnapshot": 0,
                 "nonWorkerThread": 1014, "idleWorker": 12, "endpointFiltered": 0 },
  "endpoints": [
    { "endpoint": "GET /search", "events": 29, "blockedMs": 4203, "p95EventMs": 181, "maxRequestMs": 1240,
      "requestsAffected": 8,
      "stacks": [ { "signature": "com.acme.SearchService.remote(SearchService.java:88)",
                    "count": 19, "totalMs": 3102, "frames": ["com.acme.SearchService.remote(SearchService.java:88)", "java.base/java.util.stream..."] } ] }
  ],
  "episodes": [
    { "start": "2026-12-29T14:58:10.250Z", "durationMs": 4200, "kind": "BLOCKED_ALL", "peakQueued": 5,
      "parallelism": 3, "poolSize": 3, "partial": false, "confirmed": true,
      "blockedWorkers": 3, "requiredBlockedWorkers": 2, "blockedRatio": 1.0,
      "samples": 16, "blockedSamples": 15, "blockedThreadCount": 3,
      "jfrSimultaneousWorkers": 3, "jfrSimultaneousMs": 900,
      "confirmationSource": "sampler", "requestContext": "present",
      "blockedStacks": [ "ForkJoinPool.commonPool-worker-1|java.lang.Thread.sleep:-2 <- com.acme.Foo.run:10" ],
      "opener": { "endpoint": "GET /search", "requestId": "r-8821", "blockedMs": 380,
      "stack": "com.acme.SearchService.remote(SearchService.java:88)" },
      "endpoints": [ { "endpoint": "GET /search", "blockedMs": 4100 } ] }
  ],
  "unattributed": { "events": 3, "ms": 96, "reasons": { "outsideTask": 3 }, "stacks": [] },
  "requests": [ { "requestId": "r-8821", "traceId": "4bf9…", "endpoint": "GET /search", "blockedMs": 1240, "events": 5 } ]
}
```

Estabilidade: campos podem ser **adicionados** em versões menores; nunca removidos/renomeados no mesmo `schemaVersion` (continua `"1"`; todos os campos acima de janela/descarte/parciais/contexto/amostras são aditivos, D-33/D-34). `null` é usado para ausência.

Identidades (testadas em `ReportClassificationTest`):
- `unattributedEvents == discarded.outsideTask` (não somar ambos); `discarded.noSnapshot` é reservado e sempre `0` (tarefa sem snapshot vira nível 2 `<sem-contexto>`).
- `totalBlockEvents = attributedEvents (nível 1) + taskEvents (nível 2) + agentInternalEvents + unattributed.size()` — não inclui `discarded.nonWorkerThread`, `discarded.poolOutOfScope`, `discarded.idleWorker`, `discarded.belowThreshold` nem `discarded.endpointFiltered`.
- `inScopeBlockEvents = atribuídos (blockEvents = L1 + L2) + unattributedEvents + discarded.belowThreshold + discarded.idleWorker + discarded.endpointFiltered`; `inScopeBlockedMs` é a mesma soma em ms dos blocos correspondentes.
- `summary.blockEvents = L1 + L2` e é exatamente o valor da métrica `blockedEvents` do gate; `noContextEvents = taskEvents` (nível 2) e `noContextBlockedMs` é o ms do nível 2. `summary.blockedMs` (e a métrica `blockedMs` do gate) é o ms só do nível 1; o `blockedMs` de cada endpoint soma L1+L2, enquanto `blockedMs` por request e `requestsAffected` são só nível 1.
- Não-workers nunca aparecem em `unattributed`, atribuídos nem `inScopeBlockEvents`.

### 2.4 Regras de `--fail-over` (gate de CI)

Sintaxe: `metrica>limite` ou `metrica=limite` — nos dois casos a regra **falha se a métrica for estritamente maior que o limite** (o `=` existe só para legibilidade; para contadores, `=0` significa "zero tolerância"). Métricas (todas globais ao dump; `--endpoint` filtra antes de calcular):

| Métrica | Descrição | Exemplo que falha |
|---|---|---|
| `blockedMsPerRequestP95` | p95 do blocked ms por request | `blockedMsPerRequestP95>50` |
| `maxBlockedMsPerRequest` | máximo bloqueado por um request | `maxBlockedMsPerRequest>500` |
| `blockedMs` | blocked ms nível 1 (blocos com contexto de request; nível 2 fica em `noContextBlockedMs`) | `blockedMs>1000` |
| `blockedEvents` | nº de eventos de bloqueio atribuídos (nível 1 + nível 2, incluindo `<sem-contexto>`) | `blockedEvents=0` |
| `requestsAffected` | nº de requests com bloqueio | `requestsAffected=0` |
| `starvationEpisodes` | nº de episódios | `starvationEpisodes=0` |
| `starvationConfirmed` | nº de episódios de starvation confirmados (sampler ou sobreposição JFR, conforme §2.2 item 5) | `starvationConfirmed=0` |
| `unattributedMs` | ms não atribuídos | `unattributedMs>100` |

Comportamento: imprime uma linha por regra (`PASS/FAIL  métrica: valor (limite X)`), o motivo com endpoint/request quando falha, e termina com exit code 1 se alguma falhar (0 caso contrário). Com `--format json`, o relatório JSON vai para stdout (ou `-o`), as linhas de regra e `gate: PASS/FAIL` vão para stderr e o exit code continua sendo 1/0 conforme as regras (o JSON nunca é misturado com texto).

**Regra padrão de starvation (D-33):** sem regra explícita `starvationConfirmed` e sem `--allow-starvation`, o `gate` acrescenta `starvationConfirmed=0`. A linha de falha traz a evidência para diagnóstico, ex.: `FAIL  starvationConfirmed: 1 (limite 0) [BLOCKED_ALL 1299 ms, workers 7/5 (fonte sampler, sem request context)]` (workers efetivos/requeridos; efetivos = `blockedThreadCount` do pico quando fonte sampler, senão `blockedWorkers`). A confirmação depende das amostras do sampler coletadas durante o episódio (ou, quando o agente não tem amostras, da sobreposição de eventos JFR do escopo) — nunca apenas da janela de tarefas. `--allow-starvation` remove a regra padrão (volta ao comportamento antigo: sem regras, imprime o relatório e sai com 0). Uma regra explícita `--fail-over starvationConfirmed=N` substitui a padrão. Regras `blockedEvents` continuam existindo e contam os eventos atribuídos (nível 1 **e** nível 2, inclusive `<sem-contexto>`); bloqueios sem contexto de request aparecem na linha como `[N sem contexto]` e no resumo (`requestContext`, `noRequestContext*`), mas não entram em `requestsAffected`, `blockedMsPerRequestP95`/P99 nem `maxBlockedMsPerRequest` (esses são só nível 1). Eventos malformados nunca confirmam starvation.

Exit codes: `0` ok; `1` regra de gate falhou; `2` uso inválido; `3` arquivo ilegível/sem eventos JFR; `4` dump válido, mas sem nenhum `CpD*` (avisa que o agente não estava ativo ou não gravou).

### 2.5 Exemplos

```bash
# investigar incidente
commonpool-doctor report app.jfr

# só um endpoint, JSON para o dashboard
commonpool-doctor report app.jfr -o report.json --format json --endpoint "GET /search"

# CI: falha se algum endpoint bloquear mais de 50 ms p95 por request; starvation confirmada já falha por padrão
commonpool-doctor gate perf.jfr --fail-over blockedMsPerRequestP95>50

# CI legado: permitir starvation explicitamente (opt-out) e manter só a regra de p95
commonpool-doctor gate perf.jfr --allow-starvation --fail-over blockedMsPerRequestP95>50

# juntar nosso dump com o JFR que já estava rodando
commonpool-doctor merge commonpool-doctor.jfr app.jfr -o tudo.jfr && commonpool-doctor report tudo.jfr

# Maven (perfil de perf): JVM de teste com o agente
#   mvn verify -Pperf -DargLine="-javaagent:commonpool-doctor-agent.jar=jfr.file=target/perf.jfr"
# e depois: commonpool-doctor gate target/perf.jfr --fail-over blockedEvents=0
```

## 3. Determinismo e reprodutibilidade

- O relatório é função pura dos arquivos de entrada: mesmo dump ⇒ mesma saída (exceto `generatedAt`).
- O join ordena por (threadId, start, end) e desempata pelo mais interno; empates idênticos são resolvidos por (início maior, duração menor, taskClass) — determinístico.
- `--explain` mostra, por evento descartado, o motivo (abaixo do threshold, sem tarefa, pool fora do escopo) e, por evento atribuído, o intervalo escolhido.
- O tempo é exibido em ISO-8601 com offset local no texto e UTC no JSON; internamente tudo em epoch ms.
