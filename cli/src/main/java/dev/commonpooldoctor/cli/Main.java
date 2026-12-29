package dev.commonpooldoctor.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * CLI do commonpool-doctor (M1: somente report texto e version).
 * Sem subcomando = report. Exit codes (doc 07 2.4): 0 ok, 2 uso/arquivo,
 * 3 nao e JFR, 4 JFR sem eventos CpD*. Mensagens de erro: 1 linha, sem stack.
 */
public final class Main {
    static final String VERSION = "0.2.0-SNAPSHOT";

    private Main() {}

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
                case "version" -> { out.append("commonpool-doctor ").append(VERSION).append("\n"); return 0; }
                case "report" -> { return runReport(rest, out, err); }
                case "gate", "merge" -> { err.append("comando nao implementado no M1: " + command + "\n"); return 2; }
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
                    if (!"text".equals(v)) return fail(err, "--format nao suportado no M1 (JSON no M2)", 2);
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
