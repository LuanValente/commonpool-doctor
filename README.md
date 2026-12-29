# commonpool-doctor

Agente Java para diagnosticar starvation do ForkJoinPool.commonPool() e atribuir cada bloqueio ao request de origem.

Status: M1 (v0.1) - agente FIELD/MAP, JFR, CLI report texto. Veja o plano em PLANO-M1.md e a especificacao em docs/.

## Instalacao (3 linhas)

cp commonpool-doctor-agent.jar .
java -javaagent:commonpool-doctor-agent.jar=jfr.file=target/app.jfr -jar sua-app.jar
java -jar commonpool-doctor-cli.jar report target/app.jfr

## Saida real (demo em JDK 21)

    RESUMO
    Endpoints com bloqueio no pool ........ 1
    Eventos de bloqueio (>= 10 ms) ........ 7
    Thread-time bloqueado ................. 1414 ms (soma das duracoes)
    GET /sleep          7  1414 ms  202 ms  1414 ms  1  Interpreted.block(...)

O endpoint GET /cpu (10k itens CPU-bound) nao aparece: sem bloqueio acima do threshold.

## Configuracao

| Chave | Default | Efeito |
|---|---|---|
| mode | auto | auto/FIELD/MAP |
| propagate | mdc | captura na borda (mdc/off/otel/all no contrato; M1: mdc+system properties) |
| block.threshold | 10ms | minimo de bloqueio reportado |
| task.minDuration | = block.threshold | emite CpDTaskExec sample |
| task.eventMode | sample | sample/all/off |
| pool.scope | common | common/all (filtro no CLI) |
| jfr.file | target/app.jfr | destino da gravacao |
| jfr.maxSize / jfr.maxAge | 256MiB / 30m | rotacao do JFR |

## Limitacoes e custo

- O campo synthetic private transient Object $cpd$ctx aparece em heap dump (modo FIELD).
- Modo MAP (attach) nao adiciona campo; usa mapa de contexto em bootstrap.
- Custo medido (JMH curto, JDK 21): forkChild ~597 ns sem agente vs ~924 ns com agente; forkRoot ~9.6 us vs ~12.6 us; stream CPU-bound sem regressao mensuravel (±5% em 2 iteracoes). Desvio documentado: a meta de 30 ns para fork de filho nao foi atingida nesta rodada curta; refazer com warmup maior antes de release.
- OTel e sampler de starvation sao M2; --format json/gate entram no M2.

## Quando NAO usar

- Se voce nao usa commonPool()/parallelStream ou ForkJoinPool no caminho critico.
- Se precisa de atribuicao exata por thread (use BlockHound/OTel no M2+).
- Em JVMs muito antigas sem JFR (pre-11) ou com politica que proiba -javaagent/-XX:+EnableDynamicAgentLoading para attach.

## Modulos

| Modulo | Papel |
|---|---|
| bootstrap | Bridge, TraceSnapshot, TaskContextMap - Bootstrap ClassLoader |
| agent | premain/agentmain, transformer FIELD/MAP, JFR CpDTaskExec/CpDAgentInfo |
| cli | report texto (join temporal doc 06 secao 3), exit codes 0/2/3/4 |
| demo | FixtureMain run/serve (/sleep, /cpu), AttachTool |

## Evidencias

Matriz M1 nos JDKs 17/21/25/26 (premain FIELD) e JDK 21 attach MAP: reports/m1/.

## Licenca

Apache License 2.0 - Copyright 2026 Valentedev. Veja LICENSE e NOTICE.
