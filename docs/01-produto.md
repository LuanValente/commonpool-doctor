# 01 · Produto

## 1. Problema

`ForkJoinPool.commonPool()` é um pool único, compartilhado por toda a JVM, usado por `parallelStream()`, por `CompletableFuture` (sem executor), por `ForkJoinTask.fork()` e, em relatos recentes, disputado também por virtual threads. Ninguém o gerencia, ninguém o limita por request, e o `parallelism` padrão é `availableProcessors() - 1`.

Quando uma tarefa desse pool faz I/O ou espera um lock:

- o worker fica parado (a thread **não** fica em CPU);
- o pool passa a ter menos workers úteis; se todos pararem, **toda** a JVM que depende do commonPool trava, mesmo endpoints que nunca pediram paralelismo;
- as métricas usuais enganam: CPU baixa, latência alta, "não parece código nosso";
- o sintoma no dump é genérico (`ForkJoinPool.commonPool-worker-3` parado em `socketRead`/`park`), sem request, sem endpoint, sem duração;
- o incidente clássico de 2026 (Housing.com, 10/08/2026) começou ao **subir o CPU limit de 1,5 para 2,5 cores**: o parallelism saiu de 1 e ativou um `parallelStream()` dormente com I/O no Elasticsearch. O rollback só do request de CPU não resolveu; era preciso reverter o limit.

