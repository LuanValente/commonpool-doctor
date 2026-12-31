# Decisões do projeto (DECISOES)

> Registro das decisões D-1..D-10. Status/data atualizados quando uma decisão é fechada.
> Não editar `docs/` para ajustar a especificação: contradições são registradas aqui ou no chat.

| # | Decisão | Status | Data | Notas |
|---|---|---|---|---|
| D-1 | Licença do projeto | Resolvida | 2026-12-29 | Apache-2.0 (Valentedev), já no M0 (`LICENSE`, POM raiz). |
| D-2 | Pacote e `groupId` definitivos | Resolvida (congelada no M1) | 2026-12-29 | `dev.commonpooldoctor` para pacote e `groupId`. Congelado porque os nomes dos eventos `CpD*` e o schema v1 congelam no M1 (D-10); renomear depois quebraria dumps/relatórios. |
| D-3 | Disponibilidade do nome `commonpool-doctor` | Verificado — sem colisão encontrada | 2026-12-29 | GitHub: o único repositório com esse nome é o próprio projeto (`LuanValente/commonpool-doctor`, badge no README). Maven Central: nenhum artefato `commonpool-doctor`/`dev.commonpooldoctor` (resultados são de `org.apache.commons:commons-pool*`, projeto distinto). Domínios `commonpooldoctor.dev`, `commonpool-doctor.dev`, `commonpooldoctor.com`, `commonpool-doctor.com` não resolvem. Se uma colisão aparecer antes da publicação, decidir substituto antes de publicar (não exige renomear pacote/eventos). |
| D-4 | Baseline de JDK | Resolvida | 2026-12-29 | JDK 17 (LTS) como baseline de compilação (`maven.compiler.release=17`); validação em 17/21/25/26 (doc 03 D9). As 4 JDKs estão instaladas nesta máquina (Temurin 17.0.21.1/21.0.13.1/25.0.5.1, Oracle 26.0.2.1). |
| D-5 | Detecção de bloqueio via eventos JFR do JDK + intervalos `CpDTaskExec` | Resolvida | 2026-12-29 | Sem hooks de método no M1 (doc 06 §1.1); modo hook é M3, opcional. |
| D-6 | Contrato de nomes estável | Resolvida (congelada no M1) | 2026-12-29 | Campo `$cpd$ctx`, classes do bootstrap `dev.commonpooldoctor.bootstrap.*`, prefixo de eventos `CpD`, gravação JFR `commonpool-doctor` (doc 04 §9). |
| D-7 | `pool.scope`: agente vs CLI | Resolvida | 2026-12-29 | O agente **sempre** emite `CpDTaskExec` com `poolKind` (0 = commonPool, 1 = outro `ForkJoinPool`); o filtro default `common` é aplicado no CLI via `CpDAgentInfo.poolScope`; `--pool-scope all` mostra o resto no mesmo dump. |
| D-8 | Campos extras do `CpDAgentInfo` | Resolvida | 2026-12-29 | Schema v1 já nasce com `parallelism` (int) e `poolSize` (int), além dos campos do doc 07 §1.3. |
| D-9 | CLI-2 (JSON) no M1 ou M2 | Resolvida | 2026-12-29 | JSON vai para o M2, apesar de aparecer na lista de testes do doc 09 §2.4. No M1: CLI-1, 5, 6, 8, 10 (texto). |
| D-10 | Congelamento do schema de eventos v1 | Resolvida (congela no M1) | 2026-12-29 | Campos de `CpDTaskExec` (doc 07 §1.1) e `CpDAgentInfo` (doc 07 §1.3 + D-8) congelam no M1. Não renomear sem subir `schemaVersion`. |

## Registro de verificação do nome (D-3), 2026-12-29

- Busca web por `"commonpool-doctor"` no GitHub/Maven Central: apenas o repositório do próprio projeto e artefatos de terceiros sem relação (`commons-pool`, `pool_doctor` de piscina em Android).
- `search.maven.org` por `commonpool-doctor` / `dev.commonpooldoctor`: nenhum artefato.
- DNS: `commonpooldoctor.dev`, `commonpool-doctor.dev`, `commonpooldoctor.com`, `commonpool-doctor.com` — nenhum resolve.

