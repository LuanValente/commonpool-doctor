# Changelog

Formato baseado em [Keep a Changelog](https://keepachangelog.com/pt-BR/1.1.0/) e SemVer enquanto `0.y.z`.

## [Não publicado] — develop (0.3.0-SNAPSHOT)

> **Aviso sobre 0.2.0:** a versão 0.2.0 publicada no Maven Central tem a corrida de shutdown do JFR (D-28): com `jfr.dumpPeriod > 0` (padrão 1m), `setDumpOnExit(true)` disputa com o hook de parada e o `agent.jfr` pode sair com 0 bytes (`Missing chunkfile when writing recording`). A correção está em `develop` e no patch `hotfix/0.2.1` (não publicado; aguardando decisão de release).

### Adicionado
- Agente: evento `CpDTaskStart` no início do `doExec` (pareamento exato start↔exec; tarefa em andamento vira parcial até o fim da gravação) e evidência por amostragem no `CpDStarvation` (`samples`, `blockedSamples`, `blockedThreadCount`, `requiredBlockedWorkers`, `blockedStacks`) — D-33.
- CLI: janelas explícitas (`recordingWindow`, `taskWindow`), classificação de escopo explícita (`discarded` com `non-worker-thread`, `idle-worker`, `pool-out-of-scope`, `endpoint-filtered`; `inScopeBlockEvents`/`inScopeBlockedMs`), `partialTasks`, `requestContext`/`noRequestContextEvents`/`noRequestContextBlockedMs`; blocos sintéticos do sampler para sleeps em andamento; confirmação de starvation por amostras sustentadas (`confirmationSource: sampler`; fallback `jfr-overlap` só sem amostras) — D-33/D-34.
- Gate: regra padrão `starvationConfirmed=0` (opt-out `--allow-starvation`; regra explícita `starvationConfirmed` substitui a padrão) com evidência na linha de falha (duração, workers, fonte, sem request context).
- Schema v1 aditivo (`report-schema-v1.json`) para os novos campos.
- Docs 06/07/12 §12: guia do problema real (`sinal → causa → correção`), exemplo de executor Spring com rejeição fail-fast, por que virtual threads não removem o `parallelStream` do commonPool e o limite do `ManagedBlocker`.
- Script `scripts/verify-starvation-integration.sh`: integração leve com `parallel()` + sleep + kill abrupto validando campos novos, confirmação por sampler e gate padrão.

### Corrigido
- CLI: `gate --format json` volta a emitir o relatório JSON em stdout/`-o`; linhas de regra e `gate: PASS/FAIL` vão para stderr, sem mudar o exit code.
- Classificação: bloqueios em threads não-worker vão somente para `discarded["non-worker-thread"]` (nunca para `unattributed`, atribuídos ou `inScopeBlockEvents`); `totalBlockEvents` mantém o sentido anterior.
- Relatório: bloqueio em andamento no fim da gravação (kill abrupto) e workers bloqueados sem evento JFR de sleep deixam de sumir do relatório; episódio confirmado sem contexto de request é exposto explicitamente (`requestContext: none`, `<sem-contexto>`, aviso no gate) e nunca inventa request/endpoint.
- Agente: corrida de shutdown do JFR (D-28, `setDumpOnExit` removido).
- CLI: contenção interna do agente (ex.: `TaskListenerImpl.emit` na thread chamadora do help-join) vai ao bucket AGENT-INTERNAL e fica fora do gate (D-29); nível 2 agrupado por assinatura de bloqueio com `callerFrame` (D-15/D-17); `primitiveFrame` preserva o bloqueio real (D-23).
- Starvation: confirmação por eventos com limiar calibrado e `blockedRatio` (D-22/D-25); help-join grava `CpDTaskExec` na thread chamadora (D-24); gate fail-safe com `task.eventMode=off` e clamp de `task.minDuration` (D-27).
- CI: job `Verify (JDK 17/21/25/26)` roda `./mvnw -B verify` e valida o JSON contra `report-schema-v1.json` (D-30).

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

[0.2.0]: https://github.com/LuanValente/commonpool-doctor/releases/tag/v0.2.0
