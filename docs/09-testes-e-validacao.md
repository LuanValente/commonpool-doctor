# 09 · Testes, harness e validação

## 1. Estratégia

Dois níveis, ambos obrigatórios no CI:

1. **Testes in-process (rápidos, JUnit 5):** um JVM de teste anexa o agente via Attach API (Byte Buddy Agent `ByteBuddyAgent.install()` ou nosso próprio attach) ou usa um mini-harness que chama o `premain` com um `Instrumentation` real obtido por attach. Aqui dá para forçar `mode=map`, injetar suppliers falsos, mexer no MDC e inspecionar o `Bridge` diretamente. **Limitação:** attach em teste nunca exercita FIELD (classe já carregada) — por isso o nível 2.
2. **Testes em JVM separada (fiéis ao produção):** `ProcessBuilder` sobe `java -javaagent:... -Dcommonpool.doctor.jfr.file=target/x.jfr -cp ... FixtureMain`, espera terminar, e o teste roda o CLI sobre o JFR. Cobre FIELD, JDK 17/21/25/26 e coexistência com `-javaagent` do OTel.

Ferramentas: JUnit 5, AssertJ (opcional), JMH, `jdk.jfr.consumer.RecordingFile` para inspecionar eventos nos testes, `javap`/ASM para o teste de schema do bytecode, `ProcessBuilder` para o nível 2. Sem Testcontainers, sem Docker.

## 2. Matriz de testes (o que cada um prova)

### 2.1 Contexto e propagação (doc 05)

| ID | Cenário | Esperado |
|---|---|---|
| CTX-1 | Request thread com MDC preenchido faz `list.parallelStream().map(...)` com 1000 itens; cada tarefa registra o `CURRENT` | 100% das tarefas veem o mesmo `TraceSnapshot` (referência idêntica) e os 4 campos corretos |
| CTX-2 | 2 requests concorrentes (20 threads cada) com MDC diferente; streams simultâneos | nenhuma tarefa de A vê snapshot de B (0 misturas em 10⁵ tarefas) |
| CTX-3 | Stream CPU-bound com 1M itens; contar chamadas ao `boundaryCapture` | exatamente 1 captura por stream (raiz), 0 nos filhos |
| CTX-4 | `fork()` de filho com pai portando snapshot (JMH + `-prof gc`) | `alloc.rate.norm` do caminho filho = 0 B/op |
| CTX-5 | Tarefa P (snapshot S1) faz `child.join()` (join-help, snapshot S1) | durante e depois do filho, `CURRENT` = S1 (restaurado); `exit` não apaga o pai |
| CTX-6 | P (S1) executa tarefa aninhada de outro contexto S2 via `invoke()` dentro do `exec()` | durante S2: `CURRENT`=S2; após: S1 |
| CTX-7 | `invoke()` na thread do request com MDC setado (sem fork) | MDC intacto antes/durante/depois; `CURRENT` restaurado; filhos forked dentro do `exec()` capturam o snapshot da borda |
| CTX-8 | mesmo com `propagate=mdc` | as 4 chaves do worker = snapshot durante a tarefa; valores anteriores (inclusive outras chaves) preservados após |
| CTX-9 | `propagate=mdc`, tarefa `EMPTY` em worker que acabou de rodar S1 | chaves removidas durante a tarefa e restauradas ao fim (clearOnEmpty=true); com `false`, S1 permanece |
| CTX-10 | `propagate=otel` (OTel API no classpath) | span dentro do stream tem parent correto; escopo restaurado após aninhamento; sem OTel no classpath → degrada para off com aviso |
| CTX-11 | `reinitialize()` + novo `fork()` em contexto B | tarefa carrega B; relatório nunca mostra A |
| CTX-12 | tarefa executada, depois `reinitialize()` e reexecutada no mesmo request | ctx limpo e recapturado (não é fantasma) |
| CTX-13 | `ForkJoinTask.adapt(Runnable)` e `adapt(Callable)` | snapshot atribuído nos dois |
| CTX-14 | `invokeAll(t1, t2)` e `quietlyInvoke()` | t1/t2 com snapshot correto; nenhum double-hook (contar eventos de listener = 1 por exec) |
| CTX-15 | Tarefa serializada/desserializada (`ObjectOutputStream`) | serializa sem `NotSerializableException` (campo transient); após desserializar, ctx null |
| CTX-16 | `parallelism=1` (`-Djava.util.concurrent.ForkJoinPool.common.parallelism=1` ou 0) | stream roda na thread chamadora; nenhum bloqueio atribuído a worker; relatório mostra aviso |
| CTX-17 | virtual threads chamando `parallelStream` bloqueante | atribuição correta (poolKind=0) — validar comportamento de `eventThread` na JDK alvo |

### 2.2 Instrumentação e classloading (doc 04)

