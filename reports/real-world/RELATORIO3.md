# Teste de campo — Rodada 3 (pós-correção honesta B1–B5/N1–N6) — 2026-12-29

Branch `m2`. Rodada 2 apontou: atribuição parcial (N2) e sampler cego (N1/B4)
persistiam. Esta rodada diagnosticou as causas-raiz com leitores JFR
(`Diag*.java`, `Probe*.java`) e corrigiu:

## Causas-raiz medidas
- **Join (B1/N2)**: o fim do bloco JFR ultrapassa o fim da tarefa em até 37 ms
  sob concorrência (truncamento de `currentTimeMillis` + commit tardio do
  `CpDTaskExec`). Exigir cobertura do fim zerava/enviesava a atribuição.
  Reconstruir pelo fim JFR também falha (desloca o início 15–37 ms).
  Regra final: **início do bloqueio dentro da tarefa** (tolerância 10 ms),
  desempate innermost; worker ocioso em `awaitWork` (topo da pilha) excluído.
- **Sampler (B4/N1)**: sob HTTP+help-join a fila fica ~0 (`/poolinfo` mediu
  `queued=0` em todas as amostras; `poolSize=5`, `running=0`, `active>0`).
  A definição do doc 06 §5 (exige fila) nunca dispara neste padrão.
  Regra final: episódio enquanto `running < parallelism` com
  (`queued>0` ou `active>=1`), kind pelo pico, fechamento após
  8 amostras falsas / 300 ms stale — coalesce em episódios por rajada.

## Resultados (servidor dedicado, 3 rajadas × 16 requests, pool 7)
- Atribuição: **241 eventos, 16 requests**, gate `blockedEvents=0` → FAIL exit 1.
- Starvation: **14 episódios BLOCKED_ALL** (antes: 0 em todos os cenários HTTP).
- Dump periódico: legível com o processo vivo e após kill (B2 mantido).
- Config inválida: aviso único no stderr (B3 mantido).
- JSON: `totalBlockEvents`, `unattributed.stacks` preenchido, schema v1 válido.
- Resumo: total atribuídos+não-atribuídos explícito (N3); `poolSize na inicializacao` rotulado (N5); aviso de attach dinâmico documentado no README (N6).
- Suíte: **25 testes verdes** (bootstrap 8, agent 7, cli 8, junit 2).

## Ressalvas honestas
- A regra do sampler desvia do doc 06 §5 (exige fila): sem fila, usa
  "não-produtivo sustentado". Documentado no código; se o doc prevalecer,
  reverter para exigir fila e aceitar silêncio sob help-join.
- Medições de overhead continuam sem rigor (JMH é a referência do M2).

Artefatos: `r14.jfr`, `r14-report.txt`, `r14.json`, `Diag*.java`, `Probe*.java`.