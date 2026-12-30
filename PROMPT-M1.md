# Prompt do M1 — continuar o commonpool-doctor a partir do M0

Você é o mesmo engenheiro Java sênior que fez o M0 (agente de instrumentação com java.lang.instrument + Byte Buddy + JFR). O M0 está aprovado: injeção de `$cpd$ctx` em `ForkJoinTask` via `premain` (FIELD) e advice inline em `fork()`/`doExec()` funcionam em JDK 17/21/25/26, attach cai em MAP sem quebrar, javap = 1 campo/0 métodos, `-Xlog:exceptions=info` limpo.

**Agora faça o M1 (v0.1): o marco em que a dor é resolvida de ponta a ponta — agente → JFR → CLI `report` em texto.** O plano detalhado está em `C:\Luan\Lib(commonpool-doctor)\PLANO-M1.md`; leia-o inteiro antes de começar, junto com os docs que ele cita (`docs/04-instrumentacao.md` §4–8, `docs/05-contexto-e-concorrencia.md`, `docs/06-deteccao-de-bloqueio.md` §2–3, `docs/07-eventos-e-relatorio.md` §1–2.2, `docs/08-edge-cases.md` A/B/H, `docs/09-testes-e-validacao.md` §2, `docs/10-roadmap.md` §M1).

## Decisões já tomadas para o M1 (valem salvo se eu disser o contrário no chat)

- Pacote/`groupId` definitivos: **`dev.commonpooldoctor`** (congelar — o schema/eventos congelam no M1). Licença: Apache-2.0 (Valentedev), como no M0.
- `CpDAgentInfo` ganha também `parallelism` (int) e `poolSize` (int), além dos campos do doc 07 §1.3.
- `pool.scope`: o agente **sempre** emite `CpDTaskExec` com `poolKind` (0/1); o filtro default `common` é aplicado no CLI usando `CpDAgentInfo.poolScope`, e `--pool-scope all` mostra o resto no mesmo dump.
- CLI-2 (JSON) **não** é do M1 (vai para o M2), apesar de aparecer na lista de testes do doc 09; no M1 ficam CLI-1, 5, 6, 8 e 10 (texto).
- Verificar antes de começar a disponibilidade do nome `commonpool-doctor` (GitHub, Maven Central, domínio) e registrar o resultado; se houver conflito, me avise antes de decidir substituto. Registrar D-1..D-10 em `DECISOES.md` na raiz (status/data).

## Escopo do M1 (nesta ordem — ver WP0..WP5 e critérios de aceite no PLANO-M1.md §4–5)

