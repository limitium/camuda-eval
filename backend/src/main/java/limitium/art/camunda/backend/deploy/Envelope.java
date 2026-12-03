package limitium.art.camunda.backend.deploy;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * One domain as published: its content and where it came from. The key is {@link #name}, the
 * domain's file name; a missing value (tombstone) means the domain does not run.
 *
 * <p>This is the record value applications parse. Fields are only ever added, and unknown ones are
 * ignored on reading — here and, as documented for consumers, there — so a record written by a newer
 * instance never stops an older reader.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class Envelope {

    private static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public String name;
    public String dmnXml;
    public String commit;
    /** The released version, or null for a draft. */
    public String release;
    public String line;
    /** The space a draft came from, or null for a release. */
    public String workspace;
    public String owner;
    public String baseline;
    /**
     * For a draft: the release it displaced — what ran when the first of a run of drafts was published,
     * carried over by every draft after it. Putting the release back reads it from here, because the
     * topic's own record of that release is compacted away once a draft replaces it.
     */
    public String replaces;
    public String publishedAt;
    public String publishedBy;
    /** The instance that published it. */
    public String env;

    /** A record's value, read as a consumer reads it. */
    public static Envelope read(String json) throws IOException {
        return JSON.readValue(json, Envelope.class);
    }

    public static Envelope read(JsonNode json) throws IOException {
        return JSON.treeToValue(json, Envelope.class);
    }

    public String toJson() throws IOException {
        return JSON.writeValueAsString(this);
    }

    /** The same envelope without its content, for listing what runs. */
    public Envelope summary() {
        Envelope e = new Envelope();
        e.name = name;
        e.commit = commit;
        e.release = release;
        e.line = line;
        e.workspace = workspace;
        e.owner = owner;
        e.baseline = baseline;
        e.replaces = replaces;
        e.publishedAt = publishedAt;
        e.publishedBy = publishedBy;
        e.env = env;
        return e;
    }
}
