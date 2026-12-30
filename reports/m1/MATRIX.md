# M1 validation matrix (2026-12-29)

Base: branch m1, version 0.2.0-SNAPSHOT. Demo: demo.FixtureMain run (/sleep 8x200ms + /cpu 10k).

| JDK | Modo | demo-exit | report-exit | GET /sleep eventos | poolSize | excecoes agente |
|---|---|---|---|---|---|---|
| 17.0.21.1 Temurin | premain FIELD | 0 | 0 | 7 | 7 | 0 |
| 21.0.13.1 Temurin | premain FIELD | 0 | 0 | 7 | 7 | 0 |
| 25.0.5 Temurin | premain FIELD | 0 | 0 | 7 | 7 | 0 |
| 26.0.2.1 Oracle | premain FIELD | 0 | 0 | 7 | 7 | 0 |
| 21.0.13.1 Temurin | attach MAP | 0 | 0 | 6 atribuidos | 7 | 0 |

Notas:
- 7 eventos atribuidos de 8 sleeps: o 8o roda na thread main (caller), corretamente fora do pool.
- CLI exit codes validados: 2 arquivo ausente, 3 nao-JFR, 4 JFR sem CpD*.
- JMH curto (JDK 21, 1 fork, wi=1 i=2): forkChild 597->924 ns, forkRoot 9635->12599 ns, cpuStream 3335481->3139356 ns/op. Meta de 30 ns para fork de filho NAO atingida nesta rodada curta; desvio documentado no README.
- Testes: ConfigTest 7, TaskContextMapTest 5, MainTest 3 (version/missing/not-jfr).
