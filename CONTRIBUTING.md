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

SemVer enquanto `0.y.z` (API instável). O M0 corresponde à linha 0.1.x (0.1.1 após o hotfix de CI). O `groupId` `dev.commonpooldoctor` ainda é provisório (decisão D-2).
