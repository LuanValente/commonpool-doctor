# Validação do release 0.2.0 — 2026-12-30

Ambiente: Windows 11, Maven wrapper 3.9.16 (Maven 3.9.16). JDKs: Temurin 17.0.21.1,
Temurin 21.0.13.1, Temurin 25.0.5, Oracle 26.0.2.1 (`~/.jdks/jdk-26.0.2.1+1`).

## 1. `mvn verify` com profile `release` nos 4 JDKs

Comando por JDK: `./mvnw clean verify -Prelease -Dgpg.skip=true` (a assinatura GPG
foi pulada: não há chave GPG nesta máquina; ver "Pendências").

| JDK | Resultado | Testes | Log |
|---|---|---|---|
| 17.0.21.1 Temurin | BUILD SUCCESS | 7 agent + 8 cli + 2 junit | `verify/jdk17.log` |
| 21.0.13.1 Temurin | BUILD SUCCESS | 7 + 8 + 2 | `verify/jdk21.log` |
| 25.0.5 Temurin | BUILD SUCCESS | 7 + 8 + 2 | `verify/jdk25.log` |
| 26.0.2.1 Oracle | BUILD SUCCESS | 7 + 8 + 2 | `verify/jdk26.log` |

Os jars de sources e javadoc foram gerados para bootstrap, agent, cli e junit;
o demo não gera sources/javadoc.

## 2. Bundle do Central (montado localmente, sem upload)

Comando: `./mvnw -Prelease -Dgpg.skip=true -DskipUpload=true -DskipTests deploy`.

- Bundle em `target/central-publishing/central-bundle.zip`: 85 arquivos.
- Contém os 4 módulos publicáveis + POM pai: jar, sources, javadoc, POM e
  checksums (md5/sha1/sha256/sha512) de cada arquivo.
- `commonpool-doctor-demo`: ausente (excluído por `excludeArtifacts`).
- Nenhum arquivo `*SNAPSHOT*` no bundle.
- Sem assinaturas `.asc` porque a assinatura foi pulada localmente.

## 3. Benchmark JMH (warmup real)

JMH 1.37, JDK 21 Temurin, 1 fork, 3 warmup × 1 s, 5 medição × 1 s
(`bench/jmh-{noagent,field,map}.json`, logs em `bench/*.log`).

| Benchmark (ns/op) | sem agente | FIELD | MAP |
|---|---|---|---|
| cpuStream | 4.086.206 | 3.795.989 | 3.429.173 |
| forkChild | 556 | 859 | 812 |
| forkRoot | 8.645 | 8.800 | 14.096 |
| doExecTrivial | 0,414 | 0,410 | 0,643 |

## 4. Smoke com os jars do build de release (equivalente local ao staging)

Jars copiados para diretório temporário e executados com JDK 21
(`smoke/`):

- `java -javaagent:commonpool-doctor-agent-0.2.0.jar=jfr.file=app.jfr -jar commonpool-doctor-demo-0.2.0.jar run` → exit 0.
- `java -jar commonpool-doctor-cli-0.2.0.jar report app.jfr` → exit 0, 13 eventos atribuídos (16 vistos, 3 não atribuídos), `mode=FIELD`, `version=0.2.0`.
- `gate --fail-over blockedEvents=0` → FAIL exit 1 (esperado: a demo bloqueia).
- Manifesto do agente: `Premain-Class`, `Agent-Class`, `Can-Retransform-Classes: true`, `Multi-Release: true`; entradas `META-INF/versions/24/.../shaded/net/bytebuddy` presentes.

## 5. Pendências (dependem de credenciais/contas do usuário)

- Assinar com GPG: `mvn -Prelease verify -Dgpg.keyname=<KEY_ID>` com a chave no
  keyring e a pública em keyserver.
- Verificar o namespace `dev.commonpooldoctor` no Sonatype Central Portal.
- Publicar (`mvn -Prelease deploy` com server id `central` no `settings.xml`) e
  repetir o smoke baixando os artefatos do staging.
