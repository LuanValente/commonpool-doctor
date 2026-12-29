# 05 · Contexto e concorrência (o "como exatamente", parte 2)

## 1. Modelo mental em uma frase

> O **contexto interno** (`CURRENT`, uma `ThreadLocal<Object>` do bootstrap) é a **pilha lógica** de execução: diz "qual snapshot está ativo nesta thread agora". O **campo/mapa na tarefa** diz "qual snapshot esta tarefa trouxe quando foi forked". O `doExec()` transforma um no outro: salva o `CURRENT` anterior, instala o da tarefa, e restaura o anterior no fim.

## 2. `TraceSnapshot` — o objeto que viaja

```java
package dev.commonpooldoctor.bootstrap;

public record TraceSnapshot(String requestId, String traceId, String spanId,
                            String endpoint, Object otelContext) {
    // imutável; Strings podem ser null (campo ausente no MDC/span);
    // otelContext é opaco para o bootstrap (só o agente o interpreta) e null quando propagate=off/ausente
}
```

- **Campos:** exatamente 4 Strings + 1 referência opaca. Sem maps, sem listas, sem valores de MDC arbitrários (o usuário pode adicionar chaves ao snapshot numa versão futura via `extra`? **não** — manter 4; qualquer outra coisa o usuário correlaciona por traceId).
- **Tamanho:** objeto de 32 bytes (header 16 + 5 refs 20 arredondado) + 4 Strings já existentes no MDC (normalmente sem cópia; `MDC.get` devolve a mesma referência). Total novo por captura: ~32–40 B, **uma vez por árvore de stream**, não por fork.
- **Igualdade:** o record já implementa `equals/hashCode`; útil nos testes. No hot path nunca se compara snapshot.
- **Não referencia:** `Thread`, `ForkJoinTask`, `Class`, `ClassLoader`, `Context` de OTel quando `propagate=off`. Quando `propagate=otel`, referencia o `Context` (que pode referenciar o span/request) — por isso ele **não** é serializado (campo `transient`) e o snapshot morre com a tarefa (FIELD) ou com a entrada do mapa fraco (MAP).
- **Normalização:** `null` permanece `null`; o relatório usa `<unknown>`. `endpoint` é normalizado na captura (ex.: `/users/{id}` via padrão do span; MDC cru fica como está).

## 3. Herança em árvore (e o custo em árvores profundas)

```
request thread: CURRENT=null
  └─ stream() … root.fork():  ctx==null → currentForFork(): CURRENT==null → boundaryCapture() → S  (1 alocação)
                                root.$cpd$ctx = S
  worker exec(root):          enter(S): prev=null; CURRENT=S
        ├─ childA.fork():     ctx==null → currentForFork(): CURRENT==S → devolve S (referência!)  (0 alloc)
        ├─ childB.fork():     idem S                                                              (0 alloc)
        └─ exec(root) continua (CURRENT=S)
  worker exec(childA):        enter(S): prev=null; CURRENT=S
        ├─ grandchild.fork(): devolve S … (0 alloc, para qualquer profundidade)
  worker exec(childA) fim:    exit(null): CURRENT.remove()
```

Regras:
1. `fork()` só consulta `currentForFork()` **se** `task.$cpd$ctx == null`. Tarefa já anotada (re-fork, reexecução) não é tocada — mantém o snapshot original (o "primeiro fork vence"; comportamento esperado para tarefas reutilizadas sem `reinitialize`).
2. `currentForFork()` na ordem: `CURRENT.get()` (≠ null → **devolve a referência, herdado**) → guarda de reentrância → `boundaryCapture.get()` (só na raiz) → se ainda null, `EMPTY`.
3. `CURRENT` é **plain `ThreadLocal`**, não `InheritableThreadLocal`: workers são threads de longa vida, reutilizadas entre requests; herança de thread propagaria o contexto errado. Quem herda é a **tarefa**, não a thread.
4. Guardar `S` em `CURRENT` **não** aloca; `CURRENT.set` custa um store no mapa da thread. O caminho "pai com snapshot → filho" tem: 1 `getfield` (campo da tarefa filha) + 1 `ThreadLocal.get` + 1 `putfield`. Zero alocação, zero lock, zero chamada a MDC/OTel.

## 4. `enter` / `exit`: salvar antes de aplicar, restaurar no fim (reentrância)

