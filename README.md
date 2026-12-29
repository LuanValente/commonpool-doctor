# commonpool-doctor

[![CI](https://github.com/LuanValente/commonpool-doctor/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/LuanValente/commonpool-doctor/actions/workflows/ci.yml)

Agente Java para diagnosticar starvation do `ForkJoinPool.commonPool()` e atribuir cada bloqueio ao request de origem.

**Status:** M0 concluído — spike de viabilidade (versão 0.1.1, tag `v0.1.1`). O M1 ainda não foi iniciado; veja o [roadmap](docs/10-roadmap.md).

## O que o M0 valida

- Injeção de um único campo `private transient synthetic Object $cpd$ctx` em `java.util.concurrent.ForkJoinTask` via `premain` (modo `FIELD`).
- `TraceSnapshot` imutável criado na borda do request e propagado por `fork()`/`doExec()` para as tarefas filhas, inclusive com work-stealing.
- Advice inline sem métodos novos na classe transformada (conferido com `javap`).
- `Bridge` e `TraceSnapshot` carregados pelo Bootstrap ClassLoader, sem depender do classloader da aplicação.
- `agentmain`/attach em modo degradado `MAP` (stub no-op no M0), sem quebrar a aplicação.
- Validação em JDK 17, 21, 25 e 26 (Temurin; 21 também Microsoft).

Fora do escopo do M0: JFR, eventos, CLI `report`/gate, captura MDC/OTel completa e propagação em modo `MAP`.

## Build e validação

Requisitos: JDK 17 ou superior e o Maven Wrapper incluído (`./mvnw`; no Windows, `mvnw.cmd`).

```bash
./mvnw -DskipTests package
bash scripts/run-m0.sh "$JAVA_HOME" jdk21-local
bash scripts/run-attach.sh "$JAVA_HOME" jdk21-attach
bash scripts/verify-schema.sh "$JAVA_HOME/bin/javap" java.util.concurrent.ForkJoinTask reports/m0/jdk21-local/transformed/java/util/concurrent/ForkJoinTask.class
```

`run-m0.sh` sobe a demo `/sleep` com `parallelStream` de 8 itens, imprime os snapshots vistos por workers e por `main`, confere o MDC e gera `reports/m0/<label>/` com `javap`, resumo de exceções e logs. `run-attach.sh` testa o attach dinâmico em modo `MAP`.

Evidências da matriz completa: `reports/m0/`.

## Módulos

| Módulo | Papel |
|---|---|
| `bootstrap` | `Bridge`, `TraceSnapshot`, `Sentinel` — só tipos JDK, vão para o Bootstrap ClassLoader |
| `agent` | Premain/agentmain, transformer, advice inline; Byte Buddy shaded e relocado |
| `cli` | Esqueleto da CLI (M0); `report`/gate entram no M1/M2 |
| `demo` | Aplicação de fixture `/sleep` e `AttachTool` |

## Documentação

A especificação está em [`docs/README.md`](docs/README.md). O M0 segue os docs 02–05 e 09.

## Gitflow

O repositório usa Gitflow: `main` contém releases, `develop` integra o próximo release, e features/releases/hotfixes usam branches próprias. Veja [`CONTRIBUTING.md`](CONTRIBUTING.md).

## Licença

Apache License 2.0 — Copyright 2026 Valentedev. Veja [`LICENSE`](LICENSE) e [`NOTICE`](NOTICE).
