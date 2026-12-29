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
| `partial` | boolean | true = emitido no meio do episódio (`maxEventInterval`) |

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

`jdk.ThreadPark`, `jdk.JavaMonitorEnter`, `jdk.JavaMonitorWait`, `jdk.ThreadSleep`, `jdk.SocketRead`, `jdk.SocketWrite`, `jdk.FileRead`, `jdk.FileWrite` — todos com `#threshold` = `block.threshold` (quando a JDK honrar; o CLI reaplica o threshold no join). Eventos do usuário (outra gravação) não são alterados. O CLI aceita **qualquer** número de arquivos JFR ( nossos + do usuário) e usa o que encontrar.

### 1.6 Gravação

- Nome: `commonpool-doctor`. Criada via `jdk.jfr.FlightRecorder` (API de controle): `Recording r = new Recording(); r.setName(...); r.setDestination(path); r.setToDisk(true); r.setMaxSize(...); r.setMaxAge(...);` habilitar eventos; `r.start()`. Encerrar no shutdown hook com `r.stop(); r.close();` (o destino é escrito pelo JFR).
- Se `jfr.file` já existir, o JFR sobrescreve ao iniciar (documentar). Rotação: o JFR cuida por `maxSize`/`maxAge`.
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
| `--no-stacks` | off | omite stacks (saída compacta) |
| `--max-stack-frames <N>` | `12` | frames por stack no texto (JSON sempre completo? não: aplica também, com `framesOmitted`) |

### 2.2 Saída texto (seções, nesta ordem)

1. **Cabeçalho:** arquivos lidos, data de geração, janela analisada (min/max `startEpochMillis`), `CpDAgentInfo` (versão, modo, JDK, thresholds, propagate, starvation).
2. **Resumo:**
   ```
   Endpoints com bloqueio no pool ........ 2
   Eventos de bloqueio (>= 10 ms) ........ 37
   Thread-time bloqueado ................. 4.812 ms (soma das durações)
   Bloqueio por request (p95 / p99) ...... 612 ms / 1.240 ms
   Requests afetados ..................... 14
   Episódios de starvation ............... 2 (BLOCKED_ALL 1, SATURATED 1)
   Não atribuído ......................... 3 eventos / 96 ms
   parallelism do commonPool ............. 3 (poolSize 3)
   ```
3. **Por endpoint** (`top` stacks na coluna? não: tabela + subseções):
   ```
   ENDPOINT            EVENTOS  BLOQUEADO  p95/EVENTO  MÁX/REQUEST  REQUESTS  TOP STACK
   GET /search               29    4.203ms      181 ms      1.240ms        8  SearchService.remote (SearchService.java:88)
   GET /catalog               8      609 ms       96 ms        609ms        6  CatalogDao.load (CatalogDao.java:141)
   ```
