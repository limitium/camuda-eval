package limitium.art.camunda.backend.assistant;

import limitium.art.camunda.backend.service.TestExecutionService;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import limitium.art.camunda.backend.controller.ApiErrors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The conversation with the model, against a stand-in server that answers what each test queues. */
class AssistantServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private final Deque<String> replies = new ArrayDeque<>();
    private final List<String> asked = new CopyOnWriteArrayList<>();
    /** Each answer waits for this, when a test holds the model. */
    private volatile CountDownLatch hold = new CountDownLatch(0);
    private AssistantProperties props;
    private AssistantService assistant;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", (exchange) -> {
            asked.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                hold.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ObjectNode body = JSON.createObjectNode();
            body.putArray("choices").addObject().putObject("message").put("role", "assistant").put("content", replies.isEmpty() ? "" : replies.pop());
            byte[] out = JSON.writeValueAsBytes(body);
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream o = exchange.getResponseBody()) {
                o.write(out);
            }
        });
        server.start();
        props = new AssistantProperties();
        props.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        assistant = assistant(props);
    }

    @AfterEach
    void stop() {
        hold.countDown();
        server.stop(0);
    }

    private static AssistantService assistant(AssistantProperties props) {
        return new AssistantService(props, new ChatModel(props), null, new AssistantService.Instance("dev", false, true), new TestExecutionService());
    }

    private static AssistantService.Ask question(String page, String context, String text) throws Exception {
        AssistantService.Ask r = new AssistantService.Ask();
        r.page = page;
        r.context = context == null ? null : JSON.readTree(context);
        r.dmnXml = ProposalCheckTest.XML;
        AssistantService.Turn t = new AssistantService.Turn();
        t.role = "user";
        t.content = text;
        r.messages = List.of(t);
        return r;
    }

    private Map<String, Object> ask(String page, String text) throws Exception {
        return assistant.ask(question(page, ProposalCheckTest.CONTEXT, text), "alice");
    }

    @Test
    @DisplayName("the model is told the app, the screen, what it shows and who asks, and asked for JSON")
    void instructions() throws Exception {
        replies.add("{\"answer\":\"Rule 1 gives US-LRG.\",\"proposal\":null}");
        Map<String, Object> body = ask("table", "what does rule 1 do?");
        assertEquals("Rule 1 gives US-LRG.", body.get("answer"));
        String request = asked.get(0);
        assertTrue(request.contains("\"response_format\":{\"type\":\"json_object\"}"), request);
        String system = JSON.readTree(request).path("messages").path(0).path("content").asText();
        assertTrue(system.contains("A domain's tables, in a work space"), "the table screen's guide");
        assertTrue(system.contains("Rule 1 — when country \"US\", amount >= 1000000 → gives feeCode \"US-LRG\", feeCalculatorId \"TIERED\"   [this is rule 1]"), system);
        assertTrue(system.contains("Rule 2 — when anything (every condition is -)"), system);
        assertTrue(system.contains("First matching rule wins (FIRST)"), "the hit policy in words");
        assertTrue(system.contains("the person asking: alice"), "who asks comes from the server");
        assertTrue(system.contains("Try in dev): allowed"), "what this instance allows, from the server");
        assertTrue(system.contains("\"type\": \"add_rule\""), "the table screen may propose");
        assertTrue(!system.contains("{{"), "every part filled in");
        // The question goes with the lines of the rules it names.
        String question = JSON.readTree(request).path("messages").path(1).path("content").asText();
        assertTrue(question.startsWith("what does rule 1 do?"), question);
        assertTrue(question.contains("- rule 1 of Fee Code: when country \"US\", amount >= 1000000 → gives feeCode \"US-LRG\""), question);
    }

    @Test
    @DisplayName("a refused proposal goes back to the model once with the engine's reason; the corrected one is returned")
    void repairRound() throws Exception {
        replies.add("{\"answer\":\"Here it is.\",\"proposal\":{\"type\":\"add_rule\",\"table\":\"Fee Code\",\"position\":1,\"when\":{\"country\":\"DE\"},\"then\":{\"feeCode\":\"\\\"DE\\\"\",\"feeCalculatorId\":\"\\\"BPS-FLAT\\\"\"}}}");
        replies.add("```json\n{\"answer\":\"Here it is, quoted.\",\"proposal\":{\"type\":\"add_rule\",\"table\":\"Fee Code\",\"position\":1,\"when\":{\"country\":\"\\\"DE\\\"\"},\"then\":{\"feeCode\":\"\\\"DE\\\"\",\"feeCalculatorId\":\"\\\"BPS-FLAT\\\"\"}}}\n```");
        Map<String, Object> body = ask("table", "add a rule for Germany");
        assertEquals(2, asked.size());
        String second = asked.get(1);
        assertTrue(second.contains("The app refused that proposal") && second.contains("text goes in double quotes"), second);
        assertEquals("Here it is, quoted.", body.get("answer"));
        assertNotNull(body.get("proposal"));
        assertNotNull(body.get("turn"), "the reply to send back as this turn");
    }

    @Test
    @DisplayName("refused twice: no proposal, and the reasons are said")
    void refusedTwice() throws Exception {
        String bad = "{\"answer\":\"Here.\",\"proposal\":{\"type\":\"add_rule\",\"table\":\"Fee Code\",\"when\":{\"amount\":\"= 5\"},\"then\":{\"feeCode\":\"\\\"X\\\"\",\"feeCalculatorId\":\"null\"}}}";
        replies.add(bad);
        replies.add(bad);
        Map<String, Object> body = ask("table", "add a rule");
        assertNull(body.get("proposal"));
        assertTrue(String.valueOf(body.get("refused")).contains("amount"), String.valueOf(body.get("refused")));
    }

    @Test
    @DisplayName("an action the screen does not have is dropped, whatever the model says; the screen's own are described")
    void onlyTheScreensActions() throws Exception {
        replies.add("{\"answer\":\"Added.\",\"proposal\":{\"type\":\"add_rule\",\"table\":\"Fee Code\",\"when\":{},\"then\":{\"feeCode\":\"\\\"X\\\"\",\"feeCalculatorId\":\"null\"}}}");
        Map<String, Object> body = ask("releases", "add a rule");
        assertNull(body.get("proposal"));
        String system = JSON.readTree(asked.get(0)).path("messages").path(0).path("content").asText();
        assertTrue(system.contains("## tag") && system.contains("## create_branch") && system.contains("## press"), "the releases actions");
        assertTrue(!system.contains("## add_rule") && !system.contains("## deploy"), "no other screen's actions");
        assertTrue(!system.contains("Writing cells (FEEL"), "cells only on a table's screen");
        assertTrue(system.contains("**Releases**"), "the releases guide");
    }

    @Test
    @DisplayName("an action of the screen comes back checked, with its card")
    void screenAction() throws Exception {
        replies.add("{\"answer\":\"Tagging it.\",\"proposal\":{\"type\":\"tag\",\"branch\":\"release/1.0\",\"version\":\"v1.0.0\"}}");
        Map<String, Object> body = assistant.ask(question("releases",
                "{\"branchTips\":{\"release/1.0\":{\"tip\":\"bb1bb8c\",\"nextVersion\":\"v1.0.0\",\"tags\":[]}}}", "tag it"), "alice");
        String proposal = JSON.writeValueAsString(body.get("proposal"));
        assertTrue(proposal.contains("\"confirm\":\"Tag as v1.0.0\"") && proposal.contains("\"commit\":\"bb1bb8c\""), proposal);
    }

    @Test
    @DisplayName("a commit message's first line: one line, at most 72 characters, without quotes")
    void headline() {
        assertEquals("Fee Code: German XETRA trades get DE-XETRA", AssistantService.headline("\"Fee Code: German XETRA trades get DE-XETRA.\"\nmore"));
        String longer = AssistantService.headline("Fee Code: German trades on XETRA now get their own fee code DE-XETRA with the flat calculator");
        assertTrue(longer.length() <= 72 && longer.endsWith("…"), longer);
    }

    @Test
    @DisplayName("an answer closed early at an unescaped quote is asked for again")
    void cutShortAnswer() throws Exception {
        replies.add("{\"answer\": \"A test case for rule 4 of \" }");
        replies.add("{\"answer\": \"A test case for rule 4 of Fee Code: GB, LSE.\", \"proposal\": null}");
        assertEquals("A test case for rule 4 of Fee Code: GB, LSE.", ask("table", "write a test case for rule 4").get("answer"));
        assertTrue(asked.get(1).contains("cut off at a double quote"), asked.get(1));
    }

    @Test
    @DisplayName("not JSON: asked once more, then the text itself is the answer")
    void notJson() throws Exception {
        replies.add("Sure! Press Commit changes.");
        replies.add("<think>hmm</think>{\"answer\":\"Press **Commit changes**.\",\"proposal\":null}");
        assertEquals("Press **Commit changes**.", ask("commit", "how do I commit?").get("answer"));
    }

    @Test
    @DisplayName("a review where no work spaces are kept is said, not failed")
    void reviewUnavailable() throws Exception {
        Map<String, Object> body = assistant.ask(question("space", "{}", "review my changes"), "alice");
        assertTrue(String.valueOf(body.get("answer")).startsWith("There is nothing to review here"), String.valueOf(body.get("answer")));
        assertTrue(asked.isEmpty(), "the model is not asked");
    }

    @Test
    @DisplayName("no model configured, or none answering: said, with what to set; the address shown without credentials")
    void unavailable() throws Exception {
        AssistantService.Refused off = assertThrows(AssistantService.Refused.class,
                () -> assistant(new AssistantProperties()).ask(new AssistantService.Ask(), "alice"));
        assertEquals("NOT_SET_UP", off.code);
        assertEquals(503, ApiErrors.statusOf(off.code).value());
        assertEquals("NO_QUESTION", assertThrows(AssistantService.Refused.class, () -> assistant.ask(new AssistantService.Ask(), "alice")).code);

        server.stop(0);
        props.setUrl("http://someone:secret@127.0.0.1:" + server.getAddress().getPort() + "/v1");
        ChatModel.Failed down = assertThrows(ChatModel.Failed.class, () -> assistant(props).ask(question(null, null, "hello"), "alice"));
        assertTrue(down.getMessage().contains("cannot be reached"), down.getMessage());
        assertTrue(!down.getMessage().contains("secret"), "the address is shown without its credentials: " + down.getMessage());
        assertEquals(502, new ApiErrors().modelFailed(down).getStatusCode().value());
    }

    @Test
    @DisplayName("a question is answered within its deadline or refused; no model call outlasts it")
    void deadline() throws Exception {
        props.setDeadlineSeconds(1);
        hold = new CountDownLatch(1); // the model does not answer
        long started = System.nanoTime();
        ChatModel.Failed late = assertThrows(ChatModel.Failed.class, () -> assistant(props).ask(question("commit", "{}", "how do I commit?"), "alice"));
        long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started);
        assertTrue(late instanceof ChatModel.OutOfTime, late.toString());
        assertTrue(seconds < 5, "took " + seconds + " s");
        assertEquals(504, new ApiErrors().modelFailed(late).getStatusCode().value());
    }

    @Test
    @DisplayName("only so many questions at once: one more is refused, not queued")
    void busy() throws Exception {
        props.setMaxConcurrent(1);
        AssistantService one = assistant(props);
        hold = new CountDownLatch(1);
        replies.add("{\"answer\":\"First.\",\"proposal\":null}");
        Thread first = new Thread(() -> {
            try {
                one.ask(question("commit", "{}", "how do I commit?"), "alice");
            } catch (Exception ignored) {
                // its answer is not what this test is about
            }
        });
        first.start();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (asked.isEmpty() && System.nanoTime() < until) {
            Thread.onSpinWait();
        }
        assertEquals(1, asked.size(), "the first question reached the model");
        AssistantService.Refused busy = assertThrows(AssistantService.Refused.class,
                () -> one.ask(question("commit", "{}", "and now?"), "bob"));
        assertEquals("BUSY", busy.code);
        assertEquals(503, ApiErrors.statusOf(busy.code).value());
        hold.countDown();
        first.join(10_000);
    }
}
