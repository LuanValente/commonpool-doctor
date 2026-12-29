# 08 · Edge cases (os seus 10 pontos + os que mais aparecem)

Cada caso tem: **risco**, **decisão** e **onde é verificado** (doc 09). Os três primeiros são os que você marcou como críticos.

## A. Injeção de campo vs. mapa por identidade

**Risco:** injeção de campo exige que a classe seja definida sob o nosso transformer (via `-javaagent`, pois `ForkJoinTask` é do bootstrap e carrega cedo). Com Attach API a classe já está carregada e a JVM proíbe adicionar campo (`UnsupportedOperationException: class redefinition failed: attempted to add a field`). Mapa externo, por outro lado, é ponto de contenção e de vazamento se mal feito.

**Decisão:**
- **FIELD** sempre que `classBeingRedefined == null` no transformer (load-time). O premain força o carregamento de `ForkJoinTask` sob o transformer se ela ainda não estiver carregada — assim o caminho normal (99% dos casos) é FIELD.
- **MAP** quando já carregada (premain tardio ou Attach API). Estrutura `TaskContextMap`:
  - chave = tarefa por **identidade** (`System.identityHashCode` + comparação `==` no referente; **não** usa `equals/hashCode` da tarefa, que poderia ser sobrescrito por subclasses);
  - valor = `TraceSnapshot`;
  - `WeakReference<ForkJoinTask>` + `ReferenceQueue`; expurgo **incremental** a cada N operações (ex.: a cada 64 `put`s, drena até 16 refs) + expurgo total se a tabela passar de `max(64, 2 × tamanhoVivo)`; nenhum expurgo bloqueia;
  - thread-safe sem lock global: tabela de listras (`AtomicReferenceArray<Segment>` com 16–64 segmentos; cada segmento é um array de potência de 2 com `AtomicReferenceArray<Entry>` e open addressing; `putIfAbsent` por CAS; `get` sem lock; crescimento raro com lock por segmento);
  - `get`/remove no `doExec`/`reinitialize`; `putIfAbsent` no `fork`. Nunca aloca `Entry` para leitura; para escrita, uma `Entry` por tarefa (inevitável no modo MAP).
  - Limite: acima de `cpd.map.maxEntries` (default 1.000.000) o agente **para de publicar** novos contextos (conta `dropped`) e reporta `CpDAgentInfo.mode=MAP-DEGRADED` — melhor perder atribuição do que estourar memória.
- Custo: FIELD = 1 `getfield` + 1 `putfield`; MAP = CAS em segmento. O README e o banner dizem o modo.

**Verificação:** harness FORCE_MAP roda toda a matriz de testes; JMH compara FIELD × MAP; teste de GC confirma que entradas somem após `System.gc()`; teste de contenção com 8 threads × 1M forks.

## B. Reentrância no `doExec` (join-help) e contexto anterior

**Risco:** worker executa filho de forma síncrona na própria pilha (`join()` → ajuda). `finally { CURRENT.remove(); MDC.clear(); }` apagaria o contexto do pai ao retomar.

**Decisão:**
- `enter(ctx)` **salva** `prev = CURRENT.get()` (que pode ser `null`, `EMPTY` ou `Snapshot`), instala o efetivo e devolve `prev`; `exit(prev, scope)` restaura exatamente `prev` (`remove()` se era `null`) e fecha primeiro o `scope` do app.
- MDC/OTel (quando `propagate` ligado): `applyAppContext` salva **somente as 4 chaves configuradas** (ou o `Scope` OTel anterior) e devolve um handle que restaura o que havia — nunca `MDC.clear()`, nunca copiar o mapa inteiro.
- Tarefa **sem** ctx (`null`): não toca em MDC/OTel e não limpa nada; só herda `CURRENT` para os filhos.
- `EMPTY`: não aplica nada ao app; com `propagate.clearOnEmpty` (default) remove as 4 chaves no worker durante a tarefa e restaura no fim (isola tarefas de background de herdarem requestId alheio).
- O advice usa `OnMethodExit(onThrowable = true)`; `exit` é idempotente e nunca lança.

