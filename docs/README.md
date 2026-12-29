# commonpool-doctor — Documentação técnica

> **Status:** especificação para implementação (v0.1, 29/12/2026)
> **Nome de trabalho:** `commonpool-doctor` (disponibilidade de nome/Maven Central ainda não verificada)
> **Escopo deste documento:** o que a lib deve ter, o que faz, o que não pode ser, e como construir. Edge cases de implementação ficam no doc 08 e no doc 05.

## Para que existe

Um request HTTP faz `parallelStream()` (ou submete tarefas direto ao `ForkJoinPool.commonPool()`) e, dentro de um worker desse pool, chama algo que bloqueia (HTTP, banco, arquivo, lock, sleep). O pool é compartilhado por toda a JVM; workers bloqueados viram starvation global, com CPU baixa, e o log/stack de um `ThreadDump` mostra `ForkJoinPool.commonPool-worker-N` parado em I/O — sem dizer **qual request** causou aquilo, **qual endpoint** foi afetado, nem **quanto tempo** o pool ficou preso. BlockHound detecta o bloqueio mas só em testes/threads marcadas e sem request. APM comercial (Datadog/JProfiler) tem pedaços, mas é fechado e caro. O agente OTel não propaga contexto em lambdas de `parallelStream` (issue #12000, fechada como stale).

`commonpool-doctor` é um **agente Java** (mais CLI) que, **em produção e sem APM**:

1. propaga a identidade do request (requestId, traceId, spanId, endpoint) para as tarefas do `ForkJoinPool`, sobrevivendo a work-stealing e aninhamento;
2. detecta bloqueios executados em workers do commonPool e atribui cada um ao request de origem — **por stack, não por amostragem**;
3. agrega por endpoint: episódios de bloqueio, blocked ms total/p95, top stacks, requests afetados e episódios de starvation;
4. permite gate de CI (`--fail-over`) e tem um modo de teste para JUnit.

## O que ela NÃO pode ser (resumo; detalhes no doc 02 e 09)

- ❌ Não é um substituto do BlockHound nem um "linter de parallelStream".
- ❌ Não é um APM, não coleta traces/métricas de negócio, não fala com backend nenhum (nem Datadog, nem OTLP).
- ❌ Não pode **quebrar a aplicação**: nenhum hook pode lançar exceção, alterar retorno, mudar ordem de execução ou reter classe do app.
- ❌ Não pode **vazar contexto entre requests** (o bug mais grave que ela pode causar) nem **reter tarefas/classloaders** (o segundo mais grave).
- ❌ Não pode custar caro no hot path: `fork()` é chamado milhões de vezes; sem snapshot novo, sem MDC read, sem alocação por fork.
- ❌ Não pode mentir: bloqueio só é atribuído a um request quando o intervalo de execução da tarefa daquele request cobre o evento de bloqueio.
- ❌ Não depende de OTel/Micrometer/SLF4J em compile-time: são integrações opcionais via reflexão, detectadas em runtime.
- ❌ Não suporta "attach + injeção de campo" (a JVM proíbe) — attach dinâmico roda em modo degradado e precisa dizer isso.

## Índice dos documentos

| Doc | Contexto | O que responde |
|---|---|---|
| [01-produto.md](01-produto.md) | Produto | problema, personas, casos de uso, métricas de sucesso, concorrência e posicionamento |
| [02-nao-pode-ser.md](02-nao-pode-ser.md) | Limites | non-goals, anti-padrões, restrições invioláveis, o que NUNCA fazer no código |
| [03-arquitetura.md](03-arquitetura.md) | Arquitetura | módulos, classloaders, bridge de bootstrap, modos de operação (field vs. map), decisões |
| [04-instrumentacao.md](04-instrumentacao.md) | Instrumentação | alvos exatos, `fork`/`doExec`/`reinitialize`, campo injetado, guarda de reentrância, Attach API |
| [05-contexto-e-concorrencia.md](05-contexto-e-concorrencia.md) | Semântica de contexto | `TraceSnapshot`, EMPTY vs. null, herança em árvore, reentrância, MDC/OTel, virtual threads |
| [06-deteccao-de-bloqueio.md](06-deteccao-de-bloqueio.md) | Detecção | eventos JFR, join temporal, hooks, concorrência, starvation sampler, precisão |
| [07-eventos-e-relatorio.md](07-eventos-e-relatorio.md) | Dados e saída | schema dos eventos JFR, CLI `report`, `--fail-over`, JSON, gate de CI |
| [08-edge-cases.md](08-edge-cases.md) | Edge cases | os 10 pontos A–J (campo×mapa, reentrância, bootstrap, redefinição, virtual threads…) + 15 extras |
| [09-testes-e-validacao.md](09-testes-e-validacao.md) | Qualidade | matriz de testes, harness de repro, JMH, critérios de aceite |
| [10-roadmap.md](10-roadmap.md) | Execução | M0–M3, entregáveis, quando parar |
| [11-riscos-e-alternativas.md](11-riscos-e-alternativas.md) | Riscos | concorrentes, riscos técnicos, decisões em aberto |
| [12-adocao-e-uso-real.md](12-adocao-e-uso-real.md) | Adoção | por que alguém instalaria e manteria, gatilhos, quando não usar, como validar a demanda |

## Regras de ouro (se ler só uma seção, leia esta)

1. **Nenhum código do agente pode lançar exceção para dentro do app.** Todo advice/bridge é `try/catch (Throwable)` e o advice usa `suppress = Throwable.class`. Erro do agente vira um contador interno + log rate-limited (nunca em stderr a cada chamada).
2. **Nada de classes do app em classes de bootstrap.** O que o `ForkJoinTask` instrumentado enxerga é só o bridge (bootstrap); o bridge só usa tipos JDK (`Object`, `String`, `ThreadLocal`, `Supplier`, `Function`, `AutoCloseable`).
3. **Contexto viaja na tarefa, não na thread.** A thread do pool é alheia ao request; a tarefa não.
4. **Salvar antes de aplicar, restaurar no finally.** Vale para o contexto interno do agente (TL_CURRENT) e para MDC/OTel (quando a propagação estiver ligada). Nunca "`clear()` cego".
5. **Capturar uma vez, no máximo.** Root captura da borda (MDC/OTel); filhos herdam a **referência** do snapshot do pai; snapshot é imutável e compartilhado.
6. **Só atribuir com overlap temporal comprovado.** Thread + intervalo de execução da tarefa (pilha) ∩ evento de bloqueio. Sem overlap → "unattributed", não chutar.
7. **Default é o mais seguro e barato:** `propagate=off`, `mode=auto`, thresholds de JFR em 10 ms, sem MDC no worker.
8. **O relatório precisa responder à pergunta do on-call em 10 segundos:** "qual endpoint deixou o commonPool preso, quando, por quanto tempo e em qual stack?".
