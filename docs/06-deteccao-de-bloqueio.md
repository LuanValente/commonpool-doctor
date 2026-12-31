# 06 · Detecção de bloqueio e starvation (o "como exatamente", parte 3)

## 1. Arquitetura da detecção (decidida)

```
[funcionando sempre, custo baixo]
  agente → CpDTaskStart (início do doExec: snapshot, classe, pool, startEpochMillis) +
           CpDTaskExec (intervalos de execução de tarefa em worker: início, duração, snapshot, classe, pool)
  JFR do JDK → eventos de bloqueio nativos (ThreadPark, JavaMonitorEnter, JavaMonitorWait, ThreadSleep,
              SocketRead, SocketWrite, FileRead, FileWrite) com start/end, thread, stack
  sampler → CpDStarvation (episódios do commonPool + amostras de workers bloqueados e assinaturas)

[offline, no CLI ou no observe do M3]
  join temporal (thread + intervalo) → atribuição → agregação por endpoint → relatório
```

Os eventos de bloqueio **não** são emitidos pelo agente no M1: são os do próprio JFR do JDK. O agente só grava os **intervalos de tarefa** (que o JFR não tem) e a configuração do JFR. Isso é o diferencial: ninguém precisa instrumentar bibliotecas de I/O; o bloqueio real (incluindo dentro de driver, pool de conexão, lock) aparece pelo evento nativo.

### 1.1 Por que não usar hooks de método (estilo BlockHound) como padrão

| | JFR + intervalo de tarefa (default) | Hooks em métodos bloqueantes (M3, opcional) |
|---|---|---|
| Cobertura | tudo que o JFR registra (park, monitor, socket, arquivo, sleep) | só a lista de métodos instrumentados; nativo que não passa por JDK escapa |
| Footprint | 0 instrumentação extra; eventos JFR já existem | instrumenta `LockSupport`, `Thread`, `SocketInputStream`, `FileInputStream`, `Object.wait`…; conflita com BlockHound se ambos instrumentarem os mesmos pontos |
| Atribuição | join temporal (offline, determinístico) | direta (CURRENT na thread no momento da chamada) |
| Precisão | ms; precisa de overlap | ns; exato |
| Risco de quebrar app | ~zero (só lê JFR) | médio (bytecode em classes de I/O) |

Decisão: JFR no M1/M2; hooks só se um caso de uso real exigir (ex.: bloqueio que não gera evento JFR, como espera em driver JNI) — e, nesse caso, **não** instrumentar nada que o BlockHound já instrumente quando BlockHound estiver presente.

## 2. `CpDTaskExec`: o que o agente grava

Emitido pelo listener do agente (implementa `TaskListener` do bootstrap) a partir do `enter`/`exit` do `doExec`.

Campos do evento (doc 07 tem o schema completo): `taskClass`, `poolKind` (0 common, 1 custom), `startEpochMillis`, `durationNanos`, `requestId`, `traceId`, `spanId`, `endpoint`, `sample`. O CLI descobre se a tarefa contém bloqueio pelo join — não há campo "teve bloqueio".

### 2.1 `CpDTaskStart`: início de execução (D-33)

Emitido no `enter` do `doExec` pelo mesmo listener, com `taskClass`, `poolKind`, `startEpochMillis` e o snapshot (`requestId`, `traceId`, `spanId`, `endpoint`) — sem duração. Fica habilitado por padrão junto com a gravação do agente e serve para dois casos que o `CpDTaskExec` sozinho não cobre:

- **tarefa em andamento (parcial):** `CpDTaskStart` sem `CpDTaskExec` correspondente (JVM morta ou gravação parada no meio de um bloqueio, ex.: sleep longo no worker) vira tarefa parcial com fim = fim da gravação. Ela participa da janela de tarefas, do join L2 e da atribuição de bloqueios, com `confidence: "task"` e `endpoint: "<sem-contexto>"` quando não há snapshot;
- **pareamento exato:** o CLI pareia start↔exec por `(threadId, startEpochMillis)`. Para isso, com `CpDTaskStart` habilitado o `CpDTaskExec` é emitido para **toda** tarefa rastreada (inclusive `durNs < task.minDuration`). O listener não filtra worker (D-24): o bridge chama `enter`/`exit` para toda tarefa rastreada, inclusive help-join/invoke direto no caller, que sai com `poolKind=0`; o CLI é que decide o escopo pelo nome da thread (worker do pool x `discarded.non-worker-thread`). Volume adicional: um evento por tarefa rastreada (barato no JFR; ver doc 07 §1.1).

