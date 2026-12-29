# 11 · Riscos, concorrentes e decisões em aberto

## 1. Risco competitivo

| Concorrente | O que já faz | Distância para o nosso recorte | Como monitorar |
|---|---|---|---|
| **Datadog** (PR #13872 draft, 07/12/2026; #11050 draft, 03/04/2026) | PoC interno de critical-path analysis: marca tarefas lógicas, arestas e esperas bloqueantes; JFR; cobertura ampla (executors, CF, virtual threads, Guava, RxJava, Reactor, Netty, gRPC, Kafka, LockSupport…); "not for merge" | Fechado, exige APM; não tem CLI offline nem foco em commonPool; se virar produto, é o concorrente mais sério | assinar/observar PRs e release notes do dd-trace-java e do java-profiler; comparar feature a feature a cada 3 meses |
| **BlockHound** (1.511★) | detecta bloqueio com callback e stack; testado em produção por muitos | Sem commonPool por default, sem request, sem relatório; um PR "support commonPool" é plausível — mas o foco do projeto é teste/non-blocking | observar issues/PRs do reator |
| **JProfiler** (comercial) | request tracking + "Inline Async Executions" (call site → execution site) | Comercial, request tracking off por default; não é OSS | release notes |
| **async-profiler / JFR tooling** (jfrq 1★, jafar 73★) | leitura/visualização de JFR, stalls por thread | Não instrumentam tarefa nem propagam contexto; poderiam ganhar um plugin | releases |
| **agente OTel / Micrometer** | propagação de contexto em executors | `parallelStream` continua sem propagação (issue #12000 stale; micrometer #138 aberta) | acompanhar as issues; se corrigirem a propagação, nosso diferencial #2 cai, mas os #1 (atribuição) e #3 (relatório/starvation) ficam |
| **SkyWalking** plugin `apm-jdk-forkjoinpool-plugin` | instrumentação de ForkJoinPool dentro do APM | Só dentro do APM SkyWalking | releases |

**Nosso fosso:** o join temporal (tarefa × bloqueio JFR) + CLI offline determinístico + o recorte "commonPool sem APM". Nenhum concorrente OSS tem essa combinação hoje. O fosso é raso em código (qualquer um com Byte Buddy + JFR consegue copiar) — a vantagem é ser primeiro e ter o harness/relatório bons; por isso o M1 precisa sair rápido e público.

## 2. Riscos técnicos

| # | Risco | Prob. | Impacto | Mitigação | Sinal de alerta |
|---|---|---|---|---|---|
| T1 | EVENTOS JFR de bloqueio não cobrem algum I/O real (driver JNI, Netty com epoll nativo, espera de conexão em pool) | Média | Alto (promessa) | harness com os 4 tipos de I/O; documentar o que não cobre (doc 02 §4); modo hook no M3 | DET-2/DET-3 falhando no harness |
| T2 | Threshold/JDK não honra `#threshold` da gravação | Média | Médio (volume) | join aplica o threshold; medir volume com `jfr summary`; `jfr.maxSize`/`maxAge` | JFR crescendo rápido no demo |
| T3 | Overhead de instrumentar `fork`/`doExec` acima de 2–5% | Média | Alto (adoção) | advice enxuto (só getfield/TL), sample de task events, JMH no CI noturno, `enabled=false` como escape | JMH |
| T4 | Injeção de campo falha em algum JDK (ou `ForkJoinTask` já carregada no premain) | Média | Médio | fallback MAP automático; banner/relatório dizem o modo; testar os 4 JDKs | M0/M1 |
| T5 | Coexistência com outros agentes que instrumentam `ForkJoinTask` (OTel, Datadog, APM) | Média | Médio | nomes únicos; testar dupla `-javaagent`; não chamar `retransformClasses` de classes de terceiros | INS-13 |
| T6 | Atribuição errada por intervalos imprecisos (eventos JFR com timestamp do início e duração; start em ms) | Baixa | Alto (confiança) | tolerância de 1 ms nas bordas; empate pelo mais interno; `--explain`; testes DET-5/6/10; nunca atribuir sem overlap | eventos `unattributed` altos |
| T7 | Vazamento de snapshot/contexto (campo ou mapa) | Baixa | Alto | campo transient que morre com a tarefa; `EMPTY` isola; mapa com WeakReference+queue+limite; testes de GC; snapshot sem referência a `Thread`/`Task`/`ClassLoader` | teste de GC |
| T8 | Reentrância/classloading no hook | Média | Alto (crash) | `GUARD` em todo o bridge; resolução de provedores fora do hook; teste INS-11 | StackOverflowError / deadlock no classloading |
| T9 | Propagação MDC/OTel muda comportamento do app (logs, spans) | Média | Médio | off por default; só 4 chaves; salva/restaura; `clearOnEmpty`; documentar | bug report de log |
| T10 | Virtual threads: comportamento de `eventThread`/carrier diferente | Baixa | Baixo/Médio | atribuição de bloqueio em worker é thread real; testar CTX-17; não usar carrier para atribuir bloqueio de worker | harness |
| T11 | Nome/artefato indisponível ou conflito de pacote | Baixa | Baixo | verificar Maven Central/GitHub/npm antes de publicar; escolher groupId próprio | — |
| T12 | JFR ausente (jlink) ou gravação não cria | Baixa | Baixo | `jfrAvailable=false`, exit 4 no CLI; documentar | INS |
| T13 | Modo MAP "esquecido" em produção (custo alto) | Média | Médio | `CpDAgentInfo.mode` sempre no relatório; observação automática no texto; banner | relatório |
| T14 | "Mais um BlockHound" na percepção pública | Média | Alto (adoção) | README com o exemplo de saída por endpoint e o "por que não é BlockHound" (doc 01 §6); demo com incidente reproduzido (Housing.com-like) | feedback |

## 3. Decisões em aberto (precisam de dono antes de publicar)

| # | Decisão | Opções | Recomendação | Prazo |
|---|---|---|---|---|
| D-1 | Licença | Apache-2.0, MIT, EPL | **Apache-2.0** (igual a BlockHound/async-profiler/JFR tooling; amigável a empresa) | M0 |
| D-2 | `groupId` / pacote | `io.github.<user>`, `dev.<algo>` | um domínio próprio; pacote `<groupId>.commonpooldoctor` | M0 |
| D-3 | Disponibilidade do nome `commonpool-doctor` (Maven Central, npm, GitHub, domínio) | — | verificar antes de M0 (não foi verificado ainda) | M0 |
| D-4 | Baseline JDK | 17 / 21 | **17** (compilar com `--release 17`; testar 17, 21, 25, 26) | M0 |
| D-5 | Byte Buddy versionado + shading | última 1.x estável; relocar `net.bytebuddy` | fixar versão no POM e relocar; nunca expor | M0 |
| D-6 | Nome do módulo bootstrap e do campo | `$cpd$ctx` / `dev...bootstrap` | congelar no M0; mudar depois quebra dumps/relatórios | M0 |
| D-7 | `propagate` default | off / mdc | **off** | M2 |
| D-8 | Público do `observe` | mesmo processo só (RecordingStream) / arquivo + watch | arquivo + `--watch` no CLI (mais simples, funciona para qualquer processo) | M3 |
| D-9 | Schema de eventos: JFR puro ou também um arquivo NDJSON paralelo | JFR / NDJSON | **JFR só** (sem formato proprietário); JSON é só o relatório | M1 |
| D-10 | Nome dos eventos (`CpDTaskExec` etc.) | — | congelar no M1 (renomear quebra relatórios/CLI) | M1 |

## 4. Critérios de "matar" ou "pivotar"

- Se no M0 FIELD não funcionar em ≥ 2 JDKs alvo **e** MAP custar > 10× no JMH de fork → reavaliar: talvez o produto seja só CLI + JFR (sem agente) com hooks opcionais. (Pouco provável: FIELD em load-time é bem suportado.)
- Se no M1 os eventos JFR de bloqueio não cobrirem socket/arquivo/lock no harness das 4 JDKs → reduzir a promessa para "park/monitor/sleep" (que cobrem pool de conexões, filas, locks, futures) e/ou antecipar o modo hook.
- Se um concorrente OSS entregar "atribuição por request + relatório por endpoint" antes do M1 → reposicionar para (a) o CLI/relatório como padrão aberto sobre JFR, (b) integração com o concorrente em vez de concorrência.

## 5. O que este projeto NÃO está tentando ser (repetição proposital)

Não é APM, não é profiler, não é linter, não é SaaS, não fala com a rede, não substitui BlockHound, não substitui o agente OTel. É o diagnóstico do `ForkJoinPool.commonPool` com atribuição por request, em produção, sem APM — e o relatório que transforma "o pool travou" em "o GET /search do request r-8821 bloqueou o pool por 4,2 s às 14:58".
