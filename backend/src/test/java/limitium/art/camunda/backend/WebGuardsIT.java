package limitium.art.camunda.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.classic.methods.HttpDelete;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.entity.mime.MultipartEntityBuilder;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gates every API request passes — its size, an identity, the app's own header on a change — the
 * one error shape, the space owner's say over deleting it, runs kept inside their folder, and the
 * interface served on any of its routes.
 */
class WebGuardsIT {

    private static final int PORT = 18083;
    private static final String BASE = "http://localhost:" + PORT;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path ROOT = Path.of("build/tmp/web-guards-it").toAbsolutePath();

    private static ConfigurableApplicationContext app;

    private static final String DMN = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<definitions id=\"Defs\" name=\"Defs\" namespace=\"http://camunda.org/schema/1.0/dmn\"\n"
            + "  xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\">\n"
            + "  <decision id=\"Pricing\" name=\"Pricing\">\n"
            + "    <decisionTable id=\"DT\" hitPolicy=\"UNIQUE\">\n"
            + "      <input id=\"in\"><inputExpression id=\"ie\" typeRef=\"number\"><text>amount</text></inputExpression></input>\n"
            + "      <output id=\"out\" name=\"discount\" typeRef=\"string\"/>\n"
            + "      <rule id=\"r1\"><inputEntry id=\"e1\"><text>-</text></inputEntry>"
            + "<outputEntry id=\"e2\"><text>\"0%\"</text></outputEntry></rule>\n"
            + "    </decisionTable>\n"
            + "  </decision>\n"
            + "</definitions>\n";

    private static final String SPEC = "tests:\n  - decision: Pricing\n    columns: [scenario, amount, \"=> discount\"]\n"
            + "    rows:\n      - [any, 10, \"0%\"]\n";

    @BeforeAll
    static void start() throws Exception {
        clean(ROOT);
        app = SpringApplication.run(CamundaEvalApplication.class,
                "--server.port=" + PORT,
                "--dmn.data-root=" + ROOT,
                "--dmn.git.enabled=true",
                "--dmn.auth.allow-anonymous=false",
                "--dmn.web.max-body-size=4KB");
    }

    @AfterAll
    static void stop() {
        if (app != null) {
            app.close();
        }
    }

    // --- who, and from where ------------------------------------------------------------------

    @Test
    @DisplayName("every API request needs an identity, reads included; without one it is 401 in the one error shape")
    void identityIsRequired() throws Exception {
        for (Response r : new Response[]{
                send(new HttpGet(BASE + "/api/app"), null, false),
                send(new HttpGet(BASE + "/api/workspaces"), null, false),
                send(json(new HttpPost(BASE + "/api/evaluate"), "{\"dmnXml\":\"<x/>\",\"decision\":\"d\"}"), null, true)}) {
            assertEquals(401, r.status, r.body);
            JsonNode body = MAPPER.readTree(r.body);
            assertEquals("UNAUTHORIZED", body.path("code").asText(), r.body);
            assertTrue(body.path("error").asText().contains("X-Forwarded-User"), r.body);
        }
        Response app = send(new HttpGet(BASE + "/api/app"), "alice", false);
        assertEquals(200, app.status, app.body);
        assertEquals("alice", MAPPER.readTree(app.body).path("user").asText());
        assertEquals("author", MAPPER.readTree(app.body).path("role").asText());
        assertFalse(MAPPER.readTree(app.body).path("allowDraftPublish").asBoolean());
    }

    @Test
    @DisplayName("a change without the app's own header is refused as cross-site; a read needs none")
    void changesNeedTheAppsHeader() throws Exception {
        Response forged = send(json(new HttpPost(BASE + "/api/workspaces"), "{\"name\":\"forged\",\"baseline\":\"main\"}"), "alice", false);
        assertEquals(403, forged.status, forged.body);
        assertEquals("CSRF", MAPPER.readTree(forged.body).path("code").asText(), forged.body);
        assertEquals(200, send(new HttpGet(BASE + "/api/workspaces"), "alice", false).status);
    }

