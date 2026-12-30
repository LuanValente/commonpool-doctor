# Matriz de validação — M2 (v0.2.0-SNAPSHOT, branch `m2`)

Ambiente: Windows, JDKs Temurin 17.0.21.1 / 21.0.13.1 / 25.0.5 e Oracle 26.0.2.1
(locais). IDs do doc 09 §2.1–2.4 focados no escopo M2 (doc 10).

## Aceite M2 (doc 10)

| Critério | Resultado | Evidência |
|---|---|---|
| `gate` falha/passa em fixture | OK | `reports/m2/jdk21-temurin-cli/gate-fail.txt` (exit 1), `gate-pass.txt` (exit 0); CLI-3/CLI-4 abaixo |
| `propagate=mdc`: logs do stream com requestId; MDC restaurado após join-help | OK | `reports/m2/jdk21-temurin-propagate/` — 8/8 workers `mdcRequestId=req-m0-001`, `MDC intacto: true` (CTX-8) |
| Starvation aparece no demo (DET-11) | OK | `reports/m2/jdk21-temurin/` — 1 episódio BLOCKED_ALL 547 ms, peakQueued=4, parallelism=2 |
| Attach funciona nos 4 JDKs (INS-5) | OK | `reports/m2/jdk{17,21,25,26}-temurin-attach/` — attachExit=0, reportExit=0, `mode=MAP`, `starvation=true` |
| Teste JUnit falha com mensagem útil | OK | `reports/m2/junit/` — fixture bloqueante falha com `BlockingInCommonPoolError` (duração/thread/stack); saudável passa |

## IDs M2 (doc 09)

| ID | Resultado | Nota |
|---|---|---|
| CTX-8 | OK | ver aceite; MDC aplicado por chave configurada, anteriores preservados |
| CTX-9 | OK (parcial) | `reports/m2/jdk21-temurin-ctx9/`: 1ª stream vê `ctx9-first` (8/8); 2ª stream (sem MDC) vê null nos dois modos de `clearOnEmpty` — restore entre tarefas já limpa o worker, então true/false convergem neste fixture; sem vazamento entre tarefas |
| CTX-10 | SKIP documentado | agente OTel não disponível localmente (apenas `opentelemetry-bom` em ~/.m2); código via MethodHandle presente; validar em CI com OTel no classpath |
| INS-5 | OK | attach MAP nos 4 JDKs (acima); 0 episódios nesses runs (workload não saturava) |
| INS-13 | SKIP documentado | idem CTX-10: sem o agente OTel local não há como exercitar a coexistência; nenhum campo novo colide por construção (FIELD só adiciona `cpdSnapshot` em ForkJoinTask) |
| DET-11 | OK | BLOCKED_ALL 547 ms com parallelism=2, `starvation.interval=100ms,minDuration=200ms` |
| DET-12 | OK | parallelism=1: 0 episódios, sampler off, observação no relatório |
| DET-13 | OK | `report` 2× no mesmo dump: saídas idênticas exceto `gerado em` (`jdk21-temurin-cli/det13-run{1,2}.txt`) |
| CLI-2 | OK | `--format json` validado contra `report-schema-v1.json` (draft 2020-12) com jsonschema: `JSON-SCHEMA-VALID` |
| CLI-3 | OK | `gate --fail-over blockedEvents=0` → FAIL exit 1; `blockedEvents=100` → PASS exit 0 |
| CLI-4 | OK | `blockedMsPerRequestP95>50` → FAIL (1413 > 50) exit 1 |
| CLI-7 | OK c/ limitação | merge de 2 dumps legível (49 eventos). Limitação: concatenar dumps de JVMs distintas pode colidir IDs internos de tipos (`Unknown string encoding`) — observado com 5–6 dumps (54 eventos lidos, depois aborto). O `merge` agora valida a concatenação relendo o resultado; em caso de colisão falha com exit 3 e mensagem clara, sem deixar arquivo ilegível. Evidência: `reports/m2/jdk21-temurin-big/` |
| CLI-9 | PARCIAL | dump de 730 KB (6 partes; merge de 6 bloqueado pela limitação acima): `report` em ~0,3 s. O alvo de 100 MB/200k eventos não foi exercitado; revalidar com workload maior antes do release |

## Benchmark MAP × FIELD (JMH, run curto wi=1/i=2, JDK 21)

`reports/m2/bench/` (`jmh-noagent.json`, `jmh-field.json`, `jmh-map.json`):

| Benchmark | sem agente | FIELD | MAP |
|---|---|---|---|
| forkChild (ns/op) | 789 | 723 | 875 |
| forkRoot (ns/op) | 1381 | 6337 | 11979 |
| cpuStream (ns/op) | 2879194 | 3000008 | 2780769 |
| doExecTrivial (ns/op) | 0,5 | 0,5 | 0,5 |

MAP ~2× FIELD em `forkRoot` (hash+lock por tarefa raiz), como esperado; `cpuStream`
sem overhead perceptível. Run curto infla absolutos (mesma ressalva do M1:
revalidar com warmup maior antes do release).

## Bug encontrado e corrigido no WP4

O `TaskContextMap` do M1 (CAS open-addressing) falhou no novo teste de contenção
(109 erros de integridade, 8 threads × 5000 put/get/remove): corrida tombstone/get
e `maybeGrow` sem sincronização com puts em voo. Reescrito com 64 listras
(lock + HashMap por identidade), preservando WeakReference/purge/maxEntries.
Bootstrap 8/8 verde. Commit `1bad209`.