**Verificação:** teste com tarefa pai que faz `child.join()` e mexe no MDC antes/depois; `invoke()` a partir de thread com MDC; `CountedCompleter` aninhado; exceção dentro de `exec()`.

## C. Custo de captura em árvores profundas

**Risco:** centenas de nós intermediários por stream; ler MDC/OTel em cada `fork` e/ou clonar mapas destrói o throughput (e o MDC copia mapas a cada `getCopyOfContextMap`).

**Decisão:** captura **só na raiz** (quando `CURRENT == null` na thread que faz o primeiro `fork`); filhos fazem `getfield` + `CURRENT.get()` + `putfield` com o **mesmo** `TraceSnapshot` por referência. Snapshot = 4 Strings + 1 Object opaco (imutável). Filhos com pai já anotado nunca chamam `boundaryCapture`. Alocação: 1 snapshot + 1 String? (não: as Strings do MDC são reutilizadas) por árvore, não por fork.

**Verificação:** JMH com stream de 1K/10K/1M elementos, `-prof gc`: `alloc.rate.norm` do `fork` de filho = 0 B/op; CPU additive ≤ 2% no caso CPU-bound.

## D. O abismo do Bootstrap ClassLoader

**Risco:** bytecode dentro de `ForkJoinTask` (bootstrap) chamando OTel/SLF4J/classes do agente → `NoClassDefFoundError`/`IllegalAccessError` na primeira execução.

**Decisão:** o advice **só** referencia o `Bridge` do bootstrap (jar anexado com `appendToBootstrapClassLoaderSearch` antes de qualquer carga de `ForkJoinTask`) e tipos JDK. O bridge só usa `Object/String/ThreadLocal/Supplier/Function/AutoCloseable` + `TraceSnapshot`/`Sentinel`. As integrações (MDC/OTel) são `Supplier`/`Function` preenchidos pelo agente (app classloader) em campos `volatile` do bridge. Nenhum tipo do agente/ByteBuddy vai para o bootstrap.

**Verificação:** teste que carrega `Bridge` e `TraceSnapshot` com `Class.forName(nome, false, null)` (loader bootstrap); inspeção do jar; app sem OTel/SLF4J no classpath funciona.

## E. Recursão de classloading (loop infinito durante a inicialização)

**Risco:** dentro do hook, capturar contexto carrega classes (`MDC`, `Context`) cujo `<clinit>` usa `parallelStream`/`CompletableFuture` → `fork()` antes de o primeiro terminar → `StackOverflowError`/deadlock de classloader.

**Decisão:** guarda `ThreadLocal<Boolean> GUARD` em **todo** método do bridge (captura, enter, exit, mapa, apply). Reentrante → `currentForFork()` devolve `null` (tarefa fica sem snapshot; não aloca), `enter` devolve `SKIP` (exit correspondente não faz nada). A guarda cobre só a execução do bridge, não o `exec()`. Resolução de provedores é feita fora do hook (premain/agentmain) com retry em background; o supplier no hot path só chama handles já resolvidos. Warm-up opcional em thread daemon após 1 s (desligável, `warmup=false`). Logging nunca acontece dentro do hook.

**Verificação:** teste com um `ClassLoader`/classe cujo `<clinit>` chama `parallelStream` e é carregada pelo supplier na primeira captura; medir ausência de recursão; teste com supplier que lança exceção.

## F. Restrições de redefinição (JPMS / Java 17+)

**Risco:** anexar em runtime e adicionar campo ⇒ `UnsupportedOperationException`; em `mapMode`, a retransformação precisa manter o schema idêntico; `java.base` é módulo nomeado.

**Decisão:** FIELD só em load-time; `mapMode` não adiciona campo/método/modificador; nenhuma reflexão em `java.base` (advice inline); `Can-Retransform-Classes: true`, `Can-Redefine-Classes: false`; `redefineModule` não é usado. Antes de retransformar, checar `instrumentation.isModifiableClass(fjt)`; se falso → `mode=NONE` com aviso. Se a transformação FIELD falhar, o transformer devolve os bytes do modo MAP (nunca uma classe com advice FIELD sem o campo).

