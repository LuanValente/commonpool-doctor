# Teste de campo (caso real) — 2026-12-29

Cenário: demo em modo `serve` (HttpServer, pool comum = 7 workers) sob carga
concorrente (10× `/sleep` + 3× `/cpu`; depois servidor dedicado com 8 requests
concorrentes com requestIds únicos), agente premain FIELD + `propagate=mdc` +
sampler 50 ms, dumps via término do processo e via `jcmd JFR.dump`, CLI com
opções adversariais. JDK 21 Temurin. Artefatos nesta pasta.

## Bugs / pontos negativos

### B1 (ALTO) — Atribuição zera sob carga concorrente: join exige fim do bloco dentro da tarefa
- Evidência: servidor dedicado, 8 requests × 6 itens × sleep 150 ms, 40
  `CpDTaskExec` e 219 `ThreadSleep` no dump; relatório: **0 atribuídos**,
  273 não-atribuídos (`real-report.txt`, `real-explain.txt`).
- Causa raiz medida (`Rd4`): 100% dos sleeps em workers **começam** dentro da
  tarefa, mas **100% terminam fora** dela — overrun de até **37 ms**.
  O join (`Report.java:294`) exige `t.endNanos >= block.endNanos - 5ms`
  (cobertura do fim, tolerância 5 ms). No demo sequencial do M1 o erro era
  ~2 ms; sob concorrência explode.
- Impacto: exatamente o cenário de produção (muitos requests, pool saturado)
  produz relatório sem nenhuma atribuição endpoint/request. É o defeito mais
  grave encontrado.
- Sugestão: aceitar início dentro da tarefa (com tolerância) como cobertura
  suficiente, ou ampliar a tolerância de fim proporcionalmente
  (ex.: max(5 ms, 10% da duração)); o "innermost" já desempata.

### B2 (ALTO, UX/produção) — Dump vale 0 bytes enquanto o processo vive; morte abrupta = telemetria zero
- Evidência: `real.jfr` e `server.jfr` com 0 bytes com o processo vivo e após
  terminação abrupta (`Stop-Process -Force` = TerminateProcess no Windows);
  `jcmd JFR.dump` gerou 236 KB do mesmo processo (`real-dump.jfr`).
- Causa: `JfrRecorder` usa `setDestination` + `start()` sem dump periódico
  (`setDumpPeriod`); o conteúdo só aparece no `stop()` do shutdown hook.
- Impacto: OOM-kill, `kill -9`, crash ou deploy com SIGKILL perdem **100%**
  da evidência — justamente nas situações de incidente em que o dump importa.
- Sugestão: `recording.setDumpPeriod(Duration.ofMinutes(1))` (ou chunk a cada
  N MB via `setMaxSize` com rotação) para ter sempre um arquivo legível
  recente; documentar no README.

### B3 (MÉDIO) — `propagate=<inválido>` degrada em silêncio para `off`
- Evidência: `propagate=xyz` → app roda, banner normal, nenhuma linha de
  aviso; o relatório mostra `propagate=off` (`t1.jfr`). Um typo de config faz
  o usuário acreditar que o contexto está propagado.
- Sugestão: validar o enum no parse e imprimir um aviso único no stderr
  (como já ocorre quando falta o provedor OTel/MDC).

### B4 (MÉDIO) — Sem Episódios de starvation apesar de pool saturado na prática
- Evidência: `real-report.txt` — 8 requests concorrentes (48 tarefas × 150 ms
  em 7 workers) sem nenhum `CpDStarvation`, com sampler 50 ms/minDuration 100 ms.
- Provável causa: com help-join, o `running` raramente é exatamente 0
  (o caller executa tarefas enquanto espera) e o SATURATED exige
  `active >= parallelism` com fila — janelas curtas podem não cruzar o
  minDuration de 100 ms com 2 amostras falsas consecutivas (histerese).
- Sugestão: documentar que BLOCKED_ALL é conservador sob help-join; considerar
  contar workers em join-help como "não produtivos" no sinal do sampler.

### B5 (BAIXO) — Attach tardio gera relatório "vazio" sem explicação direta
- Evidência: T9 (attach após o trabalho prévio do demo): 0 endpoints,
  72 eventos não-atribuídos. O `--explain` explica (59 non-worker + 72
  outside-task), mas o resumo padrão não menciona que eventos pré-agente
  não têm tarefa correspondente.
- Sugestão: linha de observação automática "N eventos anteriores ao attach
  não têm tarefa" quando houver outside-task em massa no início da janela.

## O que funcionou bem (sem achados)

- Carga concorrente real: 13/13 e 8/8 requests HTTP 200, sem exceções do
  agente no stderr; `propagate=mdc` correto sob concorrência
  (`mdcRequestId=req-m0-001` em todos os workers, corpo da resposta).
- Destino JFR impenetrável (T2): degrada com mensagem clara, app continua
  (exit 0) — invariante "nunca quebra o app" mantida.
- CLI adverso consistente: arquivo vazio/não-JFR/truncado (50% e 99%) → exit 3
  com mensagem de uma linha, sem stack trace; sem CpD* → exit 4; opção
  desconhecida / métrica inválida / merge com 1 arquivo / comando inválido →
  exit 2. JSON em dump truncado também exit 3 (T13/T14).
- Attach duplo no mesmo processo: não quebra (dois `agentmain` rodam, dump
  legível, exit 0) — idempotência aceitável de `premain/agentmain`.
- `report` com múltiplos arquivos (6 dumps) funciona e é rápido (0,4 s,
  42 eventos atribuídos): é hoje o workaround prático para a limitação do
  `merge` com JVMs distintas.
- `--explain` é realmente útil: separou below-threshold/no-snapshot/
  non-worker/outside-task e permitiu diagnosticar B1.

## Correções (bugfix B1–B5, revalidadas)

Commit seguinte a este relatório no branch `m2`.

- **B1** (`Report.java`): join aceita início do bloqueio dentro da tarefa (tol. 5 ms) com tolerância de fim escalonada `max(5 ms, 25% do bloco)`. Revalidação (servidor dedicado, 8 requests concorrentes): **40 eventos atribuídos** (antes: 0), os 8 `req-real-N` com ~770–825 ms e 5 eventos cada.
- **B2** (`JfrRecorder.java` + `Config.jfr.dumpPeriod`): thread daemon `commonpool-doctor-dump` faz `dump(tmp)` + rename atômico sobre o destino a cada `jfr.dumpPeriod` (default 1m; `0/off` desliga) + `setDumpOnExit(true)`. Revalidação: **471.425 bytes com o processo vivo** (antes: 0).
- **B3** (`Config.java`): `warnInvalidEnums()` imprime uma linha no stderr para `mode/propagate/pool.scope/task.eventMode` inválidos. Revalidação: `configuracao invalida ignorada (usando default): propagate=xyz`.
- **B4** (`StarvationSampler.java`): SATURATED usa a fila total (`queuedTask+queuedSubmission > 0`). Revalidação (parallelism=2): 1 episódio `BLOCKED_ALL duracao=511ms peakQueued=4`.
- **B5** (`Report.java`): contador `outside-task` alimentado também no mapa `discarded`; observação automática "N eventos fora de tarefa…" / "…sem tarefa correspondente (inicio da janela ou trabalho anterior ao attach)" quando ≥10. Revalidação: `163 eventos fora de tarefa (sem CpDTaskExec cobrindo o intervalo)`.

Suíte completa: 25 testes verdes (bootstrap 8, agent 7, cli 8, junit 2).