Rastreamento por thread (sem alocação por tarefa):

```java
// TaskListenerImpl (agent)
final class TaskListenerImpl implements TaskListener {
    static final class Frames {                 // por thread, reutilizado
        long[] startMs = new long[32];
        long[] startNanos = new long[32];
        Object[] ctx = new Object[32];
        int depth;
    }
    final ThreadLocal<Frames> frames = ThreadLocal.withInitial(Frames::new);
    final ForkJoinPool common = ForkJoinPool.commonPool();
    // chamado no enter do doExec (já dentro do bridge, guarda ativa, nunca lança); sem filtro de worker (D-24)
    public void enter(Object task, Object ctx) {
        if ("off".equals(mode)) return;
        Frames f = frames.get();
        if (f == null) { f = new Frames(); frames.set(f); }
        if (f.depth == f.ctx.length) grow(f);
        int i = f.depth++;
        f.startMs[i] = System.currentTimeMillis();
        f.startNanos[i] = System.nanoTime();
        f.ctx[i] = ctx;
        emitStart(task, ctx, f.startMs[i]);               // CpDTaskStart se habilitado
    }
    public void exit(Object task) {
        if ("off".equals(mode)) return;
        Frames f = frames.get();
        if (f == null || f.depth == 0) return;            // enter foi pulado (ex.: guarda) → nada a fazer
        int i = --f.depth;
        long durNs = System.nanoTime() - f.startNanos[i];
        boolean emit = mode == ALL || durNs >= minTaskNanos || startEnabled();
        if (emit) emit(task, f.ctx[i], f.startMs[i], durNs, poolKind(task));
        // pop; arrays nunca são liberados (capacity fica no pico da thread)
    }
}
```

- **Filtro de worker:** o listener não filtra worker; o bridge chama `enter`/`exit` para toda tarefa rastreada, inclusive help-join/invoke direto no caller (D-24). O CLI decide o escopo pelo nome da thread do evento de bloqueio.
- `poolKind(task)`: `ForkJoinTask.getPool()` (ou o pool do worker atual) `== common` ? 0 : 1; task sem pool (help-join/invoke direto no caller) → 0 (common); nunca 2 hoje.
- `emitStart`: `CpDTaskStart` no `enter` quando habilitado (`taskClass`, `poolKind`, `startEpochMillis` e snapshot), reutilizado via `ThreadLocal<CpDTaskStart>`.
- `emit`: `CpDTaskExec` reutilizado via `ThreadLocal<CpDTaskExec>`; JFR `Event` sinaliza `isEnabled()`; se falso, não preencher nada (custo zero). Preencher e `e.commit()`.
- **Janela de amostragem:** `mode=SAMPLE` (default) emite só tarefas com `durNs >= task.minDuration` (default = `block.threshold`, 10 ms), **exceto** quando `CpDTaskStart` está habilitado (padrão junto com a gravação do agente): aí o `CpDTaskExec` é emitido para toda tarefa rastreada, mesmo abaixo de `task.minDuration`, para o pareamento exato start↔exec. Como todo bloqueio reportável tem duração ≥ 10 ms, **toda tarefa que contém um bloqueio reportável é, ela mesma, ≥ 10 ms e portanto é emitida** — sem "buracos" na atribuição. Um task de 3 ms que contém um `park` de 3 ms não é reportável de qualquer forma.
- **Tarefas com duração longa mas sem bloqueio** (CPU-bound de 200 ms) também são emitidas (não sabemos antes); o CLI só usa as que contêm bloqueio. Volume: em regime típico, poucas tarefas ≥ 10 ms por segundo.
- **Intervalos aninhados (join-help):** a pilha de frames modela exatamente a pilha de execução; o exit casa com o topo (LIFO), como o `doExec` aninhado na mesma thread.
- O intervalo de tarefa é a **"pilha de execução"** que o CLI usa. `startEpochMillis` é capturado no enter (e também no `CpDTaskStart`, quando habilitado) e `durationNanos` no exit. Resolução do start: ms (epoch). O CLI tolera ±1 ms nas bordas.
- **Override da guarda:** se a guarda de reentrância estava ativa no `enter` (ex.: o próprio hook de captura chamou `fork`), o `enter` do listener não é chamado; o `exit` correspondente vê `depth==0`? Não — se o enter foi pulado, o exit **também** precisa ser pulado. Implementação: `enter` devolve no `prev` (ou num bit do retorno) se o frame foi empilhado; ou mais simples: o listener só é chamado pelo Bridge quando `enter` não retornou `SKIP`. Regra: **`Bridge.enter` chama `taskListener.enter` só quando não está em guarda e a thread é worker; `Bridge.exit` chama `taskListener.exit` só se o `enter` correspondente chamou.** O token `prev` carrega essa informação (classe interna `Token{prev, tracked}`? aloca! → usar dois retornos: `enter` devolve `prev` e `Bridge` guarda por thread um bit `tracked` no próprio frame do listener; `exit` consulta `frames.depth>0` — já resolve). Na prática: guarda ativa só ocorre em reentrância de classloading, que não executa `doExec`; o risco real é nulo, mas o invariante fica: listener.exit só pops se o topo pertence a esta tarefa? Simples e seguro: `Bridge.enter` retorna `SKIP` em guarda; nesse caso o advice do `doExec` não deve chamar nada no exit além de `Bridge.exit(SKIP, null)` (que já retorna cedo). O listener é chamado **dentro** de `Bridge.enter`/`exit` só quando não é `SKIP`. Logo, empilha e desempilha juntos.

