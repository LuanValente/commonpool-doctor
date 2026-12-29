# Prompt inicial — implementação do commonpool-doctor (comece pelo M0)

Você é um engenheiro Java sênior especializado em agentes de instrumentação de JVM (java.lang.instrument, Byte Buddy, JFR, classloading/JPMS). Vamos construir a biblioteca **commonpool-doctor** a partir da especificação que já está no repositório.

## Contexto e onde ler

- Diretório do projeto: `C:\Luan\Lib(commonpool-doctor)` (na raiz há só `docs/`, ainda sem código e sem git).
- A especificação está em `docs/`: 13 arquivos Markdown. **Leia antes de escrever qualquer código**, nesta ordem:
  1. `docs/README.md` — visão geral, índice e as 8 regras de ouro;
  2. `docs/02-nao-pode-ser.md` — limites, anti-padrões e restrições invioláveis;
  3. `docs/03-arquitetura.md` — módulos, classloaders, bridge de bootstrap, modos FIELD/MAP, ADRs e tabela de configuração;
  4. `docs/04-instrumentacao.md` — alvos, transformer, ordem do premain, campo `$cpd$ctx`, advices, guarda de reentrância;
  5. `docs/05-contexto-e-concorrencia.md` — `TraceSnapshot`, `EMPTY` vs `null`, herança, `enter`/`exit`;
  6. `docs/08-edge-cases.md` — pontos A–J (campo×mapa, reentrância no `doExec`, bootstrap, classloading, JPMS, `invoke()`, `reinitialize()`, MDC/OTel no hot path, virtual threads);
  7. `docs/09-testes-e-validacao.md` — matriz de testes e harness;
  8. `docs/10-roadmap.md` — **M0 é o seu escopo agora**; M1 em diante é referência, não faça;
  9. `docs/11-riscos-e-alternativas.md` — decisões em aberto D-1..D-10.
- Os outros (`01-produto`, `06-deteccao-de-bloqueio`, `07-eventos-e-relatorio`, `12-adocao-e-uso-real`) são contexto: consulte quando precisar, não implemente nada deles no M0.

## O que fazer agora: M0 — spike de viabilidade

**Pergunta única que o M0 tem de responder:** *dá para injetar um campo em `java.util.concurrent.ForkJoinTask` via `premain` (load time) em JDK 17/21/25/26 e rodar advice inline em `fork()`/`doExec()` sem quebrar nada?*

Entregue, nesta ordem:

1. **Build multi-módulo Maven** (use `mvnw` wrapper ou Maven instalado; se não houver Maven no PATH, me avise antes): módulos `bootstrap`, `agent`, `cli`, `demo`; `--release 17`; versões fixadas no `pom.xml`; Byte Buddy **shaded e relocado** dentro do jar do agente (nunca exposto); `bootstrap.jar` empacotado como recurso `META-INF/cpd/bootstrap.jar` dentro do agente. `cli` pode ser só o esqueleto (sem lógica de relatório).
2. **Bootstrap** (`Bridge` e `TraceSnapshot`): apenas tipos JDK (`Object`, `String`, `ThreadLocal`, `Supplier`, `Function`); sem referência a nenhuma classe do app. `Bridge`: `CURRENT` (ThreadLocal), `GUARD` (guarda de reentrância), `EMPTY` (capturado sem request) separado de `null` (não capturado), `currentForFork()`, `enter()`/`exit()` salvando e restaurando `prev`, e `init(...)` por `MethodHandles`. `TraceSnapshot` imutável e sem referência a `Thread`/`Task`/`ClassLoader`.
3. **Agente**: `premain` seguindo **exatamente** a ordem do doc 04 §3 — carregar `Config` a partir de `agentArgs` + system properties; extrair o bootstrap jar e chamar `inst.appendToBootstrapClassLoaderSearch(...)` **antes de qualquer coisa que possa carregar `ForkJoinTask`**; detectar `loadedBefore` com `inst.getAllLoadedClasses()` (sem `Class.forName` que inicialize); `inst.addTransformer(new CpdTransformer(cfg), true)`; forçar o carregamento de `ForkJoinTask` com `Class.forName("java.util.concurrent.ForkJoinTask", false, null)` sob o transformer; `Bridge.init(...)`; uma linha de banner com modo, versão e JDK. Qualquer falha no premain é capturada (`catch (Throwable)`) e o app segue rodando sem instrumentação.
4. **`CpdTransformer`**: decide FIELD vs MAP por `classBeingRedefined == null` (sem corrida); transforma **somente** `java/util/concurrent/ForkJoinTask`. Modo FIELD: campo `$cpd$ctx` (`private transient synthetic`, nada de novo método) + advice **inline** em:
   - `fork()` — `OnMethodEnter`: se a tarefa ainda não tem contexto, herda a referência do snapshot corrente (`CURRENT`) ou captura na borda; grava no campo. **Nunca** capturar de novo em filho.
   - `doExec()` — `OnMethodEnter`/`OnMethodExit(onThrowable = Throwable.class)`: instala o `CURRENT` do worker a partir do campo, salva `prev` e restaura no exit (reentrância/join-help).
   - **Não** instrumente `invoke()`, `exec()`, `reinitialize()`, nem `ForkJoinPool`/`Stream` no M0.
   - Todo advice protegido com `suppress = Throwable.class` e todo método do `Bridge` com `try/catch (Throwable)`: **nenhuma exceção do agente pode vazar para o app**.
   - Reentrância de classloading: `GUARD` por thread em volta de tudo que o hook chama; resolução de provedores fora do hook.
   - Modo MAP no M0 é só um **stub que não quebra** (pode ser um mapa mínimo ou no-op), usado quando `loadedBefore == true` / `agentmain`; o banner tem de dizer `mode=MAP`.
