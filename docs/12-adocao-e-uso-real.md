# 12 · Adoção e uso real (como fazer as pessoas usarem de verdade)

> Este documento responde a uma pergunta diferente dos outros: não "como construir", mas **"por que alguém instalaria, continuaria usando e recomendaria"**. As decisões de produto estão no doc 01; os riscos técnicos e de percepção, no doc 11; o roadmap, no doc 10. Aqui está o plano de adoção.

## 1. Resumo em um parágrafo

`commonpool-doctor` tem **dois públicos com motivações diferentes**: quem está **no meio de (ou logo depois de) um incidente** de starvation do `ForkJoinPool.commonPool` e precisa saber qual request e qual endpoint causaram, e quem quer **prevenir** que isso volte (gate de CI, teste JUnit) ou **tirar uma dor diária** (MDC/OTel que se perde dentro de `parallelStream`). Ninguém instala um agente por precaução genérica: a adoção depende de uma **dor ativa agora**, de um **custo de experimentar de uma linha** e de um **relatório que responde em 10 segundos**. A estratégia é: o incidente traz a primeira instalação; o gate e a propagação de contexto é que fazem ficar. E a demanda precisa ser **validada com pessoas reais antes do M1**, porque hoje ela está documentada como *dor*, não como *demanda por esta ferramenta*.

## 2. Para quem (e o que cada um quer ouvir)

| Persona | Situação | Dor em uma frase | O que a convence | Uso típico |
|---|---|---|---|---|
| **Dev/SRE de plantão** | Incidente em andamento: latência alta, CPU baixa, dump com `commonPool-worker-N` parado em `socketRead`/`park`, ninguém sabe qual endpoint | "O pool travou e eu não sei o culpado" | "Sobe canário com `-javaagent`, roda `report app.jfr`, sai o endpoint, o request e a stack" | Episódico, durante/após incidente; pode virar `observe` (M3) |
| **Dev do time** | Suspeita de regressão após deploy: latência subiu quando mudaram CPU limit ou adicionaram um stream | "Quero provar (ou descartar) que é bloqueio no pool" | Um `perf.jfr` de teste de carga + `report` com blocked ms por endpoint | Sob demanda, por deploy |
| **Tech lead / plataforma** | Quer impedir que o problema volte | "Não quero descobrir isso de novo em produção" | `gate perf.jfr --fail-over blockedEvents=0` no job de perf/smoke | **Contínuo** — o uso que mais retém |
| **Dev que usa OTel/MDC** | Log dentro do `parallelStream` sem requestId; span filho sem parent | "Meu contexto some dentro do stream" | `propagate=mdc,otel` — uma flag, sem `Context.wrap` manual | **Diário** — o uso mais frequente |
| **Maintainer de lib/framework** | Quer garantir que a lib não bloqueia o pool nos testes dos usuários | "Quero um teste que falhe com mensagem útil" | Extensão JUnit: `BlockingInCommonPoolError` com request, pool e stack | **Por teste**, em CI de quem usa a lib |
| **Time sem APM** | Startup ou time com custo apertado; muito `parallelStream`/`CompletableFuture`; não paga Datadog/JProfiler | "Esse diagnóstico só existe em ferramenta cara" | Agente + CLI, OSS, zero backend, zero custo por host | Contínuo quando há dor |
| **SRE que já usa JFR em produção** | Já tem gravação rotativa ligada | "Não quero mais uma ferramenta; quero um JFR comum" | O artefato é JFR padrão; a CLI só faz o join; qualquer ferramenta lê | Baixo atrito: sobe a instância com o agente |

**Por que essas pessoas e não "todo mundo que usa Java":** o recorte é estreito de propósito (doc 01 §6). Um time que não usa `parallelStream`/`ForkJoinTask` no caminho quente não é público — e o relatório vazio é a prova.

## 3. Gatilhos reais de adoção