### 4.1 O problema (join-help)

Uma thread de pool pode executar tarefas **aninhadas** de forma síncrona: `doExec` do pai → `exec()` → `child.join()` → o worker "ajuda" executando `child.doExec()` **na mesma pilha da thread**. Se o `finally` do filho fizesse `MDC.clear()` / `CURRENT.remove()`, ao voltar para o pai o contexto do pai teria sumido.

### 4.2 O algoritmo

```java
// CÓDIGO ILUSTRATIVO — implementação real no módulo bootstrap
static final ThreadLocal<Object> CURRENT = new ThreadLocal<>();
static final Object SKIP = new Object();       // 'não mexa': guarda de reentrância

public static Object enter(Object ctxOfTask) {
    if (guardActive()) return SKIP;            // reentrância / classloading dentro do hook
    Object prev = CURRENT.get();               // pode ser null, EMPTY ou Snapshot
    Object effective = (ctxOfTask != null) ? ctxOfTask
                     : (prev != null) ? prev : null;
    if (effective == null) { CURRENT.remove(); } else { CURRENT.set(effective); }
    return prev;                               // token opaco para o exit
}

public static void exit(Object prev, AutoCloseable scope) {
    try { if (scope != null) scope.close(); } catch (Throwable ignore) { count("scope-close"); }
    if (prev == SKIP) return;                  // enter não mexeu em nada
    if (prev == null) CURRENT.remove(); else CURRENT.set(prev);   // restaura exatamente o que havia
}
```

Para reentrância de execução na **mesma thread**:

| Situação | `prev` (antes do filho) | `CURRENT` durante o filho | Após `exit` do filho |
|---|---|---|---|
| filho de mesma árvore (join-help) | `S` | `S` | `S` (pai preservado) |
| pai `S1`, tarefa aninhada de outro request `S2` (ex.: `invoke` de tarefa com ctx `S2`) | `S1` | `S2` | `S1` |
| tarefa sem ctx (`null`), thread com `S` | `S` | `S` (herda) | `S` |
| tarefa sem ctx, thread sem ctx | `null` | `null` | `null` (remove) |
| `EMPTY` (capturado sem request) | `null` | `EMPTY` | `null` |

`EMPTY` existe para distinguir "**capturei e não havia request**" de "**não capturei**" (`null`). Com isso:
- uma tarefa com `EMPTY` **não** herda o contexto de outra coisa na thread (não há "vazamento" de um request para uma tarefa de background forked no mesmo worker);
- `EMPTY` nunca é aplicado ao MDC/OTel (só `Snapshot` é);
- filhos de `EMPTY` herdam `EMPTY` (não voltam a chamar `boundaryCapture`).

### 4.3 Sequência completa no `doExec` (advice inline)

```
execEnter:
   Object c    = task.$cpd$ctx;             // 1 getfield (FIELD) ou mapGet (MAP)
   prev        = Bridge.enter(c);           // guarda, salva CURRENT, instala c (ou prev)
   scope       = Bridge.applyAppContext(c); // SÓ se propagate != off e c for Snapshot; senão null
   // exec() roda aqui
execExit (finally, inclusive em exceção):
   Bridge.exit(prev, scope);                // fecha scope (restaura MDC/OTel) e restaura CURRENT
```

Ordem no exit: fecha **primeiro** o scope do app (MDC/OTel) e **depois** restaura `CURRENT`. Se o contrário, um `MDC.put` de um listener qualquer durante o fechamento veria o contexto errado. O `scope.close()` é idempotente e à prova de exceção.

## 5. Propagação para o app (MDC / OTel) — `applyAppContext`

Por padrão `propagate=off`: `applyAppContext` devolve `null` e **nada** é escrito no MDC nem no OTel. A atribuição (doc 06) funciona sem isto, porque o snapshot já está no `CURRENT`/evento.

Com `propagate=mdc`:
```java
// pseudo
AutoCloseable applyAppContext(Object ctx) {
    if (propagateMdc == false || !(ctx instanceof TraceSnapshot s)) return null;   // EMPTY/null: nada
    if (guardActive()) return null;
    Map<String,String> prevVals = new HashMap<>(4);   // só as 4 chaves configuradas (não o MDC inteiro!)
    for each (key, value) in [(mdcRequestId, s.requestId), (mdcTraceId, s.traceId), ...]:
        prevVals.put(key, MDC.get(key));
        if (value != null) MDC.put(key, value); else MDC.remove(key);
    return () -> { for each key: restore prevVals (put ou remove); };   // nunca lança
}
```