Estados que o listener precisa por thread: a pilha de frames (acima) e o `CURRENT` (do Bridge). A pilha só existe para threads worker que executam tasks; para threads comuns fica vazia (arrays não alocados).

## 3. Join temporal (no CLI) — o algoritmo exato

Entrada: `List<TaskInterval>` (de `CpDTaskExec`) e `List<BlockEvent>` (dos eventos JDK), ambos com `threadId`, início e fim em epoch ms/nanos.

```
Para cada evento de bloqueio B (thread = eventThread de B; janela [B.start, B.end]; duração B.dur >= block.threshold):
  1. candidatos = TaskIntervals com threadId == B.threadId  &&  intervalo cobre B.start
                    (task.startMs <= B.startMs + 1 && task.endMs  >= B.endMs - 1)
  2. se candidatos vazio → B é "fora de tarefa" (bloqueio no worker entre tarefas, ou worker de outro pool):
        se worker do escopo (commonPool; ou qualquer ForkJoinPool com poolScope=all) → "unattributed-outside-task"
        (conta em unattributed.outside-task, discarded.outside-task e inScopeBlockEvents); senão descarte de escopo
  3. task = o candidato MAIS INTERNO (maior startMs; empate → menor duração)   // pilha: filho vem depois do pai
  4. atribuição:
        snapshot = task.snapshot (requestId, traceId, spanId, endpoint)
          com snapshot → nível 1 (contexto: endpoint e request, confiança alta)
          sem snapshot → nível 2 (tarefa+stack: endpoint "<sem-contexto>", confiança média; NUNCA descarta como no-snapshot)
        block.attributedTask = task; block.thread = B.threadId; block.durationMs = B.dur; block.stack = B.stackTrace
  5. (opcional, p/ "tempo bloqueado exclusivo") se a task tem tarefa filha que também contém bloqueio,
     o evento pertence à filha (o passo 3 já garante) — pai recebe só o que não está em filha
```

