# Plano M2 (v0.2) — gate, JSON, starvation, propagação, MAP maduro, JUnit

Base: branch `m1` @ `747a731` → branch `m2`. Versão mantida em `0.2.0-SNAPSHOT`
(roadmap: M2 = v0.2). Escopo autoritativo: `docs/10-roadmap.md` (M2) + doc 07 §2,
doc 06 §5, doc 05 §5–6, doc 09 §2.1–2.4. Fora do M2 (M3): observe/RecordingStream
live no CLI, hook/CpDBlock, HTML, publicar no Maven Central.

## WP0 — Base e decisões
- Branch `m2` a partir da M1; este plano; registrar desvio do merge/RecordingStream do JUnit se houver.

## WP1 — CLI: JSON v1, gate, merge, opções
- `--format json` com schema v1 em `cli/src/main/resources/.../report-schema-v1.json`; escrita à mão (sem dependências), UTC no JSON.
- `gate --fail-over metrica>limite|=limite` (doc 07 §2.4): linhas PASS/FAIL, exit 1 se alguma regra falhar; sem regra = report exit 0. Exit codes 0/1/2/3/4.
- `merge a.jfr b.jfr -o saida.jfr`: concatenação de chunks JFR validada empiricamente (report lê os dois dumps); se a concatenação não funcionar em alguma JDK, documentar limitação.
- `--requests`, `--endpoint`, `--min-blocked-ms`, `--max-stack-frames` já parseados no M1: ligar no JSON e garantir filtros.
- Golden files (texto e JSON) em `cli/src/test/resources/golden/` a partir da fixture do demo, com `generatedAt` normalizado no teste.

## WP2 — Starvation sampler (DET-11/12)
- Evento `CpDStarvation` (doc 07 §1.2) + `StarvationSampler`: thread daemon `commonpool-doctor-sampler`, `Thread` simples, intervalo configurável (250 ms), condições BLOCKED_ALL/SATURATED do doc 06 §5, histerese (fim após 2 amostras falsas), `starvation.minDuration` = 2×intervalo, `partial` a cada `starvation.maxEventInterval` (30 s), `parallelism==1` nunca emite.
- `CpDAgentInfo.starvation` reflete o sampler efetivamente ligado; CLI substitui o placeholder: seção STARVATION com episódios, opener (primeiro bloqueio sobreposto) e endpoints envolvidos; JSON `episodes[]`; episódios parciais do mesmo início são mesclados no CLI (vale o mais longo).
- Demo: cenário que satura o pool (muitos sleeps simultâneos com parallelism limitado via `-Djava.util.concurrent.ForkJoinPool.common.parallelism`) para DET-11.

## WP3 — propagate=mdc|otel|all (CTX-8/9/10, INS-13)
- `AppContextAttacher` no agente registrado em `Bridge.init(capture, attacher)`: MDC via MethodHandles no app loader (só as chaves configuradas `mdc.*`, salva/restaura, nunca `clear()`); `clearOnEmpty=true` remove as chaves em tarefas EMPTY; OTel via MethodHandle (`Context.current`/`makeCurrent`/`Scope.close`, `Span.current` para trace/span/endpoint) resolvidos fora do hook, degrada para off com 1 aviso se ausente.
- Captura na borda estendida com OTel quando propagate inclui otel (doc 05 §6).
- `propagate=off` (default) não muda comportamento do M1.

## WP4 — MAP maduro
- Teste de contenção do `TaskContextMap` (8 threads × N ops, contadores e integridade), `maxEntries` → `MAP-DEGRADED` no `CpDAgentInfo` de shutdown quando degradado.
- Attach validado nos 4 JDKs (17/21/25/26) com a demo.

## WP5 — Módulo `junit` (commonpool-doctor-junit)
- `@ExtendWith(CommonPoolDoctorExtension.class)` + `@FailOnCommonPoolBlocking` (método/classe): listener em memória via `RecordingStream` (eventos de bloqueio do JDK + `CpDTaskExec` se o agente estiver ativo, join temporal síncrono no fim do teste), lança `BlockingInCommonPoolError` com duração, thread/worker, request/endpoint (se houver agente) e stack. Sem agente, casa por nome da thread worker do commonPool.

## WP6 — Validação e docs
- Matriz doc 09 §2.1–2.4 focada nos IDs do M2 (CTX-8/9/10, INS-5/13, DET-11/12/13, CLI-2/3/4/7) nos JDKs 17/21/25/26; benchmark MAP × FIELD (JMH existente + modo MAP).
- `reports/m2/` com evidências; README com seção CI (gate Maven/Gradle), propagate e JUnit; `DECISOES.md` atualizado.

## Aceite (doc 10)
gate pass/fail em fixture • propagate=mdc com requestId nos logs do stream e MDC restaurado após join-help • starvation no demo (DET-11) • attach nos 4 JDKs • teste JUnit falha com mensagem útil.