| # | Gatilho | Quem | O que a pessoa faz | O que ganha | Versão |
|---|---|---|---|---|---|
| G1 | **Incidente de starvation do commonPool** (o caso Housing.com, 10/08/2026: subir o CPU limit de 1,5 → 2,5 cores ativou um `parallelStream()` dormente com I/O no Elasticsearch; o rollout só do limit não resolveu) | Dev/SRE de plantão | Sobe um pod/instância canário com `-javaagent:commonpool-doctor-agent.jar=jfr.file=app.jfr`, reproduz/espera, roda `commonpool-doctor report app.jfr` | Sai de "o pool travou" para "o `GET /search` do request r-8821 bloqueou 4,2 s em `SearchService.remote:88`" e vê o endpoint que abriu o starvation | M1 |
| G2 | **Suspeita de regressão pós-deploy** (latência subiu após mudar CPU limit ou adicionar stream) | Dev do time | Gate/relatório sobre o `perf.jfr` de um teste de carga ou de um run de staging | Prova (ou descarta) que a causa é bloqueio no pool, com stack | M1 |
| G3 | **Gate de CI em job de perf/smoke**: um PR adicionou `parallelStream` com HTTP/banco dentro | Tech lead / plataforma | `commonpool-doctor gate perf.jfr --fail-over blockedEvents=0` (ou `blockedMsPerRequestP95>50`, `starvationEpisodes=0`) | O build falha antes do merge, com endpoint + stack | M2 |
| G4 | **"Meu log no `parallelStream` não tem requestId / meu span perdeu o parent"** | Dev com OTel/MDC | `propagate=mdc,otel` nas opções do agente | O stream deixa de perder contexto, sem `Context.wrap` manual | M2 |
| G5 | **Teste de integração de lib/framework** que usa `parallelStream` | Maintainer | `@ExtendWith(CommonPoolDoctorExtension.class)` + `@FailOnCommonPoolBlocking` | Teste falha com `BlockingInCommonPoolError` + request + pool, em vez de ficar lento ou flaky | M2 |
| G6 | **Time sem APM** com muito `parallelStream`/`CompletableFuture` | Startup / custo apertado | Agente + CLI, zero backend | Diagnóstico que hoje só existe em APM comercial | M1 |
| G7 | **Time que já grava JFR em produção** | SRE | Sobe a instância com o agente e mantém o JFR rotativo que já existe | Atrito baixo: artefato JFR comum, lido por qualquer ferramenta | M1 |

**Leitura da tabela:** G1, G2, G6 e G7 são **portas de entrada** (o agente entra durante um problema). G3, G4 e G5 são **âncoras de retenção** (o agente fica porque faz parte do fluxo normal). Um produto só com portas de entrada tem uso episódico e desinstalação; por isso o M2 (gate + propagação + JUnit) importa tanto quanto o M1 para a adoção.

## 4. Quando NÃO usariam (e por que é saudável dizer isso)

| Situação | Por que não | O que dizer |
|---|---|---|
| Não há `parallelStream`/`ForkJoinTask` no caminho quente (I/O fora do stream, virtual threads com executor próprio, `CompletableFuture` com pool dedicado) | Não há a dor; o relatório sai vazio | "Não é para você — e tudo bem" |
| Já têm Datadog/JProfiler com request tracking ligado | O APM cobre; só trocam se quiserem algo OSS, offline e sem custo por host | "Se um dia quiserem sem APM, o relatório é o mesmo JFR" |
| Aplicação batch/CLI sem requests HTTP | A atribuição por request perde valor; sobra só o stack (que `async-profiler`/JFR já cobrem) | "Para batch, olhe o stack; o join temporal não ajuda" |
| Plataforma que proíbe `-javaagent` por política | Só sobra attach em runtime = modo MAP (mais caro, sem injeção de campo) | Ser honesto: "em modo MAP o custo é maior; o relatório avisa o modo" |
| "Instalei, descobri que o `parallelStream` bloqueia, corrigi" | Sem gate e sem propagação, a ferramenta é usada uma vez e desinstalada | É o **risco de retenção mais sério** — ver §8 |

Escrever isso no README (seção "Quando NÃO usar") **aumenta** a confiança de quem tem a dor real: quem lê uma lista de exclusão honesta acredita no resto.

## 5. O que precisa ser verdade para a adoção acontecer

