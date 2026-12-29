
---

## Rodada 2 — teste de campo pós-bugfix (2026-12-29, branch m2 @47563da)

Cenário: servidor dedicado (pool 7) com 16 requests concorrentes × 6 itens ×
sleep 150 ms, premain FIELD + `propagate=mdc` + dump periódico 1 s + sampler
50 ms; processo **morto abruptamente** (`Stop-Process -Force`) após a carga.
Depois: attach tardio (MAP) sob carga, config hostil, gate, JSON+schema,
merge de JVMs distintas, overhead grosseiro. JDK 21 Temurin. Artefatos:
`r2a.jfr`, `r2a-report.txt`, `r2a.json`, `r2c1.jfr`, `r2-merged.jfr`, `probe.txt`.

### Confirmado funcionando (regressão zero nas correções B1–B5)
- **B1**: 80 eventos atribuídos, 16 requests, `gate blockedEvents=0` → FAIL exit 1.
- **B2**: dump 849.321 bytes vivo e legível após kill abrupto (relatório exit 0).
- **B3**: config hostil → 1 aviso no stderr, app continua (exit 0), relatório ok.
- **B5**: observação "245 eventos fora de tarefa…" presente no texto; JSON com
  `unattributed.reasons.outsideTask=245` e **validado contra o schema v1**.
- **Attach tardio (C1)**: mode=MAP, 40 eventos, 8 requests atribuídos pós-attach.
- **Merge**: 80+40+8 = 128 eventos lidos após merge de dumps de JVMs distintas.

### Novos achados

#### N1 (ALTO) — Sampler de starvation continua zerado sob saturação real
- Evidência: 16 requests × 6 × 150 ms em 7 workers, sampler 50 ms /
  minDuration 100 ms → **0 episódios** (`r2a-report.txt`).
- Causa raiz medida (`Probe.java`/`probe.txt`): durante a carga,
  `running=0` na maioria das amostras **mas** `queuedTask` oscila para 0 em
  várias amostras enquanto `queuedSub` permanece alto (e vice-versa). O
  episódio abre/fecha antes de cruzar `minDuration`+histerese — o sinal
  fragmenta e nunca estabiliza como episódio único.
- Sugestão: usar fila total (`queuedTask+queuedSub`) também no BLOCKED_ALL e
  manter o episódio aberto enquanto *qualquer* worker estiver não-produtivo
  (`running < parallelism` com fila), com kind decidido pelo pico da janela.

#### N2 (MÉDIO) — Atribuição parcial sob carga pesada: ~1/3 dos sleeps fora de tarefa
- Evidência: 80 atribuídos vs **245 não-atribuídos** (33.955 ms), todos
  `outside-task` — inclui 140 sleeps dos workers (mesma stack do atribuído).
- Provável causa: com 16 requests, tarefas do caller que ajudam no join
  executam itens de outras requests fora do intervalo registrado, ou o
  overrun ultrapassa a tolerância escalonada (25% do bloco) em parte dos
  casos.
- Impacto: o relatório subestima o bloqueio total em ~3x; rankings de
  endpoint/request ficam enviesados para os casos "fáceis".

#### N3 (MÉDIO) —úmeros do resumo são internamente inconsistentes
- Evidência: "Eventos de bloqueio 80" (só atribuídos) vs "Nao atribuido 245
  eventos" — o total real é 325. `blockedMsPerRequestP95` é calculado só sobre
  requests atribuídos. Um leitor rápido conclui que houve 80 bloqueios.
- Sugestão: linha "total de eventos de bloqueio vistos (atribuídos + não)".

#### N4 (BAIXO) — `unattributed.stacks` vazio no JSON apesar de texto mostrar stacks
- Evidência: texto lista 2 stacks não-atribuídas; JSON `stacks: []`.
- Sugestão: preencher `unattributed.stacks[]` {signature,count,durationMs}.

#### N5 (BAIXO) — `poolSize` no cabeçalho vem 0/5 defasado
- Evidência: premain mostra `poolSize 0` (pool ainda não criado no load);
  attach mostra 5 (amostra no agentmain). Nenhum dos dois é o pico real (7).
- Sugestão: CLI calcular o máximo de `poolSize` observado nos `CpDTaskExec`
  (thread distinta) ou rotular como "na inicialização".

#### N6 (BAIXO) — Aviso de attach dinâmico polui o stderr da aplicação
- Evidência: 4 linhas `WARNING: A Java agent has been loaded dynamically…`
  do próprio JDK no `r2c1-err.txt`. Não é erro do agente, mas em produção
  attach frequente vai sujar logs e pode alarmar monitoramento.
- Sugestão: documentar no README (usar `-XX:+EnableDynamicAgentLoading`
  quando o time controlar a JVM; em diagnóstico, aceitar o ruído).

### Overhead (medição grosseira, sem rigor estatístico)
Demo `run` 3× sem/com agente: ~112 ms vs ~28 ms — **invertido** por ruído de
JIT/cache de SO; não concluo nada sobre overhead aqui (o bench sério continua
sendo o JMH do M2). O agente não quebrou nenhuma resposta: 16/16 HTTP 200 sob
carga com premain e attach.