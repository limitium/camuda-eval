package limitium.art.camunda.backend.deploy;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Kafka target against a real broker: one record per domain, tombstones, read back, topic checks. */
class KafkaTargetIT {

    private static EmbeddedKafkaKraftBroker broker;

    @BeforeAll
    static void start() throws Exception {
        broker = new EmbeddedKafkaKraftBroker(1, 1);
        // One broker: its transaction log (deploys are transactions) cannot have the default three copies
        broker.brokerProperties(Map.of("transaction.state.log.replication.factor", "1",
                "transaction.state.log.min.isr", "1"));
        broker.afterPropertiesSet();
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()))) {
            admin.createTopics(List.of(
                    new NewTopic("dmn-rules-it", 1, (short) 1).configs(Map.of("cleanup.policy", "compact")),
                    new NewTopic("dmn-rules-raw", 1, (short) 1).configs(Map.of("cleanup.policy", "compact")),
                    new NewTopic("dmn-rules-tx", 1, (short) 1).configs(Map.of("cleanup.policy", "compact")),
                    new NewTopic("dmn-rules-crash", 1, (short) 1).configs(Map.of("cleanup.policy", "compact")),
                    new NewTopic("dmn-rules-wrong", 3, (short) 1))).all().get();
        }
    }

    @AfterAll
    static void stop() {
        if (broker != null) {
            broker.destroy();
        }
    }

    private static Envelope envelope(String name, String commit) {
        Envelope e = new Envelope();
        e.name = name;
        e.dmnXml = "<definitions/>";
        e.commit = commit;
        e.release = "v1.0.0";
        return e;
    }

    @Test
    @DisplayName("publishes one record per domain; reads back the newest; a tombstone stops a domain")
    void publishAndReadBack() throws Exception {
        KafkaTarget target = new KafkaTarget("it", broker.getBrokersAsString(), "dmn-rules-it", Map.of(), 20);
        target.publish(List.of(envelope("pricing", "a1"), envelope("fees", "a1")), List.of());
        target.publish(List.of(envelope("pricing", "b2")), List.of("fees"));
        Map<String, Envelope> held = target.readBack().running;
        assertEquals(List.of("pricing"), List.copyOf(held.keySet()));
        assertEquals("b2", held.get("pricing").commit);
        assertTrue(target.check().isEmpty(), String.valueOf(target.check()));
        List<RuleTarget.Published> history = target.history();
        assertEquals(4, history.size(), "every record, oldest first: two files, a new pricing, and fees stopped");
        assertEquals("a1", history.get(0).envelope.commit);
        assertTrue(history.get(3).envelope == null, "the stop is a tombstone");
    }

    @Test
    @DisplayName("a topic that is not compacted, or has several partitions, is reported")
    void wrongTopicIsReported() throws Exception {
        KafkaTarget target = new KafkaTarget("wrong", broker.getBrokersAsString(), "dmn-rules-wrong", Map.of(), 20);
        List<String> problems = target.check();
        assertEquals(2, problems.size(), String.valueOf(problems));
        assertTrue(target.describe().toString().contains("dmn-rules-wrong"));
        assertTrue(!target.describe().containsKey("properties"), "client settings, and so secrets, are never described");
    }

    @Test
    @DisplayName("a missing topic is reported, and reading or checking it never creates it")
    void missingTopicIsNotCreated() throws Exception {
        KafkaTarget target = new KafkaTarget("missing", broker.getBrokersAsString(), "dmn-rules-missing", Map.of(), 20);
        assertTrue(target.readBack().running.isEmpty());
        List<String> problems = target.check();
        assertEquals(1, problems.size(), String.valueOf(problems));
        assertTrue(problems.get(0).contains("does not exist"), problems.get(0));
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()))) {
            assertFalse(admin.listTopics().names().get().contains("dmn-rules-missing"), "reading must not auto-create the topic");
        }
    }

    private static KafkaProducer<String, String> transactional(String id) {
        Map<String, Object> config = Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString(),
                ProducerConfig.TRANSACTIONAL_ID_CONFIG, id);
        KafkaProducer<String, String> producer = new KafkaProducer<>(config, new StringSerializer(), new StringSerializer());
        producer.initTransactions();
        return producer;
    }

    @Test
    @DisplayName("a deploy is one transaction: one that was aborted is never read as what runs")
    void abortedDeployIsNotRead() throws Exception {
        KafkaTarget target = new KafkaTarget("tx", broker.getBrokersAsString(), "dmn-rules-tx", Map.of(), 20);
        target.publish(List.of(envelope("pricing", "a1"), envelope("fees", "a1")), List.of());
        try (KafkaProducer<String, String> other = transactional("someone-else")) {
            other.beginTransaction();
            other.send(new ProducerRecord<>("dmn-rules-tx", "pricing", envelope("pricing", "zz").toJson())).get();
            other.send(new ProducerRecord<>("dmn-rules-tx", "fees", null)).get();
            other.abortTransaction();
        }
        Map<String, Envelope> held = target.readBack().running;
        assertEquals(List.of("fees", "pricing"), List.copyOf(held.keySet()));
        assertEquals("a1", held.get("pricing").commit);
        assertEquals(2, target.history().size(), "the aborted records are not history either");
    }

    @Test
    @DisplayName("a deploy left open by an instance that died is fenced off and dropped by the next deploy")
    void openDeployIsFencedByTheNext() throws Exception {
        KafkaTarget target = new KafkaTarget("crash", broker.getBrokersAsString(), "dmn-rules-crash", Map.of(), 20);
        KafkaProducer<String, String> crashed = transactional(target.transactionalId());
        crashed.beginTransaction();
        crashed.send(new ProducerRecord<>("dmn-rules-crash", "pricing", envelope("pricing", "half").toJson())).get();
        // never committed: the instance is gone
        target.publish(List.of(envelope("pricing", "b2")), List.of());
        Map<String, Envelope> held = target.readBack().running;
        assertEquals("b2", held.get("pricing").commit);
        assertEquals(1, target.history().size(), "the half deploy is not history");
        crashed.close(java.time.Duration.ZERO);
    }

    @Test
    @DisplayName("a record with an unknown field is read; one that is not an envelope is reported, never thrown")
    void unknownFieldsAndBadRecords() throws Exception {
        Map<String, Object> config = Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString());
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(config, new StringSerializer(), new StringSerializer())) {
            producer.send(new ProducerRecord<>("dmn-rules-raw", "pricing",
                    "{\"name\":\"pricing\",\"commit\":\"c1\",\"release\":\"v1.0.0\",\"addedLater\":{\"x\":1}}")).get();
            producer.send(new ProducerRecord<>("dmn-rules-raw", "fees", "not an envelope")).get();
        }
        KafkaTarget target = new KafkaTarget("raw", broker.getBrokersAsString(), "dmn-rules-raw", Map.of(), 20);
        RuleTarget.Held held = target.readBack();
        assertEquals("c1", held.running.get("pricing").commit);
        assertTrue(held.unreadable.containsKey("fees"), String.valueOf(held.unreadable));
        List<RuleTarget.Published> history = target.history();
        assertEquals(2, history.size());
        assertTrue(history.get(1).envelope == null && history.get(1).unreadable != null, "unreadable, not a tombstone");
    }

    @Test
    @DisplayName("an unreachable server fails within its timeout, with a reason")
    void unreachableFailsFast() {
        KafkaTarget target = new KafkaTarget("down", "127.0.0.1:1", "dmn-rules-it", Map.of(), 2);
        long started = System.nanoTime();
        Exception failure = org.junit.jupiter.api.Assertions.assertThrows(Exception.class, target::readBack);
        assertTrue((System.nanoTime() - started) / 1_000_000_000 < 20, "took too long");
        assertTrue(failure.getMessage() != null);
    }
}
