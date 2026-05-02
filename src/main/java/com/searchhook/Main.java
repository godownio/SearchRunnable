package com.searchhook;

import javax.swing.SwingUtilities;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            SwingUtilities.invokeLater(new Runnable() {
                @Override
                public void run() {
                    new SearchHookFrame().setVisible(true);
                }
            });
            return;
        }

        Path root = Paths.get(args[0]).toAbsolutePath().normalize();
        if (!Files.exists(root)) {
            System.err.println("Path does not exist: " + root);
            System.exit(2);
        }

        SearchScanner scanner = new SearchScanner();
        SearchScanner.ScanSummary summary = scanner.scan(root);
        System.out.print(SearchScanner.formatSummary(summary));
    }
}