1. **A dor existe agora** naquele time (incidente recente ou suspeita ativa). Ninguém instala agente por precaução.
2. **O custo de experimentar é uma linha** (`-javaagent:...`) e a remoção é igualmente fácil (tirar a linha; opcionalmente apagar o JFR).
3. **Confiança de que não quebra a aplicação:** zero exceção para dentro do app (regra de ouro 1), overhead documentado (JMH no README), modo FIELD por padrão, o relatório diz o modo.
4. **O relatório responde em 10 segundos.** Se exigir abrir JMC e caçar eventos, ninguém usa. É a regra de ouro 8, e aqui ela vira requisito de adoção.

Transformando em **experiência de primeira vez** (o "primeiro minuto" decide):

```bash
# 1) instalar: uma flag, zero código
java -javaagent:commonpool-doctor-agent.jar=jfr.file=app.jfr -jar app.jar
# 2) (quando houver um bloqueio) ler o arquivo que já está sendo gravado
commonpool-doctor report app.jfr
# 3) remover: tirar a flag. Opcionalmente apagar o arquivo.
```

O README precisa ter **essas três linhas no topo**, o exemplo de saída por endpoint logo em seguida (antes de qualquer teoria) e a seção "Quando NÃO usar" (§4). Demo de um comando que reproduz um incidente (fixture `GET /sleep` 8 × 200 ms) fecha a dúvida "isso realmente acha o culpado?".

## 6. O ponto mais honesto: dor documentada ≠ demanda por esta ferramenta

O que existe hoje como evidência de dor:

- o incidente Housing.com (10/08/2026) descrito em post técnico — mostra que o problema acontece de verdade e é caro;
- OTel #12000 (contexto em `parallelStream`) fechada como **stale** em 03/10/2025 e Micrometer context-propagation #138 aberta desde 28/06/2023 — mostram que o buraco de propagação é conhecido e antigo;
- Datadog #13872 (draft, 07/12/2026) — um APM grande está estudando o tema.

O que **não** existe: ninguém sentiu falta do `commonpool-doctor` até agora (o repositório não existe), ninguém pediu esse CLI, e "tive um incidente" não é o mesmo que "instalaria um agente". A dor está documentada; a demanda precisa ser **validada**. A boa notícia: como o custo de experimentar é uma linha, a validação pode ser barata.

## 7. Como validar a demanda (antes e depois do M1)

### 7.1 Antes do M1: 3–5 conversas reais

Roteiro de 20 minutos (com devs/SREs de times que usam `parallelStream` ou `CompletableFuture`; pode ser call, DM ou 2–3 issues em fóruns/comunidades como r/java, Stack Overflow, issues do OTel/Micrometer):

1. "Nos seus serviços, onde aparece `parallelStream()` ou `ForkJoinPool.commonPool()`? Com que frequência?"
2. "Você já perdeu tempo com algo lento/paralelo que não era CPU nem o endpoint esperado? **O que você fez?**" (não induzir "commonPool" na pergunta)
3. "Como você descobriu a causa? Quanto tempo levou? O que precisou instalar?" (mapear a alternativa atual: thread dump, async-profiler, JFR, APM, adivinhação)
4. "Se eu te der um agente que responde 'endpoint X, request Y, stack Z, 4,2 s', o que precisaria ser verdade para você usar em produção?" (procura: licença, overhead, "pode aparecer no heap dump?", política de `-javaagent`, custo)
5. Mostrar a saída de exemplo (só depois das 4 primeiras) e perguntar: "isto resolveria o que você fez na pergunta 2?"

Sinais de **go** (pelo menos 2 de 3):
- descrevem espontaneamente o incidente (starvation, rollback de CPU limit, "o pool parou") sem você induzir;
- já gastaram tempo relevante (horas/dias) ou dinheiro (APM) tentando achar a causa;
- perguntam "quando posso testar?" ou oferecem um ambiente para rodar.

Sinais de **pivô** (repensar alvo/posicionamento):
- todos dizem "nunca vi isso" mesmo depois de lembrar de casos concretos;
- a resposta é "já resolvemos com o APM" ou "já trocamos por virtual threads + executor próprio" em 4 de 5 conversas (para o que fazer depois de um achado real, ver §12);
- a objeção dominante é política contra `-javaagent` — nesse caso o produto teria de ser outro (ex.: análise de JFR sem agente, com hook opcional), ou o alvo passa a ser o gate/CI.