    @Test
    @DisplayName("only its owner deletes a space")
    void onlyTheOwnerDeletes() throws Exception {
        String ws = createWorkspace("alice", "mine");
        Response bob = send(new HttpDelete(BASE + "/api/workspaces/" + ws), "bob", true);
        assertEquals(403, bob.status, bob.body);
        assertEquals("NOT_OWNER", MAPPER.readTree(bob.body).path("code").asText(), bob.body);
        assertEquals(204, send(new HttpDelete(BASE + "/api/workspaces/" + ws), "alice", true).status);
    }

    // --- one error shape ------------------------------------------------------------------------

    @Test
    @DisplayName("every error is {code, error} with the code's status, Spring's own included")
    void errorsHaveOneShape() throws Exception {
        assertError(send(new HttpGet(BASE + "/api/dmn"), "alice", false), 400, "BAD_REQUEST", "ws is required");
        assertError(send(new HttpGet(BASE + "/api/applications/nope"), "alice", false), 404, "NO_SUCH_APPLICATION", "nope");
        assertError(send(new HttpGet(BASE + "/api/commit?rev=nope"), "alice", false), 404, "NO_SUCH_COMMIT", "nope");
        assertError(send(new HttpGet(BASE + "/api/workspaces/feature/alice/gone/changes"), "alice", false), 404, "NOT_FOUND", "no such working set");
        assertError(send(json(new HttpPost(BASE + "/api/lifecycle/release"), "{not json"), "alice", true), 400, "BAD_REQUEST", "");
        assertError(send(json(new HttpPost(BASE + "/api/diff"), "{\"leftXml\":\"<x/>\"}"), "alice", true), 400, "BAD_REQUEST", "required");
        HttpGet unknown = new HttpGet(BASE + "/api/nope");
        unknown.setHeader("Accept", "application/json");
        assertError(send(unknown, "alice", false), 404, "NOT_FOUND", "");
    }

    @Test
    @DisplayName("a body over the cap is refused 413, whether its length is declared or not")
    void bodiesAreCapped() throws Exception {
        String big = "{\"leftXml\":\"" + "x".repeat(5000) + "\",\"rightXml\":\"<x/>\"}";
        assertError(send(json(new HttpPost(BASE + "/api/diff"), big), "alice", true), 413, "PAYLOAD_TOO_LARGE", "4 KB");
        HttpPost chunked = new HttpPost(BASE + "/api/diff");
        chunked.setEntity(new InputStreamEntity(new ByteArrayInputStream(big.getBytes(StandardCharsets.UTF_8)), -1, ContentType.APPLICATION_JSON));
        assertError(send(chunked, "alice", true), 413, "PAYLOAD_TOO_LARGE", "4 KB");
    }

    // --- test runs --------------------------------------------------------------------------------

    @Test
    @DisplayName("a run's file name cannot leave the runs folder; a proper one runs and is polled")
    void runsStayInTheirFolder() throws Exception {
        for (String name : new String[]{"../../escape", "/tmp/escape", "..", ".hidden", "a/b"}) {
            Response refused = run(name);
            assertError(refused, 400, "BAD_REQUEST", "fileName");
        }
        try (Stream<Path> all = Files.walk(ROOT)) {
            assertTrue(all.noneMatch(p -> p.getFileName().toString().startsWith("escape")), "nothing written for a refused name");
        }
        assertFalse(Files.exists(ROOT.getParent().resolve("escape")), "nothing written outside the data root");
        assertFalse(Files.exists(Path.of("/tmp/escape")), "nothing written at an absolute path");

        Response started = run("pricing");
        assertEquals(200, started.status, started.body);
        String id = MAPPER.readTree(started.body).path("id").asText();
        await().atMost(30, SECONDS).until(() -> send(new HttpGet(BASE + "/api/runs/" + id + "/status"), "alice", false).body.contains("\"finished\""));
        JsonNode status = MAPPER.readTree(send(new HttpGet(BASE + "/api/runs/" + id + "/status"), "alice", false).body);
        assertEquals("passed", status.path("result").asText(), status.toString());
        assertError(send(new HttpGet(BASE + "/api/runs/not-a-run/status"), "alice", false), 404, "NO_SUCH_RUN", "");
        assertEquals(404, send(new HttpGet(BASE + "/api/runs/" + id + "/log"), "alice", false).status, "only the status is served");
    }

    // --- the interface ---------------------------------------------------------------------------