- **Cobertura do intervalo:** exige que o bloqueio comece **e** termine dentro do intervalo da tarefa (com tolerância de 1 ms). Um bloqueio que começa dentro e "vaza" para depois do fim da tarefa não existe (a tarefa não pode terminar enquanto a linha está bloqueada), mas a tolerância cobre imprecisão de ms.
- **Thread:** `eventThread` do evento JFR (thread lógica). Se o dump não tiver `eventThread` (evento de versão antiga/ origem nativa), usar `thread` (carrier). No caso de virtual thread que chama `doExec` diretamente e bloqueia dentro de `exec()`, o evento `ThreadPark` tem `eventThread` = virtual thread e `carrierThread` = carrier; a task interval foi gravada com thread lógica = virtual thread (o listener só rastreia workers! → task em virtual thread **não** é rastreada; só interessa bloqueio em worker do pool, e o worker é thread real). Logo, para o recorte "worker do commonPool", `eventThread` é sempre uma `ForkJoinWorkerThread` real — o problema de virtual thread não afeta a atribuição de bloqueio do pool. Fica como nota de validação (doc 09 §5).
- **Pool scope:** `common` → só `poolKind==0` (commonPool). `all` → `poolKind 0 ou 1` (qualquer ForkJoinPool). Tarefas executadas em thread chamadora (`invoke()`) não entram (não são worker); bloqueio na thread chamadora não é starvation de pool.
- **Classificação explícita de escopo (D-33/D-34/D-36):** evento de bloqueio em thread que não é worker de ForkJoinPool vai **somente** para `discarded["non-worker-thread"]` (nunca para `unattributed`, atribuídos nem `inScopeBlockEvents`); worker ocioso (bloqueado em `awaitWork`) vai para `discarded["idle-worker"]` (conta no escopo); worker de ForkJoinPool fora do escopo (`poolScope=common` e `poolKind!=0`) vai para `discarded["pool-out-of-scope"]`; bloqueio abaixo do threshold vai para `discarded["below-threshold"]`; bloqueio fora do filtro de endpoint (`--endpoint`) vai para `discarded["endpoint-filtered"]` (todos contam no escopo exceto `non-worker-thread` e `pool-out-of-scope`).
  - **Tarefa sem snapshot não é descartada:** vira nível 2 (`<sem-contexto>`), com tarefa+stack; por isso `discarded.noSnapshot` é reservado e sempre `0`.
  - **Identidades:** `inScopeBlockEvents = atribuídos (L1+L2) + unattributed (outside-task) + below-threshold + idle-worker + endpoint-filtered` (mesma soma em ms para `inScopeBlockedMs`); `unattributedEvents == discarded.outsideTask` (não somar os dois); `totalBlockEvents = attributedEvents (nível 1) + taskEvents (nível 2) + agentInternalEvents + unattributed.size()` (não inclui `non-worker-thread`, `pool-out-of-scope`, `idle-worker`, `below-threshold` nem `endpoint-filtered`); `blockedEvents` do gate = nível 1 + nível 2; `blockedWorkers` = workers JFR reais distintos, enquanto texto, gate e `blockedRatio` usam os workers **efetivos** (`blockedThreadCount` do pico quando `confirmationSource=sampler`, senão `blockedWorkers`).
- **Tarefas parciais (D-33):** tarefa iniciada (`CpDTaskStart`) e sem `CpDTaskExec` porque a gravação terminou/morreu durante o bloqueio é tratada como tarefa válida até o fim da gravação. Sem isso, um sleep longo em andamento no worker fazia o bloqueio real sumir do join e o episódio parecer apenas "pool ocioso".
- **Blocos sintéticos do sampler (D-33/D-36):** a confirmação do episódio acontece **antes** de qualquer bloco sintético, usando apenas os blocos JFR reais; só depois, para episódio **confirmado** com `confirmationSource == "sampler"`, o CLI cria um bloco sintético por worker/episódio com tarefa parcial sem **qualquer** bloco JFR real não ocioso do mesmo worker sobreposto ao episódio (ex.: `Thread.sleep` em andamento que o JFR só emitiria no fim). A assinatura vem das amostras (`blockedStacks`), a duração é a interseção episódio × tarefa parcial (aproximada em ms), o tipo é inferido (`Thread.sleep` → `jdk.ThreadSleep`, `LockSupport.park` → `jdk.ThreadPark`, monitor → `jdk.JavaMonitorWait`, senão `sampler`), o rótulo leva sufixo ` (sampler)` e `endpoint: "<sem-contexto>"`. Bloco real de qualquer tipo no worker impede o sintético (o real vence). Os sintéticos passam pela classificação/atribuição normal (L2); o `requestContext` de todos os episódios é recalculado com os blocos finais.

Complexidade: ordenar eventos por thread+início e usar uma pilha por thread → O((T+B) log(T+B)). Sem dependência externa.

## 4. Thresholds e custo

| Parâmetro | Default | Onde atua |
|---|---|---|
| `block.threshold` | `10ms` | (a) threshold dos eventos JFR do JDK habilitados; (b) mínimo para o join; (c) default de `task.minDuration` |
| `task.minDuration` | =`block.threshold` | emissão de `CpDTaskExec` no modo `sample` |
| `jfr.maxSize` / `jfr.maxAge` | `256MiB` / `30m` (default) — produção: `6h` | gravação JFR |

