package example;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import limitium.art.camunda.evaluator.DmnEvaluator;
import limitium.art.camunda.evaluator.DmnEvaluator.DmnDecisionEvaluator;
import limitium.art.camunda.evaluator.Evaluation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The rules one application runs, kept up to date from its topic ({@code dmn-<application>-<tier>}).
 *
 * <p>The topic holds one record per rule file, keyed by the file's name; a record without a value
 * means the file was stopped. A deploy writes every file at one commit in one Kafka transaction, and
 * this reads committed records only, so it never sees half a deploy, nor one that was aborted. It
 * still switches only to a whole deploy: every file the code needs, all at one commit, from this
 * tier, every decision parsed — anything else on the topic was not written by a deploy. Until then
 * the rules it runs stay as they are, and {@link #status()} says why.
 *
 * <p>Rules are evaluated by camunda-eval's evaluator library, which camunda-eval tests them with: the
 * same engine and version, FEEL only (a file naming any other expression language is refused, so a
 * rule can never run code), and safe to share between threads.
 */
public final class RuleFeed implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RuleFeed.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false); // envelopes may gain fields

    /** One rule file as deployed: the record's value. */
    public static final class Envelope {
        public String name;        // the file, as in the record's key: "fee"
        public String dmnXml;      // the DMN file itself
        public String commit;      // the git commit it is from
        public String release;     // the release tag ("v1.0.0"), or null for a draft
        public String line;        // the release branch ("release/1.0"), or the branch a draft targets
        public String workspace;   // for a draft: the work space it came from
        public String publishedAt; // when it was deployed (ISO-8601, UTC)
        public String publishedBy; // who deployed it
        public String env;         // the tier whose camunda-eval instance deployed it
    }

    /** One deploy, parsed. Immutable and shared by every thread; take one per request. */
    public static final class RuleSet {
        public final String commit;
        public final String release;
        public final String publishedAt;
        private final Map<String, Map<String, DmnDecisionEvaluator>> decisions; // file -> decision id -> decision

        RuleSet(DmnEvaluator evaluator, Map<String, Envelope> files) {
            Envelope first = files.values().iterator().next();
            this.commit = first.commit;
            this.release = first.release;
            this.publishedAt = first.publishedAt;
            Map<String, Map<String, DmnDecisionEvaluator>> parsed = new TreeMap<>();
            for (Map.Entry<String, Envelope> file : files.entrySet()) {
                // Refuses a file that is not FEEL throughout, before anything of it is parsed
                parsed.put(file.getKey(), Collections.unmodifiableMap(evaluator.loadDecisionsFromString(file.getValue().dmnXml)));
            }
            this.decisions = Collections.unmodifiableMap(parsed);
        }

        public Set<String> files() {
            return decisions.keySet();
        }

        /**
         * Evaluates one decision of one file; the decisions it requires run too. No rule matching is an
         * answer, not an error: {@link Evaluation#matched()} is false and the result list is empty.
         */
        public Evaluation evaluate(String file, String decision, Map<String, ?> variables) {
            Map<String, DmnDecisionEvaluator> inFile = decisions.get(file);
            DmnDecisionEvaluator d = inFile == null ? null : inFile.get(decision);
            if (d == null) {
                throw new IllegalArgumentException(file + " has no decision " + decision + " at " + commit);
            }
            return d.evaluate(variables);
        }

        @Override
        public String toString() {
            return (release != null ? release : "a draft") + " at " + commit.substring(0, 7)
                    + " (" + String.join(", ", files()) + "), deployed " + publishedAt;
        }
    }

    private final String topic;
    private final String tier;
    private final Set<String> needs;
    private final KafkaConsumer<String, String> consumer;
    private final DmnEvaluator evaluator = new DmnEvaluator();
    private final Map<String, Envelope> onTopic = new TreeMap<>(); // what the topic holds now, by file
    private final Set<String> unreadable = new TreeSet<>();
    private final AtomicReference<RuleSet> running = new AtomicReference<>();
    private final Thread thread;
    private volatile String status = "starting";
    private volatile boolean stop;

    /**
     * @param kafka the tier's brokers (bootstrap.servers) and any security settings; a group.id is ignored
     * @param topic this application's topic on this tier, e.g. dmn-emea-street-prod
     * @param tier  the tier this runs in (dev, stg, prod); rules another tier's instance deployed are refused
     * @param needs the rule files this code evaluates; nothing runs until every one of them is deployed
     */
    public RuleFeed(Properties kafka, String topic, String tier, Set<String> needs) {
        Properties p = new Properties();
        p.putAll(kafka);
        p.remove(ConsumerConfig.GROUP_ID_CONFIG);                 // every replica reads the whole topic
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false"); // and never stores how far it got
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed"); // a deploy is a transaction
        this.consumer = new KafkaConsumer<>(p, new StringDeserializer(), new StringDeserializer());
        this.topic = topic;
        this.tier = tier;
        this.needs = new TreeSet<>(needs);
        this.thread = new Thread(this::read, "rule-feed " + topic);
        this.thread.setDaemon(true);
    }

    public RuleFeed start() {
        thread.start();
        return this;
    }

    /** True once a whole deploy is loaded. Until then the application should take no traffic. */
    public boolean ready() {
        return running.get() != null;
    }

    /** The rules running now. Take it once per request and evaluate everything against it. */
    public RuleSet rules() {
        RuleSet rules = running.get();
        if (rules == null) {
            throw new IllegalStateException("no rules loaded yet: " + status);
        }
        return rules;
    }

    /** What runs and, while the topic holds something this will not switch to, why. */
    public String status() {
        return status;
    }

    private void read() {
        try {
            List<TopicPartition> partitions = partitions();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions); // the topic is the whole state: read it all, every start
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            boolean caughtUp = false;
            boolean changed = true;
            while (!stop) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofSeconds(1));
                for (ConsumerRecord<String, String> record : records) {
                    fold(record);
                    changed = true;
                }
                // Nothing is applied before the topic is read to where it ended at the start: an older
                // deploy further back would run for a moment.
                if (!caughtUp) {
                    caughtUp = reached(end);
                }
                if (caughtUp && changed) {
                    settle();
                    changed = false;
                }
            }
        } catch (WakeupException e) {
            // closing
        } catch (Exception e) {
            status = "stopped reading " + topic + ": " + e;
            log.error(status, e);
        } finally {
            consumer.close();
        }
    }

    private List<TopicPartition> partitions() throws InterruptedException {
        while (true) {
            List<PartitionInfo> infos = consumer.partitionsFor(topic);
            if (infos != null && !infos.isEmpty()) {
                List<TopicPartition> partitions = new ArrayList<>();
                for (PartitionInfo info : infos) {
                    partitions.add(new TopicPartition(topic, info.partition()));
                }
                return partitions;
            }
            status = "topic " + topic + " does not exist";
            log.warn(status);
            Thread.sleep(5000);
        }
    }

    private boolean reached(Map<TopicPartition, Long> end) {
        for (Map.Entry<TopicPartition, Long> e : end.entrySet()) {
            if (consumer.position(e.getKey()) < e.getValue()) {
                return false;
            }
        }
        return true;
    }

    private void fold(ConsumerRecord<String, String> record) {
        String file = record.key();
        if (file == null) {
            return;
        }
        unreadable.remove(file);
        if (record.value() == null) {
            onTopic.remove(file); // stopped: the application no longer runs this file
            return;
        }
        try {
            onTopic.put(file, JSON.readValue(record.value(), Envelope.class));
        } catch (IOException e) {
            onTopic.remove(file);
            unreadable.add(file);
            log.error("{} at offset {} of {} is not an envelope: {}", file, record.offset(), topic, e.getMessage());
        }
    }

    /** Switches to what the topic holds if it is a whole deploy; otherwise keeps what runs and says why. */
    private void settle() {
        RuleSet now = running.get();
        String refused = refusal();
        if (refused != null) {
            status = (now == null ? "nothing runs: " : "still running " + now + ": ") + refused;
            log.warn(status);
            return;
        }
        // A redeploy, or another tag on the same commit, gives the same rules; they are parsed again
        // anyway (deploys are rare) so that what is reported running is what the topic says.
        String commit = onTopic.values().iterator().next().commit;
        try {
            RuleSet next = new RuleSet(evaluator, new TreeMap<>(onTopic));
            running.set(next);
            status = "running " + next;
            log.info(status);
        } catch (RuntimeException e) {
            status = (now == null ? "nothing runs: " : "still running " + now + ": ")
                    + "the deploy at " + commit.substring(0, 7) + " does not parse: " + e.getMessage();
            log.error(status);
        }
    }

    /** Why what the topic holds is not a whole deploy from this tier, or null when it is one. */
    private String refusal() {
        if (!unreadable.isEmpty()) {
            return "unreadable records for " + unreadable;
        }
        if (onTopic.isEmpty()) {
            return "nothing is deployed to " + topic;
        }
        Set<String> missing = new TreeSet<>(needs);
        missing.removeAll(onTopic.keySet());
        if (!missing.isEmpty()) {
            return "nothing deployed for " + missing;
        }
        Set<String> commits = new TreeSet<>();
        Set<String> tiers = new TreeSet<>();
        for (Envelope e : onTopic.values()) {
            commits.add(String.valueOf(e.commit));
            tiers.add(String.valueOf(e.env));
        }
        if (!tiers.equals(Collections.singleton(tier))) {
            return "deployed by the " + String.join(" and ", tiers) + (tiers.size() == 1 ? " instance" : " instances")
                    + ", and this is " + tier;
        }
        if (commits.size() > 1) {
            return "the files are at " + commits.size() + " commits, which no deploy writes (redeploy to put it right)";
        }
        return null;
    }

    @Override
    public void close() throws InterruptedException {
        stop = true;
        consumer.wakeup();
        thread.join(10_000);
    }
}
