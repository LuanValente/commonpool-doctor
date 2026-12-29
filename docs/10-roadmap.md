# 10 · Roadmap de execução

Estimativas em "dias de trabalho de uma pessoa" e servem só para ordenar — o escopo é cortado por critério de aceite, não por data. Regra geral: **cada milestone tem de rodar de ponta a ponta** (agente → JFR → CLI) antes de começar o próximo.

## M0 — Spike de viabilidade (1–2 dias)

**Pergunta que o M0 responde:** "dá para injetar campo em `ForkJoinTask` em JDK 17/21/25/26 via premain e rodar advice inline sem quebrar nada?"

- Projeto multi-módulo vazio (bootstrap, agent, cli, demo) + build.
- Bootstrap: `Bridge` mínimo (`CURRENT`, `EMPTY`, `currentForFork`) e `TraceSnapshot`; jar no bootstrap.
- Transformer FIELD em `ForkJoinTask`: `defineField` + advice em `fork` (enter) e `doExec` (enter/exit) que só *contam* e imprimem em um buffer (sem JFR).
- Premain na ordem do doc 04 §3; forçar carga de `ForkJoinTask`; `javap` da classe transformada.
- Demo: endpoint com `parallelStream` + sleep; provar que o worker vê o snapshot e que a thread do request continua com MDC intacto.
- Rodar em JDK 17, 21, 25, 26.

**Aceite M0:** `javap` mostra 1 campo e 0 métodos novos; demo emite "worker X tarefa Y viu snapshot Z" para todos os itens; `-Xlog:exceptions` limpo; attach em runtime cai para MAP sem quebrar (pode ser um stub do mapa).

**Não fazer no M0:** JFR, CLI, OTel, sampler, map completo.

## M1 — v0.1: agente FIELD + eventos + report (1–3 semanas)

**Aceite M1 (demo de 1 comando):**

```bash
java -javaagent:commonpool-doctor-agent.jar=jfr.file=target/app.jfr -jar demo.jar
# dispara GET /sleep (8 itens × 200 ms) e GET /cpu
commonpool-doctor report target/app.jfr
# ENDPOINT   EVENTOS BLOQUEADO ...
# GET /sleep       8  1.6xx ms ...   SearchService.remote ...
```

Escopo:
- `CpdTransformer` completo: FIELD (defineField + 3 advices), fallback MAP, `getAllLoadedClasses` no premain, forçar carga, `retransformClasses` para already-loaded.
- `Bridge` completo: `CURRENT`, `GUARD`, `EMPTY`, `SKIP`, `enter`/`exit`, `currentForFork`, `reinitialize`; `TaskListener` interface + impl no agente.
- `TaskContextMap` (modo MAP) com as regras do doc 08 A.
- Captura na borda: **só MDC** via reflexão (requestId, traceId, spanId, endpoint) + provedor system-property fallback; OTel só no M2.
- Eventos: `CpDTaskExec`, `CpDAgentInfo`; configuração da gravação JFR com os 8 eventos JDK + threshold; `CpDTaskExec.isEnabled()` respeitado.
- CLI `report` texto: join temporal, agregação por endpoint, top stacks, unattributed, cabeçalho/resumo/observações; `--top`, `--no-stacks`, `--block-threshold`, `--explain`; exit codes 0/2/3/4.
- Testes: matriz 2.1 (CTX-1..9, 11..16), 2.2 (exceto 13), 2.3 (DET-1..10, 13, 14), 2.4 (CLI-1, 2, 5, 6, 8, 10); JMH do `fork` de filho e do stream CPU-bound.
- README: instalação, config, exemplo de saída, limitações (doc 02 §4), "campo `$cpd$ctx` aparece no heap dump".

**Não fazer no M1:** starvation sampler, `--fail-over`, JSON, propagate, JUnit, observe.

## M2 — v0.2: gate, JSON, starvation, propagação, MAP maduro (1–3 semanas)

- `--format json` + JSON Schema v1 no repositório; golden files.
- `gate` com `--fail-over` (regras do doc 07 §2.4) e exit codes; exemplo de job Maven/Gradle no README.
- `CpDStarvation` + sampler daemon (doc 06 §5) com histerese e `partial`; validação no harness (DET-11, DET-12).
- `propagate=mdc|otel|all` com `applyAppContext` (chaves configuráveis; `clearOnEmpty`); integração OTel via `MethodHandle` (Context.current, makeCurrent/Scope, Span.current, atributos); testes CTX-8..10 e coexistem com `-javaagent` OTel (INS-13).
- MAP: teste de contenção, `maxEntries`, `MAP-DEGRADED`; attach em todos os JDKs; banner e `CpDAgentInfo` corretos.
- Extensão JUnit 5 (`commonpool-doctor-junit`): `@ExtendWith(CommonPoolDoctorExtension.class)` + `@FailOnCommonPoolBlocking` (escopo da classe/método): registra um listener em memória (não depende de JFR) e lança `BlockingInCommonPoolError` no fim do teste com request/pool/stack. Alternativa via `mode=hook`? Não no M2: usar o mesmo mecanismo de eventos em memória (listener + join síncrono no fim do teste).
- `merge`; `--requests`; `--endpoint`; `--min-blocked-ms`; `--max-stack-frames`.
- Matriz completa 2.1–2.4 em 17/21/25/26; publish dos golden files; benchmark MAP × FIELD.

**Aceite M2:** `gate` falha/passa com fixture; `propagate=mdc` faz log dentro do stream sair com requestId e MDC restaurado após join-help; starvation aparece no demo (DET-11); attach funciona nos 4 JDKs; teste JUnit falha com mensagem útil.

## M3 — v0.3: operação (2–4 semanas, opcional por demanda)

- `observe`: `RecordingStream` + join em janela deslizante; saída texto/JSON a cada N segundos ou em episódio; `--live` no CLI (lê arquivo em crescimento? preferir stream TCP? **não**: `RecordingStream` no mesmo processo só; para outro processo, arquivo com rotação e CLI em loop `--watch`).
- `pool.scope=all` (custom pools) testado com `new ForkJoinPool(n)`.
- Modo hook (`CpDBlock`) apenas se existir caso real sem evento JFR; integração com BlockHound (não duplicar instrumentação).
- HTML estático de 1 arquivo (`--format html`), sem JS externo.
- Publicação: Maven Central (groupId real, assinatura, sources/javadoc), página de releases, `commonpool-doctor` no GitHub com issues templates, política de privacidade "zero rede".
- `jlink` sem `jdk.jfr`: caminho `jfrAvailable=false`.
- Documentação de upgrade de schema (v1 → v2 se necessário).

## Fora do roadmap (não planejado)

- Detecção de pinning de virtual threads, vazamento de memória, deadlock genérico, análise estática de código, UI web, integração com backend de APM, suporte a outras linguagens/JVMs.

## Ordem de risco (o que pode inviabilizar)

1. FIELD não funcionar em algum JDK do alvo (M0 detecta em dias; fallback MAP cobre a funcionalidade, não o custo).
2. Eventos JFR não aparecerem para os casos do harness na JDK 21 (M1 detecta; o fallback é o modo hook, M3 — ou reduzir a promessa, doc 02 §4).
3. Overhead acima do limite no stream CPU-bound (M1, JMH) — mitigar com `task.eventMode=sample` e advice enxuto; se persistir, rever a decisão de instrumentar `fork` (não há alternativa boa: é o único ponto).
