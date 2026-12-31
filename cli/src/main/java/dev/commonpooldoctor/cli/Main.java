package dev.commonpooldoctor.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * CLI do commonpool-doctor (M2: report texto/JSON, gate, merge, version).
 * Sem subcomando = report. Exit codes (doc 07 2.4): 0 ok, 2 uso/arquivo,
 * 3 nao e JFR, 4 JFR sem eventos CpD*. Mensagens de erro: 1 linha, sem stack.
 */
public final class Main {
    // fallback so para execucao por classpath de classes (dev/testes);
    // no JAR empacotado vale Implementation-Version do manifesto.
    static final String FALLBACK_VERSION = "0.3.0-SNAPSHOT";

    private Main() {}

    /** Le a versao do manifesto do JAR; usa a constante so fora do JAR. */
    static String version() {
        try {
            String v = Main.class.getPackage().getImplementationVersion();
            if (v != null && !v.isBlank()) {
                return v;
            }
        } catch (Throwable ignored) {
            // usa fallback
        }
        return FALLBACK_VERSION;
    }

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) System.exit(code);
    }

    static int run(String[] args, Appendable out, Appendable err) {
        List<String> rest = new ArrayList<>(List.of(args));
        String command = "report";
        if (!rest.isEmpty() && !rest.get(0).startsWith("-")) command = rest.remove(0);
        try {
            switch (command) {
                case "version" -> { out.append("commonpool-doctor ").append(version()).append("\n"); return 0; }
                case "report" -> { return runReport(rest, out, err); }
                case "gate" -> { return runGate(rest, out, err); }
                case "merge" -> { return runMerge(rest, out, err); }
                default -> { err.append("uso invalido: comando desconhecido " + command + "\n"); return 2; }
            }
        } catch (IOException e) {
            return fail(err, String.valueOf(e.getMessage()), 2);
        } catch (IllegalArgumentException e) {
            return 2;
        }
    }

    private static int runReport(List<String> args, Appendable out, Appendable err) throws IOException {
        Report.Options opts = new Report.Options();
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            switch (arg) {
                case "--top" -> opts.top = intArg(args, ++i, arg, err);
                case "--no-stacks" -> opts.noStacks = true;
                case "--explain" -> opts.explain = true;
                case "--requests" -> opts.requests = true;
                case "--block-threshold" -> { opts.blockThresholdMs = longArg(args, ++i, arg, err); opts.blockThresholdSet = true; }
                case "--min-blocked-ms" -> opts.minBlockedMs = longArg(args, ++i, arg, err);
                case "--max-stack-frames" -> opts.maxStackFrames = intArg(args, ++i, arg, err);
                case "--pool-scope" -> {
                    String v = valueArg(args, ++i, arg, err);
                    if (!"common".equals(v) && !"all".equals(v)) return fail(err, "--pool-scope deve ser common ou all", 2);
                    opts.poolScope = v;
                }
                case "--endpoint" -> opts.endpointFilter = valueArg(args, ++i, arg, err);
                case "-o", "--output" -> opts.output = valueArg(args, ++i, arg, err);
                case "--format" -> {
                    String v = valueArg(args, ++i, arg, err);
                    if (!"text".equals(v) && !"json".equals(v)) return fail(err, "--format deve ser text ou json", 2);
                    opts.format = v;
                }
                default -> {
                    if (arg.startsWith("-")) return fail(err, "uso invalido: opcao desconhecida " + arg, 2);
                    files.add(Path.of(arg));
                }
            }
        }
        if (files.isEmpty()) return fail(err, "uso invalido: informe ao menos um arquivo .jfr", 2);
        for (Path f : files) if (!Files.isRegularFile(f)) return fail(err, "arquivo nao encontrado: " + f, 2);
        Report.Result result = Report.analyze(files, opts);
        if (result.exitCode == 4) return fail(err, "nenhum evento CpD* encontrado (agente nao estava ativo)", 4);
        if (result.exitCode == 3) return fail(err, "arquivo nao e um JFR valido (ou sem eventos JFR): " + files.get(0), 3);
        if (opts.output != null) Files.writeString(Path.of(opts.output), result.text, StandardCharsets.UTF_8);
        else out.append(result.text);
        return 0;
    }

    private static int runGate(List<String> args, Appendable out, Appendable err) throws IOException {
        Report.Options opts = new Report.Options();
        opts.format = "text";
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            switch (arg) {
                case "--fail-over" -> opts.failOverRules.add(valueArg(args, ++i, arg, err));
                case "--allow-starvation" -> opts.allowStarvation = true;
                case "--endpoint" -> opts.endpointFilter = valueArg(args, ++i, arg, err);
                case "--min-blocked-ms" -> opts.minBlockedMs = longArg(args, ++i, arg, err);
                case "--block-threshold" -> { opts.blockThresholdMs = longArg(args, ++i, arg, err); opts.blockThresholdSet = true; }
                case "--pool-scope" -> {
                    String v = valueArg(args, ++i, arg, err);
                    if (!"common".equals(v) && !"all".equals(v)) return fail(err, "--pool-scope deve ser common ou all", 2);
                    opts.poolScope = v;
                }
                case "--requests" -> opts.requests = true;
                case "-o", "--output" -> opts.output = valueArg(args, ++i, arg, err);
                case "--format" -> {
                    String v = valueArg(args, ++i, arg, err);
                    if (!"json".equals(v)) return fail(err, "gate aceita apenas --format json ou nenhum", 2);
                    opts.format = v;
                }
                default -> {
                    if (arg.startsWith("-")) return fail(err, "uso invalido: opcao desconhecida " + arg, 2);
                    files.add(Path.of(arg));
                }
            }
        }
        if (files.isEmpty()) return fail(err, "uso invalido: informe ao menos um arquivo .jfr", 2);
        for (Path f : files) if (!Files.isRegularFile(f)) return fail(err, "arquivo nao encontrado: " + f, 2);
        List<Report.GateRule> rules;
        try { rules = Report.parseGateRules(opts.failOverRules); }
        catch (IllegalArgumentException e) { return fail(err, e.getMessage(), 2); }
        // D-33: por padrao qualquer episodio de starvation confirmado derruba o gate.
        // --allow-starvation faz opt-out; uma regra explicita starvationConfirmed tambem substitui a padrao.
        if (!opts.allowStarvation) {
            boolean hasStarvationRule = false;
            for (Report.GateRule r : rules) {
                if ("starvationConfirmed".equals(r.metric)) {
                    hasStarvationRule = true;
                    break;
                }
            }
            if (!hasStarvationRule) {
                rules.add(new Report.GateRule("starvationConfirmed", 0L));
            }
        }
        Report.Result result = Report.analyze(files, opts);
        if (result.exitCode == 4) return fail(err, "nenhum evento CpD* encontrado (agente nao estava ativo)", 4);
        if (result.exitCode == 3) return fail(err, "arquivo nao e um JFR valido (ou sem eventos JFR): " + files.get(0), 3);
        // Em --format json o relatorio JSON e a saida (stdout/-o); linhas de gate vao para stderr
        // para nao corromper o JSON nem mudar o exit code da regra.
        boolean json = "json".equals(opts.format);
        Appendable gateOut = json ? err : out;
        String text;
        int code = 0;
        if (!rules.isEmpty()) {
            boolean failed = false;
            for (Report.GateRule rule : rules) {
                long value;
                try { value = Report.gateMetric(result.analysis, rule.metric); }
                catch (IllegalArgumentException e) { return fail(err, e.getMessage(), 2); }
                boolean fail = value > rule.limit;
                if (fail) failed = true;
                String line = Report.gateLine(result.analysis, rule, value, fail);
                if (json) {
                    gateOut.append(line);
                } else if (opts.output == null) {
                    out.append(line);
                } else {
                    textAppend(opts, line);
                }
            }
            if (Report.gateDegraded(result.analysis)) {
                failed = true;
                String line = "FAIL  " + Report.gateDegradedReason(result.analysis) + "\n";
                if (json) gateOut.append(line);
                else if (opts.output == null) out.append(line);
                else textAppend(opts, line);
            }
            String tail = failed ? "gate: FAIL\n" : "gate: PASS\n";
            if (json) gateOut.append(tail);
            else if (opts.output == null) out.append(tail);
            else textAppend(opts, tail);
            code = failed ? 1 : 0;
            text = json ? result.text : (opts.output != null ? takeText(opts) : "");
        } else {
            text = result.text;
            code = 0;
        }
        if (opts.output != null) Files.writeString(Path.of(opts.output), text, StandardCharsets.UTF_8);
        else if (rules.isEmpty() || json) out.append(text);
        return code;
    }

    private static void textAppend(Report.Options opts, String line) { opts.outputText.append(line); }
    private static String takeText(Report.Options opts) { return opts.outputText.toString(); }

    private static int runMerge(List<String> args, Appendable out, Appendable err) throws IOException {
        List<Path> files = new ArrayList<>();
        String output = null;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if ("-o".equals(arg) || "--output".equals(arg)) {
                output = valueArg(args, ++i, arg, err);
            } else if (arg.startsWith("-")) {
                return fail(err, "uso invalido: opcao desconhecida " + arg, 2);
            } else {
                files.add(Path.of(arg));
            }
        }
        if (files.size() < 2) return fail(err, "uso invalido: merge exige ao menos dois arquivos .jfr", 2);
        if (output == null) return fail(err, "uso invalido: merge exige -o <saida.jfr>", 2);
        for (Path f : files) if (!Files.isRegularFile(f)) return fail(err, "arquivo nao encontrado: " + f, 2);
        Path outPath = Path.of(output);
        try (java.io.OutputStream os = Files.newOutputStream(outPath)) {
            for (Path f : files) os.write(Files.readAllBytes(f));
        } catch (IOException e) {
            return fail(err, "merge: erro de E/S ao escrever " + output + ": " + e.getMessage(), 2);
        }
        // Validação: relê a concatenação por inteiro. Dumps de JVMs distintas podem
        // colidir IDs internos de tipos e quebrar a leitura no meio (Unknown string
        // encoding); nesse caso falha explicitamente em vez de deixar arquivo ilegível.
        try (jdk.jfr.consumer.RecordingFile rf = new jdk.jfr.consumer.RecordingFile(outPath)) {
            while (rf.hasMoreEvents()) {
                rf.readEvent();
            }
        } catch (Throwable e) {
            try { Files.deleteIfExists(outPath); } catch (Throwable ignored) {}
            return fail(err, "merge: concatenacao ilegivel (" + e.getMessage() + "); dumps de JVMs distintas podem colidir IDs de tipos - limite conhecido, ver reports/m2", 3);
        }
        return 0;
    }

    private static int intArg(List<String> args, int i, String name, Appendable err) throws IOException {
        try { return Integer.parseInt(valueArg(args, i, name, err)); }
        catch (NumberFormatException e) { fail(err, "uso invalido: " + name + " exige um inteiro", 2); throw new IllegalArgumentException("invalid"); }
    }
    private static long longArg(List<String> args, int i, String name, Appendable err) throws IOException {
        try { return Long.parseLong(valueArg(args, i, name, err)); }
        catch (NumberFormatException e) { fail(err, "uso invalido: " + name + " exige um inteiro", 2); throw new IllegalArgumentException("invalid"); }
    }
    private static String valueArg(List<String> args, int i, String name, Appendable err) throws IOException {
        if (i >= args.size()) { fail(err, "uso invalido: " + name + " exige um valor", 2); throw new IllegalArgumentException("missing"); }
        return args.get(i);
    }
    private static int fail(Appendable err, String message, int code) {
        try { err.append(message).append("\n"); } catch (IOException ignored) {}
        return code;
    }
}
