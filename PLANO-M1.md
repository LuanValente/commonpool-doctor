# Plano do M1 — v0.1 (agente FIELD + JFR + CLI report)

> Base: resultado do M0 (spike) + especificação em `docs/`. O M1 é o **primeiro marco que entrega a dor resolvida de ponta a ponta** (agente → JFR → CLI). Tudo o que não estiver na §1 fica para o M2.

## 1. O que "termos o que queremos" significa no M1

Ao final do M1, uma pessoa consegue, com **1 comando de agente e 1 comando de CLI**, sair de "o commonPool travou" para:

```bash
java -javaagent:commonpool-doctor-agent.jar=jfr.file=target/app.jfr -jar demo.jar
commonpool-doctor report target/app.jfr
# ENDPOINT       EVENTOS  BLOQUEADO  p95/EVENTO  MÁX/REQUEST  REQUESTS  TOP STACK
# GET /sleep           8    1.6xx ms      200 ms     1.6xx ms         1  demo.SleepController.work(SleepController.java:NN)
```

| Entra no M1 (v0.1) | Fica para o M2 (v0.2) |
|---|---|
| Agente FIELD + MAP completo (attach), advice em `fork`/`doExec`/`reinitialize` | `propagate=mdc|otel` (MDC/OTel no worker), `applyAppContext` |
| `TaskListener` + `CpDTaskExec` (intervalos de execução) | Sampler + `CpDStarvation` (episódios BLOCKED_ALL/SATURATED) |
| Gravação JFR própria: 8 eventos do JDK + threshold + `CpDAgentInfo` | `gate` + `--fail-over` (exit 1) e `--format json` (schema v1) |
| CLI `report` em texto: join temporal, agregação, stacks, `--explain` | Extensão JUnit, `merge`/`--requests`/`--endpoint` além do previsto, `observe` |
| Captura na borda: MDC (SLF4J via MethodHandles) + fallback via system properties | OTel, modo hook (`CpDBlock`), `--format html` |
| Exit codes 0/2/3/4, testes da matriz, JMH, README | — |

**O que o M1 NÃO responde ainda:** episódio de starvation agregado, falha de build no CI, log dentro do `parallelStream` com requestId. Esses são M2 — ver doc 10.

## 2. Ponto de partida: o que o M0 deixou e o que falta

| Componente | Estado no M0 | Falta para o M1 |
|---|---|---|
| `bootstrap.Bridge` | `CURRENT`, `GUARD`, `EMPTY`, `SKIP`, `currentForFork`, `enter(ctx)`, `exit`, `applyAppContext`, `init` | `TaskListener` (gancho `enter(task, ctx)`/`exit(task)` chamado dentro de `enter`/`exit` só quando não é `SKIP`); funções do mapa (`mapOnFork`/`mapGet`/`mapRemove`); `enter`/`exit` passam a receber a tarefa |
| `bootstrap.TraceSnapshot` | record com 4 Strings + `otelContext` (null no M1) | ok — só ler os campos no emissor de evento |
| `agent.CpdTransformer` | FIELD completo (fork, doExec) + **stub** MAP | advice de `reinitialize` (FIELD e MAP), `MapAdvice` real com `@Advice.This` |
| `agent.FieldAdvice` | fork enter, doExec enter/exit | advice de `reinitialize` (`ctx = null`); `@Advice.This` no `doExec` para o listener |
| `agent.Config` | `enabled`, `mode`, `verbose`, `propagate`, `bootstrapJar`, `dump.dir`, `mdc.*` | `jfr.file`, `jfr.maxSize`, `jfr.maxAge`, `block.threshold`, `pool.scope`, `task.events`, `task.eventMode`, `task.minDuration` (nomes exatamente como no doc 03 §6) |
| `agent.BoundaryCapture` | MDC via `org.slf4j.MDC` (MethodHandles), chaves `mdc.*` | fallback por system properties quando não há SLF4J; nada de OTel |
| JFR | não existe | `CpDTaskExec`, `CpDAgentInfo`, gravação `commonpool-doctor`, shutdown hook, 8 eventos JDK com threshold |
| `agentmain` (attach) | MAP no-op | MAP funcional (contexto + eventos + relatório com aviso `mode=MAP`) |
| `demo` | `/sleep` (main, sem HTTP), buffer de eventos sem JFR | `/sleep` e `/cpu`, MDC por request, stack de bloqueio legível, execução de 1 comando |
| `cli` | esqueleto | `report` texto completo + exit codes |
| Licença / git | Apache-2.0 (Valentedev), 11 commits | ok |