- Salva/restaura **apenas as chaves configuradas**. Nunca `MDC.clear()`, nunca copiar/limpar o mapa inteiro (outras chaves que o código do stream colocou no worker continuam lá — e se o stream colocou chaves próprias, elas ficam; não é nosso papel limpá-las).
- `MDC` é resolvido por reflexão (classe `org.slf4j.MDC` no loader do app; `org.slf4j.MDC.getMDCAdapter()`). Se ausente → `propagate=mdc` degrada para off **avisando uma vez** no `CpDAgentInfo`.
- Com `propagate=otel`: `scope = Context.current().makeCurrent()`-style: salva `Context prev = Context.current()`, faz `s.otelContext.makeCurrent()` e devolve um scope que chama `scope.close()` (OTel `Scope`) e nunca fecha o `prev`. Só aplica se `s.otelContext != null`. Cuidado: `Context.makeCurrent()` retorna `Scope` que **precisa** ser fechado na mesma thread (é o que o exit faz).
- `propagate=all` = mdc + otel.
- `propagate` nunca mexe em `CURRENT`; `CURRENT` é sempre gerido por `enter`/`exit`.
- **Tarefa sem ctx (`null`)**: `applyAppContext(null) = null`, e o MDC/OTel da thread fica exatamente como estava (é o caso de `invoke()` na thread do request: o contexto já está na thread).
- **`EMPTY`**: com `propagate.clearOnEmpty=true` (default), as 4 chaves configuradas são removidas do worker durante a tarefa (evita que uma tarefa de background "herde" por acidente o requestId de um request anterior que usou o worker); restauradas no fim. Com `false`, não toca.

## 6. Captura na borda (`boundaryCapture`)

O `Supplier<Object>` registrado pelo agente no bootstrap. Ordem de resolução de cada campo (primeiro não-vazio vence):

**requestId:** MDC[`requestId`]; senão atributo do span `request.id`? (não padrão) → não; senão `traceId` do OTel (o trace id é um bom requestId na falta); senão `null`.
**traceId:** MDC[`traceId`]; senão `Span.current().getSpanContext().getTraceId()` (se `isValid()`; `"00000000000000000000000000000000"` inválido).
**spanId:** MDC[`spanId`]; senão `Span.current().getSpanContext().getSpanId()`.
**endpoint:** MDC[`endpoint`,`http.route`,`uri`]; senão `Span.current().getAttribute(Key.of("http.route"/"url.path"/"http.target"))`; senão `null`.
**otelContext:** só se `propagate` inclui `otel`: `Context.current()`; senão `null`.

- **Tudo via reflexão**, com `MethodHandle`s resolvidos uma vez e cacheados em `volatile`. A resolução é feita **fora** do hook (premain/agentmain + retry em background); o supplier no hot path só invoca handles já resolvidos.
- Se só o MDC existir, não toca em OTel. Se só o OTel existir, não toca em MDC. Se nada existir, devolve `TraceSnapshot(null,null,null,null,null)`? **Não**: devolve `EMPTY`. Se algum campo existir, snapshot com os presentes.
- Custo: 4 `MDC.get` (mapa pequeno) + 1 `Span.current()` (ThreadLocal) **na raiz**, uma vez por árvore de stream — não no worker. Em stream CPU-bound de 1M itens com 1 raiz, isso é desprezível; o hot path são os milhões de filhos (0 chamadas).
- O supplier **não** chama `MDC.getCopyOfContextMap()` nem `Context.current()` mais de uma vez.

## 7. Virtual threads, ScopedValue e JDK 21+

