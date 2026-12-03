package limitium.art.camunda.backend.deploy;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.OutOfOrderSequenceException;
import org.apache.kafka.common.errors.ProducerFencedException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One Kafka topic, keyed by domain, compacted, one partition so the rules have a single order.
 *
 * <p>A deploy is one transaction: clients reading committed records (as they must, and as this class
 * reads) see all of its records or none, never some files at the new commit and others at the old.
 * Its transactional id is the topic's, so a deploy still open from a crashed instance is fenced off
 * by the next one rather than left hanging.
 *
 * <p>Clients are made per call and closed after it: deploys are rare, and nothing then holds a
 * connection (or a credential) longer than the action that needed it. Every call, closing included,
 * is bounded by the application's timeout, so a dead broker costs seconds, not minutes. Nothing here
 * creates a topic: a missing one is reported, and a deploy to it refused, rather than auto-created
 * with the broker's defaults (not compacted, so old rules would expire).
 */
public class KafkaTarget implements RuleTarget {

    private final String name;
    private final String bootstrapServers;
    private final String topic;
    private final Map<String, String> clientProperties;
    private final Duration timeout;
    /** Closing waits at most this long for in-flight requests: the work is done or failed by then. */
    private final Duration closeTimeout;

    public KafkaTarget(String name, String bootstrapServers, String topic, Map<String, String> clientProperties, int timeoutSeconds) {
        this.name = name;
        this.bootstrapServers = bootstrapServers;
        this.topic = topic;
        this.clientProperties = clientProperties == null ? Collections.emptyMap() : clientProperties;
        this.timeout = Duration.ofSeconds(Math.max(1, timeoutSeconds));
        this.closeTimeout = timeout.compareTo(Duration.ofSeconds(5)) < 0 ? timeout : Duration.ofSeconds(5);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Map<String, Object> describe() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", name);
        d.put("type", "kafka");
        d.put("topic", topic);
        d.put("where", bootstrapServers);
        return d;
    }

    private Properties base() {
        Properties p = new Properties();
        p.putAll(clientProperties);
        p.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        p.put(AdminClientConfig.CLIENT_ID_CONFIG, "camunda-eval-" + name);
        return p;
    }

    private Properties consumer() {
        Properties p = base();
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, String.valueOf(timeout.toMillis()));
        // Reading must never create the topic it reads.
        p.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, "false");
        // A deploy is a transaction; one aborted, or still open, must not count as what runs.
        p.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        return p;
    }

    @Override
    public void publish(List<Envelope> envelopes, Collection<String> stop) throws Exception {
        Properties p = base();
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, String.valueOf(timeout.toMillis()));
        p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, String.valueOf(Math.max(timeout.toMillis(), 30_000)));
        p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, String.valueOf(Math.min(timeout.toMillis(), 30_000)));
        p.put(ProducerConfig.TRANSACTIONAL_ID_CONFIG, transactionalId());
        KafkaProducer<String, String> producer = new KafkaProducer<>(p, new StringSerializer(), new StringSerializer());
        try {
            producer.initTransactions();
            producer.beginTransaction();
            try {
                List<Future<RecordMetadata>> sent = new ArrayList<>();
                for (Envelope envelope : envelopes) {
                    sent.add(producer.send(new ProducerRecord<>(topic, envelope.name, envelope.toJson())));
                }
                for (String domain : stop) {
                    sent.add(producer.send(new ProducerRecord<>(topic, domain, null)));
                }
                for (Future<RecordMetadata> f : sent) {
                    f.get(timeout.toMillis() * 2, TimeUnit.MILLISECONDS); // a failed send fails the deploy here
                }
                producer.commitTransaction();
            } catch (ProducerFencedException | OutOfOrderSequenceException | AuthorizationException e) {
                throw e; // the producer cannot go on, not even to abort; closing it abandons the transaction
            } catch (Exception e) {
                try {
                    producer.abortTransaction();
                } catch (RuntimeException ignored) {
                    // the deploy failed either way; what failed first is what is reported
                }
                throw e;
            }
        } finally {
            producer.close(closeTimeout);
        }
    }

    /** The same for every deploy to this topic, so a newer deploy fences off one left open. */
    String transactionalId() {
        return "camunda-eval-" + topic;
    }

    @Override
    public Held readBack() throws Exception {
        Held held = new Held();
        read(record -> {
            if (record.value() == null) {
                held.remove(record.key());
            } else {
                held.put(record.key(), record.value());
            }
        });
        return held;
    }

    @Override
    public List<Published> history() throws Exception {
        List<Published> history = new ArrayList<>();
        read(record -> {
            Published published = new Published();
            published.key = record.key();
            published.offset = record.offset();
            published.at = Instant.ofEpochMilli(record.timestamp()).toString();
            if (record.value() != null) {
                try {
                    published.envelope = Envelope.read(record.value()).summary();
                } catch (Exception e) {
                    published.unreadable = Held.why(e);
                }
            }
            history.add(published);
        });
        history.sort(Comparator.comparingLong(x -> x.offset));
        return history;
    }

    /** Every keyed record from the beginning to the end as it is now; a topic that does not exist holds none. */
    private void read(Consumer<ConsumerRecord<String, String>> each) {
        KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumer(), new StringDeserializer(), new StringDeserializer());
        try {
            List<PartitionInfo> infos = consumer.partitionsFor(topic, timeout);
            if (infos == null || infos.isEmpty()) {
                return;
            }
            List<TopicPartition> partitions = new ArrayList<>();
            for (PartitionInfo info : infos) {
                partitions.add(new TopicPartition(topic, info.partition()));
            }
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions, timeout);
            long deadline = System.nanoTime() + timeout.toNanos();
            while (!reached(consumer, end)) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("reading " + topic + " took longer than " + timeout.getSeconds() + "s");
                }
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (record.key() != null) {
                        each.accept(record);
                    }
                }
            }
        } finally {
            consumer.close(closeTimeout);
        }
    }

    private static boolean reached(KafkaConsumer<String, String> consumer, Map<TopicPartition, Long> end) {
        for (Map.Entry<TopicPartition, Long> e : end.entrySet()) {
            if (consumer.position(e.getKey()) < e.getValue()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public List<String> check() throws Exception {
        Properties p = base();
        p.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, String.valueOf((int) timeout.toMillis()));
        p.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, String.valueOf((int) timeout.toMillis()));
        List<String> problems = new ArrayList<>();
        Admin admin = Admin.create(p);
        try {
            TopicDescription description;
            try {
                description = admin.describeTopics(Collections.singleton(topic))
                        .allTopicNames().get(timeout.toMillis(), TimeUnit.MILLISECONDS).get(topic);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof UnknownTopicOrPartitionException) {
                    problems.add(topic + " does not exist; create it compacted (cleanup.policy=compact) with one partition");
                    return problems;
                }
                throw e;
            }
            if (description.partitions().size() != 1) {
                problems.add(topic + " has " + description.partitions().size()
                        + " partitions; with more than one, the rules have no single order");
            }
            ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
            Config config = admin.describeConfigs(Collections.singleton(resource)).all()
                    .get(timeout.toMillis(), TimeUnit.MILLISECONDS).get(resource);
            String policy = config.get("cleanup.policy") == null ? "" : config.get("cleanup.policy").value();
            if (!policy.contains("compact")) {
                problems.add(topic + " is not compacted (cleanup.policy=" + policy
                        + "); old rules expire and what runs can no longer be read back");
            }
            return problems;
        } finally {
            admin.close(closeTimeout);
        }
    }
}