## 3. Decisões que precisam estar fechadas ANTES de codar o M1

| # | Decisão | Por que agora | Recomendação |
|---|---|---|---|
| D-2/D-6 | Pacote/`groupId` definitivos (hoje `dev.commonpooldoctor`, provisório) | Os eventos `CpD*` e o schema são congelados no M1 (D-10); renomear depois quebra dumps e relatórios. Renomear agora é barato (só o M0) | **Congelar `dev.commonpooldoctor`** (e `groupId` igual) — ou renomear **antes** do primeiro commit do M1 |
| D-3 | Disponibilidade do nome `commonpool-doctor` (GitHub, Maven Central, domínio) | Publicar no fim do M1 ou logo depois | Verificar antes de começar; se colidir, decidir o substituto antes do M1 (o nome dos eventos/pacote não precisa mudar) |
| — | **Campos que faltam no `CpDAgentInfo`** para o resumo do doc 07 §2.2: `parallelism` (e `poolSize` se quiser exibir) | O schema v1 congela no M1; adicionar campo depois é permitido, mas melhor já nascer certo | Adicionar `parallelism` (int) e `poolSize` (int) ao `CpDAgentInfo` já no M1 |
| — | `pool.scope` no agente vs. no CLI | O documento permite `--pool-scope all` **sobre o mesmo dump** | O agente **emite sempre** (com `poolKind` 0/1); o filtro default `common` é aplicado no CLI usando `CpDAgentInfo.poolScope`; `--pool-scope all` mostra o resto |
| — | Contradição do doc 09: CLI-2 (JSON) está na lista de testes do M1, mas JSON é "não fazer no M1" (doc 10) | Evita retrabalho | **CLI-2 vai para o M2**; no M1 ficam CLI-1, 5, 6, 8, 10 (texto) |
| D-1 | Licença | já resolvida no M0: Apache-2.0 | manter |

> Registre as decisões em `DECISOES.md` na raiz (tabela D-1..D-10 com status/data), para não ficarem só no chat.

## 4. Pacotes de trabalho (ordem de execução)

Estimativas em dias de trabalho de uma pessoa. Cada WP termina com o verificador mais barato que prove o resultado.

### WP0 — Congelamento e config (0,5 dia)
- Confirmar §3, criar `DECISOES.md`, tag `m0` e branch `m1`.
- `Config`: todas as chaves do M1 (doc 03 §6), parsers de duração/tamanho (`10ms`, `256MiB`, `30m`, `6h`), `agentArgs` + `-Dcommonpool.doctor.*`.
- **Aceite:** teste unitário de precedência e parsing; nenhuma chave do M1 ausente.

