package com.ourgiant.docscrubber.cli;

import com.ourgiant.docscrubber.DocumentScanner;
import com.ourgiant.docscrubber.DocumentScanner.ScanResult;
import com.ourgiant.docscrubber.FolderContents;
import com.ourgiant.docscrubber.engine.Finding;
import com.ourgiant.docscrubber.engine.RulesEngine;
import com.ourgiant.docscrubber.parser.ParserRegistry;
import com.ourgiant.docscrubber.report.BatchReportWriter;
import com.ourgiant.docscrubber.report.BatchReportWriter.Entry;
import com.ourgiant.docscrubber.rules.RuleSet;
import com.ourgiant.docscrubber.rules.RulesLoader;
import com.ourgiant.docscrubber.rules.RulesValidator;
import com.ourgiant.docscrubber.rules.ValidationResult;
import com.ourgiant.docscrubber.rules.detector.DetectorRegistry;
import com.ourgiant.docscrubber.score.Scorer;
import com.ourgiant.docscrubber.score.Verdict;
import com.ourgiant.docscrubber.util.AppVersion;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * {@code doc-scrubber scan ...}: scans documents without a window, for CI jobs and AI ingestion
 * pipelines. Never touches Swing or AWT, so it runs on a headless server.
 *
 * <p>Exit codes: 0 every document passed; 1 at least one failed the gate (verdict at or above
 * {@code --fail-on}, or no readable text with {@code --fail-on-unreadable}); 2 bad arguments or an
 * invalid rules file; 3 nothing failed the gate but at least one document could not be scanned. A
 * document that was never read is not treated as a pass.</p>
 */
public final class Cli {

    public static final int OK = 0;
    public static final int FAILED_GATE = 1;
    public static final int USAGE = 2;
    public static final int SCAN_ERROR = 3;

    static final String USAGE_TEXT = """
        Usage: doc-scrubber scan [options] <file or folder>...

        Scans documents for hidden prompt-injection instructions without opening a window.

        Options:
          --fail-on LEVEL       Fail when a document is at or above LEVEL: low, suspicious (default),
                                compromised, or never
          --fail-on-unreadable  Also fail when a document has no readable text (a scan or image), since
                                its content was not checked
          --json                Print one JSON report for all documents instead of text
          --output FILE         Write the report to FILE instead of standard output
          --rules FILE          Use this rules.json instead of the bundled rules
          -r, --recursive       Include files in subfolders of a folder (otherwise only its own files)
          -q, --quiet           Text output: one line per document, no findings
          -v, --verbose         Log progress to standard error
          -h, --help            Show this help
          --version             Show the version

        Exit codes:
          0  every document passed
          1  at least one document failed (see --fail-on and --fail-on-unreadable)
          2  bad arguments or an invalid rules file
          3  nothing failed, but at least one document could not be scanned
        """;

    /** Parsed command line. */
    record Options(List<Path> paths, Verdict failOn, boolean failOnUnreadable, boolean json, Path output, Path rules,
                   boolean recursive, boolean quiet) {
    }

    private final PrintStream out;
    private final PrintStream err;

    public Cli(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    /** True if {@code args} ask for the command line rather than the window. */
    public static boolean wants(String[] args) {
        return args.length > 0;
    }

    /** Whether to log progress: Main configures logging from this before anything logs. */
    public static boolean verbose(String[] args) {
        return List.of(args).contains("-v") || List.of(args).contains("--verbose");
    }

    public int run(String[] args) {
        if (args.length == 1 && (args[0].equals("-h") || args[0].equals("--help") || args[0].equals("help"))) {
            out.print(USAGE_TEXT);
            return OK;
        }
        if (args.length == 1 && args[0].equals("--version")) {
            out.println("DocScrubber " + AppVersion.resolve());
            return OK;
        }
        if (!args[0].equals("scan")) {
            err.println("doc-scrubber: unknown command '" + args[0] + "'. Run without arguments to open the window.");
            err.print(USAGE_TEXT);
            return USAGE;
        }
        Options options;
        try {
            options = parse(args);
        } catch (IllegalArgumentException e) {
            err.println("doc-scrubber: " + e.getMessage());
            err.println("Run 'doc-scrubber --help' for usage.");
            return USAGE;
        }
        if (options == null) {
            out.print(USAGE_TEXT);
            return OK;
        }
        return scan(options);
    }

    /** Null for {@code scan --help}. */
    static Options parse(String[] args) {
        List<Path> paths = new ArrayList<>();
        Verdict failOn = Verdict.SUSPICIOUS;
        boolean failOnUnreadable = false;
        boolean json = false;
        boolean recursive = false;
        boolean quiet = false;
        Path output = null;
        Path rules = null;
        boolean endOfOptions = false;
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if (endOfOptions || !arg.startsWith("-") || arg.equals("-")) {
                paths.add(Path.of(arg));
                continue;
            }
            switch (arg) {
                case "--" -> endOfOptions = true;
                case "-h", "--help" -> {
                    return null;
                }
                case "--fail-on" -> failOn = failOnLevel(value(args, ++i, arg));
                case "--fail-on-unreadable" -> failOnUnreadable = true;
                case "--json" -> json = true;
                case "--output", "-o" -> output = Path.of(value(args, ++i, arg));
                case "--rules" -> rules = Path.of(value(args, ++i, arg));
                case "-r", "--recursive" -> recursive = true;
                case "-q", "--quiet" -> quiet = true;
                case "-v", "--verbose" -> {
                    // handled by Main before logging starts
                }
                default -> throw new IllegalArgumentException("unknown option '" + arg + "'");
            }
        }
        if (paths.isEmpty()) {
            throw new IllegalArgumentException("no files or folders to scan");
        }
        return new Options(paths, failOn, failOnUnreadable, json, output, rules, recursive, quiet);
    }

