package limitium.art.camunda.backend.deploy;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** A server this instance deploys to: one topic, keyed by domain. */
public interface RuleTarget {

    String name();

    /** What may be shown about this server: never its credentials. */
    Map<String, Object> describe();

    /** Publishes every envelope, then a tombstone for each name in {@code stop}; all sent before it returns. */
    void publish(List<Envelope> envelopes, Collection<String> stop) throws Exception;

    /**
     * What the topic holds now, by domain: read back, never remembered. A record that cannot be read
     * as an envelope is reported, not thrown: one bad record must not stop every deploy after it.
     */
    Held readBack() throws Exception;

    /** What a topic holds: the envelopes by domain, and the domains whose newest record could not be read. */
    class Held {
        public final Map<String, Envelope> running = new TreeMap<>();
        /** Domain → why its record could not be read. Something is there, so a deploy still stops it. */
        public final Map<String, String> unreadable = new TreeMap<>();

        /** The newest record of a domain, as it was written. */
        public void put(String key, String value) {
            try {
                running.put(key, Envelope.read(value));
                unreadable.remove(key);
            } catch (Exception e) {
                running.remove(key);
                unreadable.put(key, why(e));
            }
        }

        public void remove(String key) {
            running.remove(key);
            unreadable.remove(key);
        }

        /** The parser's first line: where and what, without echoing the whole record back. */
        public static String why(Exception e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().split("\n", 2)[0];
        }
    }

    /**
     * One record as published, oldest first: an envelope, or a tombstone (null) that stopped a file.
     * A record that could not be read has neither, and says why in {@link #unreadable}.
     */
    class Published {
        public String key;
        public Envelope envelope;
        /** When the record was written (the broker's timestamp). */
        public String at;
        public long offset;
        public String unreadable;
    }

    /** Every record still on the topic, oldest first: what was deployed here, and when. */
    List<Published> history() throws Exception;

    /**
     * Problems with how the topic is set up (missing, not compacted, several partitions); empty when
     * sound. A deploy is refused while there are any.
     */
    List<String> check() throws Exception;
}
