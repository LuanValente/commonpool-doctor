# 04 · Instrumentação (o "como exatamente", parte 1)

## 1. Alvos — exatamente três métodos, uma classe

Classe: `java.util.concurrent.ForkJoinTask` (módulo `java.base`). Contrato lido no fonte do OpenJDK master em 29/12/2026:

| Método | Assinatura (JVM) | Modificadores | Onde o advice entra | Por quê |
|---|---|---|---|---|
| `fork` | `()Ljava/util/concurrent/ForkJoinTask;` | `public final` | **OnMethodEnter** (antes de enfileirar!) | único ponto onde a tarefa é publicada para outro worker; capturar aqui, e a tarefa já nasce com contexto |
| `doExec` | `()V` | package-private `final`, retorna `void`, chama `exec()` | OnMethodEnter + OnMethodExit | funil de **toda** execução: workers, `invoke()`, `quietlyInvoke()`, `invokeAll`, join-help |
| `reinitialize` | `()V` | `public` | OnMethodExit | zera o contexto de tarefa reutilizada (evita "trace fantasma") |

Fonte (OpenJDK master): `invoke()` é literalmente `doExec(); return join();`, e `fork()` é `public final`. `doExec()` é `final void` (não é mais `boolean` como em versões antigas; o advice não pode assumir retorno — só ler/escrever o campo e a TL).