### WP1 — Bridge completo, `TaskListener` e MAP funcional (1,5–2 dias)
- `bootstrap.TaskListener`: interface com `enter(Object task, Object ctx)` e `exit(Object task)`; registrada em `Bridge.init` (ou setter próprio), resolvida no premain.
- `Bridge`: `enter(task, ctx)`/`exit(task, prev, scope)` chamam o listener **só** quando o `enter` não foi `SKIP` (empilha e desempilha sempre juntos); `reinitialize` zera o contexto (campo ou mapa).
- `TaskContextMap` (bootstrap, só tipos JDK): chave por identidade, `WeakReference` + `ReferenceQueue`, listras com CAS, expurgo incremental, `maxEntries` → `MAP-DEGRADED` (para de publicar e conta `dropped`). Funções `mapOnFork` (no máximo 1 `putIfAbsent`, nunca sobrescreve), `mapGet`, `mapRemove`.
- `MapAdvice` real (`fork`, `doExec`, `reinitialize` com `@Advice.This Object task`; **um** lookup por `doExec`, via `@Advice.Local`).
- `FieldAdvice`: acrescentar `reinitialize` (`ctx = null` no exit) e `@Advice.This` no `doExec`.
- **Aceite:** CTX-1..9, 11..16 verdes em `mode=auto`/FIELD **e** `mode=map`; teste de vazamento (entradas somem após GC); `javap`: FIELD 1 campo/0 métodos, MAP 0 campos/0 métodos; `reinitialize()` + novo `fork()` não carrega snapshot antigo (CTX-11/12); attach (`agentmain`) funciona e o relatório avisa `mode=MAP`.

### WP2 — JFR: eventos, listener e gravação (1–2 dias)
- `CpDTaskExec`: campos/tipos do doc 07 §1.1 (`taskClass`, `poolKind`, `startEpochMillis`, `durationNanos`, `requestId`, `traceId`, `spanId`, `endpoint`, `sample`), `@StackTrace(false)`, categoria `commonpooldoctor`.
- `CpDAgentInfo`: campos do doc 07 §1.3 **+ `parallelism` e `poolSize`** (decisão §3); emitido 1× no start e 1× no shutdown.
- `JfrRecorder`/`JfrConfig`: `Recording` nomeada `commonpool-doctor`, destino `jfr.file`, `toDisk`, `maxSize`, `maxAge`, habilita os 8 eventos JDK com `threshold = block.threshold`, registra os `CpD*`, `start()`; shutdown hook `stop()`+`close()` (idempotente); falha → 1 aviso, app segue.
- Ordem no premain: passos 1–7 do doc 04 §3, depois a gravação sobe, o `TaskListener` é registrado, o `CpDAgentInfo` é emitido e só então o banner.
- `TaskListenerImpl` (agente): `Thread.currentThread() instanceof ForkJoinWorkerThread`; pilha de frames por thread (LIFO, arrays que crescem e nunca encolhem); `mode=sample` emite só tarefas com `dur >= task.minDuration` (default = `block.threshold`, 10 ms — garante que toda tarefa com bloqueio reportável é emitida); `mode=all`/`off`; `poolKind` por `ForkJoinTask.getPool() == commonPool`; `CpDTaskExec.isEnabled()` falso → não preenche nada; evento reutilizado por thread.
- **Aceite:** teste lê o JFR com `RecordingFile` e encontra `CpDAgentInfo` (modo, JDK, thresholds) e `CpDTaskExec` com os campos certos; `parallelStream` de 8×200 ms gera tarefas com `dur >= 200 ms` e `requestId/endpoint` preenchidos; tarefa de 3 ms não gera evento em `sample`; `-Xlog:exceptions=info` limpo.

### WP3 — Demo / harness (0,5–1 dia)
- `FixtureMain` em dois modos: **run** (default, 1 comando): executa `GET /sleep` (8 itens × 200 ms em `parallelStream`, MDC com `requestId`/`traceId`/`spanId`/`endpoint="GET /sleep"`) e `GET /cpu` (10k itens CPU, `endpoint="GET /cpu"`), imprime o resultado e encerra (o shutdown hook fecha o JFR); **serve**: `HttpServer` do JDK com `/sleep` e `/cpu`, MDC por request.
- O `Thread.sleep` fica em um método nomeado (`demo.SleepController.work(int)`) para a stack do evento de bloqueio mostrar exatamente onde o stream bloqueia.
- Manter `--preload-forkjoin`/`--wait-ms` do M0 para os testes de attach.
- **Aceite:** o comando do doc 10 §M1 roda e gera `target/app.jfr` com eventos `CpDTaskExec`, bloqueios `ThreadSleep` e `CpDAgentInfo`.

