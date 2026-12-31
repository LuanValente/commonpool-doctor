# Como contribuir

## Gitflow

### Branches permanentes

- `main`: releases publicadas. Só recebe merge de `release/*` e `hotfix/*`. Cada release recebe uma tag `vX.Y.Z`.
- `develop`: integração do próximo release. Recebe features e back-merges de release/hotfix.

### Branches temporárias

- `feature/<nome>`: sai de `develop` e volta para `develop` via Pull Request.
- `release/<versao>`: sai de `develop`; congela a versão e recebe só correções. Ao fechar, faz merge `--no-ff` em `main`, recebe a tag `v<versao>`, faz back-merge em `develop` e o `develop` passa para o próximo `-SNAPSHOT`.
- `hotfix/<versao>`: sai de `main`; faz merge em `main`, recebe a tag `v<versao>` e faz back-merge em `develop`.

### Fluxo de feature

```bash
git switch develop
git pull --ff-only
git switch -c feature/minha-feature
# commits...
git push -u origin feature/minha-feature
# abrir Pull Request para develop
```

### Fluxo de release

```bash
git switch develop
git switch -c release/0.2.0
# ajustar a versão para 0.2.0 e validar
git commit -am "chore(release): prepare 0.2.0"
git switch main
git merge --no-ff release/0.2.0
git tag -a v0.2.0 -m "Release 0.2.0"
git switch develop
git merge --no-ff main
# bump para 0.3.0-SNAPSHOT
git push origin main develop v0.2.0
git push origin --delete release/0.2.0
```

### Fluxo de hotfix

```bash
git switch main
git switch -c hotfix/0.2.1
# corrigir, ajustar a versão para 0.2.1 e validar
git commit -am "fix: ..."
git switch main
git merge --no-ff hotfix/0.2.1
git tag -a v0.2.1 -m "Release 0.2.1"
git switch develop
git merge --no-ff main
git push origin main develop v0.2.1
git push origin --delete hotfix/0.2.1
```

## Commits

Use Conventional Commits em inglês: `feat:`, `fix:`, `docs:`, `test:`, `build:`, `ci:`, `chore:`, `refactor:`. Um assunto por commit, mensagem no imperativo. Referencie docs ou issues quando aplicável.

## Pull Requests

- Base `develop` (ou `main` para `hotfix/*`).
- `main` e `develop` são protegidas: sem force-push, sem deleção e com o check `M0 (JDK 21)` obrigatório em Pull Requests.
- O workflow `CI` precisa passar. Para mudanças no agente ou na demo, rode também `bash scripts/run-m0.sh "$JAVA_HOME" local`.
- Não commite credenciais, logs locais, `target/` nem relatórios fora de `reports/m0/`.
- Respeite as regras do doc 02: nenhum hook pode lançar exceção para a aplicação, alterar retorno ou vazar contexto entre requests.

## Versionamento

SemVer enquanto `0.y.z` (API instável). O M0 corresponde à linha 0.1.x, o M1 à 0.1.1 e o M2 à 0.2.0. A 0.2.1 é o hotfix do shutdown do JFR (D-28) e a 0.3.0 consolida o `develop` com o sinal de starvation mais confiável (D-33 a D-38). O `groupId` `io.github.luanvalente` reflete o namespace verificado no Sonatype (decisão D-14).

## Publicação no Maven Central (release)

O build de publicação fica no profile `release` do `pom.xml` pai
(`maven-source-plugin`, `maven-javadoc-plugin`, `maven-gpg-plugin` e
`central-publishing-maven-plugin`). Ele não roda no `verify` do dia a dia.

Configuração única da máquina/CI (fora do repositório):

- Conta no Sonatype Central Portal e namespace `io.github.luanvalente` verificado
  pelo fluxo do portal (registro DNS do domínio `commonpooldoctor.dev` ou
  arquivo de verificação no repositório GitHub, conforme o portal oferecer).
- Chave GPG com a pública publicada em keyserver. A chave **não** fica no POM:
  passe `-Dgpg.keyname=<KEY_ID>` (e `-Dgpg.passphrase=...` ou server id
  `gpg.passphrase` no `settings.xml`, nunca no repositório).
- `settings.xml` com o server id `central` (usuário = token do portal).

Fluxo de release:

```bash
git switch develop
git switch -c release/0.2.0
# congelar versão (0.2.0) nos 6 pom.xml; atualizar README e CHANGELOG
./mvnw -Prelease verify
./mvnw -Prelease deploy          # envia o bundle; com autoPublish=false, publicar no portal
git commit -am "chore(release): prepare 0.2.0"
git switch main
git merge --no-ff release/0.2.0
git tag -a v0.2.0 -m "Release 0.2.0"
git switch develop
git merge --no-ff main
# bump para 0.3.0-SNAPSHOT
git push origin main develop v0.2.0
git push origin --delete release/0.2.0
```

Para montar e inspecionar o bundle sem enviar nada (sem credenciais):

```bash
./mvnw -Prelease -Dgpg.skip=true deploy -DskipUpload=true
unzip -l target/central-bundle.zip
```

O `commonpool-doctor-demo` é excluído do bundle via `excludeArtifacts` e não
gera sources/javadoc jars. O smoke pós-publicação deve baixar os jars do
staging do Central e rodar a demo com `-javaagent` + `report`.
