package limitium.art.camunda.backend.config;

import java.util.regex.Pattern;

/** What may be shown or logged of a configured address. */
public final class Urls {

    private static final Pattern USERINFO = Pattern.compile("([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\\s]*@");

    private Urls() {
    }

    /**
     * {@code https://user:token@host/repo.git} becomes {@code https://host/repo.git} — in a URL, or
     * anywhere in a message quoting one. A URL can carry credentials, and a URL (or an error naming
     * it) is exactly what ends up in logs and on screens.
     */
    public static String withoutCredentials(String text) {
        return text == null ? null : USERINFO.matcher(text).replaceAll("$1");
    }
}
