package limitium.art.camunda.backend.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import limitium.art.camunda.backend.config.Urls;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * One chat completion from an OpenAI-compatible server, asked for a JSON object. Nothing else is
 * sent anywhere: the server is the one configured, and what it says back is only text until the
 * assistant has checked it. A completion may be sent more than once (a server that refuses JSON
 * mode, a failed generation); with a deadline, none is sent after it and none outlasts it.
 */
@Component
public class ChatModel {

    private static final Logger LOG = LoggerFactory.getLogger(ChatModel.class);

    /** A turn of the conversation: system, user or assistant. */
    public static class Message {
        public final String role;
        public final String content;

        public Message(String role, String content) {
            this.role = role;
            this.content = content;
        }
    }

    /** The model could not be asked, or did not answer; the message says which, in words. */
    public static class Failed extends RuntimeException {
        public Failed(String message) {
            super(message);
        }
    }

    /** The question's time ran out before the model answered. */
    public static class OutOfTime extends Failed {
        public OutOfTime(String message) {
            super(message);
        }
    }

    private final AssistantProperties props;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    /** Some servers refuse response_format; once one has, it is not sent again. */
    private volatile boolean jsonMode = true;

    public ChatModel(AssistantProperties props) {
        this.props = props;
    }

    public String endpoint() {
        String url = props.getUrl().trim().replaceAll("/+$", "");
        return url.endsWith("/chat/completions") ? url : url + "/chat/completions";
    }

    public String complete(List<Message> messages) {
        return complete(messages, null);
    }

    /** @param deadline when the question this is part of must be answered by; null for none */
    public String complete(List<Message> messages, Instant deadline) {
        try {
            HttpResponse<String> response = send(messages, jsonMode, deadline);
            if (response.statusCode() == 400 && jsonMode && response.body().contains("response_format")) {
                LOG.info("assistant: {} refuses response_format; asking without it from now on", Urls.withoutCredentials(endpoint()));
                jsonMode = false;
                response = send(messages, false, deadline);
            }
            if (response.statusCode() / 100 == 5) {
                // A local server sometimes fails one generation (Ollama in JSON mode does); once more.
                response = send(messages, jsonMode, deadline);
            }
            if (response.statusCode() / 100 != 2) {
                throw new Failed("the model server answered " + response.statusCode() + ": " + abbreviate(response.body(), 300));
            }
            JsonNode body = json.readTree(response.body());
            JsonNode content = body.path("choices").path(0).path("message").path("content");
            if (!content.isTextual()) {
                throw new Failed("the model server sent no answer");
            }
            JsonNode usage = body.path("usage");
            LOG.info("assistant: {} prompt tokens, {} answer tokens", usage.path("prompt_tokens").asInt(-1), usage.path("completion_tokens").asInt(-1));
            LOG.debug("assistant reply: {}", content.asText());
            return content.asText();
        } catch (Failed e) {
            throw e;
        } catch (java.net.http.HttpTimeoutException e) {
            // A timeout that ends at the deadline (give or take the clock) was the deadline's.
            if (deadline != null && !Instant.now().plusMillis(100).isBefore(deadline)) {
                throw new OutOfTime("the question took longer than " + props.getDeadlineSeconds() + " s in all");
            }
            throw new Failed("the model took longer than " + props.getTimeoutSeconds() + " s");
        } catch (java.net.ConnectException e) {
            // The address may carry credentials: never in a message the screen shows.
            throw new Failed("the model server at " + Urls.withoutCredentials(endpoint()) + " cannot be reached");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failed("interrupted");
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new Failed(Urls.withoutCredentials(message));
        }
    }

    /** As long as one answer may take, and never past the deadline; none at all once it has passed. */
    private Duration timeLeft(Instant deadline) {
        Duration each = Duration.ofSeconds(Math.max(1, props.getTimeoutSeconds()));
        if (deadline == null) {
            return each;
        }
        Duration left = Duration.between(Instant.now(), deadline);
        if (left.isNegative() || left.isZero()) {
            throw new OutOfTime("the question took longer than " + props.getDeadlineSeconds() + " s in all");
        }
        return left.compareTo(each) < 0 ? left : each;
    }

    private HttpResponse<String> send(List<Message> messages, boolean asJson, Instant deadline) throws Exception {
        Duration timeout = timeLeft(deadline);
        ObjectNode request = json.createObjectNode();
        request.put("model", props.getModel());
        request.put("temperature", props.getTemperature());
        request.put("max_tokens", props.getMaxTokens());
        request.put("stream", false);
        if (asJson) {
            request.putObject("response_format").put("type", "json_object");
        }
        ArrayNode list = request.putArray("messages");
        for (Message m : messages) {
            list.addObject().put("role", m.role).put("content", m.content);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(endpoint()))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(request)));
        if (props.getApiKey() != null && !props.getApiKey().isBlank()) {
            builder.header("Authorization", "Bearer " + props.getApiKey().trim());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String abbreviate(String text, int max) {
        String t = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