    @Test
    @DisplayName("any route of the interface is the index, told where it is served from; files and the API are not")
    void pagesAreTheIndex() throws Exception {
        for (String route : new String[]{"/", "/tables/x", "/domains/y/z", "/work/feature/alice/x"}) {
            Response page = send(html(new HttpGet(BASE + route)), null, false);
            assertEquals(200, page.status, route);
            assertTrue(page.body.contains("<base href=\"/\">"), route + ": " + page.body);
            assertTrue(page.body.contains("<script>window.BASE_URL = \"\";</script>"), route + ": " + page.body);
            assertTrue(page.body.indexOf("<base") < page.body.indexOf("./assets/app.js"), "the base comes before any URL");
        }
        Response file = send(new HttpGet(BASE + "/assets/app.js"), null, false);
        assertEquals(200, file.status);
        assertTrue(file.body.contains("export const app"), file.body);
        // An unknown API path is not the interface, and its error is the API's, whatever the browser accepts.
        assertError(send(html(new HttpGet(BASE + "/api/nope")), "alice", false), 404, "NOT_FOUND", "");
        Response missing = send(html(new HttpGet(BASE + "/assets/missing.js")), null, false);
        assertEquals(404, missing.status, missing.body);
        assertFalse(missing.body.contains("<base"), "a missing file is not the interface");
    }

    @Test
    @DisplayName("an unknown role stops the instance from starting")
    void unknownRoleStopsStartup() {
        Throwable failure = assertThrows(Exception.class, () -> SpringApplication.run(CamundaEvalApplication.class,
                "--server.port=0", "--dmn.data-root=" + ROOT.resolve("role"), "--dmn.role=deploy").close());
        while (failure.getCause() != null) {
            failure = failure.getCause();
        }
        assertTrue(failure.getMessage().contains("dmn.role must be author or deployer, not \"deploy\""), failure.toString());
    }

    // --- helpers -----------------------------------------------------------------------------------

    private static void assertError(Response r, int status, String code, String says) throws Exception {
        assertEquals(status, r.status, r.body);
        JsonNode body = MAPPER.readTree(r.body);
        assertEquals(code, body.path("code").asText(), r.body);
        assertTrue(body.path("error").isTextual() && body.path("error").asText().contains(says), r.body);
    }

    private static Response run(String fileName) throws Exception {
        HttpPost post = new HttpPost(BASE + "/api/runs");
        post.setEntity(MultipartEntityBuilder.create()
                .addTextBody("fileName", fileName)
                .addBinaryBody("dmnContent", DMN.getBytes(StandardCharsets.UTF_8), ContentType.APPLICATION_XML, "x.dmn")
                .addBinaryBody("yamlContent", SPEC.getBytes(StandardCharsets.UTF_8), ContentType.TEXT_PLAIN, "x.yaml")
                .build());
        return send(post, "alice", true);
    }

    private static String createWorkspace(String user, String name) throws Exception {
        Response created = send(json(new HttpPost(BASE + "/api/workspaces"), "{\"name\":\"" + name + "\",\"baseline\":\"main\"}"), user, true);
        assertEquals(201, created.status, created.body);
        return MAPPER.readTree(created.body).get("id").asText();
    }

    private static HttpUriRequestBase json(HttpUriRequestBase request, String body) {
        request.setEntity(new StringEntity(body, ContentType.APPLICATION_JSON));
        return request;
    }

    private static HttpUriRequestBase html(HttpUriRequestBase request) {
        request.setHeader("Accept", "text/html,application/xhtml+xml");
        return request;
    }

    private static Response send(HttpUriRequestBase request, String user, boolean fromApp) throws Exception {
        if (user != null) {
            request.setHeader("X-Forwarded-User", user);
        }
        if (fromApp) {
            request.setHeader("X-Requested-By", "camunda-eval");
        }
        try (CloseableHttpClient client = HttpClients.createDefault()) {
            return client.execute(request, response -> new Response(response.getCode(),
                    response.getEntity() == null ? "" : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8)));
        }
    }

    private static void clean(Path root) throws Exception {
        if (Files.exists(root)) {
            try (Stream<Path> walk = Files.walk(root)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    private record Response(int status, String body) {
    }
}
