# 02 · O que a lib NÃO pode ser

Este documento é um contrato. Se uma decisão de implementação violar algo aqui, a decisão está errada — ou este documento precisa ser mudado explicitamente.

## 1. Non-goals (não faz e não vai fazer)

| Não é | Por quê | O que fazer se o usuário pedir |
|---|---|---|
| APM / tracer distribuído | Já existem OTel, Datadog, SkyWalking; o valor aqui é o diagnóstico do pool | exportar eventos JSON (doc 07) para o APM consumir |
| Profiler de CPU / alocação | async-profiler/JFR já cobrem; amostragem de CPU diluiria o foco | apontar a ferramenta certa |
| Linter estático de `parallelStream` | é outro produto, e ferramentas 0★ ocupam esse espaço em semanas | nenhuma análise de código-fonte no escopo |
| Detector de vazamento de memória, deadlock genérico, pinning de virtual threads | cada um é uma lib | só entra se virar um event hook trivial (não é prioridade) |
| Servidor/UI/SaaS/banco | o relatório é um arquivo + CLI; produção não deve ganhar mais um processo para operar | HTML/JSON estáticos no M3 |
| Mecanismo de "consertar" a aplicação | ela **diagnostica**; a correção (trocar pool, tirar I/O do stream) é humana | modo teste bloqueia antes do merge |
| Dependência obrigatória de OTel, Micrometer, SLF4J, Reactor | a lib precisa rodar em app pelado | integrações via reflexão, detectadas em runtime |

## 2. Anti-padrões proibidos (com o sintoma que cada um causa)

1. **"`finally { MDC.clear(); }`"** — apaga o contexto do request que executou uma subtarefa de forma síncrona (join-help). Sintoma: logs do request perdem requestId depois de um stream. → salvar o contexto anterior e restaurar (doc 05 §4).
2. **Capturar contexto em todo `fork()` lendo MDC/OTel** — milhões de lookups por stream; sintoma: throughput cai e o MDC (que copia mapa) vira hotspot. → capturar só quando a tarefa é raiz e o fio não tem snapshot; filhos herdam referência (doc 05 §3).
3. **Clonar o mapa MDC inteiro no snapshot** — alocação e retenção de objetos grandes por árvore; sintoma: GC pressure e vazamento de valores de MDC. → snapshot com 4 Strings + referência opaca de OTel (doc 05 §2).
4. **`ThreadLocal` com referência à `Thread`/`ForkJoinTask`/`ClassLoader`** — vaza o classloader e a tarefa. Sintoma: Metaspace/old gen cresce a cada redeploy. → o snapshot não referencia thread, tarefa nem classe do app.
5. **Instrumentar `ForkJoinPool.execute`/`submit` ou `Stream`** — pega só a borda (o `execute` recebe a lambda externa, mas as subtarefas internas do stream não passam por lá; issue #12000 do OTel é exatamente isso) e depende de classes de stream. → instrumentar só `ForkJoinTask` (`fork`, `doExec`, `reinitialize`).
6. **Hook que lança exceção** — `NoClassDefFoundError` dentro do `fork` derruba a aplicação inteira. → `suppress = Throwable.class` no advice + try/catch em todo o bridge.
7. **Logar em toda chamada** (ou `System.err`) — enche o disco e o I/O do próprio agente vira bloqueio. → logs rate-limited, no máximo 1 por minuto por tipo de erro, e nunca dentro de hook.
8. **Atribuir bloqueio "pela thread"** — worker não tem request; bloquear com base em qual thread está com `park` sem cruzar com o intervalo da tarefa = culpar o request errado. → join temporal obrigatório (doc 06 §3).
9. **Contar bloqueio de thread que não é do pool** — `Thread.sleep` no request thread não é starvation do commonPool; `ForkJoinPool` custom fora do escopo é só se opt-in. → só workers do commonPool (default).
10. **"Auto-instalar" sem pedir** — um agente que se instala via `Thread.start` ou lê config remota é inaceitável. → só `-javaagent`/attach explícito; zero rede.
11. **Deixar o agente engolir/alterar exceções da tarefa** — o advice `OnMethodExit` com `suppress` já garante que a exceção original segue; nunca capturar `exec()` e retornar `true`/`false` no lugar.
12. **Fallback silencioso** — attach dinâmico não injeta campo; se o relatório não disser "modo MAP degradado", o usuário acha que tem o mesmo custo do modo FIELD.

## 3. Restrições invioláveis (hard constraints)

| # | Restrição | Como é verificado |
|---|---|---|
| R1 | Zero exceções do agente para o app | teste de fuzz com bridge quebrado de propósito; todo advice com `suppress` |
| R2 | Zero troca de contexto entre requests | teste de estresse com 2+ requests simultâneos verificando snapshot em cada tarefa |
| R3 | Zero alocação por `fork()` de filho | JMH + `-prof gc` (alloc.rate.norm) no cenário "pai com snapshot" |
| R4 | Zero retenção de tarefas após conclusão | teste de GC com `WeakReference` + `System.gc()` em modo FIELD (campo na tarefa morre com ela) e MAP (ReferenceQueue) |
| R5 | Nenhuma classe do agente/app no bootstrap além do bridge | inspeção do jar + teste `Class.forName(bridge, false, null)` e `Class.forName(traceSnapshot, false, null)` |
| R6 | Nenhuma dependência obrigatória de OTel/SLF4J/Reactor | build do módulo agent sem essas libs em compile scope; teste com app pelado |
| R7 | Nenhuma operação de rede | revisão de dependências; teste com SecurityManager? (removido) → teste de fumaça + revisão |
| R8 | Nenhuma escrita em disco fora do caminho de output configurado | idem |
| R9 | Funciona em JDK 17, 21, 25, 26 | matriz de CI |
| R10 | Sem o agente, o JFR gerado pelo usuário é legível por qualquer parser JFR | eventos custom são ignorados por parsers desconhecidos; sem alterar eventos de sistema |

## 4. Limites de confiança (o que a lib promete e o que não promete)

- **Promete** bloqueios que passam por um dos eventos JFR habilitados (`ThreadPark`, `JavaMonitorEnter`, `JavaMonitorWait`, `SocketRead`, `SocketWrite`, `FileRead`, `FileWrite`, `ThreadSleep`) e cuja duração ≥ threshold (default 10 ms).
  - Isso cobre: `park`/`unpark` (LockSupport, `CompletableFuture.get`, `CountDownLatch.await`, filas), espera de lock intrínseco, espera de I/O de socket e arquivo de APIs JDK instrumentadas pelo JFR, `Thread.sleep`, e esperas nativas de I/O que o JFR registra.
- **Não promete** capturar:
  - bloqueio dentro de bibliotecas que fazem I/O sem passar por JDK NIO/InputStream do JFR (ex.: driver que usa `epoll` puro com JNI, espera em spin, espera de conexão do pool Hikari que na verdade é `park` → esse aparece);
  - bloqueios < threshold;
  - CPU-bound no worker (isso não é bloqueio; é profiler);
  - deadlock/livelock sem evento de espera (deadlock com `park` aparece como bloqueio longo).

## 5. Frase de posicionamento (para README e para dizer "não" a features)

> "commonpool-doctor responde **quem, em qual endpoint, quanto tempo e onde** bloqueou o `ForkJoinPool.commonPool`. Ele não é um APM, não é um profiler e não corrige o seu código: ele transforma 'o pool travou' em um culpado com request e stack — em produção, sem APM."