**NÃO instrumentar (e por quê):**
- `invoke()`, `join()`, `get()`, `invokeAll()`, `quietlyInvoke()`: todos passam por `doExec()` (e `fork()` no caso do `invokeAll`). Instrumentar duplicaria hooks.
- `exec()`: é `abstract`; cada subclasse (`CountedCompleter`, `AdaptedRunnable`, `AdaptedCallable`, `ReduceTask`, `ForEachTask`, `Collector`…) teria de ser instrumentada — e todas já passam por `doExec()`.
- `ForkJoinPool.execute/submit/invoke` e `Stream`: é o erro do agente OTel (#12000): pega a lambda externa, mas não as subtarefas internas. Como o recorte é qualquer `ForkJoinTask`, o pool do stream é coberto de graça; `pool.scope=all` no CLI estende para `new ForkJoinPool(n)` sem instrumentar mais nada.
- `ForkJoinWorkerThread`: não é preciso; a identidade do worker no JFR é o id da thread Java.

**Consequência importante:** comportamento herdado. `CountedCompleter` (usado por streams), `ForkJoinTask.adapt(Runnable/Callable)`, `invokeAll` e`new ForkJoinTask() {…}` anônimo usam o mesmo `fork`/`doExec` da classe base. Nada de casos especiais por subclasse.

## 2. O transformer: decisão FIELD vs MAP sem corrida

Um único `ClassFileTransformer` registrado com `instrumentation.addTransformer(t, true)`. O parâmetro `classBeingRedefined` diz se a classe está sendo **definida agora** (load-time) ou **retransformada**:

```java
public byte[] transform(Module module, ClassLoader loader, String className,
                        Class<?> classBeingRedefined, ProtectionDomain pd, byte[] original) {
    if (!"java/util/concurrent/ForkJoinTask".equals(className)) return null; // null = sem mudança
    try {
        boolean fieldAllowed = (classBeingRedefined == null) && !forceMapMode;
        if (fieldAllowed) {
            try {
                return fieldMode(original);          // adiciona $cpd$ctx + 3 advices com getfield/putfield
            } catch (Throwable t) {
                record("field mode falhou, caindo para map: " + t); // NUNCA propagar
            }
        }
        return mapMode(original);                    // 3 advices, sem campo, sem método novo
    } catch (Throwable t) {
        record("transform falhou: " + t);
        return null;                                 // app segue sem instrumentação, não quebra
    }
}
```

- `fieldMode` e `mapMode` produzem **bytes completos** a partir de `original`; se `fieldMode` lançar, `mapMode` parte do original de novo (não há transformação parcial).
- Em `mapMode`, a retransformação **não pode** adicionar campo/método nem mudar modificadores — o advice inline não adiciona nada; se o Byte Buddy tentar adicionar algo, a JVM rejeita; o teste de CI cobre isso.
- **Nunca** use `MethodDelegation`/`@Advice.FieldValue` fora de inline: `Advice.to(...)` é inlined por padrão; o código do advice é copiado para o método alvo, então a classe do advice nunca é carregada em runtime e só pode referenciar tipos visíveis ao bootstrap (bridge + JDK). `@Advice.Origin` não é usado (evita constant pool extra).

## 3. Premain — ordem exata (cada passo tem um porquê)

```
1. Instrumentation inst = agente;   // recebido no premain
2. Config cfg = Config.load(agentArgs, System.getProperties());
3. bootstrapJar = extrair recurso "META-INF/cpd/bootstrap.jar" para tmp (ou cfg.bootstrapJar)
   inst.appendToBootstrapClassLoaderSearch(new JarFile(bootstrapJar));
   // ANTES de qualquer coisa que possa carregar ForkJoinTask (o advice referencia Bridge;
   // a resolução do Bridge acontece na 1ª execução, mas melhor garantir).
4. Rode a checagem de capacidade (sem tocar em ForkJoinTask!):
   boolean loadedBefore = Arrays.stream(inst.getAllLoadedClasses())
       .anyMatch(c -> c.getName().equals("java.util.concurrent.ForkJoinTask"));
   // getAllLoadedClasses NÃO carrega classes; Class.forName(initialize=false) carregaria — não use aqui.
5. inst.addTransformer(new CpdTransformer(cfg), /*canRetransform*/ true);
6. if (loadedBefore) {
       // já carregada (ex.: outro agente antes, ou JVM interna): retransformar → MAP
       // a classe já está carregada; obter a referência sem inicializar e retransformar:
       Class<?> fjt = Class.forName("java.util.concurrent.ForkJoinTask", false, null);
       inst.retransformClasses(fjt);
       Mode = MAP;
   } else {
       // ainda não carregada: forçar o carregamento SOB o nosso transformer, já em FIELD
       Class.forName("java.util.concurrent.ForkJoinTask", false, null);
       Mode = modeConfirmadoPeloTransformer (FIELD ou MAP se caiu no fallback);
   }
7. Bridge.init(...);  // escreve os volatile do bridge via MethodHandles/reflexão:
                      //   boundaryCapture, appContextAttacher (se propagate != off)
8. JfrConfig.configure(cfg);   // habilita eventos do JDK + nossa gravação; ver doc 06/07
9. if starvation.enabled: startSamplerDaemon();
10. log rate-limited de uma linha: "commonpool-doctor 0.1.0 | mode=FIELD | jdk=21.0.x | jfr=...".
```

**Por que forçar o carregamento no passo 6 é seguro:** `initialize=false` define a classe e roda o transformer, mas **não** executa `<clinit>`; nenhum trabalho de fork acontece. A classe é a mesma que seria carregada depois; todos os usos posteriores enxergam o campo.

**agentmain (Attach API):** mesmo caminho, mas o passo 6 quase sempre cai em `loadedBefore=true` → `retransformClasses` → MAP. Se por acaso não estiver carregada, ainda dá FIELD. Sempre reportar o modo no `CpDAgentInfo` e no banner (uma linha, sem flood).

## 4. O campo injetado (modo FIELD)

| Propriedade | Valor | Motivo |
|---|---|---|
| nome | `$cpd$ctx` | improvável colidir; verificar se já existe no bytecode; se existir, reutilizar (retransformação) |
| descritor | `Ljava/lang/Object;` | precisa aceitar `TraceSnapshot`, `EMPTY` e `null` sem referenciar tipos do app |
| flags | `private transient synthetic` | private = não polui API; **transient** = `ForkJoinTask implements Serializable`, não queremos serializar snapshot (que pode conter contexto OTel não serializável); synthetic = invisível para reflexão "de negócio" |
| volatile? | **não** por default | a publicação da tarefa na work queue do ForkJoinPool é um CAS (volatile write) → happens-before para o worker que a adquire; o campo é escrito antes do enfileiramento e lido depois. Se o teste de estresse em ARM acusar algo, trocar para `volatile` (custo desprezível); decisão registrada |
| escrita | só em `fork` (enter) e `reinitialize` (exit) | não há outro escritor; executores não tocam no campo |

Byte Buddy: `builder.defineField("$cpd$ctx", Object.class, Visibility.PRIVATE, FieldManifestation.TRANSIENT, SyntheticState.SYNTHETIC)`. O builder é `new ByteBuddy().redefine(typeDescription, classFileLocator)` com `ClassFileLocator.ForClassLoader.ofBootLoader()` (lê o `jrt:/`); não usar `AgentBuilder` neste ponto — queremos o transformer cru para enxergar `classBeingRedefined`.

## 5. Advice — modo FIELD (Byte Buddy `Advice`, inline)

```java
final class FieldAdvice {
    // fork: capturar ANTES de enfileirar (senão o worker pode executar antes de o contexto ser anexado)
    @Advice.OnMethodEnter(suppress = Throwable.class)
    static void fork(@Advice.FieldValue(value = "$cpd$ctx", readOnly = false) Object ctx) {
        if (ctx == null) {
            Object c = Bridge.currentForFork();   // snapshot herdado do pai, ou captura na borda, ou EMPTY
            if (c != null) ctx = c;               // write-back do FieldValue(readOnly=false)
        }
    }

    @Advice.OnMethodEnter(suppress = Throwable.class)
    static void execEnter(@Advice.FieldValue("$cpd$ctx") Object ctx,
                          @Advice.Local("cpdPrev") Object prev,
                          @Advice.Local("cpdScope") AutoCloseable scope) {
        prev  = Bridge.enter(ctx);                // salva TL anterior, instala o efetivo; SKIP se guarda/reentrância
        scope = Bridge.applyAppContext(ctx);      // só se propagate != off e ctx for Snapshot; senão null
    }

    @Advice.OnMethodExit(onThrowable = true, suppress = Throwable.class)
    static void execExit(@Advice.Local("cpdPrev") Object prev,
                         @Advice.Local("cpdScope") AutoCloseable scope) {
        Bridge.exit(prev, scope);                 // restaura TL anterior e fecha o scope (MDC/OTel)
    }

    @Advice.OnMethodExit(suppress = Throwable.class)
    static void reinit(@Advice.FieldValue(value = "$cpd$ctx", readOnly = false) Object ctx) {
        ctx = null;
    }
}
```

Advice aplicado por `builder.visit(Advice.to(FieldAdvice.class).on(named("fork")))` etc. (método `named` + `takesArguments(0)` para não pegar sobrecargas).

Pontos que **têm** de ser verdade:
- `fork` só captura se `ctx == null`. Se um filho é forked de dentro de uma tarefa, `Bridge.currentForFork()` devolve o snapshot do pai (via `CURRENT`) sem ler MDC/OTel e sem alocar.
- `execEnter` **não** altera o contexto do app (MDC/OTel) por si só; quem altera é `applyAppContext` (opt-in). E o contexto interno (TL) é salvo/restaurado por `enter`/`exit`.
- Se a tarefa não tem `ctx` (caso de `invoke()` na thread chamadora, ou tarefa forked antes do attach), `enter(null)` **não** aplica contexto ao app e **não** limpa nada: o `CURRENT` interno recebe o contexto efetivo (corrente da thread ou captura da borda) só para os filhos herdarem; o MDC/OTel da thread fica intacto.
- `OnMethodExit(onThrowable = true)` garante restauração quando `exec()` lança; a exceção original não é tocada (`suppress` só suprime exceções *do advice*).
- Nada de campos extras na classe, nada de métodos extras, nada de `@Advice.Origin`.

## 6. Advice — modo MAP (sem campo)

```java
final class MapAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    static void fork(@Advice.This Object task) { Bridge.mapOnFork(task); }

    @Advice.OnMethodEnter(suppress = Throwable.class)
    static void execEnter(@Advice.This Object task,
                          @Advice.Local("cpdPrev") Object prev,
                          @Advice.Local("cpdScope") AutoCloseable scope) {
        prev  = Bridge.enter(Bridge.mapGet(task));
        scope = Bridge.applyAppContext(Bridge.mapGet(task)); // 2 lookups? ver nota abaixo
    }

    @Advice.OnMethodExit(onThrowable = true, suppress = Throwable.class)
    static void execExit(@Advice.This Object task,
                         @Advice.Local("cpdPrev") Object prev,
                         @Advice.Local("cpdScope") AutoCloseable scope) {
        Bridge.exit(prev, scope);
    }

    @Advice.OnMethodExit(suppress = Throwable.class)
    static void reinit(@Advice.This Object task) { Bridge.mapRemove(task); }
}
```

> **Nota:** no modo MAP, fazer **um** lookup só: `Object c = Bridge.mapGet(task); prev = Bridge.enter(c); scope = Bridge.applyAppContext(c);` usando um `@Advice.Local("cpdCtx") Object` — o rascunho acima mostra dois lookups só para legibilidade; a implementação usa o local. A mesma regra vale para FIELD (1 `getfield`).

`Bridge.mapOnFork(task)` = `if (ctxMap.get(task) == null) putIfAbsent(task, currentForFork())` — emite no máximo 1 escrita, nunca sobrescreve contexto já existente.

## 7. Guarda de reentrância (classloading dentro do hook)

Cenário real: `Bridge.currentForFork()` → `boundaryCapture.get()` → primeira chamada do `MDC`/`Context.current()` → carrega classes do provider → `<clinit>` usa `parallelStream()` → `fork()` de novo antes de a primeira captura terminar → recursão/StackOverflow ou deadlock de classloader.

Regra: **todo** método do bridge começa com a guarda por thread:

```java
private static final ThreadLocal<Boolean> GUARD = ThreadLocal.withInitial(() -> Boolean.FALSE);

static Object currentForFork() {
    Object cur = CURRENT.get();
    if (cur != null) return cur;                 // inclui EMPTY
    if (Boolean.TRUE.equals(GUARD.get())) return null; // reentrância: não captura, não aloca
    GUARD.set(Boolean.TRUE);
    try {
        Supplier<Object> s = boundaryCapture;    // volatile, pode ser null
        Object snap = (s != null) ? s.get() : null;
        return (snap != null) ? snap : EMPTY;
    } catch (Throwable t) {
        return EMPTY;                            // nunca propaga
    } finally {
        GUARD.set(Boolean.FALSE);
    }
}
```

- A guarda cobre **só a execução do bridge** (captura, enter, apply, exit), não o corpo de `exec()`: tarefas filhas forked durante o `exec()` são capturadas normalmente (a guarda já voltou a false).
- `enter`, `exit`, `mapOnFork`, `mapGet`, `mapRemove` e `applyAppContext` usam o mesmo padrão; `enter` devolve `SKIP` quando a guarda está ativa (e `exit(SKIP, null)` não faz nada).
- Não chamar `Supplier.get()` nem resolver provedores com a guarda baixa dentro do hook; a resolução de classes do OTel/SLF4J é feita **fora** do hook (premain/agentmain; ou o supplier já resolvido). Warm-up opcional: uma thread daemon, 1 s após o premain, faz uma captura dummy fora de qualquer request para carregar as classes do provider antes do primeiro request (desligável).
- Logging: o agente nunca loga dentro de hook; erros incrementam `AtomicLong[]` e são emitidos por um reporter a cada 60 s (JUL, WARNING, 1 linha).

## 8. Retransformação e Attach API (resumo operacional)

| Situação | O que acontece | Modo |
|---|---|---|
| `-javaagent` normal, `ForkJoinTask` não carregada no premain | passo 6 do premain carrega sob o transformer | FIELD |
| `-javaagent`, `ForkJoinTask` já carregada antes do premain | `retransformClasses` | MAP |
| Attach API em runtime | `retransformClasses` (classe já carregada) | MAP |
| `javaagent` + `mode=map` | transformação sem campo (para benchmark/teste) | MAP |
| `isModifiableClass(ForkJoinTask) == false` | desiste de instrumentar, loga uma vez, `CpDAgentInfo.mode=NONE` | NONE (relatório explica) |

- Requer `Can-Retransform-Classes: true`. **Não** requer `Can-Redefine-Classes` (não redefinimos com mudança de schema em classe carregada).
- `retransformClasses` só é chamado uma vez, no premain/agentmain, antes de app rods. Não há retransformação periódica.
- A transformação de `java.base` não precisa de `redefineModule`/opens para o advice inline; se no futuro algum código do agente precisar de reflexão em `ForkJoinTask`, abrir o pacote `java.util.concurrent` via `Instrumentation.redefineModule`. Evitar.

## 9. Contrato de nomes (para não quebrar depois)

| Item | Valor | Observação |
|---|---|---|
| campo injetado | `$cpd$ctx` | pode aparecer em heap dumps; documentar no README (não é bug) |
| classe do bridge | `dev.commonpooldoctor.bootstrap.Bridge` | nome estável; o pacote não deve ser usado por mais nada |
| snapshot | `dev.commonpooldoctor.bootstrap.TraceSnapshot` | record final `(String requestId, String traceId, String spanId, String endpoint, Object otelContext)`, com construtor que normaliza `null → ""`? (preferir `null` e usar `<unknown>` só no relatório) |
| sentinela | `dev.commonpooldoctor.bootstrap.Sentinel.EMPTY` | objeto único; nunca vira evento; só viaja em campo/TL/mapa |
| sistema de nomes | `commonpool-doctor` / prefixo de eventos `CpD` | eventos JFR: `CpDTaskExec`, `CpDStarvation`, `CpDAgentInfo` (doc 07) |

## 10. Checklist de aceite da instrumentação

- [ ] Transformação FIELD adiciona exatamente 1 campo e 0 métodos; javap confirma `private transient synthetic java.lang.Object $cpd$ctx` e nenhum outro membro novo.
- [ ] Transformação MAP adiciona 0 campos e 0 métodos (retransformação passa sem `UnsupportedOperationException`).
- [ ] `java -javaagent` em JDK 17, 21, 25, 26: `CpDAgentInfo.mode=FIELD`.
- [ ] Attach em runtime nos mesmos JDKs: `mode=MAP`; app não quebra; relatório funciona (com aviso de modo).
- [ ] Nenhuma exceção do agente visível com `-Xlog:exceptions` ou handler global nos testes.
- [ ] `fork` de filho com pai portando snapshot: 0 alocação (JMH `-prof gc`).
- [ ] Tarefa passada por `invoke()` na thread do request: MDC/OTel da thread intactos ao final e durante.
- [ ] `reinitialize()` + novo `fork()` em contexto diferente: snapshot novo, sem fantasma.
