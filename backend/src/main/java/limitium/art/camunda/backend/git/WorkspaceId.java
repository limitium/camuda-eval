package limitium.art.camunda.backend.git;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A working space is a branch, and its id <em>is</em> the branch name, so owner and kind are read off
 * the ref rather than stored in a sidecar that could disagree with it.
 *
 * <pre>
 * feature/alice/pricing-q4   kind=FEATURE  owner=alice  name=pricing-q4
 * hotfix/bob/rounding        kind=HOTFIX   owner=bob    name=rounding
 * </pre>
 *
 * <p>Owner and name are each one strict slug: lower-case letters and digits, with '.', '_' and '-'
 * inside, never "..", never "__" and never a "/". The id comes straight from a URL and becomes both a
 * ref name and a folder name, so anything else is not a work space at all — not even one to look for.
 */
public final class WorkspaceId {

    /** Starts and ends with a letter or digit, so "." and ".." can never be one. */
    private static final Pattern PART = Pattern.compile("[a-z0-9](?:[a-z0-9._-]{0,98}[a-z0-9])?");

    public enum Kind {
        FEATURE("feature"),
        HOTFIX("hotfix");

        public final String prefix;

        Kind(String prefix) {
            this.prefix = prefix;
        }

        static Kind fromPrefix(String prefix) {
            for (Kind kind : values()) {
                if (kind.prefix.equals(prefix)) {
                    return kind;
                }
            }
            return null;
        }
    }

    public final Kind kind;
    public final String owner;
    public final String name;

    private WorkspaceId(Kind kind, String owner, String name) {
        this.kind = kind;
        this.owner = owner;
        this.name = name;
    }

    public static WorkspaceId of(Kind kind, String owner, String name) {
        String safeName = slug(name);
        if (!validPart(safeName)) {
            throw new IllegalArgumentException("working space name must contain a letter or digit");
        }
        String safeOwner = slug(owner);
        if (!validPart(safeOwner)) {
            throw new IllegalArgumentException("the owner's name must contain a letter or digit");
        }
        return new WorkspaceId(kind, safeOwner, safeName);
    }

    /**
     * Parses a branch name back into an id, or returns null if it is not a working space branch —
     * including any name with a part that is not a strict slug ("feature/alice/x/../main" is none).
     */
    public static WorkspaceId parse(String branch) {
        if (branch == null) {
            return null;
        }
        String[] parts = branch.split("/", -1);
        if (parts.length != 3) {
            return null;
        }
        Kind kind = Kind.fromPrefix(parts[0]);
        if (kind == null || !validPart(parts[1]) || !validPart(parts[2])) {
            return null;
        }
        return new WorkspaceId(kind, parts[1], parts[2]);
    }

    /** Whether a name claims to be a work space (feature/… or hotfix/…), valid or not: a bad one is a bad request. */
    static boolean claimsToBeOne(String branch) {
        if (branch == null) {
            return false;
        }
        for (Kind kind : Kind.values()) {
            if (branch.startsWith(kind.prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    /**
     * One part as a ref and a folder both allow. "__" is refused because the folder joins the parts
     * with it: with it allowed, owner a__b / name c and owner a / name b__c would share one folder.
     */
    static boolean validPart(String part) {
        return part != null && PART.matcher(part).matches()
                && !part.contains("..") && !part.contains("__") && !part.endsWith(".lock");
    }

    public String branch() {
        return kind.prefix + "/" + owner + "/" + name;
    }

    /**
     * A directory name for this workspace's checkout. Flattened because a checkout per working space
     * nested three deep would collide with the repository layout itself. Neither part contains "__"
     * or starts or ends with "_", so two ids never share a directory.
     */
    public String checkoutDir() {
        return kind.prefix + "__" + owner + "__" + name;
    }

    /** Keeps a branch name legal and a path traversal impossible in one step. */
    private static String slug(String value) {
        if (value == null) {
            return "";
        }
        String cleaned = value.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._-]+", "-")
                .replaceAll("-{2,}", "-")
                .replaceAll("\\.{2,}", ".")
                .replaceAll("_{2,}", "_")
                .replaceAll("^[-._]+|[-._]+$", "");
        if (cleaned.endsWith(".lock")) {
            cleaned = cleaned.substring(0, cleaned.length() - ".lock".length()) + "-lock";
        }
        return cleaned.length() > 100 ? cleaned.substring(0, 100).replaceAll("[-._]+$", "") : cleaned;
    }

    @Override
    public String toString() {
        return branch();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof WorkspaceId && branch().equals(((WorkspaceId) other).branch());
    }

    @Override
    public int hashCode() {
        return branch().hashCode();
    }
}