## Itens fora do M1 (não são decisões pendentes, são escopo de M2/M3)

`--format json`, `gate`/`--fail-over`, sampler/`CpDStarvation`, `propagate=mdc|otel`, OTel (INS-13, CTX-10), extensão JUnit, `merge`, `observe`, modo hook/`CpDBlock`, `--format html`. Ver `docs/10-roadmap.md`.
| D-11 | Escopo e branch do M2 | Resolvida | 2026-12-29 | Branch `m2` a partir de `m1` @ `747a731`; versão `0.2.0-SNAPSHOT` (roadmap: M2 = v0.2). Plano em `PLANO-M2.md`; escopo no doc 10. D-9 (JSON) é entregue no WP1 do M2. |

| D-12 | `merge` por concatenação de chunks JFR | Resolvida c/ limitação | 2026-12-29 | Concatenação funciona para dumps da mesma JVM/layout (2 dumps OK), mas JVMs distintas podem colidir IDs internos de tipos (`Unknown string encoding`) — observado com 5–6 dumps no JDK 21 (lê 54 eventos e aborta). O `merge` valida relendo a saída; em colisão, exit 3 com mensagem clara e nenhum arquivo deixado. Alternativa futura: re-encode via `Recording` (M3). Plano WP1 já previa documentar a limitação. |
| D-13 | Build de publicação e release 0.2.0 | Resolvida | 2026-12-30 | Versão congelada em `0.2.0` nos 6 POMs. Profile `release` no POM pai: `maven-source-plugin` 3.3.1, `maven-javadoc-plugin` 3.12.0 (`doclint=none`), `maven-gpg-plugin` 3.2.8 em `verify`, `central-publishing-maven-plugin` 0.12.0 (`autoPublish=false`, `excludeArtifacts=commonpool-doctor-demo`). Metadados `url`, `scm` (tag `v${project.version}`), `developers` e `issueManagement` no POM pai. Chave GPG e token do Central ficam fora do repositório (`-Dgpg.keyname`/settings do usuário ou CI); namespace `dev.commonpooldoctor` verificado no Central Portal antes do primeiro deploy. |
| D-15 | Atribuição em camadas com confiança explícita | Resolvida (develop) | 2026-12-31 | Nível 1 `context` (tarefa com snapshot: endpoint e request, confiança alta); nível 2 `task` (tarefa casada por thread+intervalo com snapshot vazio: endpoint `<sem-contexto>`, thread+intervalo da tarefa e top frame fora de `java.*`/`jdk.*`, confiança média, sem request); nível 3 `none` (sem tarefa: `unattributed.outside-task`, confiança nenhuma, como antes). Cada bloco recebe um só nível. `<sem-contexto>` agrega em POR ENDPOINT pela mesma ordem (blockedMs desc). Gate `blockedEvents` = nível 1 + nível 2 (texto explicita `[N sem contexto]`); `requestsAffected`, `blockedMsPerRequestP95` e `maxBlockedMsPerRequest` = nível 1 apenas. JSON v1 ganha campos aditivos (`confidence`, `taskThread`, `taskStartEpochMs`, `topFrame`, `summary.noContextEvents`/`noContextBlockedMs`) sem bump de `schemaVersion` (doc 07 §2.3 permite campos aditivos em versão menor); schema do CLI atualizado. |
| D-14 | Versão da CLI lida do manifesto do JAR | Resolvida (develop) | 2026-12-31 | CLI `VERSION` hardcoded corrigido na develop (`Main.version()` lê `Implementation-Version` do manifesto, com fallback `0.3.0-SNAPSHOT` só em execução por classpath de classes; manifesto do `cli/pom.xml` com `Implementation-Version=${project.version}`); entra na próxima release (0.3.0 ou hotfix 0.2.1, conforme demanda). O artefato 0.2.0 publicado mostra `0.2.0-SNAPSHOT` e não é alterado (imutável no Central). |