    private static String value(String[] args, int i, String option) {
        if (i >= args.length || args[i].startsWith("--")) {
            throw new IllegalArgumentException(option + " needs a value");
        }
        return args[i];
    }

    /** Null means never fail on the verdict. */
    private static Verdict failOnLevel(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "low", "low-risk" -> Verdict.LOW_RISK;
            case "suspicious" -> Verdict.SUSPICIOUS;
            case "compromised", "likely-compromised" -> Verdict.LIKELY_COMPROMISED;
            case "never", "none" -> null;
            default -> throw new IllegalArgumentException("--fail-on must be low, suspicious, compromised or never, not '" + value + "'");
        };
    }

    private int scan(Options options) {
        DetectorRegistry detectors = new DetectorRegistry();
        RuleSet ruleSet;
        String rulesSource;
        try {
            if (options.rules() == null) {
                ruleSet = new RulesLoader().loadDefault();
                rulesSource = "bundled default";
            } else {
                ruleSet = new RulesLoader().load(options.rules());
                rulesSource = options.rules().toString();
            }
        } catch (IOException e) {
            err.println("doc-scrubber: could not read rules: " + e.getMessage());
            return USAGE;
        }
        ValidationResult validation = new RulesValidator(detectors).validate(ruleSet);
        if (!validation.isValid()) {
            err.println("doc-scrubber: the rules in " + rulesSource + " are not valid:");
            validation.getErrors().forEach(e -> err.println("  " + e));
            return USAGE;
        }

        ParserRegistry parsers = new ParserRegistry();
        List<Entry> entries = new ArrayList<>();
        List<Path> files = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        for (Path path : options.paths()) {
            if (Files.isDirectory(path)) {
                FolderContents contents;
                try {
                    contents = FolderContents.read(path, parsers::isSupported);
                } catch (IOException e) {
                    entries.add(Entry.failed(path, "could not read folder: " + e.getMessage()));
                    continue;
                }
                if (contents.tooManyDirect() || (options.recursive() && contents.tooManyNested())) {
                    err.println("doc-scrubber: " + path + " has more than " + String.format("%,d", FolderContents.MAX_FILES)
                        + " supported files. Nothing was scanned; pass narrower paths.");
                    return USAGE;
                }
                List<Path> chosen = options.recursive() ? contents.all() : contents.direct();
                chosen.stream().filter(seen::add).forEach(f -> {
                    files.add(f);
                    entries.add(Entry.pending(f));
                });
                if (!options.recursive() && !contents.nested().isEmpty()) {
                    err.println("note: " + contents.nested().size() + " supported file(s) in subfolders of " + path
                        + " were not scanned; use --recursive to include them.");
                }
                if (options.recursive() && contents.unreadableFolders() > 0) {
                    entries.add(Entry.failed(path, contents.unreadableFolders() + " subfolder(s) could not be read, so their files were not scanned"));
                }
            } else if (!Files.exists(path)) {
                entries.add(Entry.failed(path, "no such file or folder"));
            } else if (!parsers.isSupported(path)) {
                entries.add(Entry.failed(path, "unsupported file type"));
            } else if (seen.add(path)) {
                files.add(path);
                entries.add(Entry.pending(path));
            }
        }
        // Scanned results replace their placeholders, so the report keeps the order the paths were given in.
        java.util.Iterator<Entry> scanned = scanAll(files, ruleSet, parsers, detectors).iterator();
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).result() == null && entries.get(i).error() == null) {
                entries.set(i, scanned.next());
            }
        }
        if (entries.isEmpty()) {
            err.println("note: no supported documents were found to scan.");
        }

        try {
            report(options, entries, rulesSource);
        } catch (IOException e) {
            err.println("doc-scrubber: could not write the report: " + e.getMessage());
            return USAGE;
        }
        return exitCode(options, entries);
    }

    /** Same pool size as the window: half the cores, at most 4. Results come back in the order given. */
    private List<Entry> scanAll(List<Path> files, RuleSet ruleSet, ParserRegistry parsers, DetectorRegistry detectors) {
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "docscrubber-cli-scan");
            t.setDaemon(true);
            return t;
        });
        try {
            DocumentScanner scanner = new DocumentScanner(parsers, new RulesEngine(detectors), new Scorer());
            List<Future<ScanResult>> futures = new ArrayList<>();
            for (Path file : files) {
                futures.add(pool.submit(() -> scanner.scan(file, ruleSet)));
            }
            List<Entry> entries = new ArrayList<>();
            for (int i = 0; i < files.size(); i++) {
                try {
                    entries.add(Entry.scanned(futures.get(i).get()));
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    entries.add(Entry.failed(files.get(i), describe(cause)));
                }
            }
            return entries;
        } finally {
            pool.shutdownNow();
        }
    }

    static String describe(Throwable cause) {
        String message = cause.getMessage() != null ? cause.getMessage() : cause.toString();
        return message.strip().split("\\R", 2)[0];
    }

    private void report(Options options, List<Entry> entries, String rulesSource) throws IOException {
        OutputStream target = options.output() == null ? out : Files.newOutputStream(options.output());
        try {
            if (options.json()) {
                new BatchReportWriter().write(target, entries, rulesSource);
            } else {
                PrintStream text = target == out ? out : new PrintStream(target, true, StandardCharsets.UTF_8);
                writeText(text, options, entries);
                text.flush();
            }
        } finally {
            if (target != out) {
                target.close();
            }
        }
    }

    private void writeText(PrintStream text, Options options, List<Entry> entries) {
        Map<Verdict, Integer> counts = new EnumMap<>(Verdict.class);
        int errors = 0;
        int unreadable = 0;
        for (Entry entry : entries) {
            if (entry.result() == null) {
                errors++;
                text.println("ERROR  " + entry.file() + ": " + entry.error());
                continue;
            }
            ScanResult result = entry.result();
            counts.merge(result.report().getVerdict(), 1, Integer::sum);
            if (!result.hasReadableText()) {
                unreadable++;
            }
            String mark = fails(options, result) ? "FAIL " : "ok   ";
            text.println(mark + "  " + result.summary() + "  " + entry.file());
            if (options.quiet()) {
                continue;
            }
            for (Finding finding : result.report().getFindings()) {
                text.println("         " + finding.getSeverity().json() + "  " + finding.getRuleId() + " " + finding.getRuleName()
                    + "  [" + finding.getLocation().describe() + "]");
                text.println("           " + finding.getEvidence());
            }
            for (String limitation : result.report().getLimitations()) {
                text.println("         note: " + limitation);
            }
        }
        StringBuilder summary = new StringBuilder("\n").append(entries.size()).append(" document(s): ");
        List<String> parts = new ArrayList<>();
        for (Verdict verdict : Verdict.values()) {
            parts.add(counts.getOrDefault(verdict, 0) + " " + verdict.display().toLowerCase(Locale.ROOT));
        }
        parts.add(errors + " could not be scanned");
        summary.append(String.join(", ", parts));
        if (unreadable > 0) {
            summary.append(". ").append(unreadable).append(" had no readable text, so their content was not checked");
        }
        summary.append('.');
        text.println(summary);
        text.println(options.failOn() == null ? "Failing on: nothing (--fail-on never)"
            : "Failing on: " + options.failOn().display() + " or worse" + (options.failOnUnreadable() ? ", or no readable text" : ""));
    }

    private static boolean fails(Options options, ScanResult result) {
        boolean onVerdict = options.failOn() != null && result.report().getVerdict().compareTo(options.failOn()) >= 0;
        return onVerdict || (options.failOnUnreadable() && !result.hasReadableText());
    }

    static int exitCode(Options options, List<Entry> entries) {
        boolean failed = entries.stream().anyMatch(e -> e.result() != null && fails(options, e.result()));
        if (failed) {
            return FAILED_GATE;
        }
        return entries.stream().anyMatch(e -> e.result() == null) ? SCAN_ERROR : OK;
    }
}