- Habilitar `jdk.ThreadPark`, `jdk.JavaMonitorEnter`, `jdk.JavaMonitorWait`, `jdk.ThreadSleep`, `jdk.SocketRead`, `jdk.SocketWrite`, `jdk.FileRead`, `jdk.FileWrite` com `#threshold=10 ms` (eventos com duração) na **nossa** gravação; não mexer em gravações do usuário. Se alguma chave `#threshold` não surtir efeito na JDK alvo (validar no harness), o threshold é aplicado no join (custo: mais eventos).
- Eventos de bloqueio só custam quando há bloqueio ≥ threshold. Sem `CpDTaskStart`, `CpDTaskExec` só é emitido para tarefas ≥ 10 ms; **com `CpDTaskStart` habilitado** (padrão da gravação do agente) o `CpDTaskExec` é emitido para **toda** tarefa rastreada, para o pareamento exato start↔exec (um evento barato por tarefa). Custo esperado em regime normal: ~0 além desse evento por tarefa.
- Modo `task.eventMode=all` (debug): emite toda tarefa; **não** usar em produção; o relatório avisa se detectar volume anormal (> N eventos/s).

## 5. Starvation sampler

Thread daemon própria (`commonpool-doctor-sampler`), `Thread` simples (nunca um `ForkJoinPool`), período `starvation.interval` (250 ms). Lê de `ForkJoinPool.commonPool()` (instância do JDK; agente referencia direto):

| Métrica | Método |
|---|---|
| parallelism | `getParallelism()` |
| poolSize | `getPoolSize()` |
| active | `getActiveThreadCount()` |
| running | `getRunningThreadCount()` (informativo; no JDK 25+ retorna 0 mesmo em CPU — JDK-8322732; não é prova de bloqueio) |
| queuedTask | `getQueuedTaskCount()` |
| queuedSubmission | `getQueuedSubmissionCount()` |
| steal | `getStealCount()` |

