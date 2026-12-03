package limitium.art.camunda.backend.config;

import java.util.Locale;

/**
 * What this instance is for, from {@code dmn.role}: read once, at startup, and injected wherever it
 * matters. An unknown value stops the instance from starting — a typo such as {@code Deployer} or
 * {@code deploy} must never quietly turn a production instance into one that edits rules.
 */
public enum Role {

    /** Work spaces, tables, tests, release branches, tags, and deploying. */
    AUTHOR,
    /** Deploys release tags and changes nothing else: production. */
    DEPLOYER;

    /** Case and surrounding spaces do not matter; anything but the two names is refused. */
    public static Role parse(String value) {
        if (value != null) {
            for (Role role : values()) {
                if (role.name().equalsIgnoreCase(value.trim())) {
                    return role;
                }
            }
        }
        throw new IllegalArgumentException("dmn.role must be author or deployer, not \"" + value + "\"");
    }

    public boolean deploysOnly() {
        return this == DEPLOYER;
    }

    /** As the API and the interface name it: {@code author} or {@code deployer}. */
    public String value() {
        return name().toLowerCase(Locale.ROOT);
    }
}