E há dois efeitos colaterais relacionados: o contexto (MDC, traceId/spanId) **não** é propagado para as lambdas de `parallelStream` (OTel issue #12000, fechada como stale em 03/10/2025; Micrometer context-propagation #138 aberta desde 2023), então nem logs nem traces conseguem dizer quem causou o bloqueio.

## 2. Proposta de valor

> **"Em qualquer JVM em produção, sem APM, diga em 10 segundos qual request, em qual endpoint, por quanto tempo e em qual stack bloqueou o ForkJoinPool.commonPool."**

Três cunhas, nesta ordem de importância:

1. **Atribuição por request** (o que ninguém tem em OSS): cada bloqueio em worker carrega requestId/traceId/spanId/endpoint de origem. É o que transforma "o pool travou" em "o GET /search do cliente X travou o pool por 4,2 s às 14:03".
2. **Conserto da propagação de contexto** em `parallelStream`/commonPool (feature opt-in): resolve OTel #12000 e o "MDC sumiu no worker" sem workaround manual. Não é só um bugfix: é o veículo da atribuição.
3. **Starvation + relatório por endpoint + gate de CI**: a agregação que ninguém faz (blocked ms por endpoint, p95 por episódio, top stacks, episódios em que todos os workers pararam, requests afetados) e o botão `--fail-over` para impedir regressão.

## 3. Personas

| Persona | O que quer | O que a lib entrega |
|---|---|---|
| Dev de backend (usuário principal) | Descobrir qual endpoint/código está pendurando o commonPool e provar com stack | `report` por endpoint + top stacks + trecho de timeline |
| SRE/on-call | Culpado, escopo e tempo durante o incidente | episódios de starvation, requests afetados, "primeiro request que abriu o buraco" |
| Tech lead / plataforma | Adotar em N serviços sem APM novo, sem overhead surpresa | um `-javaagent` + 2 properties, overhead documentado, relatório em CI |
| Maintainer de lib/framework | Garantir que sua lib não bloqueia o commonPool (testes) | modo teste (JUnit) que falha com request+pool no erro |

## 4. Casos de uso (user stories)

- **US-1 (produção, diagnóstico):** como dev, rodo a JVM com `-javaagent:commonpool-doctor.jar` e, após um incidente, gero `commonpool-doctor report app.jfr`; vejo por endpoint: nº de episódios, blocked ms total/p95, top 5 stacks e requests afetados.
- **US-2 (produção, ao vivo):** como on-call, com `observe` ligado a um arquivo JFR rotativo, vejo os episódios de starvation no momento em que acontecem, com os endpoints que os causaram. (M3; M1 só arquivo.)
- **US-3 (CI):** como tech lead, adiciono `--fail-over blockedMsPerRequestP95>50 --fail-over starvationEpisodes=0` ao job de smoke/perf e o build falha se um endpoint passar a bloquear o commonPool.
- **US-4 (testes):** como dev, quero que meu teste de integração falhe com `BlockingInCommonPoolError: GET /x bloqueou 214 ms em ForkJoinPool.commonPool-worker-2 [requestId=... spanId=...]` em vez de esperar um teste ficar lento.
- **US-5 (propagação):** como dev, ligo `propagate=mdc,otel` e meus logs dentro de `parallelStream()` passam a ter o MDC do request, e meus spans filhos passam a ter o parent correto — sem `Context.wrap` manual.
- **US-6 (custom pool):** como dev, quero marcar `ForkJoinPool`s próprios (ex.: `new ForkJoinPool(8)`) como escopo adicional, porque também podem ser o gargalo. (opt-in, M2.)

## 5. Métricas de sucesso

| Dimensão | Métrica | Meta (M1–M2) |
|---|---|---|
| Corretude | bloqueios atribuídos a um request com stack completa; zero contexto trocado entre requests | 100% nos testes; 0 falhas na matriz de estresse |
| Precisão | eventos de bloqueio com overlap comprovado / eventos reportados | 100% (o que não tiver overlap vira `unattributed`, não é chutado) |
| Custo | overhead de CPU no caminho sem bloqueio (stream CPU-bound pequeno, 1k itens) | ≤ 2% (meta), ≤ 5% (limite) |
| Custo | alocação por `fork()` quando o pai já tem snapshot | 0 bytes adicionais |
| Robustez | exceções lançadas pelo agente para o app | 0 (sempre) |
| Memória | retenção de tarefas/conteúdos após GC | 0 (teste com WeakReference + System.gc()) |

## 6. Concorrência e posicionamento

| Concorrente | O que cobre | O que a lib explora |
|---|---|---|
| BlockHound (1.511★, 2018) | detecta bloqueio em thread marcada non-blocking; feito para teste | commonPool não é o default; sem request; sem relatório por endpoint. Nossa lib **não** tenta substituí-lo: quando BlockHound está presente, nossos hooks de teste delegam a ele (doc 06) |
| async-profiler (9.222★) | amostragem de CPU/wall/lock | sem atribuição por request, sem "episódio de starvation" por endpoint |
| JFR (JDK 26) | eventos de bloqueio (ThreadPark, JavaMonitorEnter, SocketRead, FileRead…) | não há evento de ForkJoinPool; não carrega request/span |
| jfrq (1★, 2026) / jafar (73★) | CLI/shell de análise de JFR | leem o que existe; não instrumentam tarefa nem propagam contexto |
| Quarkus JFR extension | request ID em eventos REST | não detecta bloqueio |
| Datadog dd-trace-java PR #13872 (draft, 07/12/2026) + #11050 | PoC interno de critical-path analysis; marca tarefas lógicas e esperas em JFR | fechado, "not for merge", exige APM; nós somos OSS, sem APM, com recorte no commonPool |
| JProfiler (comercial) | request tracking + inline async executions | comercial, request tracking desligado por padrão |

**Posicionamento:** não é APM, não é profiler de CPU, não é linter. É o **diagnóstico do pool compartilhado**, com atribuição por request, que pode ser usado sozinho (arquivo JFR + CLI) ou ao lado de OTel/BlockHound.

## 7. Escopo por versão (resumo; roadmap no doc 10)

- **v0.1 (M1):** agente `-javaagent`, injeção de campo, captura em `fork`, atribuição de bloqueios em workers do commonPool via JFR + join temporal, evento próprio, CLI `report`. Demo funcionando.
- **v0.2 (M2):** `--fail-over` + JSON, starvation sampler, propagação MDC/OTel opt-in, fallback de mapa (attach dinâmico) e modo teste JUnit.
- **v0.3 (M3):** live `observe`, custom pools, HTML, integração opcional com Micrometer (métricas agregadas), hardening JDK 21/25/26, publicação Maven Central.

## 8. Fora de escopo desde já (para evitar deriva)

- UI web própria, servidor, banco de dados, backend SaaS.
- Coleta contínua de CPU/alocação (não é profiler).
- Análise estática de código-fonte (não é linter).
- Detecção de deadlock genérica, vazamento de memória, pinning de virtual threads (só se virar um event hook trivial depois; hoje não).
- Suporte a Kotlin coroutines/Reactor como cidadãos de primeira classe (a fronteira é `ForkJoinTask`; o que estiver dentro de um stream/FJTask é coberto).