Registrar as respostas (sem nomes, sem dados internos) num arquivo de descoberta no repositório. **Nada de números inventados**: se 3 de 5 descreveram o incidente, o doc diz "3/5", não "a maioria esmagadora".

### 7.2 Depois do M1: sinais de uso real (não de vaidade)

| Sinal | O que mede | Onde ver | Não confundir com |
|---|---|---|---|
| Instalação que **permanece** após 2–4 semanas | retenção real | stars não! Use: quem abriu issue, quem mandou feedback, quem reabriu o agente depois de incidente | clonagem/download é tráfego, não uso |
| Uso recorrente do `report` em JFRs novos (datas diferentes, apps diferentes) | o agente está rodando em mais de um lugar | relatos de usuários em discussions/issues | um único usuário repetindo o mesmo dump |
| Gate em CI citado em receitas/README de outros | virou parte do fluxo | referências ao comando `gate` | "estrela, mas ninguém usa" |
| `propagate=mdc,otel` citado por usuários | a âncora diária pegou | issues/relatos | pedidos teóricos |
| Extensão JUnit usada por maintainers | a âncora de teste pegou | dependentes (Maven Central/npm-like), issues | — |
| Tempo de "primeiro relatório útil" | fricção | relatos de onboarding; meta: < 15 min do download ao primeiro endpoint listado | tempo de build |

Leitura: **se após 2–3 meses só há uso episódico em incidente**, o posicionamento se confirma como "ferramenta de resgate" (ok, mas não escala sozinha) e o esforço de adoção deve migrar para as âncoras (M2). Se nem o uso episódico aparece, o diagnóstico de §7.1 estava errado — voltar às conversas antes de construir M3.

## 8. Momento de lançar e posicionamento

| Momento | O que publicar | Por quê |
|---|---|---|
| **M1** | Repositório público, README com 3 linhas + saída de exemplo + demo de 1 comando + limitações + "quando não usar". Post curto com o incidente reproduzido (variante do Housing.com: subir parallelism/CPU limit e mostrar o stream dormente bloqueando o pool) | O incidente é a porta de entrada; o M1 é o suficiente para "ajudar no meu incidente" |
| **M2** | Seção de CI (`gate` com exemplo de job Maven/Gradle), seção de propagação (`propagate`), seção JUnit, JSON | São as âncoras de retenção; só agora faz sentido pedir que o time **deixe** o agente ligado |
| **M3** | `observe`/`--watch` e HTML | Operação contínua, para quem já usa |

Mensagem central (uma frase, consistente em README, release e post):

> "Descubra qual request e qual endpoint bloquearam o `ForkJoinPool.commonPool` — em produção, sem APM."

O que **não** fazer para adoção: métricas de pânico ("pare de congelar em produção"), promessas que o doc 02 §4 proíbe, comparar com BlockHound de forma agressiva (T14 — "mais um BlockHound" é risco real; responder com "o que é diferente" e o exemplo de saída, não com ataque), e esconder o modo MAP ou os requisitos de JDK. Cada promessa contrariada por um teste de harness é confiança perdida (T1, T3, T6).

## 9. Riscos de adoção

| # | Risco | Sinal | Mitigação |
|---|---|---|---|
| A1 | **Uso episódico e desinstalação** — instala no incidente, corrige o `parallelStream`, tira o agente | ninguém mantém o agente após 2 semanas; issues só de primeiro uso | gate (G3), propagação (G4), JUnit (G5) como âncoras; README com "deixe ligado para…" condicionado a ter a dor |
| A2 | **"Mais um BlockHound"** na percepção pública | comentários "isso já não existe?" / "BlockHound faz isso" | demo com incidente real reproduzido; tabela "não é / é" no README curto; não chamar de "detector de bloqueio" genérico (doc 01 §6) |
| A3 | **Política contra `-javaagent`** em empresas | "aqui não podemos subir agente" | attach documentado como alternativa com o custo real (modo MAP, §4 do doc 08); sem promessa de que "é igual" |
| A4 | **Medo de quebrar produção** | "passa no teste, mas não em prod" | regra de ouro 1, JMH no README, `enabled=false`, canário de um pod, "remover = tirar a flag" |
| A5 | **Medo de privacidade/PII** (requestId no JFR) | "isso vai vazar dado?" | zero rede (doc 02), só 4 chaves, nada de payload/args, tamanho do JFR documentado, JFR fica na máquina |
| A6 | **Descoberta** — ninguém acha porque não procura pelo nome | tráfego só do post de lançamento | conteúdo ancorado na pergunta do usuário ("parallelStream perde contexto", "ForkJoinPool starvation", "como achar quem bloqueou o commonPool"); issue templates; não gastar em anúncio antes de retenção |
| A7 | **Expectativa errada de escopo** — acham que é profiler/APM/linter | issues pedindo features fora do doc 02 | README com non-goals em negrito + "quando NÃO usar" (§4) |