| ID | Cenário | Esperado |
|---|---|---|
| INS-1 | `javap -p` na classe transformada em FIELD | 1 campo novo `$cpd$ctx` (private transient synthetic), 0 métodos novos |
| INS-2 | bytes da classe em MAP | schema idêntico ao original (nenhum campo/método novo) |
| INS-3 | retransformar uma classe FIELD (teste) | reutiliza o campo existente; não duplica; não lança |
| INS-4 | premain em JDK 17/21/25/26 | `mode=FIELD`; app roda |
| INS-5 | attach em runtime em JDK 17/21/25/26 | `mode=MAP`; app roda; relatório funciona |
| INS-6 | `forceMap=true` (system property de teste) no premain | `mode=MAP`; mesma matriz de contexto passa |
| INS-7 | `isModifiableClass == false` simulado (mock) | `mode=NONE`; app sem crash; aviso |
| INS-8 | `Bridge` e `TraceSnapshot` via `Class.forName(..., false, null)` | carregam no bootstrap |
| INS-9 | app sem OTel/SLF4J no classpath | agente funciona (atribuição só com requestId nulo ou via propriedade), sem `NoClassDefFoundError` |
| INS-10 | supplier que lança exceção em toda captura | captura resulta em `EMPTY`; contador de erro incrementa; app segue; 0 exceções vazam |
| INS-11 | `<clinit>` do supplier usa `parallelStream` (reentrância) | sem StackOverflow; a tarefa interna do `<clinit>` fica sem snapshot; captura original completa |
| INS-12 | agente anexado 2× | segunda vez é no-op; sem dupla instrumentação (contar listener=1) |
| INS-13 | `-javaagent:commonpool-doctor.jar` + `-javaagent:opentelemetry-javaagent.jar` | ambos funcionam; sem colisão de campo; relatório ok (testar versões atuais do OTel) |
| INS-14 | agente não transforma nenhuma outra classe (listener registra nomes) | apenas `java/util/concurrent/ForkJoinTask` |
| INS-15 | `-Xlog:exceptions=info` durante a suíte | nenhuma exceção originada do agente |

### 2.3 Detecção e atribuição (doc 06)

| ID | Cenário | Esperado |
|---|---|---|
| DET-1 | endpoint demo com `parallelStream` de 8 itens, cada um `Thread.sleep(200)` | eventos `ThreadSleep` no worker casam com tarefas; blockedMs ≈ 1600 (thread-time), 8 eventos ou agregado conforme JDK; requestId/endpoint corretos |
| DET-2 | `parallelStream` com I/O de socket (servidor local que responde devagar) | evento `SocketRead`; atribuição correta |
| DET-3 | `parallelStream` com lock intrínseco contendedido por outra thread | `JavaMonitorEnter`; atribuição correta (tempo = evento) |
| DET-4 | bloqueio de 3 ms (abaixo do threshold) | não reportado; nenhum evento de task (abaixo de minDuration) |
| DET-5 | bloqueio de 200 ms em endpoint A; endpoint B sem bloqueio, mesmo worker | todos os eventos atribuídos a A; B não aparece |
| DET-6 | bloqueio em tarefa filha (join-help) | atribuído à tarefa mais interna; pai não recebe o mesmo evento; total de ms não dobra |
| DET-7 | bloqueio em thread que não é worker (request thread, pool custom) | fora do relatório com `pool.scope=common`; com `all` o custom aparece com poolKind=1 |
| DET-8 | tarefa forked sem request (background) que bloqueia | `unattributed` (`noSnapshot`), nunca atribuída a request |
| DET-9 | dump com 2× `SocketRead` sobrepostos (dois workers) | ambos contados (thread-time), p95 por request calculado corretamente |
| DET-10 | `Thread.sleep` de 500 ms fora de qualquer tarefa em worker entre tasks | `unattributed` (`outsideTask`) |
| DET-11 | starvation: 2 endpoints, pool parallelism 2, dois sleeps de 1 s simultâneos | `CpDStarvation` emitido (BLOCKED_ALL), duração ≈ 1 s, opener = primeiro bloqueio, endpoints envolvidos |
| DET-12 | sampler com parallelism=1 | nenhum `CpDStarvation`; `CpDAgentInfo` mostra parallelism=1 |
| DET-13 | join determinístico: rodar `report` 2× no mesmo dump | saídas idênticas (exceto `generatedAt`) |
| DET-14 | task interval emitido sem stack; bloqueio com stack | atribuição ok; stack do bloqueio aparece; sem exigir stack da task |

### 2.4 CLI / relatório (doc 07)