- **Threads lógicas vs. carriers:** a partir do JDK 21, um evento JFR de bloqueio tem `eventThread` (a thread lógica, que pode ser virtual) e, quando aplicável, `carrierThread`. O intervalo de tarefa é indexado por `Thread.currentThread()` do `doExec` (a thread lógica). O join temporal usa `eventThread` quando presente, e só cai para `thread` (carrier) se não houver `eventThread`. **Validar no harness (doc 09 §5)**: se um `parallelStream` for iniciado dentro de uma virtual thread, o root `invoke()` roda na virtual thread e os filhos nos workers do commonPool — os dois devem atribuir corretamente.
- **CommonPool × virtual threads:** o scheduler padrão de virtual threads é um `ForkJoinPool` próprio, mas as **carrier threads são `ForkJoinWorkerThread`** (de um pool diferente do commonPool). Como a instrumentação é em `ForkJoinTask` (e não no pool), ela cobre **qualquer** `ForkJoinPool`; `pool.scope=common` filtra pelo pool dono da thread (`ForkJoinTask.getPool()` no doExec ou `pool.parallelism`/nome da thread `ForkJoinPool.commonPool-worker-*` — preferir `ForkJoinPool.getPool()` via handle, que é exato). O relatório nunca deve afirmar que um worker é do commonPool sem checar o pool.
- **ScopedValue:** não é propagado. `ScopedValue` é vinculado dinamicamente **na thread que executa**, dentro de um escopo léxico (`ScopedValue.where(...).run(...)`); não existe API para "ler o binding da thread A e instalar na thread B" sem reexecutar o lambda, o que exigiria instrumentar o call site e acoplar a JDK 21+ em compile-time (JDK 17 é o baseline). Fica documentado como limitação; a captura pode, numa versão futura, ler `ScopedValue` por `ScopedValue.getWhere` se o usuário indicar keys via config, mas não está no escopo.
- **Não prender referências pesadas:** o snapshot não guarda `Thread`; nada no bootstrap referencia `ForkJoinWorkerThread`.

## 8. Vazamentos (o que é garantido)

| Objeto | Onde vive | Quando morre | Garantia |
|---|---|---|---|
| `TraceSnapshot` de uma tarefa | campo `$cpd$ctx` da tarefa | com a tarefa (GC) | FIELD: sem referência externa; MAP: `WeakReference` + remoção em `doExec`/`reinitialize` |
| `CURRENT` (TL) | thread do pool | `remove()` no `exit` quando `prev == null`; última tarefa da thread pode deixar `CURRENT` com `EMPTY`/`null` — nunca com "lixo" de request se o exit rodou | exit sempre roda (`onThrowable=true`) |
| entrada no mapa MAP | `TaskContextMap` | removida em `doExec` exit? **não** (a tarefa pode ser relida em `get`/`join`, mas o contexto só é lido em `doExec`/`reinitialize`) → removida em `reinitialize` e coletada por `WeakReference`; expurgo por `ReferenceQueue` na operação | `WeakReference` + purge |
| `otelContext` | snapshot | com o snapshot | pode segurar o span/request até a tarefa morrer; em stream de vida curta, ok; em tarefas de longa duração com `propagate=otel`, ele vive o que a tarefa viver (documentado) |
| classes do app no agente | mapa de integrações | — | só `Supplier`/`Function` estáticos; nada por instância |

## 9. Casos de borda de contexto (resumo; lista completa no doc 08)

| Caso | Comportamento |
|---|---|
| Tarefa executada via `invoke()`/`quietlyInvoke()`/`invokeAll` **sem** `fork()` | `ctx == null` → `enter` herda o `CURRENT` da thread (ou null); MDC/OTel intactos; filhos que ela der fork herdam o snapshot capturado por eles no `fork()` |
| `ForkJoinTask.adapt(Runnable)` | mesma classe base; `fork`/`doExec` da base; sem caso especial |
| Tarefa cujo `exec()` chama `fork()` e `join()` (`CountedCompleter`) | filhos herdam `S` por referência; join-help restaura corretamente (§4) |
| `reinitialize()` e reuso | `$cpd$ctx = null` (FIELD) / mapa remove (MAP) |
| Tarefa enfileirada antes do attach e executada depois | sem snapshot → herda `CURRENT` (null) → sem atribuição (correto: não sabemos o request) |
| Duas tarefas do mesmo request em workers diferentes | cada uma com o mesmo `S` (referência); atribuição por thread+tempo não se confunde |
| `parallelStream` sem request (ex.: aquecimento, batch) | `EMPTY`; aparece como `unattributed` no relatório (com stack), nunca como "request X" |
| `ForkJoinPool.managedBlock`? | Não é coberto (é espera cooperativa de um `ForkJoinPool` custom); aparece como `unattributed` se o evento JFR existir |
