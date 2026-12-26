package com.ourgiant.docscrubber;

import com.ourgiant.docscrubber.cli.Cli;

/**
 * Opens the window, or with arguments runs the command line ({@code doc-scrubber scan ...}). The
 * choice is made before anything loads Swing, AWT or logging, so the command line runs headless and
 * keeps standard output for its report.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        // POI logs through the Log4j API, which has no provider bundled and says so as an "ERROR" on
        // every run. Its own simple logger, at ERROR, drops that line and POI's warnings about file
        // quirks (duplicate shape ids and the like), which say nothing about the scan.
        System.setProperty("log4j2.loggerContextFactory", "org.apache.logging.log4j.simple.SimpleLoggerContextFactory");
        System.setProperty("org.apache.logging.log4j.simplelog.level", "ERROR");
        if (Cli.wants(args)) {
            System.setProperty("java.awt.headless", "true");
            // Read by logback.xml: progress only with --verbose, warnings otherwise, all on standard error.
            System.setProperty("docscrubber.console.level", Cli.verbose(args) ? "INFO" : "WARN");
            int code = new Cli(System.out, System.err).run(args);
            System.out.flush();
            System.exit(code);
        }
        GuiLauncher.launch();
    }
}
