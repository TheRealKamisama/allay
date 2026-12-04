package dev.allay.bridge;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Append-only log of every non-read call: who, what, with which params, and the outcome. */
public final class AuditLog implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger("allaymcp/audit");
    private static final int MAX_PARAMS = 512;
    private final BufferedWriter out;

    public AuditLog(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        this.out = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    public synchronized void record(String bridge, Principal who, String method, String params, String outcome) {
        String p = params.length() > MAX_PARAMS ? params.substring(0, MAX_PARAMS) + "…" : params;
        String line = Instant.now() + "\t" + bridge + "\t" + who.name() + "\t" + method + "\t" + p + "\t" + outcome;
        try {
            out.write(line.replace('\n', ' '));
            out.newLine();
            out.flush();
        } catch (IOException e) {
            LOG.warn("audit log write failed: {}", e.toString());
        }
    }

    @Override
    public synchronized void close() throws IOException {
        out.close();
    }
}
