# commonpool-doctor

[![CI](https://github.com/LuanValente/commonpool-doctor/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/LuanValente/commonpool-doctor/actions/workflows/ci.yml)

Agente Java para diagnosticar starvation do `ForkJoinPool.commonPool()` e atribuir cada bloqueio ao request de origem.

Status: develop (0.4.0-SNAPSHOT; última release: 0.3.0, ainda não publicada no Maven Central — última publicada: 0.2.1) — agente FIELD/MAP, JFR, CLI report/gate/merge/JSON, sampler de starvation com evidência por amostras e rede `jfr-simultaneous` no gate (D-33/D-37/D-38), propagação MDC/OTel, modo MAP maduro e extensão JUnit 5. Veja a especificação em `docs/`.

> **Publicação no Maven Central:** a última versão publicada é a 0.2.1 (corrige a corrida de shutdown do JFR da 0.2.0, D-28). A 0.3.0 é a última release (GitHub) e ainda não foi publicada no Central; a publicação segue o fluxo do `CONTRIBUTING.md` (`./mvnw -Prelease deploy` + confirmação no Central Portal). Os exemplos abaixo usam a 0.3.0.

## Instalacao (3 linhas)

```bash
java -javaagent:commonpool-doctor-agent-0.3.0.jar=jfr.file=target/app.jfr -jar sua-app.jar
java -jar commonpool-doctor-cli-0.3.0.jar report target/app.jfr
```

Artefatos da release 0.3.0 (`io.github.luanvalente:<artefato>:0.3.0`; última publicada no Maven Central: `0.2.1`):

| Artefato | Uso |
|---|---|
| `commonpool-doctor-bootstrap` | classpath de bootstrap (anexado pelo agente) |
| `commonpool-doctor-agent` | `-javaagent` (jar shaded com Byte Buddy relocado) |
| `commonpool-doctor-cli` | CLI `report`/`gate`/`merge` |
| `commonpool-doctor-junit` | extensão JUnit 5 |

`commonpool-doctor-demo` não é publicado: é apenas fixture de validação.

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
| propagate | off | off/mdc/otel/all: captura na borda e aplica no worker (MDC por chave configurada; OTel via MethodHandle). Ver seção Propagação |
| block.threshold | 10ms | minimo de bloqueio reportado |
| task.minDuration | = block.threshold | emite CpDTaskExec sample |
| task.eventMode | sample | sample/all/off |
| pool.scope | common | common/all (filtro no CLI) |
| jfr.file | target/app.jfr | destino da gravacao |
| jfr.maxSize / jfr.maxAge | 256MiB / 30m | rotacao do JFR |
| starvation.interval / starvation.minDuration | 250 ms / 2× intervalo | sampler de starvation (DET-11/12) |
| starvation.maxEventInterval | 30 s | episódio parcial do mesmo início |

## Limitacoes e custo

- O campo synthetic private transient Object $cpd$ctx aparece em heap dump (modo FIELD).
- Modo MAP (attach) nao adiciona campo; usa mapa de contexto em bootstrap.
- Overhead medido (JMH 1.37, JDK 21 Temurin, 3 warmup + 5 medição × 1 s, 1 fork; `reports/release/bench/`): cpuStream 4,09 ms sem agente / 3,80 ms FIELD / 3,43 ms MAP; forkChild 556 ns sem agente / 859 ns FIELD / 812 ns MAP; forkRoot 8,64 µs sem agente / 8,80 µs FIELD / 14,10 µs MAP. Custo do agente no fork de filho ~250–300 ns; stream CPU-bound dentro do ruído (1 fork, erro de ±5–20%).
- Sampler de starvation (0.3.0): evidência por amostras e episódios BLOCKED_ALL/SATURATED no relatório; confirmação por sampler ou `jfr-simultaneous` (D-33/D-38). OTel: captura+propagação via MethodHandle (CTX-10/INS-13 com skip documentado: sem teste ponta a ponta com agente OTel local).
- `merge` de dumps de JVMs distintas pode falhar (exit 3 com mensagem) por colisão de IDs de tipos JFR (limitação D-12).
- Attach MAP no meio da carga não atribui tarefas que já estavam em execução no momento do attach.
- A meta de 30 ns para fork de filho (M1) não é atingida nesta linha; o desvio fica documentado com os números medidos acima.

## CI: gate e JSON

```bash
# falha (exit 1) se qualquer request bloquear o pool
java -jar commonpool-doctor-cli-0.3.0.jar gate app.jfr --fail-over blockedEvents=0
# ou por p95 por request
java -jar commonpool-doctor-cli-0.3.0.jar gate app.jfr --fail-over 'blockedMsPerRequestP95>50'
# JSON validável contra report-schema-v1.json
java -jar commonpool-doctor-cli-0.3.0.jar report app.jfr --format json
```

Maven (exec-plugin apontando para o jar do CLI) e Gradle (JavaExec) seguem o mesmo comando; o doc 07 §2.5 traz os exemplos completos.

## Propagação de contexto (propagate)

Com `propagate=mdc`, as chaves configuradas (`mdc.requestId` etc.) são aplicadas no worker durante a tarefa e restauradas ao sair — logs dentro do stream saem com o requestId (CTX-8). `propagate=otel|all` captura trace/span via MethodHandle no classpath da aplicação; sem provedor, degrada para off com um aviso.

## Testes: extensão JUnit 5

```java
@ExtendWith(CommonPoolDoctorExtension.class)
class MeuTeste {
    @Test
    @FailOnCommonPoolBlocking(minBlockedMs = 10)
    void naoBloqueiaPool() { /* parallelStream com sleep falha aqui */ }
}
```

Dependência: `io.github.luanvalente:commonpool-doctor-junit:0.3.0`. O teste falha com `BlockingInCommonPoolError: <endpoint> bloqueou N ms em ForkJoinPool.commonPool-worker-X [requestId=...]` + stack. Sem o agente, o casamento é por nome da thread worker.

## Quando NAO usar

- Se voce nao usa commonPool()/parallelStream ou ForkJoinPool no caminho critico.
- Se precisa de atribuicao exata por thread (use BlockHound/OTel).
- Em JVMs muito antigas sem JFR (pre-11) ou com politica que proiba -javaagent/-XX:+EnableDynamicAgentLoading para attach.
- Attach dinâmico (`agentmain`) emite 4 linhas `WARNING: A Java agent has been loaded dynamically…` do próprio JDK no stderr. Nao é erro do agente. Se o time controla a JVM, use `-XX:+EnableDynamicAgentLoading`; em diagnóstico pontual, aceite o ruído (N6).

## Modulos

| Modulo | Papel |
|---|---|
| bootstrap | Bridge, TraceSnapshot, TaskContextMap - Bootstrap ClassLoader |
| agent | premain/agentmain, transformer FIELD/MAP, JFR CpDTaskExec/CpDAgentInfo/CpDStarvation |
| cli | report texto/JSON, gate, merge; exit codes 0/1/2/3/4 |
| junit | extensão JUnit 5 (`@FailOnCommonPoolBlocking`) |
| demo | FixtureMain run/serve (/sleep, /cpu), AttachTool (não publicado) |

## Evidencias

Matrizes M1 e M2 nos JDKs 17/21/25/26 (premain FIELD e attach MAP) em `reports/m1/` e `reports/m2/`. Rodadas de campo em `reports/real-world/` (`RELATORIO*.md`). Benchmark de release em `reports/release/bench/`.

## Licenca

Apache License 2.0 - Copyright 2026 Valentedev. Veja LICENSE e NOTICE.