### WP4 — CLI `report` (texto) (2–3 dias)
- `Main`: subcomando default `report`, `version`; opções `--top N`, `--no-stacks`, `--block-threshold <ms>`, `--min-blocked-ms <N>`, `--explain`; exit codes **0** (ok), **2** (arquivo/uso), **3** (não é JFR), **4** (JFR sem eventos `CpD*` → "agente não estava ativo"). Sem stack trace cru: mensagem de 1 linha.
- Leitura: `jdk.jfr.consumer.RecordingFile` (streaming, sem carregar tudo), aceita 1..N arquivos.
- **Join temporal (doc 06 §3, exato):** para cada evento de bloqueio B (8 tipos JDK) com `dur >= threshold` (do `CpDAgentInfo.blockThresholdMs`, senão `--block-threshold`; `--min-blocked-ms` por cima): candidatos = `CpDTaskExec` da **mesma thread** com `task.startMs <= B.startMs + 1` e `task.endMs >= B.endMs - 1`; vence o **mais interno** (maior `startMs`; empate → menor duração). Sem candidato → `unattributed.outsideTask`. Candidato com snapshot vazio (`EMPTY`/sem request) → `unattributed.noSnapshot`. **Nunca** atribuir sem overlap. Intervalos de tarefa aninhados (join-help) formam a pilha; o pai não recebe o que é da filha; total de ms é **thread-time** (soma, não deduplica eventos sobrepostos em workers diferentes).
- Thread: casar por `RecordedThread.getJavaThreadId()` (o evento `CpDTaskExec` é emitido pela própria thread que executou o `doExec`).
- Filtro de pool: `poolKind` 0 sempre; `1` só se `poolScope=all` (do `CpDAgentInfo`; sem agente, `common`).
- Agregação: por endpoint (eventos, blockedMs, p95 por evento, máx/request, requests afetados, top N stacks — assinatura = 1º frame fora de `java.*`/`jdk.*`/`sun.*`/`com.sun.*`; frames JDK no meio colapsados em `...`, máx. 12); por request (blockedMs somado, p95/p99 nearest-rank, requests afetados); endpoints ordenados por blockedMs desc, desempate alfabético (determinismo — DET-13).
- Saída texto nas 8 seções do doc 07 §2.2. A seção 5 (starvation) sai como `nenhum episódio registrado (sampler a partir do M2)` quando não há `CpDStarvation`, para o contrato de seções não mudar depois. Observações automáticas: `mode=MAP`, `task.eventMode=all`, `parallelism=1`, `propagate=off`, `sem CpDAgentInfo (dump sem agente)`.
- `--explain`: imprime a regra e os descartes agregados (abaixo do threshold, thread não-worker, fora de tarefa, sem snapshot, pool fora do escopo).
- **Aceite:** CLI-1 (golden text), CLI-5, CLI-6, CLI-8, CLI-10 (texto com offset local; determinismo), DET-13 (2 execuções = saída idêntica); `report` do dump da demo mostra `GET /sleep` com ~1600 ms e `GET /cpu` fora; exit 4 em JFR sem `CpD*`.

### WP5 — Validação em 4 JDKs, JMH, README, reports (1 dia)
- Rodar demo + `report` + `javap` + `-Xlog:exceptions=info` em JDK 17/21/25/26 (premain → FIELD; attach → MAP) e salvar em `reports/m1/<jdk>-.../` (mesmo formato do M0).
- Matriz do doc 09 aplicável ao M1: **2.1** (CTX-1..9, 11..16; CTX-10/17 = skip documentado, são M2), **2.2** (INS-1..12, 14, 15; INS-13 OTel fica para o M2), **2.3** (DET-1..10, 13, 14), **2.4** (CLI-1, 5, 6, 8, 10).
- JMH: fork de filho ≤ 30 ns e **0 B/op**; fork raiz ≤ 2 µs; `doExec` trivial ≤ 40 ns adicionais; stream CPU-bound ≤ 2% (5% aceitável); modo MAP registrado.
- README: as 3 linhas de instalação, exemplo de saída real, tabela de config, limitações (doc 02 §4), "quando NÃO usar" (doc 12 §4), `$cpd$ctx` aparece em heap dump, modo FIELD×MAP e o custo medido.
- **Aceite:** relatório do M1 em `reports/m1/` com os 4 JDKs; README revisado; commits limpos; nenhuma pendência escondida.

