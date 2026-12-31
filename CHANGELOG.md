# Changelog

Formato baseado em [Keep a Changelog](https://keepachangelog.com/pt-BR/1.1.0/) e SemVer enquanto `0.y.z`.

## [Não publicado] — develop (0.4.0-SNAPSHOT)

### Documentação
- 0.3.0 publicada no Maven Central (31/12/2026): deployment `9076e669-f75c-411f-877b-7b5fe62b1701` publicado no Central Portal; os 5 artefatos (`parent`, `bootstrap`, `agent`, `cli`, `junit`; `demo` excluído) já resolvem em `repo1.maven.org` com `latest=0.3.0`. README, a nota da seção 0.3.0 e a GitHub Release atualizados; nenhuma mudança de código.

## [0.3.0] — 2026-12-31

Release 0.3.0: consolida o trabalho de `develop` sobre o hotfix 0.2.1 — confiabilidade do sinal de starvation (evidência por amostras, sondagem periódica, `kind` por evidência), rede de segurança `jfr-simultaneous` no gate, integração de starvation no CI e correções da revisão por pares (D-33 a D-38).

> **Publicação no Maven Central:** 0.3.0 publicada em 31/12/2026 (deployment `9076e669-f75c-411f-877b-7b5fe62b1701`; 5 artefatos: `parent`, `bootstrap`, `agent`, `cli`, `junit`; `demo` excluído). A 0.2.1 é a release anterior (corrige a corrida de shutdown do JFR da 0.2.0, D-28).

### Adicionado
- Agente: evento `CpDTaskStart` no início do `doExec` (pareamento exato start↔exec; tarefa em andamento vira parcial até o fim da gravação) e evidência por amostragem no `CpDStarvation` (`samples`, `blockedSamples`, `blockedThreadCount`, `requiredBlockedWorkers`, `blockedStacks`) — D-33.
- CLI: janelas explícitas (`recordingWindow`, `taskWindow`), classificação de escopo explícita (`discarded` com `non-worker-thread`, `idle-worker`, `pool-out-of-scope`, `endpoint-filtered`; `inScopeBlockEvents`/`inScopeBlockedMs`), `partialTasks`, `requestContext`/`noRequestContextEvents`/`noRequestContextBlockedMs`; blocos sintéticos do sampler para sleeps em andamento; confirmação de starvation por amostras sustentadas (`confirmationSource: sampler`; fallback `jfr-overlap` só sem amostras) — D-33/D-34.
- Gate: regra padrão `starvationConfirmed=0` (opt-out `--allow-starvation`; regra explícita `starvationConfirmed` substitui a padrão) com evidência na linha de falha (duração, workers, fonte, sem request context).
- Schema v1 aditivo (`report-schema-v1.json`) para os novos campos.
- Docs 06/07/12 §12: guia do problema real (`sinal → causa → correção`), exemplo de executor Spring com rejeição fail-fast, por que virtual threads não removem o `parallelStream` do commonPool e o limite do `ManagedBlocker`.
- Agente/CLI (D-37): evidência de amostragem do sampler inclui workers do commonPool em `WAITING`/`TIMED_WAITING`/`BLOCKED` (fora de `awaitWork`, de espera interna do pool e de bloqueio dentro do agente) **ou** em `RUNNABLE` com topo nativo de E/S (socket/arquivo/canal/poll/seletor); identidade por `ForkJoinWorkerThread`/`getPool() == commonPool` (não pelo nome). `kind` classificado pela evidência (`BLOCKED_ALL` se bloqueados >= `requiredBlockedWorkers`; `SATURATED` se bloqueio parcial; sem evidência não há episódio, inclusive CPU pura) — `running == 0` deixa de ser prova porque no JDK 25/26 `getRunningThreadCount()` retorna 0 sempre (JDK-8322732); `runningAtPeak` segue informativo. Sondagem periódica fora de episódio (1 coleta a cada `max(1 s, 4×intervalo)` enquanto `active >= 1`, logo na primeira amostra ativa após ociosidade ≥ período de sondagem) e coleta a cada amostra em episódio aberto; falha na coleta ignora o tick (`captureBlocked` retorna `-1`) e fecha episódio aberto por stale se persistir; histerese 8 amostras ou `max(8×intervalo, 300 ms)` sem condição; tempos internos em `nanoTime` (epoch ms lido só ao abrir o episódio e usado no `emit`). Limiar de 80% em `Report.samplerSustained` passa a rejeitar negativos e `blockedSamples > samples`.
- CLI/Starvation (D-38): rede de segurança contra falso negativo do gate — quando há amostras e o sampler não confirma (ex.: export cedo, razão < 80%, frame nativo fora da allow-list), o CLI confirma pela fonte `jfr-simultaneous` se eventos JFR reais (não ociosos, nunca sintéticos) mostram ≥ `requiredBlockedWorkers` workers do commonPool **simultaneamente** bloqueados por um trecho contínuo ≥ 500 ms (`JFR_SIMULTANEOUS_MIN_MS` = `starvation.minDuration` padrão); exigir simultaneidade (e não workers distintos ao longo do episódio, regra legada `jfr-overlap` de `samples == 0`) evita confirmar rajadas isoladas e mantém CPU pura como candidato. Episódios ganham campos aditivos `jfrSimultaneousWorkers` e `jfrSimultaneousMs`; `confirmationSource` ganha o valor `jfr-simultaneous` (schema v1 aditivo). Reanálise do JFR antigo do run1 com o CLI novo: 200/281 = 71,2% no sampler, mas 7 workers simultâneos por até 948 ms → confirmado `jfr-simultaneous` e gate padrão FAIL rc 1.
- Script `scripts/verify-starvation-integration.sh`: 5 cenários (`sleep`, `nativeio`, `cpu-then-nativeio` com CPU longa antes do socket, `selector` e `cpu-full`), `-Djava.util.concurrent.ForkJoinPool.common.parallelism=4`, marcador `BLOCKING` impresso dentro do lambda e aguardado após `READY` (sleep de ~3 s depois do bloqueio real), kill abrupto com fallback WinPID, asserções regex em qualquer posição do JSON (`starvationConfirmed`/`starvationCandidates`, `confirmationSource`, `kind`, `samples`/`blockedSamples > 0`, `blockedStacks` com o frame esperado, `requestContext` none; `cpu-full` sem episódio e gate PASS) e dump de `.err` em falha; job de CI `starvation-integration` (JDK 21) com upload de artefatos em falha. `.gitattributes` fixa `*.sh` em LF.

### Corrigido
- CLI: `gate --format json` volta a emitir o relatório JSON em stdout/`-o`; linhas de regra e `gate: PASS/FAIL` vão para stderr, sem mudar o exit code.
- Starvation (revisão por pares, D-36): episódio só é confirmado com blocos JFR **reais** antes de qualquer bloco sintético; sintéticos só para episódio confirmado com fonte `sampler` e worker com tarefa parcial sem **qualquer** bloco JFR real não ocioso sobreposto; `requestContext` recalculado com os blocos finais; episódios no mesmo instante fundem mantendo o kind mais severo.
- Starvation: texto, gate e `blockedRatio` usam os **workers efetivos** (pico `blockedThreadCount` do sampler quando `confirmationSource=sampler`, senão `blockedWorkers` JFR reais); `requiredBlockedWorkers` emitido pelo agente é informativo e o CLI recalcula o mínimo em aritmética `long`; contadores malformados (negativos ou `blockedSamples > samples`) são normalizados, nunca confirmam e contaminam episódios fundidos; linhas de stack negativas (`arquivo:-2`) são aceitas.
- Relatório: avisos de amostragem de `CpDTaskExec` só aparecem sem `CpDTaskStart` (com `CpDTaskStart`, `CpDTaskExec` é emitido para toda tarefa rastreada e há aviso próprio); tarefa sem snapshot vira nível 2 `<sem-contexto>` (nunca descarte), `noSnapshot` fica reservado `0`; identidades de escopo/contagem corrigidas em docs 06/07/12 e D-34 (D-36).
- Scripts: `verify-schema.sh` usa `LC_ALL=C` também no `comm` (funcionava só em locale C; quebrava em `pt_BR.UTF-8`).
- Classificação: bloqueios em threads não-worker vão somente para `discarded["non-worker-thread"]` (nunca para `unattributed`, atribuídos ou `inScopeBlockEvents`); `totalBlockEvents` mantém o sentido anterior.
- Relatório: bloqueio em andamento no fim da gravação (kill abrupto) e workers bloqueados sem evento JFR de sleep deixam de sumir do relatório; episódio confirmado sem contexto de request é exposto explicitamente (`requestContext: none`, `<sem-contexto>`, aviso no gate) e nunca inventa request/endpoint.
- Agente: corrida de shutdown do JFR (D-28, `setDumpOnExit` removido).
- CLI: contenção interna do agente (ex.: `TaskListenerImpl.emit` na thread chamadora do help-join) vai ao bucket AGENT-INTERNAL e fica fora do gate (D-29); nível 2 agrupado por assinatura de bloqueio com `callerFrame` (D-15/D-17); `primitiveFrame` preserva o bloqueio real (D-23).
- Starvation: confirmação por eventos com limiar calibrado e `blockedRatio` (D-22/D-25); help-join grava `CpDTaskExec` na thread chamadora (D-24); gate fail-safe com `task.eventMode=off` e clamp de `task.minDuration` (D-27).
- CI: job `Verify (JDK 17/21/25/26)` roda `./mvnw -B verify` e valida o JSON contra `report-schema-v1.json` (D-30).

### Limitações conhecidas (0.3.0, D-35/D-36/D-37)
- O limiar de 80% das amostras continua sem held-out independente (pendência P1): a fronteira 4/5 é testada e os cenários `sleep`/`nativeio`/`cpu-then-nativeio`/`selector`/`cpu-full` rodam em CI, mas não substituem um dataset externo não usado no ajuste. As ~81 amostras de I/O nativo inferidas no run1 (200/281 = 71,2%) não foram recontadas no JFR antigo; a regressão é coberta pelo cenário `nativeio`. A allow-list de I/O nativo cobre topo nativo de E/S (socket/arquivo/canal/poll/seletor); bloqueio nativo fora dessa lista (ex.: syscall próprio via FFM/JNI, ou outro JDK com frames diferentes) não é reconhecido. A rede de segurança `jfr-simultaneous` (D-38) reutiliza o limiar calibrado de workers e o `minDuration` padrão (500 ms), mas também não foi calibrada em dataset externo; o JFR só grava o evento de bloqueio ao concluir a chamada, então bloqueios ainda em andamento no kill abrupto não entram na simultaneidade medida (o trecho é um limite inferior).
- O sampler chama `Thread.getAllStackTraces()` a cada amostra durante episódio ativo e, fora de episódio, no máximo uma vez a cada `max(1 s, 4×intervalo)` enquanto houver worker ativo (em CPU contínua, ~1 coleta/s); falha nessa coleta (`-1`) ignora o tick — amostras podem faltar no episódio, sem contar 0 falso.
- Tarefas parciais/pareamento usam o fim da gravação global (multi-arquivo/corte no meio de `doExec`), e a duração de blocos sintéticos é aproximada em ms (interseção episódio × tarefa parcial).
- `scripts/verify-starvation-integration.sh` depende de `kill -9` por PID (fallback `taskkill` via `/proc/<pid>/winpid` no Windows), `grep -E`, `sleep 3` depois de `BLOCKING` (além da espera por `READY`/`BLOCKING`) e tempos de ~4–8 s por cenário; em runner muito lento pode exigir ajuste de tempo. O check `Starvation integration (JDK 21)` ainda não é required nos rulesets (ação manual no GitHub; ver D-30/D-32). Os demais itens de held-out/JMC/soak seguem pendentes.

## [0.2.1] — 2026-12-31

Hotfix da linha 0.2.x (D-28/D-31): corrige a corrida de shutdown do JFR e destrava o CI.

### Corrigido
- Agente: corrida de shutdown do JFR (D-28) — `setDumpOnExit(true)` removido de `JfrRecorder`; com `jfr.dumpPeriod > 0` (padrão 1m) o `agent.jfr` podia sair com 0 bytes (`Missing chunkfile when writing recording`). O hook próprio de parada continua escrevendo o destino e o dump periódico cobre morte abrupta; teste de soak `JfrRecorderShutdownTest`.
- CI: gate M0 na `main` (YAML `on:` sem aspas e exceções internas do JDK capturadas) — mudança só de CI, sem efeito nos artefatos publicados.

### Publicado no Maven Central
- `io.github.luanvalente:commonpool-doctor-parent:0.2.1` (POM pai)
- `io.github.luanvalente:commonpool-doctor-bootstrap:0.2.1`
- `io.github.luanvalente:commonpool-doctor-agent:0.2.1`
- `io.github.luanvalente:commonpool-doctor-cli:0.2.1`
- `io.github.luanvalente:commonpool-doctor-junit:0.2.1`
- `commonpool-doctor-demo` não é publicado.

## [0.2.0] — 2026-12-30

M2: operação da CLI (gate/JSON/merge), starvation, propagação de contexto, MAP maduro, extensão JUnit e build de publicação no Maven Central.

### Adicionado
- CLI: `--format json` (schema v1 em `report-schema-v1.json`), `gate --fail-over`, `merge`, filtros `--requests`, `--endpoint`, `--min-blocked-ms`, `--max-stack-frames`.
- Agente: evento `CpDStarvation` + sampler daemon com episódios BLOCKED_ALL/SATURATED (DET-11/12) e agrupamento por rajada.
- Propagação de contexto `propagate=mdc|otel|all` (MDC por chave configurada; OTel via MethodHandle; degrada para off com aviso quando ausente).
- Modo MAP maduro: `TaskContextMap` com listras, `maxEntries` e `MAP-DEGRADED` no `CpDAgentInfo`.
- Módulo `commonpool-doctor-junit`: extensão JUnit 5 com `@FailOnCommonPoolBlocking`.
- Profile Maven `release` no `pom.xml` pai: sources jar, javadoc jar (`doclint=none`), assinatura GPG, `central-publishing-maven-plugin` (exclui `commonpool-doctor-demo`). Metadados `scm`, `developers`, `issueManagement` e `url` para o Central.

### Corrigido
- Atribuição de bloqueios: join temporal ajustado (tolerância do fim do bloco e exclusão de worker ocioso), mais eventos atribuídos sob carga (N2).
- Sampler de starvation: mantém episódio enquanto `running < parallelism` e há fila ou trabalhadores ativos; kind decidido pelo pico da janela (N1/B4).
- Relatório: linha de total de eventos de bloqueio vistos (N3), `unattributed.stacks[]` preenchido no JSON (N4), `poolSize` rotulado como "na inicializacao" (N5).
- Dump periódico legível após kill abrupto; aviso único para configuração inválida; observação de attach dinâmico no README (N6).
- README documenta o aviso do JDK para attach dinâmico (`-XX:+EnableDynamicAgentLoading`).

### Publicado no Maven Central
- `io.github.luanvalente:commonpool-doctor-parent:0.2.0` (POM pai)
- `io.github.luanvalente:commonpool-doctor-bootstrap:0.2.0`
- `io.github.luanvalente:commonpool-doctor-agent:0.2.0`
- `io.github.luanvalente:commonpool-doctor-cli:0.2.0`
- `io.github.luanvalente:commonpool-doctor-junit:0.2.0`
- `commonpool-doctor-demo` não é publicado (fixture de validação, excluído por `excludeArtifacts`).

### Overhead medido (release)
JMH 1.37, JDK 21 Temurin, 3 warmup + 5 iterações de 1 s, 1 fork (`reports/release/bench/`):

| Benchmark | sem agente | FIELD | MAP |
|---|---|---|---|
| cpuStream (ns/op) | 4.086.206 | 3.795.989 | 3.429.173 |
| forkChild (ns/op) | 556 | 859 | 812 |
| forkRoot (ns/op) | 8.645 | 8.800 | 14.096 |
| doExecTrivial (ns/op) | 0,414 | 0,410 | 0,643 |

Custo do agente no fork de filho ~250–300 ns; `cpuStream` dentro do ruído (erro de ±5–20%, 1 fork). A meta de 30 ns para fork de filho não é atingida.

### Limitações conhecidas
- `merge` de dumps de JVMs distintas pode falhar (exit 3 com mensagem) por colisão de IDs de tipos JFR (D-12).
- Attach MAP no meio da carga não atribui tarefas já em execução.
- Propagação OTel sem teste ponta a ponta (CTX-10/INS-13 sem agente OTel local).

[0.2.1]: https://github.com/LuanValente/commonpool-doctor/releases/tag/v0.2.1
[0.3.0]: https://github.com/LuanValente/commonpool-doctor/releases/tag/v0.3.0
[0.2.0]: https://github.com/LuanValente/commonpool-doctor/releases/tag/v0.2.0