| ID | Cenário | Esperado |
|---|---|---|
| CLI-1 | `report` em dump gerado pelo harness | seções 1–8 na ordem; números batem com a fixture (golden file) |
| CLI-2 | `--format json` | valida contra JSON Schema v1; campos e tipos |
| CLI-3 | `gate --fail-over blockedEvents=0` com bloqueio | exit 1, linha FAIL com métrica; sem bloqueio → exit 0 |
| CLI-4 | `gate --fail-over blockedMsPerRequestP95>50` (acima/abaixo) | falha/passa conforme o limite |
| CLI-5 | arquivo inexistente / não-JFR | exit 2 / exit 3 com mensagem; nunca stack trace cru |
| CLI-6 | JFR sem eventos `CpD*` | exit 4 com aviso "agente não estava ativo" |
| CLI-7 | `merge` de 2 dumps | arquivo combinado legível; `report` vê os dois |
| CLI-8 | `--explain` | lista eventos descartados com motivo |
| CLI-9 | dump grande (100 MB sintético, 200k eventos) | `report` < 10 s, memória < 512 MB |
| CLI-10 | fuso local ≠ UTC | texto com offset, JSON em UTC |

## 3. Harness de reprodução (o "app de demo")

```
demo/
  FixtureMain            → recebe cenário por argumento/HTTP; cada endpoint com um cenário
  endpoints:
    GET /cpu           → parallelStream de 10k itens, CPU puro (não deve aparecer no relatório)
    GET /sleep         → parallelStream de 8 itens com Thread.sleep(200)
    GET /http          → parallelStream de 4 itens chamando stub HTTP local lento
    GET /lock          → parallelStream competindo por lock intrínseco
    GET /ok            → trabalho normal sem stream (controle)
    GET /nested        → stream que, dentro do map, chama outro stream e join (aninhamento)
  runner de carga    → N requisições concorrentes com requestId/traceId por request (MDC manual ou OTel agent)
```

O harness roda em JVM separada com `-javaagent`; os testes de sistema disparam HTTP, aguardam e analisam o JFR + o relatório. Fixtures golden ficam em `src/test/resources/golden/` (relatório texto e JSON), atualizadas manualmente com revisão.

## 4. Performance (JMH)

| Cenário | Métrica | Meta |
|---|---|---|
| `fork()` filho com pai portando snapshot (FIELD) | ns/op e alloc B/op | ≤ 30 ns; **0 B/op** |
| `fork()` de raiz (captura MDC 4 chaves + OTel span) | ns/op | ≤ 2 µs; 1 snapshot alocado |
| `doExec` de tarefa trivial (advice FIELD) | ns/op | ≤ 40 ns adicionais vs. baseline sem agente |
| stream CPU-bound de 1k itens (total) | tempo | ≤ 2% de overhead vs. sem agente; ≤ 5% aceitável |
| stream com 10k tarefas, 0 bloqueios | alocações | só as do app (advice não aloca) |
| modo MAP, 8 threads × 1M forks | throughput vs. FIELD | registrar (não tem meta; é degradado) |
| sampler | — | < 0,1% CPU |

JMH com `-prof gc`, `-f 3`, `-wi 5`, `-i 5`; rodar no CI noturno e publicar o resultado no README (tabela por JDK).

## 5. Riscos de validação (coisas que só o harness responde)

1. **Qual evento JFR cada tipo de bloqueio gera** em cada JDK (17/21/25/26): `Object.wait` gera `JavaMonitorWait` ou `ThreadPark`? `socketRead` de NIO gera `SocketRead`? `CompletableFuture.get` gera `ThreadPark`? Montar tabela empírica e mantê-la no doc.
2. **`#threshold` nas opções da gravação**: confirmar que `10 ms` é aceito e aplicado para cada evento na JDK alvo; se não, o join aplica o threshold.
3. **`eventThread` em virtual threads**: confirmar que para worker real é a thread real e em que caso aparece carrierThread.
4. **Coexistência com o agente OTel** (ambos em `ForkJoinTask.fork`), com `-javaagent` duplo e com attach posterior.
5. **Ordem de carregamento**: confirmar em cada JDK que `ForkJoinTask` não está carregada no premain (senão o default vira MAP e o README precisa dizer "no JDK X é MAP").

## 6. Definição de pronto (v0.1)

- [ ] Matriz 2.1–2.4 verde em JDK 17, 21, 25, 26 (níveis 1 e 2; CTX-10/17 podem ser "skip" documentado no primeiro CI se a integração OTel/virtual threads for M2).
- [ ] JMH dentro da meta ou desvio justificado no README.
- [ ] Golden files de `report` texto e JSON.
- [ ] Nenhuma exceção do agente nos logs.
- [ ] README com: instalação (`-javaagent` e attach), tabela de configuração, exemplo de saída, limitações conhecidas, módulo FIELD/MAP, custo.
- [ ] Demo reproduzível com 1 comando (`mvn -pl demo exec:java` ou similar) + 3 comandos de CLI no README.