5. **Demo** (`demo/`): `FixtureMain` simples (pode ser `com.sun.net.httpserver.HttpServer` ou só `main`) com um endpoint `/sleep`: `parallelStream()` de 8 itens, cada um com `Thread.sleep(200)`, MDC preenchido na thread do request com `requestId`/`traceId` (ou `spanId`/`endpoint`). O buffer de eventos do M0 (sem JFR) deve imprimir “worker X tarefa Y viu snapshot Z” para **todos** os itens, e a demo deve provar que o MDC da thread do request continua intacto depois do `join()`.
6. **Teste do schema do bytecode**: um teste/script que roda `javap -p` na classe transformada e falha se houver algo diferente de **1 campo novo e 0 métodos novos** (comparado ao original). Guarde a saída no relatório.
7. **Execução nos JDKs**: rode a demo e o `javap` em JDK 17, 21, 25 e 26. Antes, verifique o que está instalado neste Windows (`java -version`, `mvn -version`, diretórios de JDK); se faltar algum, **liste o que falta e me pergunte** — não instale nada por conta própria. Rode também com `-Xlog:exceptions=info` e confirme que nenhuma exceção se originou do agente.

## Critério de aceite do M0 (é isto que eu vou conferir)

- `javap -p` da `ForkJoinTask` transformada: exatamente 1 campo `$cpd$ctx`, 0 métodos novos.
- Demo emite “worker X tarefa Y viu snapshot Z” para todos os 8 itens do `/sleep`; MDC do request intacto após o `join()`.
- `-Xlog:exceptions=info` limpo (nenhuma exceção do agente).
- `mode=FIELD` no `premain` em 17/21/25/26; attach em runtime (`agentmain`) cai em `mode=MAP` sem quebrar.
- Se o JDK não permitir FIELD em algum deles, o fallback para MAP funciona e você me mostra a evidência (banner + relatório curto do que aconteceu).

## Restrições invioláveis (releia o doc 02 e as 8 regras de ouro)

- Nada de exceção, `System.exit`, retorno alterado ou ordem de execução alterada dentro do app.
- Nenhuma classe do app em classes de bootstrap; o bridge só usa tipos JDK.
- Não instrumentar nada além de `ForkJoinTask`; não chamar `retransformClasses` de classes de terceiros.
- Zero rede; nada de telemetria; nada de dependência em OTel/SLF4J/Micrometer em compile-time.
- Não mexa em `docs/` para “ajustar a especificação” ao que você fez. Se encontrar contradição ou algo inviável, **pare, registre a evidência e me pergunte**.
- **Fora do escopo do M0 (não faça):** JFR, CLI `report`/`gate`, OTel, sampler de starvation, mapa completo, modo hook, extensão JUnit, `observe`.
- Decisões ainda em aberto (doc 11 §3): licença (recomendação: Apache-2.0), `groupId`/`pacote` e disponibilidade do nome `commonpool-doctor`. Use um `groupId` provisório isolado no `pom.xml` da raiz (fácil de trocar) e me lembre dessas pendências no fim.
- Inicialize um repositório git na raiz com `.gitignore` para `target/` (e `.idea/`, `*.iml`, `.classpath` etc.) e faça commits pequenos por etapa; mensagens em inglês, convencionais (`build:`, `feat:`, `test:`).

## Forma de trabalhar e de reportar

- Identificadores de código em inglês; comentários e documentação de código em português. Responda sempre em português.
- Antes de começar, leia os docs e me mande um plano curto (módulos, classes, ordem) — se algo estiver bloqueante, pergunte antes de codar.
- Valide cada etapa com o comando mais barato que prove o resultado (build, teste, `javap`, demo, `-Xlog:exceptions`).
- Ao final, entregue um relatório no chat: o que funciona, em quais JDKs rodou (com versões), a saída do `javap`, a saída da demo, o resultado do `-Xlog:exceptions=info`, e o que não foi possível validar; liste também as decisões pendentes (licença, `groupId`, nome) e o que você precisa de mim para seguir para o M1.

Comece lendo `docs/README.md`, `docs/02-nao-pode-ser.md`, `docs/03-arquitetura.md`, `docs/04-instrumentacao.md` e `docs/10-roadmap.md` (seção M0) e responda com o plano do M0 antes de criar arquivos.