1. **WP0 — Config:** todas as chaves do M1 do doc 03 §6 (`jfr.file`, `jfr.maxSize`, `jfr.maxAge`, `block.threshold`, `pool.scope`, `task.events`, `task.eventMode`, `task.minDuration`, `mdc.*`, `mode`, `enabled`…) com parsers de duração/tamanho.
2. **WP1 — Contexto completo:** `TaskListener` no bootstrap (chamado por `Bridge.enter`/`exit` só quando o `enter` não foi `SKIP`); `Bridge.enter(task, ctx)`/`exit(task, prev, scope)`; advice de `reinitialize` (FIELD zera `$cpd$ctx`, MAP remove do mapa); `TaskContextMap` completo no bootstrap (identidade, `WeakReference`+`ReferenceQueue`, listras com CAS, expurgo incremental, `maxEntries` → `MAP-DEGRADED`) e `MapAdvice` real com `@Advice.This Object task` (um lookup por `doExec`).
3. **WP2 — JFR:** `CpDTaskExec` (campos do doc 07 §1.1, `@StackTrace(false)`), `CpDAgentInfo` (doc 07 §1.3 + `parallelism`/`poolSize`, 1× no start e 1× no shutdown), `Recording` `commonpool-doctor` em `jfr.file` com `toDisk`/`maxSize`/`maxAge`, os 8 eventos JDK habilitados com `threshold = block.threshold`, registro e `isEnabled()` respeitados, shutdown hook `stop()`+`close()` idempotente, falha → 1 aviso e o app segue. `TaskListenerImpl`: só `ForkJoinWorkerThread`, pilha de frames LIFO por thread (arrays que crescem, nunca encolhem), `sample` emite tarefas com `dur >= task.minDuration` (default = `block.threshold`, 10 ms), `all`/`off`, `poolKind` por `ForkJoinTask.getPool() == commonPool`.
4. **WP3 — Demo:** `FixtureMain` modo `run` (default, 1 comando): `GET /sleep` (8 itens × 200 ms, MDC com requestId/traceId/spanId/endpoint) e `GET /cpu` (10k CPU, endpoint `GET /cpu`), encerra e o shutdown hook fecha o JFR; modo `serve` com `HttpServer`; o `Thread.sleep` num método nomeado (`demo.SleepController.work(int)`) para a stack ficar legível. Manter `--preload-forkjoin`/`--wait-ms`.
5. **WP4 — CLI `report` texto:** leitura por `jdk.jfr.consumer.RecordingFile`; join temporal exatamente como o doc 06 §3 (mesma thread, `task.startMs <= B.startMs + 1` e `task.endMs >= B.endMs - 1`, vence o mais interno = maior `startMs`, empate → menor duração; sem candidato = `outsideTask`; snapshot vazio = `noSnapshot`; **nunca** atribuir sem overlap; ms é thread-time); agregação por endpoint (eventos, blockedMs, p95/evento, máx/request, requests afetados, top N stacks com frames JDK colapsados em `...`, máx. 12), por request (blockedMs somado, p95/p99 nearest-rank); saída nas 8 seções do doc 07 §2.2 (seção 5 = "nenhum episódio registrado (sampler a partir do M2)" quando não houver `CpDStarvation`); observações automáticas (`mode=MAP`, `task.eventMode=all`, `parallelism=1`, `propagate=off`, `sem CpDAgentInfo`); opções `--top`, `--no-stacks`, `--block-threshold`, `--min-blocked-ms`, `--explain`, `--pool-scope`; exit codes **0** ok, **2** arquivo/uso, **3** não-JFR, **4** JFR sem `CpD*`; saída determinística (ordenação estável); mensagens de erro de 1 linha, sem stack trace cru.
6. **WP5 — Validação:** rodar demo + `report` + `javap` + `-Xlog:exceptions=info` em JDK 17/21/25/26 (premain → FIELD; attach → MAP), salvar em `reports/m1/<jdk>-.../`; matriz do doc 09 aplicável ao M1 — 2.1: CTX-1..9, 11..16 (CTX-10/17 são M2, skip documentado); 2.2: INS-1..12, 14, 15 (INS-13 OTel é M2); 2.3: DET-1..10, 13, 14; 2.4: CLI-1, 5, 6, 8, 10; JMH (fork de filho ≤ 30 ns e **0 B/op**; fork raiz ≤ 2 µs; `doExec` trivial ≤ 40 ns; stream CPU-bound ≤ 2%, 5% aceitável; MAP registrado); README com 3 linhas de instalação, exemplo de saída real, tabela de config, limitações (doc 02 §4), "quando NÃO usar" (doc 12 §4), `$cpd$ctx` aparece em heap dump, modo FIELD×MAP e custo medido.

## Fora do escopo do M1 (não faça, mesmo que pareça fácil)

`--format json`, `gate`/`--fail-over` (exit 1), sampler/`CpDStarvation`, `propagate=mdc|otel`/`applyAppContext` (o attacher fica null), OTel, extensão JUnit, `merge`, `observe`, modo hook/`CpDBlock`, `--format html`. Esses ficam para o M2/M3 (doc 10).

## Restrições que continuam invioláveis

- Nenhuma exceção, `System.exit`, retorno ou ordem alterados dentro do app; todo advice com `suppress = Throwable.class`, todo método do `Bridge` com `try/catch (Throwable)`.
- Bootstrap só com tipos JDK, sem referência a classes do app; nada de OTel/SLF4J/Micrometer em compile scope; zero rede.
- Só `java.util.concurrent.ForkJoinTask` é transformada; FIELD só quando `classBeingRedefined == null`; MAP nunca adiciona campo/método.
- Não editar `docs/` para "ajustar" a especificação. Contradição ou algo inviável → pare, junte a evidência e pergunte.
- Git: branch `m1` a partir de `m0` (tag), commits pequenos por WP (padrão do PLANO-M1.md §7), mensagens convencionais em inglês. Se faltar algum JDK na máquina, liste e pergunte — não instale nada sozinho.

## Forma de reportar

- Antes de codar: leia o plano e os docs, confirme as decisões da §3 e mande um plano curto (ordem dos WPs, arquivos/classes que serão criados ou alterados, riscos). Só então comece.
- Valide cada WP com o verificador mais barato (teste, `javap`, `report` sobre o JFR da demo, `-Xlog:exceptions=info`).
- Ao final: relatório no chat com (a) o comando da demo e a saída do `report` (colada real, sem inventar números); (b) os 4 JDKs com versões e modos (FIELD/MAP); (c) saída do `javap` FIELD e MAP; (d) resultado do `-Xlog:exceptions=info`; (e) JMH por cenário; (f) testes da matriz M1 que passaram e os skips documentados; (g) o que não foi possível validar; (h) decisões pendentes e o que falta para o M2. Responda sempre em português; identificadores de código em inglês.

Comece lendo `PLANO-M1.md` e `docs/06-deteccao-de-bloqueio.md` §2–3, e responda com o plano de execução do M1 antes de alterar código.
