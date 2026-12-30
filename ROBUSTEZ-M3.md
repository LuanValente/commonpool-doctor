# Robustez — M3 (publicação e release)

Escopo único: transformar o código atual (M2, v0.2.0-SNAPSHOT) num release
publicável e repetível. Nenhuma feature nova entra aqui — `observe`, HTML,
hook mode e `pool.scope=all` continuam fora (ver `docs/10-roadmap.md` §M3).

Estado verificado em 2026-12-30: branch `m2` local nunca enviada; versão
`0.2.0-SNAPSHOT` nos 6 `pom.xml`; nenhum plugin de deploy, assinatura,
sources ou javadoc no build; artefatos de estresse pendentes sem commit.

## 1. Congelar uma versão (pré-requisito de tudo)

- `0.2.0-SNAPSHOT` → `0.2.0` no `pom.xml` pai e nos 5 módulos
  (`bootstrap`, `agent`, `cli`, `demo`, `junit`).
- Decidir os untracked de `reports/real-world/` (`Stress.java`,
  `stress*.jfr/.json`): commitar como evidência da rodada de estresse ou
  descartar. Não deixar release com árvore suja.
- Merge `m2` → `main`, push, tag `v0.2.0`. A partir daí o release só sai da tag.

## 2. Publicar os artefatos certos

Módulos publicáveis no Maven Central (groupId `dev.commonpooldoctor`):

| Artefato | Publica? | Observação |
|---|---|---|
| `commonpool-doctor-bootstrap` | sim | jar pequeno, vai no bootstrap classpath |
| `commonpool-doctor-agent` | sim | jar shaded (ByteBuddy realocado); é o `-javaagent` |
| `commonpool-doctor-cli` | sim | jar da CLI `report`/`gate`/`merge` |
| `commonpool-doctor-junit` | sim | extensão JUnit 5 |
| `commonpool-doctor-demo` | não | só fixture de validação; manter fora do Central |
| `commonpool-doctor-parent` | sim | pom pai (atual) |

Para cada publicável, o Central exige: POM completo, jar, sources jar,
javadoc jar, assinatura GPG de todos os arquivos e checksum.

## 3. Build de publicação (o mínimo)

Hoje não existe nada disso no build. Adicionar ao `pom.xml` pai, sob um
profile `release` (não roda no `test` do dia a dia):

1. `maven-source-plugin` — gera o sources jar.
2. `maven-javadoc-plugin` — gera o javadoc jar (com `-Xdoclint:none` se o
   javadoc atual não passar no doclint estrito; sem isso o build quebra no JDK 21+).
3. `maven-gpg-plugin` — assina jar/pom/sources/javadoc na fase `verify`.
4. `central-publishing-maven-plugin` (Sonatype) — publica e valida o bundle;
   alternativa equivalente: `nexus-staging-maven-plugin`.
5. Metadados que faltam no POM pai e o Central valida: `<scm>`, `<developers>`,
   `<issueManagement>` (GitHub issues) e `<url>` do projeto.

Nada além disso: sem assembly novo, sem `jlink`, sem site de documentação.

## 4. Conta e namespace (uma vez só, fora do código)

- Conta no Sonatype Central Portal.
- Verificação do namespace `dev.commonpooldoctor`: provar controle via
  registro DNS ou arquivo no repositório (o nome foi checado na decisão D-3
  e estava livre; a verificação formal é pré-requisito do primeiro deploy).
- Chave GPG pública publicada num keyserver, com o `<gpg.keyname>` fora do
  repositório (settings do usuário/CI).

## 5. Validação antes de publicar (necessária, não decorativa)

- Benchmark JMH com warmup real (os números atuais são de run curto, wi=1/i=2;
  o README já recomenda refazer antes do release) — publicar os overheads
  medidos no changelog da tag, não estimativas.
- `mvn verify` limpo nos 4 JDKs da matriz (17/21/25/26) a partir da tag:
  a assinatura e os jars extras não podem mudar o comportamento do agente.
- Smoke do artefato publicado: baixar do staging, rodar o demo com
  `-javaagent` do jar do Central e gerar um `report` — prova que shade,
  manifesto (`Premain-Class`/`Agent-Class`) e multi-release do agente
  sobrevivem ao pipeline.
- Confirmar no staging que `demo` não entrou no bundle e que nenhum
  `SNAPSHOT` vazou.

## 6. Limitações que vão junto no release (documentar, não corrigir aqui)

- `merge` de dumps de JVMs distintas pode falhar (exit 3 com mensagem) por
  colisão de IDs de tipos JFR — limitação D-12, já documentada.
- Attach MAP no meio da carga não atribui tarefas já em execução.
- Propagação OTel sem teste ponta a ponta (CTX-10/INS-13 sem agente OTel local).

## Fora deste documento

`observe`/`RecordingStream`, `--format html`, modo hook, `pool.scope=all`,
`jlink` sem JFR e qualquer feature nova. Se um dia entrarem, ganham o próprio
plano — aqui só o caminho para publicar o que já existe.