**Verificação:** premain + attach nos JDK 17/21/25/26; teste que força falha de FIELD e confirma fallback MAP; `javap` provando schema igual no modo MAP.

## G. `exec()` vs `doExec()` vs `invoke()` (subclasses, adapt, invokeAll)

**Risco:** `invoke()` chama `doExec()` **direto** na thread atual, sem `fork()`. Se só `fork()` captura e `doExec()` limpa cegamente, o contexto do request na thread é apagado; e o root de um `parallelStream` pode ser executado via `invoke`/`doExec` na thread chamadora.

**Decisão:**
- `fork()` (OnMethodEnter): captura **se** `ctx == null`: `CURRENT` (pai) → senão `boundaryCapture` → senão `EMPTY`. Nunca sobrescreve ctx existente.
- `doExec()` (enter/exit): se `ctx == null` → **não mexe** em MDC/OTel nem em `CURRENT` (só herda para os filhos); se `ctx != null` → aplica (Snapshot) ou isola (EMPTY) e restaura.
- `adapt(Runnable/Callable)`, `CountedCompleter`, operações de stream: não precisam de caso especial (passam por `fork`/`doExec` da base). `invokeAll` usa `fork` + `doExec` (o `t1.doExec()` é coberto). `quietlyInvoke` idem.
- Nunca instrumentar `invoke()` (evita hook duplicado).

**Verificação:** tarefa com `invoke()` na thread do request (MDC intacto antes/durante/depois); `ForkJoinTask.adapt` com Runnable e Callable; `invokeAll(t1, t2)`; root de `parallelStream` executado na thread chamadora (parallelism 1).

## H. Tarefas reutilizáveis (`reinitialize()`)

**Risco:** campo/mapa mantém o snapshot da execução anterior → "trace fantasma" numa segunda execução, possivelmente de outro request (vazamento entre requests).

**Decisão:** advice em `reinitialize()` (OnMethodExit): FIELD → `$cpd$ctx = null`; MAP → `mapRemove(task)`. Um `fork()` posterior captura de novo. Tarefa reexecutada **sem** `reinitialize()` mantém o snapshot original (primeiro fork vence) — documentado; não é vazamento entre requests porque reexecutar sem reinitialize já é uso indevido da tarefa (o status/resultado também estariam errados).

**Verificação:** tarefa executada, `reinitialize()`, fork em contexto B → relatório mostra B, nunca A; teste com tarefa usada em 2 requests.

## I. Custo de leitura de MDC/OTel no hot path

**Risco:** `MDC.get` é lookup em mapa thread-local; `Span.current()` é TL; dezenas de milhares de forks/s tornam isso mensurável se chamado sempre.

**Decisão:** ler na **borda** só quando `CURRENT == null` e a tarefa não tem ctx (raiz). Filhos com pai portando snapshot: zero leitura. `Span.current()`/atributos: `MethodHandle`s resolvidos uma vez. Se `propagate` não inclui otel, **não** chama OTel na captura. Se os provedores não existem, `boundaryCapture` é `null` (custo: 1 leitura volatile) e o resultado é `EMPTY`.

**Verificação:** JMH com 1M itens; contagem de invocações ao supplier = 1 por stream (instrumentar com contador em teste).

## J. Virtual threads e ScopedValue (Java 21+)

**Risco:** assumir que só existe o commonPool; ou tentar propagar `ScopedValue` (impossível sem reexecutar o lambda); ou guardar `Thread`/carrier no snapshot.

**Decisão:**
- Instrumentação na classe base `ForkJoinTask` cobre **qualquer** `ForkJoinPool` (o scheduler de virtual threads incluso, embora ele não use `ForkJoinTask` para continuations — o que importa é não depender de "commonPool" no hook). No relatório, o pool é classificado por `ForkJoinTask.getPool() == ForkJoinPool.commonPool()`.
- Snapshot não guarda thread nem carrier. O join temporal usa `eventThread` (thread lógica) — para bloqueios em worker do pool, é sempre uma thread real.
- `ThreadLocal` (não `InheritableThreadLocal`, não `ScopedValue`) para `CURRENT`/`GUARD`: funciona igual em virtual threads.
- `ScopedValue`: fora de escopo (documentado em 05 §7). Não tentar "ler binding da thread A e instalar em B".