## 10. Checklist dos primeiros 90 dias (depois do M1)

- [ ] 3–5 conversas registradas **antes** do M1 (doc de descoberta, sem dados sensíveis); decisão go/pivô escrita.
- [ ] README com: 3 linhas de instalação, exemplo de saída por endpoint, demo de 1 comando, "quando NÃO usar", limitações conhecidas, tabela de config, custo (JMH).
- [ ] 1 issue template de bug e 1 de "não funcionou no meu app" (com JDK, modo FIELD/MAP, trecho do relatório).
- [ ] Post de lançamento no formato **problema → reprodução → saída → limitação** (sem hype).
- [ ] Pelo menos 1 relato externo de uso (issue, discussion ou comentário) arquivado em `docs/adoption-log.md` (sem nomes).
- [ ] Revisão em 60 dias: usar os sinais da §7.2; decidir se M2 é a prioridade (recomendado) ou se a descoberta precisa ser refeita.
- [ ] Ao publicar M2: receita de gate para Maven e Gradle, receita de `propagate`, exemplo JUnit; revisar a mensagem central.

## 11. Resumo do que "usar de verdade" significa para nós

- **Primeira instalação:** pouco drama, uma flag, no meio de um incidente ou de uma suspeita. O incidente reproduzido no README e o relatório de 10 segundos são o produto.
- **Permanência:** gate no CI (G3), propagação de MDC/OTel (G4) e JUnit (G5). Sem isso, a lib é ferramenta de resgate.
- **Crescimento:** boca a boca de quem teve a dor e achou o culpado — não campanha. Um post técnico honesto com a saída real vale mais que qualquer anúncio.
- **Validação:** conversas reais antes e depois; números pequenos e verdadeiros (ex.: "3 de 5"), nunca inventados.
- **Limite:** se as conversas não mostrarem a dor sem indução, mude o alvo — não insista na adoção de algo que ninguém pediu.


## 12. Guia do problema real (issue #939): sinal → causa → correção

