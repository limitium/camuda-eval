package limitium.art.camunda.backend.git;

import java.util.regex.Pattern;

/**
 * A remote address may carry its credentials ({@code https://user:token@host/repo.git}); nothing this
 * package logs or reports ever does. Applied to addresses and to messages that may quote one.
 */
final class RemoteUrls {

    private static final Pattern USER_INFO = Pattern.compile("([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\\s]*@");

    private RemoteUrls() {
    }

    /** {@code https://user:token@host/repo.git} as {@code https://host/repo.git}, wherever it appears in the text. */
    static String withoutCredentials(String text) {
        return text == null ? null : USER_INFO.matcher(text).replaceAll("$1");
    }
}