**Verificação:** app com virtual threads chamando `parallelStream` e bloqueando dentro; `Thread.ofVirtual()` executando `invoke()` de uma `ForkJoinTask`; relatório confirma atribuição e `poolKind`.

## K. Outros edge cases mapeados

| Caso | Decisão |
|---|---|
| `ForkJoinTask` já carregada antes do premain (outro agente antes) | `getAllLoadedClasses` no premain → `retransformClasses` → MAP; sem crash |
| Outro agente também instrumenta `ForkJoinTask` (ex.: OTel, que adiciona o próprio campo) | nosso campo tem nome único; ambos os transformers são encadeados pela JVM; testar com `-javaagent:otel.jar` junto; não depender de ordem |
| Agente anexado duas vezes | flag estática no `Bridge` (`INSTALLED`); segundo attach é no-op com aviso |
| `ForkJoinTask` serializada/desserializada | campo `transient` → `null` após desserializar; `doExec` trata `null` sem apagar contexto; sem `NotSerializableException` |
| `OutOfMemoryError`/`StackOverflowError` dentro de `exec()` | `onThrowable = true` restaura; `exit` não aloca (scope já criado; `close` em try/catch) |
| `exit` quando `enter` retornou `SKIP` (reentrância) | `exit` retorna cedo; listener não desempilha |
| Listener de task lança exceção | chamadas ao listener dentro de try/catch no bridge; em erro desliga o listener (`AtomicBoolean`) e loga uma vez |
| JFR ausente (`jlink` sem `jdk.jfr`) | `Class.forName("jdk.jfr.FlightRecorder")` falha → `jfrAvailable=false`; o bridge não referencia JFR; eventos não são emitidos; `CpDAgentInfo` não existe; banner avisa "sem JFR" |
| Gravação JFR não pôde ser criada (disco cheio/permissão) | agente continua; loga uma vez; `report` avisa que não há `CpD*` (exit 4) |
| `parallelism == 1` | sem workers extras; sampler não emite starvation; relatório mostra aviso; atribuição de bloqueio na thread chamadora não se aplica (não é worker) |
| `commonPool` com `-Djava.util.concurrent.ForkJoinPool.common.parallelism=0` | idem (parallelism 1 efetivo) |
| Bloqueio que começa na tarefa e "vaza" (tolerância) | overflow não ocorre por construção; o join aceita folga de 1 ms nas bordas |
| Eventos JFR de bloqueio sem stack (threshold/stackTrace desabilitado) | stack vazia → relatório agrupa em `(sem stack)`; a atribuição não depende de stack |
| Dumps de outro usuário (sem `CpDTaskExec`) | relatório mostra eventos de bloqueio em workers do commonPool pelo nome da thread, mas tudo como `unattributed` (não há request) |
| `endpoint` nulo (request fora de HTTP, jobs) | agrupado em `<sem-endpoint>`, ainda com requestId |
| 2 requests com mesmo traceId (raro) | atribuição é por tarefa/intervalo; requestId é só rótulo |
| Relógio (NTP) mudando no meio | intervalos usam `nanoTime` para duração e wall-clock só para o start; join usa epoch ms com tolerância; `--explain` mostra eventos descartados por inconsistência |
| Dump com `CpDAgentInfo` de versões diferentes (merge) | usa o primeiro por início; avisa divergência |
| Muitos endpoints (> 500) | tabela ordenada por blockedMs desc; `--top` limita; JSON sempre completo |
| Arquivo JFR gigante (GB) | streaming via `RecordingFile.readEvent` (não carrega tudo); manter índice por thread e dois ponteiros (tarefas ativas por thread) |