Definição de episódio (D-37; pela evidência amostrada — NÃO usa `running == 0` como prova, porque no JDK 25+ `getRunningThreadCount()` retorna 0 mesmo com workers em CPU, JDK-8322732):
- A cada amostra com episódio aberto (ou na sondagem periódica, ver abaixo), o sampler conta `blockedNow` = workers do commonPool bloqueados (regra em "Evidência por amostragem"). `requiredBlockedWorkers = max(1, min(parallelism-1, ceil(2*parallelism/3)))` (aritmética `long`, sem overflow; idêntico no agente e no CLI); `blockedEnough = required > 0 && blockedNow >= required`.
- **Condição de episódio:** `nonProductive = parallelism > 1 && (blockedEnough || (blockedNow > 0 && active >= 1))`. Sem evidência de bloqueio (CPU pura: `blockedNow == 0`) não há episódio, mesmo com pool cheio e fila.
- **kind pela evidência (`sampleKind`):** `BLOCKED_ALL` quando `blockedEnough` (ex.: todos em socket read nativo); `SATURATED` quando há bloqueio parcial (> 0) sem atingir o limiar. `runningAtPeak` continua emitido como informativo (no JDK 25+ tende a 0).
- **Fim (histerese):** o episódio aberto termina após 8 amostras consecutivas sem condição (`falseStreak >= 8`) ou quando `now - lastTrue > max(8 × intervalo, 300 ms)` (`stale`). Duração mínima para virar evento: `starvation.minDuration` = 2 × intervalo.
- **Emissão:** `CpDStarvation` no fim do episódio (`partial=false`) e a cada `starvation.maxEventInterval` = 30 s se o episódio continuar (`partial=true`, para live; com `jfr.dumpPeriod` o dump periódico preserva o último evento mesmo após kill abrupto); no shutdown com episódio aberto emite o que houver se durar o mínimo. Campos: `startEpochMillis`, `durationMillis`, `kind`, `peakQueued`, `parallelism`, `poolSize`, `stealDelta`, `activeAtPeak`, `runningAtPeak`, `partial`, `samples`, `blockedSamples`, `blockedThreadCount`, `requiredBlockedWorkers`, `blockedStacks`. No agente, diferenças internas usam `System.nanoTime()` com sentinel (`Long.MIN_VALUE`); epoch ms é lido só ao abrir o episódio (`startEpochMs`) e usado no `emit` com a duração em ms.
- **Evidência por amostragem (D-33/D-37):** a coleta roda a cada amostra durante episódio ativo; fora de episódio, no máximo uma coleta a cada `max(1 s, 4 × intervalo)` enquanto houver worker ativo (`active >= 1`) — `shouldProbe`, a primeira amostra ativa após ociosidade ≥ período de sondagem já coleta —, o que cobre também a transição CPU → I/O nativo no mesmo período cheio (a sondagem não é mais one-shot). Falha na coleta (`captureBlocked` retorna `-1`) ignora o tick inteiro (não conta amostra nem zera bloqueados); se o episódio estava aberto e a falha persiste além do `stale`, ele fecha por tempo nessa via. Cada amostra conta workers **do commonPool** (identidade `t instanceof ForkJoinWorkerThread && worker.getPool() == ForkJoinPool.commonPool()`, não pelo nome da thread) em `WAITING`/`TIMED_WAITING`/`BLOCKED` fora de `awaitWork` e de espera interna do pool (`Thread.start0`/`start` chamado por `ForkJoinPool`/`ForkJoinTask`/`SharedThreadContainer` antes de qualquer frame de aplicação), excluindo bloqueio dentro do próprio agente (primeiro frame não-JDK em `dev.commonpooldoctor.agent`/`.bootstrap`), **ou** em `RUNNABLE` com topo de pilha nativo de E/S bloqueante (workers parados no kernel ficam `RUNNABLE` para a JVM — D-37): classes `java.net.*`, `sun.nio.ch.*`, `java.io.*`, `sun.net.*`, `jdk.internal.net.*` com métodos nativos `read*`/`write*`/`connect*`/`accept*`/`recv*`/`receive*`/`send*`/`poll*`/`select*`/`open*`/`force*`/`transfer*`/`socketRead*`/`socketWrite*`/`socketConnect*`/`socketAccept*` — frames atuais como `sun.nio.ch.SocketDispatcher.read0/readv0/write0`, `sun.nio.ch.FileDispatcherImpl.read0/write0`, `sun.nio.ch.Net.accept/poll/connect0`, `java.io.FileInputStream.readBytes`, `java.io.FileOutputStream.writeBytes`, `sun.nio.ch.UnixDomainSockets.receive0/send0` (e o legado `java.net.SocketInputStream.socketRead0`) —, mais seletor bloqueado: `sun.nio.ch.WEPoll.wait` (Windows), `sun.nio.ch.EPoll.wait` (Linux), `sun.nio.ch.KQueue.poll`/`KQueue.wait` (macOS). Assinaturas: até 5 linhas `worker|frame <- ...` (até 6 frames e 320 chars, pulando `ForkJoinPool`/`ForkJoinWorkerThread`/`ForkJoinTask` e frames do agente/bootstrap). `samples` = amostras no episódio; `blockedSamples` = amostras com `blockedNow >= requiredBlockedWorkers`; `blockedThreadCount` = pico de workers distintos bloqueados. O `requiredBlockedWorkers` emitido é **informativo** — o CLI recalcula o mínimo a partir de `parallelism` e ignora o valor do evento.
- **Confirmação no CLI:** com `samples > 0`, o episódio é confirmado pela fonte `sampler` se `blockedThreadCount >= requiredBlockedWorkers` e `blockedSamples*5 >= samples*4` (≥ 80% das amostras bloqueadas; `Report.samplerSustained` rejeita negativos e `blockedSamples > samples`; fronteira 4/5 testada; held-out independente do limiar segue pendência P1). Se as amostras não confirmam, vale a **rede de segurança D-38**: o CLI mede nos blocos JFR reais (não ociosos, nunca sintéticos) de workers do commonPool, recortados para a janela do episódio (intervalos unidos por worker), o pico de workers **simultaneamente** bloqueados (`jfrSimultaneousWorkers`) e o maior trecho contínuo com ≥ `requiredBlockedWorkers` simultâneos (`jfrSimultaneousMs`); confirma com `confirmationSource: "jfr-simultaneous"` se esse trecho for ≥ 500 ms (`Report.JFR_SIMULTANEOUS_MIN_MS` = `starvation.minDuration` padrão = 2 × 250 ms). Exigir simultaneidade — e não apenas workers distintos ao longo do episódio — evita confirmar rajadas isoladas; um episódio SATURATED só por CPU não tem blocos JFR e segue candidato. Só quando `samples == 0` (agente antigo/fixture) o CLI usa a regra legada de sobreposição de eventos JFR reais (não ociosos) de ≥ `requiredBlockedWorkers` workers (`confirmationSource: "jfr-overlap"`). **Contadores malformados** (negativos ou `blockedSamples > samples`) são normalizados para 0/clamp, nunca confirmam (fonte `none`) e contaminam episódios parciais fundidos por meio de uma flag `malformed`.
- O sampler **não** correlaciona com requests (não tem snapshot) e o relatório expõe a ausência de contexto sem inventar nada: `requestContext: "present"`/`"none"` (por episódio e no resumo, sendo `present` no resumo só quando há `attributedEvents > 0`), `noRequestContextEvents`/`noRequestContextBlockedMs`, `endpoint: "<sem-contexto>"` e `sem-contexto-de-request` no texto do episódio confirmado. Quando existe tarefa parcial com snapshot na mesma thread, o CLI usa o snapshot; senão, não atribui a request. O CLI cruza episódios com os bloqueios atribuídos no mesmo intervalo (incluindo sintéticos do sampler) e lista culpados quando existem (`endpoint`, `requestId`, soma de `blockedMs`).
- **Gate (D-33):** por padrão `gate` inclui `starvationConfirmed=0` — qualquer episódio confirmado (por sampler, pela rede de segurança JFR simultânea ou, na ausência de amostras, por sobreposição JFR) derruba o gate com duração, workers e fonte na linha (`--allow-starvation` faz opt-out; regra explícita `starvationConfirmed` substitui a padrão). O limiar não depende só da janela de tarefas: a confirmação usa as amostras do sampler coletadas durante o episódio (ou a sobreposição JFR quando não há amostras).
- Custo: 7 leituras voláteis/contadores a cada `starvation.interval` (250 ms default); `Thread.getAllStackTraces()` a cada amostra durante episódio ativo (incidente) e, fora de episódio, no máximo uma coleta a cada `max(1 s, 4 × intervalo)` enquanto houver worker ativo (pool ocioso não coleta); em carga CPU contínua isso é ~1 coleta/s, não por tick (D-37). Nunca chama `toString()` do pool.
- `parallelism == 1`: o commonPool não tem workers extras; `parallelStream` não paraleliza. O sampler não gera episódios (não há starvation) — e o relatório deve mostrar "`parallelism=1`: streams paralelos não usaram o pool" (foi o gatilho do incidente Housing.com: CPU 1.5 → 2.5 cores fez `parallelism` ir de 1 para ≥ 2).