Este guia nasceu da revalidação local do `jenkins-infra/plugin-health-scoring` (#939): um agendador interno disparava `parallelStream()` e cada worker fazia uma chamada bloqueante longa. O agente não foi alterado para "consertar" o app — ele passou a **mostrar** o que o relatório antigo escondia (tarefa em andamento sem `CpDTaskExec`, workers bloqueados amostrados pelo sampler, ausência de contexto de request) e o gate passou a **falhar** diante de starvation confirmada (D-33/D-34). Este guia é o que fazer com o relatório na mão.

### 12.1 Ler o sinal

| Sinal no relatório | Causa provável | Correção |
|---|---|---|
| `starvationConfirmed > 0`, episódio `BLOCKED_ALL`, `requestContext: "none"`, `endpoint: "<sem-contexto>"`, `blockedStacks` com `Thread.sleep` / `SocketRead` / `LockSupport.park` / monitor dentro de um método da aplicação | Chamada bloqueante dentro de `parallelStream()`/`ForkJoinTask` disparada **fora de um request** (scheduler, listener, startup, batch) ou sem propagação de contexto. Os workers do commonPool ficam parados e o pool inteiro para | Tirar o I/O bloqueante do commonPool: executor dedicado (ver §12.2) ou virtual threads por tarefa; manter `parallelStream` só para CPU curta. Se o bloqueio está em request, garantir propagação (`propagate=mdc|otel`) e timeouts de conexão/leitura |
| `starvationConfirmed > 0`, `requestContext: "present"`, endpoint e `blockedStacks` claros | Mesma causa, mas dentro de um request rastreável; o endpoint `opener` do episódio mostra quem abriu o buraco | Corrigir o chamador (mover I/O para executor/virtual thread ou limitar o paralelismo) e usar o gate para não regredir |
| `starvationCandidates > 0` (**não** confirmado; gate passa) | Sampler viu fila/ativos, mas menos de 80% das amostras com workers bloqueados ou menos que `requiredBlockedWorkers`, **e** os eventos JFR reais não mostram `requiredBlockedWorkers` workers do commonPool simultaneamente bloqueados por ≥ 500 ms (senão a fonte seria `jfr-simultaneous`) | Não é starvation por bloqueio: pode ser CPU ou rajada curta. Medir CPU; se for CPU, limitar concorrência/tamanho do stream em vez de culpar bloqueio |
| Episódio `SATURATED` com `samples > 0` e `blockedThreadCount == 0` (ou baixo) | Pool ocupado por trabalho de CPU, não por espera | Ajustar paralelismo/tamanho do stream ou mover CPU para pool dedicado; o relatório não deve ser lido como "bloqueio" |
| `blockedEvents: 0` / `inScopeBlockEvents: 0`, `discarded.nonWorkerThread` alto | Bloqueio em threads que não são workers do commonPool (Tomcat, Hikari, JGit, main); `blockedEvents` conta nível 1 + nível 2 (`<sem-contexto>`), então zero significa que nenhum bloqueio de worker do escopo foi atribuído | Não é starvation do pool; o relatório agora separa isso em `discarded` em vez de misturar em `unattributed` |
| `discarded.outsideTask` alto, `partialTasks: 0` | Bloqueio real em worker entre tarefas (help-join, código do pool sem tarefa rastreada) | Investigar a stack em `unattributed.stacks`; pode ser chamada feita pelo próprio worker fora de `doExec` |
| `discarded.idleWorker` alto | Workers bloqueados em `awaitWork` esperando trabalho (ociosos) | Normal; não é bloqueio de aplicação |
| `Eventos sem contexto de request` / `noRequestContextBlockedMs` altos com `propagate=off` | Contexto de request não chega aos workers | Configurar `propagate=mdc` ou `propagate=otel` (ou passar o contexto explicitamente); sem isso, o endpoint fica `<sem-contexto>` (nível 2) e o gate `blockedEvents` enxerga esses eventos como L2 — mas eles não entram em `requestsAffected`, `blockedMsPerRequestP95`/`maxBlockedMsPerRequest` (só nível 1); `starvationConfirmed` enxerga igual |
| `partialTasks > 0` no relatório | A JVM/gravação terminou no meio de tarefas (típico de kill abrupto durante bloqueio longo) | Não é erro: essas tarefas foram consideradas até o fim da gravação. Se aparecerem muitas em regime normal, a gravação está sendo encerrada com trabalho em voo |
| Eventos em `agentInternal*` | Threads do próprio agente (sampler periódico, contenção interna) | Fora do gate; ignorar para diagnóstico do app |

Confirmação de leitura: `confirmationSource: "sampler"` = evidência sustentada por amostras (workers bloqueados durante o episódio, incluindo I/O nativo em RUNNABLE desde D-37); `"jfr-simultaneous"` = as amostras não atingiram 80% (ex.: export cedo, fase sem bloqueio, frame nativo fora da allow-list), mas eventos JFR reais mostram ≥ `requiredBlockedWorkers` workers do commonPool bloqueados ao mesmo tempo por ≥ 500 ms (D-38; campos `jfrSimultaneousWorkers`/`jfrSimultaneousMs`); `"jfr-overlap"` = agente antigo/sem amostras, confirmação por sobreposição de eventos JFR reais (não ociosos) de ≥ required workers distintos — regra legada, sem exigir simultaneidade; `"none"` = candidato. O texto do episódio mostra `samples=bloqueadas/total`, `pico`, `workersBloqueados=efetivos/requeridos` e `fonte` — os **efetivos** são o pico do sampler (`blockedThreadCount`) quando a fonte é sampler, senão os workers JFR reais distintos (`blockedWorkers`); o `requiredBlockedWorkers` emitido pelo agente é informativo e o CLI recalcula o mínimo a partir de `parallelism`. Contadores malformados (negativos ou `blockedSamples > samples`) nunca confirmam.

### 12.2 Correção no app (exemplo Spring)

Antes — I/O bloqueante dentro do stream, sem request e sem limite:

```java
@Scheduled(fixedDelay = 60_000)
public void probeAll() {
    items.parallelStream().forEach(item -> client.fetch(item)); // cada worker do commonPool para no I/O
}
```

Depois — executor dedicado, limitado e com rejeição fail-fast (sem fila infinita), e o stream deixa de ser dono do bloqueio:

```java
@Bean(destroyMethod = "shutdown")
public ThreadPoolTaskExecutor probeExecutor() {
    ThreadPoolTaskExecutor ex = new ThreadPoolTaskExecutor();
    ex.setThreadNamePrefix("probe-");
    ex.setCorePoolSize(4);
    ex.setMaxPoolSize(4);
    ex.setQueueCapacity(0);       // sem fila: quando os 4 estão ocupados, rejeita na hora (fail-fast)
    ex.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
    ex.initialize();
    return ex;
}

@Scheduled(fixedDelay = 60_000)
public void probeAll() {
    for (Item item : items) {
        probeExecutor.execute(() -> probeOne(item)); // bloqueio acontece nas threads "probe-*"
    }
}
```

- O limitador é o executor: 4 chamadas simultâneas no máximo; a 5ª é rejeitada e o erro aparece no log na hora (fail-fast) em vez de enfileirar e mascarar.
- Configure timeouts de conexão/leitura no cliente HTTP (connect/read) — sem timeout, o executor dedicado só troca o pool que trava.
- Se o paralelismo for realmente desejado para CPU, `parallelStream` pode ficar em trechos sem I/O; para I/O concorrente use o executor acima ou `Executors.newVirtualThreadPerTaskExecutor()` (uma virtual thread por item, com limite de concorrência via semáforo se o downstream não aguentar).
- Tratar rejeição (log/métrica) faz parte do fail-fast: rejeitar sem observar vira perda silenciosa de itens.

### 12.3 Duas confusões comuns

- **Virtual threads não removem o `parallelStream` do commonPool.** Criar uma virtual thread (ou usar `newVirtualThreadPerTaskExecutor`) onde roda um `parallelStream()` não move os workers do stream para as virtual threads: o `invoke`/fork dos filhos continua acontecendo no `ForkJoinPool.commonPool`, e um `Thread.sleep`/socket dentro do stream continua bloqueando workers reais do commonPool (é exatamente o que `blockedStacks` mostra com `ForkJoinPool.commonPool-worker-*`). Virtual threads resolvem o problema **quando a chamada bloqueante roda na própria virtual thread** (ou em executor dedicado), não quando ela está dentro de um stream paralelo.
- **`ManagedBlocker` só ajuda pools que cooperam.** `ForkJoinPool.managedBlock`/`ManagedBlocker` só compensa em um `ForkJoinPool` que honra o mecanismo (o pool da tarefa cria threads de compensação temporárias, dentro do limite máximo do pool). No commonPool, o limite é fixo (default 256), bloqueios longos/ pendurados esgotam a compensação, e o mecanismo não cobre bloqueio fora de `managedBlock` (um `Thread.sleep` cru, socket, JDBC não chamam `managedBlock`), nem executors que não são ForkJoinPool. Use como paliativo só em bibliotecas que já cooperam com ManagedBlocker; a correção estrutural é tirar o bloqueio de cima do pool.

### 12.4 Limite do que foi provado

A revalidação local do plugin-health-scoring foi executada em clone descartável, com patch local no agendador e sem credenciais reais; ela comprova que o agente/CLI mostram o sinal (tarefas parciais, workers bloqueados amostrados, `requestContext: "none"`, gate padrão falhando) e que a correção do app é responsabilidade de quem o mantém — nenhuma correção foi aplicada no app. Os números da execução ficam nos artefatos locais (fora do git), e a tabela acima é qualitativa de propósito: não prometa ganho de latência sem medir no seu app.