4. **Top stacks por endpoint** (N): contagem, ms totais, frames (`classe.metodo(arquivo:linha)`, 12 primeiros; frames JDK/reflexão no meio são colapsados em `...`; `--no-stacks` omite).
5. **Episódios de starvation:** início (hora local ISO), duração, tipo, pico de fila, parallelism/poolSize, endpoints envolvidos + blockedMs, e **"primeiro bloqueio do episódio"** (o que abriu o buraco: endpoint, requestId, stack, duração).
6. **Requests afetados** (`--requests`): requestId, traceId, endpoint, blockedMs, nº eventos, primeiro stack (1 linha).
7. **Não atribuído:** eventos fora de tarefa ou em tarefa sem snapshot: total, ms, top stacks; e a razão agregada (`fora-de-tarefa: 2`, `sem-snapshot: 1`).
8. **Observações:** avisos automáticos — `mode=MAP (attach)*; `task.eventMode=all*`; `parallelism=1`; `propagate=off`; `sem CpDAgentInfo (dump sem agente)`; `amostragem de CpDTaskExec pode omitir tarefas < X ms`.

### 2.3 JSON (schema v1, resumido)

```json
{
  "schemaVersion": "1",
  "tool": { "name": "commonpool-doctor", "version": "0.1.0" },
  "generatedAt": "2026-12-29T15:04:11Z",
  "files": ["app.jfr"],
  "agent": { "mode": "FIELD", "jdk": "21.0.5+11", "propagate": "off", "blockThresholdMs": 10, "poolScope": "common" },
  "window": { "start": "2026-12-29T14:31:00Z", "end": "2026-12-29T15:02:44Z" },
  "summary": {
    "endpointsWithBlocking": 2, "blockEvents": 37, "blockedMs": 4812,
    "blockedMsPerRequestP95": 612, "blockedMsPerRequestP99": 1240, "requestsAffected": 14,
    "starvationEpisodes": 2, "unattributedEvents": 3, "unattributedMs": 96,
    "parallelism": 3, "poolSize": 3
  },
  "endpoints": [
    { "endpoint": "GET /search", "events": 29, "blockedMs": 4203, "p95EventMs": 181, "maxRequestMs": 1240,
      "requestsAffected": 8,
      "stacks": [ { "signature": "com.acme.SearchService.remote(SearchService.java:88)",
                    "count": 19, "totalMs": 3102, "frames": ["com.acme.SearchService.remote(SearchService.java:88)", "java.base/java.util.stream..."] } ] }
  ],
  "episodes": [
    { "start": "2026-12-29T14:58:10.250Z", "durationMs": 4200, "kind": "BLOCKED_ALL", "peakQueued": 5,
      "parallelism": 3, "poolSize": 3, "opener": { "endpoint": "GET /search", "requestId": "r-8821", "blockedMs": 380,
      "stack": "com.acme.SearchService.remote(SearchService.java:88)" },
      "endpoints": [ { "endpoint": "GET /search", "blockedMs": 4100 } ] }
  ],
  "unattributed": { "events": 3, "ms": 96, "reasons": { "outsideTask": 2, "noSnapshot": 1 }, "stacks": [] },
  "requests": [ { "requestId": "r-8821", "traceId": "4bf9…", "endpoint": "GET /search", "blockedMs": 1240, "events": 5 } ]
}
```

Estabilidade: campos podem ser **adicionados** em versões menores; nunca removidos/renomeados no mesmo `schemaVersion`. `null` é usado para ausência.

### 2.4 Regras de `--fail-over` (gate de CI)

Sintaxe: `metrica>limite` ou `metrica=limite` — nos dois casos a regra **falha se a métrica for estritamente maior que o limite** (o `=` existe só para legibilidade; para contadores, `=0` significa "zero tolerância"). Métricas (todas globais ao dump; `--endpoint` filtra antes de calcular):

| Métrica | Descrição | Exemplo que falha |
|---|---|---|
| `blockedMsPerRequestP95` | p95 do blocked ms por request | `blockedMsPerRequestP95>50` |
| `maxBlockedMsPerRequest` | máximo bloqueado por um request | `maxBlockedMsPerRequest>500` |
| `blockedMs` | total de blocked ms (todos os endpoints) | `blockedMs>1000` |
| `blockedEvents` | nº de eventos de bloqueio atribuídos | `blockedEvents=0` |
| `requestsAffected` | nº de requests com bloqueio | `requestsAffected=0` |
| `starvationEpisodes` | nº de episódios | `starvationEpisodes=0` |
| `unattributedMs` | ms não atribuídos | `unattributedMs>100` |

Comportamento: imprime uma linha por regra (`PASS/FAIL  métrica: valor (limite X)`), o motivo com endpoint/request quando falha, e termina com exit code 1 se alguma falhar (0 caso contrário). Sem `--fail-over`, `gate` é igual a `report` com exit 0.

Exit codes: `0` ok; `1` regra de gate falhou; `2` uso inválido; `3` arquivo ilegível/sem eventos JFR; `4` dump válido, mas sem nenhum `CpD*` (avisa que o agente não estava ativo ou não gravou).

### 2.5 Exemplos

```bash
# investigar incidente
commonpool-doctor report app.jfr

# só um endpoint, JSON para o dashboard
commonpool-doctor report app.jfr -o report.json --format json --endpoint "GET /search"

# CI: falha se algum endpoint bloquear mais de 50 ms p95 por request ou houver starvation
commonpool-doctor gate perf.jfr --fail-over blockedMsPerRequestP95>50 --fail-over starvationEpisodes=0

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
