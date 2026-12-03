package limitium.art.camunda.backend.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import limitium.art.camunda.backend.service.VersionedFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * A folder standing in for a topic, one file per domain: for a laptop or a test with no broker.
 * Same contract as Kafka — a tombstone removes the domain, a record that cannot be read is reported
 * rather than thrown — so nothing above it can tell.
 */
public class FileTarget implements RuleTarget {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HISTORY = ".history.jsonl";

    private final String name;
    private final Path dir;

    public FileTarget(String name, Path dir) {
        this.name = name;
        this.dir = dir;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Map<String, Object> describe() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", name);
        d.put("type", "file");
        d.put("topic", dir.getFileName().toString());
        d.put("where", dir.toString());
        return d;
    }

    @Override
    public synchronized void publish(List<Envelope> envelopes, Collection<String> stop) throws IOException {
        Files.createDirectories(dir);
        for (Envelope envelope : envelopes) {
            VersionedFiles.writeAtomically(dir.resolve(envelope.name + ".json"), envelope.toJson().getBytes(StandardCharsets.UTF_8));
        }
        for (String domain : stop) {
            Files.deleteIfExists(dir.resolve(domain + ".json"));
        }
        // The folder keeps a log too, so it has a history like a topic does.
        StringBuilder log = new StringBuilder();
        String at = Instant.now().toString();
        for (Envelope envelope : envelopes) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("key", envelope.name);
            line.put("at", at);
            line.put("envelope", envelope.summary());
            log.append(JSON.writeValueAsString(line)).append('\n');
        }
        for (String domain : stop) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("key", domain);
            line.put("at", at);
            log.append(JSON.writeValueAsString(line)).append('\n');
        }
        Files.write(dir.resolve(HISTORY), log.toString().getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    @Override
    public synchronized List<Published> history() throws IOException {
        List<Published> history = new ArrayList<>();
        Path log = dir.resolve(HISTORY);
        if (!Files.exists(log)) {
            return history;
        }
        long offset = 0;
        for (String line : Files.readAllLines(log, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            Published p = new Published();
            p.offset = offset++;
            try {
                JsonNode node = JSON.readTree(line);
                p.key = node.path("key").asText(null);
                p.at = node.has("at") ? node.get("at").asText() : null;
                p.envelope = node.hasNonNull("envelope") ? Envelope.read(node.get("envelope")) : null;
            } catch (IOException e) {
                p.unreadable = Held.why(e);
            }
            history.add(p);
        }
        return history;
    }

    @Override
    public synchronized Held readBack() throws IOException {
        Held held = new Held();
        if (!Files.isDirectory(dir)) {
            return held;
        }
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                String fileName = file.getFileName().toString();
                if (fileName.endsWith(".json") && !fileName.startsWith(".")) {
                    // The file name is the key, as a record's key is: what it holds may not be readable.
                    held.put(fileName.substring(0, fileName.length() - ".json".length()), Files.readString(file, StandardCharsets.UTF_8));
                }
            }
        }
        return held;
    }

    /** A folder is always ready: it is created on the first publish. */
    @Override
    public List<String> check() {
        return Collections.emptyList();
    }
}