## 5. Critério de aceite do M1 (o que eu vou conferir)

- [ ] Demo de 1 comando gera `target/app.jfr`; `commonpool-doctor report target/app.jfr` lista `GET /sleep` (~1.6 s bloqueado, 8 eventos, stack apontando para o `sleep` da demo) e não lista `GET /cpu`.
- [ ] `mode=FIELD` em JDK 17/21/25/26; attach → `mode=MAP` funcional (atribuição correta + aviso no relatório).
- [ ] `javap`: FIELD = 1 campo novo/0 métodos; MAP = 0 campos/0 métodos.
- [ ] Matriz 2.1/2.2/2.3 do M1 verde nos 4 JDKs; CLI-1/5/6/8/10 verdes; saída determinística.
- [ ] `-Xlog:exceptions=info` sem exceção originada do agente.
- [ ] JMH dentro da meta (ou desvio justificado no README); 0 B/op no fork de filho.
- [ ] README com instalação, saída, config, limitações, custo e "quando não usar".
- [ ] `DECISOES.md` com D-1..D-6 resolvidas; nome disponível verificado (ou substituto decidido).

## 6. Riscos específicos do M1 e como tratar

| Risco | Sinal | Ação |
|---|---|---|
| Nome do evento/timestamp: usar `startEpochMillis` do evento e não o timestamp do JFR | atribuição com offsets estranhos | teste DET-1 compara `startEpochMillis` do `CpDTaskExec` com o do bloqueio |
| Eventos JFR do JDK não aparecerem para socket/lock no harness | DET-2/DET-3 falham | registrar a tabela empírica por JDK; se um tipo não gerar evento, documentar como limitação do M1 (doc 02 §4) — não esconder |
| Threshold da gravação não honrado em alguma JDK | JFR grande no demo | o CLI reaplica o threshold no join; medir com `jfr summary` |
| Volume de `CpDTaskExec` em `mode=sample` | JFR crescendo rápido | 10 ms de piso por default; `task.events=false` desliga (perde atribuição); `jfr.maxSize`/`maxAge` |
| `enter`/`exit` do listener desalinhados (guarda, exceção, join-help) | frames negativos ou evento com duração errada | invariante: listener só é chamado quando `enter` não foi `SKIP`; teste com exceção dentro do `exec()` e com aninhamento |
| Tempo de `report` em dump grande | > 10 s | streaming com `RecordingFile`, sem carregar stacks de tudo; medir com dump sintético |
| Escopo do M1 escorregar para M2 | PR com `--format json`, `gate`, `propagate` | regra: M2 listado na §1 é congelado até o aceite do M1 |

## 7. Ordem sugerida de commits

1. `chore: freeze M1 decisions and config keys` (WP0)
2. `feat(bootstrap): complete Bridge, TaskListener hook and MAP context map` (WP1)
3. `feat(agent): full MAP advice and reinitialize handling` (WP1)
4. `feat(agent): JFR task events, agent info and recording` (WP2)
5. `feat(demo): sleep and cpu endpoints with one-command run` (WP3)
6. `feat(cli): report text with temporal join and aggregation` (WP4)
7. `feat(cli): explain, exit codes and unattributed reporting` (WP4)
8. `test: M1 matrix and golden report` + `bench: JMH fork and cpu stream` (WP5)
9. `docs: M1 README and validation reports` (WP5)