## 6. Modo hook (M3, opcional) — só o essencial

Se `mode.detect=hook` (e BlockHound ausente): Byte Buddy advice em `LockSupport.park`/`parkNanos`/`parkUntil`, `Thread.sleep`, `Object.wait`, `SocketInputStream.read`, `FileInputStream.read` (lista fechada), com `OnMethodEnter`/`OnMethodExit`: se `CURRENT` é `Snapshot` e a thread é worker, mede a duração (nanoTime) e emite `CpDBlock` (campos: snapshot, taskClass, method, `durationMs`, stack). Vantagens: atribuição exata sem join; funciona em JDKs/configs em que o JFR não gravou o evento; permite o modo teste (JUnit) ser síncrono. Riscos: ver §1.1. **Não** é default; **não** é pré-requisito para nada do M1/M2; o CLI aceita dumps com `CpDBlock` direto (união com os eventos JDK, deduplicando (thread, início, duração)).

## 7. O que o relatório NUNCA afirma

- Não afirma que o bloqueio foi **causa** da latência de outro endpoint sem overlap temporal (ele mostra o overlap; conclusão é do humano).
- Não afirma que o worker é do commonPool sem `poolKind==0`.
- Não atribui a um request um bloqueio sem task interval que o cubra.
- Não soma bloqueios de threads diferentes como se fossem sequenciais: blocked ms é **soma de duração de eventos** (paralelismo conta) e é apresentado como "thread-time bloqueado", com `episodes` separado.
- Não esconde o que não foi atribuído: seção `unattributed` sempre presente, com stacks e total.
- Não atribui request/endpoint a bloqueio sem snapshot: `endpoint: "<sem-contexto>"`, `requestContext: "none"` e aviso explícito no episódio confirmado, no resumo e no gate (`sem request context`).
- Não apresenta tarefa em andamento como concluída: `CpDTaskStart` sem `CpDTaskExec` é marcada `partial` e limitada ao fim da gravação; o relatório informa `partialTasks` e a observação correspondente.
- Não soma descartes fora do escopo (ex.: bloqueio em thread Tomcat/Hikari) como bloqueio do pool nem como `unattributed`: ficam em `discarded["non-worker-thread"]`.
