# camunda-eval

DMN decision tables and their test cases, kept in git and taken through their whole life in one web
app: edit them in a work space, test them, merge them, release them as tags, and deploy them to the
applications that run them, through Kafka. Several instances (dev, stg, prod) meet only in one git
remote; prod can only deploy released versions. Under the app is a Java 8 library that evaluates DMN
on Camunda's engine, runs YAML test cases, and diffs and merges DMN three ways.

## Modules

| folder | what it is |
|---|---|
| `evaluator/` | Java 8 library: `DmnEvaluator` (Camunda DMN 7.17, FEEL only, safe to share between threads), the YAML test format and its runner (`testspec`), three-way diff and merge of DMN and test specs (`diff`) |
| `evaluator-test/` | Java 8 library: `DmnYamlTestFactory`, JUnit 5 dynamic tests from DMN + YAML files |
| `backend/` | the service (Spring Boot 3, Java 17): rules in git (JGit), the test gate, releases, deploys to Kafka, the assistant; serves the UI |
| `frontend/` | the UI (Vue 3, Tailwind 4, Vite), built into the service by its Gradle build |
| `docker/`, `docker-compose.yml`, `Dockerfile` | the image and a dev + prod demo |
| `helm/` | the Kubernetes chart, one instance per tier, and each tier's values: [helm/README.md](helm/README.md) |
| `e2e/` | the end-to-end check before a release |
| `docs/` | for the teams whose applications run the rules: [consuming-rules.md](docs/consuming-rules.md) and a reference client |

## Build and run

Needs JDK 17 (the libraries are compiled for Java 8), Node 22, and Docker for the demo and the e2e check.

```sh
./gradlew build                                   # libraries, UI, service jar (backend/build/libs) and every test
./gradlew test -x installFrontend -x buildFrontend # the Java tests only
make demo                                         # dev + prod in Docker: http://localhost:7080 and :7081
make dev                                          # the service on :7070, the UI with hot reload on :5173
helm/deploy.sh dev                                # install or upgrade the dev tier on Kubernetes
make help                                         # the rest
```

The service is configured with `dmn.*` properties; `backend/src/main/resources/application.properties`
lists every one with its default. In Docker the same settings come from plain environment variables
(`docker/entrypoint.sh`, and the demo below). `BASE_URL=myapp` serves the UI and the API under `/myapp/`
instead of the domain's root, from the same build.

## Security

- **Identity** comes from a header set by the proxy that is the only route to the service
  (`dmn.auth.user-header`, default `X-Forwarded-User`); a request to `/api` without it is refused
  with 401. `dmn.auth.allow-anonymous` (one fixed user) is for a laptop or the demo only.
- **Writes** must carry `X-Requested-By: camunda-eval`, which a page on another site cannot add; the
  UI is served from the same origin, so no CORS is allowed.
- **A deploy-only instance** (`dmn.role=deployer`, any other value than `author`/`deployer` stops
  startup) refuses every write except deploying a release tag, redeploying and putting one back.
- **Only FEEL runs.** A DMN file naming another expression language (JUEL, a script engine) is refused
  before it is parsed, and the engine is built with them switched off: a rule can never run code.
- **Limits:** request bodies (`dmn.web.max-body-size`), one evaluation (`dmn.evaluation.timeout-seconds`),
  one domain's tests (`dmn.tests.timeout-seconds`), assistant questions (deadline and concurrency).
- **Secrets** (git token, Kafka SASL, assistant key) come from the environment; they are never shown
  by the API or written to a log, and the image hands them to the service in a file only it can read.
  The service runs as an unprivileged user.

## The evaluator library

```java
DmnEvaluator evaluator = new DmnEvaluator();      // one is enough: it is safe to share between threads
DmnEvaluator.DmnDecisionEvaluator fee = evaluator.loadRuleFromString(dmnXml, "FeeCalculator");

Map<String, Object> trade = new HashMap<>();
trade.put("country", "US");
trade.put("amount", 2000000);
Evaluation result = fee.evaluate(trade);
if (result.matched()) {                            // no rule matching is an answer, not an exception
    Object amount = result.result().getSingleEntry();
}
```

`loadDecisionsFromString` gives every decision of a file; `Evaluation` also says which rules matched
(`matchedRules()`) and what the tables on the way gave (`resultsOf(decision)`). A file that is not
FEEL throughout is refused with `DmnSafety.NonFeelExpressionException`.

### Test cases in YAML

Each `fee.dmn` has its cases in `fee.yaml`: one block per decision, a `scenario` column, the values
the cases supply, and `=> name` columns for the results they expect (`~` expects that no rule
matches; several matched rules are expected as a list, `[A, B]`):

```yaml
tests:
  - decision: FeeCode
    columns: [scenario,                  country, market, amount,  "=> feeCode", "=> feeCalculatorId"]
    rows:
      - [large US main-market trade,     US,      NYSE,   2000000, US-LRG,       TIERED]
      - [London pays stamp duty,         GB,      LSE,    10000,   UK-STAMP,     STAMP]
```

A block that supplies every result of a table on the way cuts the chain there and tests what follows
alone; one that supplies none of them runs the whole chain (supplying only some is an error). The same
runner (`testspec.CaseRunner`) serves the editor, the release gate and JUnit:

```java
class RuleTest {
    @TestFactory
    Stream<DynamicTest> rules() throws Exception {
        return DmnYamlTestFactory.from(Paths.get("src/test/resources/rules"));   // every *.dmn with its *.yaml
    }
}
```

## Demo with Docker

`docker compose up --build` starts dev and prod, which meet only in one git remote. dev authors,
tests, tags releases and tries rules. prod changes nothing: it shows what runs and any commit, runs
tests and tries values, and deploys release tags — every other write is refused with
403 (`DeployOnlyGuard`), and it only reads the git remote.

| | dev | prod |
|---|---|---|
| UI | http://localhost:7080 (as alice) | http://localhost:7081 (as carol, deploy only) |
| brokers | `kafka-dev:9092` (host: `localhost:19092`) | `kafka-prod:9092` (host: `localhost:29092`) |
| topics | `dmn-emea-street-dev`, `dmn-amer-street-dev` | `dmn-emea-street-prod`, `dmn-amer-street-prod` |
| drafts | can be tried here | not allowed |

Each instance is configured by plain environment variables (see `docker/entrypoint.sh`):
`RULES_ENV` (tier), `RULES_ROLE` (author | deployer), `RULES_ALLOW_DRAFT`, `KAFKA_BOOTSTRAP`,
`RULES_APPS` (`name=file,file[@topic] …`), `RULES_TOPIC_TEMPLATE` (default `dmn-{app}-{env}`),
`KAFKA_PROPERTIES` (extra client settings, one `key=value` per line), `GIT_REMOTE_URL`, `GIT_USER`,
`GIT_TOKEN`, `RULES_USER`. The entrypoint hands them to the service in a file only the service can
read, never as command-line arguments, and the service runs as the unprivileged user `rules`.
Both applications read one domain, `fee`, with two tables: Fee Code (country, market and amount
give a fee code and the calculator to use) and Fee Calculator (the fee amount from the calculator and
the amount), plus their test cases. The shared git repository is seeded with it on first start from
`docker/seed` (`docker/seed.sh`); put other `dmn/*.dmn` and `yaml/*.yaml` files there to start
with different rules. The topics are created compacted with one partition by `docker/create-topics.sh`. Set `RULES_APPS`
in a `.env` file to change the applications for both tiers; `docker compose down -v` starts afresh.
The host ports are variables too (`DEV_PORT`, `PROD_PORT`, `KAFKA_DEV_PORT`, `KAFKA_PROD_PORT`, and
`RULES_IMAGE` for the image's name), so a second stack can run beside this one under another `-p`.

How a deploy lands on an application's topic, and what an application must do to run the rules from
it, is in [docs/consuming-rules.md](docs/consuming-rules.md), with a Java 8 reference client in
`docs/client-example` (`./gradlew -p docs/client-example run` follows the demo's dev topic).

## End-to-end check before a release

`e2e/run.sh` builds the image from the working tree and starts a fresh dev + prod stack beside the
demo (project `camunda-e2e`, UIs on :7180 and :7181, its own git remote, brokers and volumes — the
demo is not touched). It then drives the life of a rule through the UI in headless Chrome
(`e2e/lifecycle.mjs`): start a work space, change a result and add a rule, see a test fail and fix
it, save, ask History for the cell (and check that clicking other cells reads nothing), commit, publish a draft, merge into main, create `release/1.0`,
tag `v1.0.0`, deploy it on dev, then deploy it on prod and open its history there. Each step is
checked where it lands — the remote repository, the topics, the API — and any page error, console
error or failed request fails the run. `e2e/layout.mjs` then opens every screen at 1440, 1024 and
768 px wide and fails on a page that scrolls sideways, text cut off without an ellipsis, a control
covered by another or without a name, or an action whose label wraps.

```bash
e2e/run.sh                 # screenshots and results in e2e/out; the stack is removed afterwards
KEEP=1 e2e/run.sh          # leaves it up to look around
```

Needs Docker, Node and Google Chrome (`CHROME=/path/to/chrome` for another location). The stack's
assistant points at Ollama on this machine so that its button and drawer are checked too; nothing is
asked of it, so no model has to be running (`ASSISTANT_URL=` turns it off and skips that screen).

## History, at any grain

**History** on a table (in a work space, or opened at any commit) shows beside the grid the commits
that changed one thing, newest first, each with its author, date and the value before and after:

| level | what it shows | shown per commit |
|---|---|---|
| Cell | one rule's one condition or result | `"US-MAIN"` → `"US-NMS"` |
| Rule | every cell of that rule, its note, its place among the rules | the cells that changed |
| Column | the column's heading and its cell in every rule | each rule's cell that changed |
| Table | everything in the table | each rule that changed, hit policy, columns |
| Domain | every table and the test cases | the same, per table, and whether the tests changed |

It is read only on request: opening it shows the cell picked in the grid (or the table, with none
picked), and after that only a level pressed or **Show the history of …** for a newly picked cell
reads again — clicking about the grid to edit it reads nothing, and the panel keeps what it shows,
outlined in the grid. In a work space, saved but uncommitted changes come first. Identity is the DMN id, which the editor keeps, so a rule is the
same rule however it is edited or moved; a rule that only shifted because another came or went did
not move. A merge that only brought a change in — a landing, a pull — is not listed: the commit that
made the change is, under its own author. A merge is listed only when it produced something neither
side had.

```
GET /api/history?domain=fee&ws=feature/alice/x&decision=FeeCode&rule=FeeCode_r2&column=FeeCode_out_feeCode
GET /api/history?domain=fee&rev=v1.1.0&decision=FeeCode          # a table, up to a version
```

## Assistant (Qwen)

The **Assistant** button in the top band opens a side panel about the screen that is open. It
answers questions (how to deploy here, where a commit goes, tag or release branch, what a rule does),
and does things for the person — **one action at a time, each shown as a card the person confirms**;
nothing happens until they press its button, which runs the same code as the screen's own button:

| screen | actions |
|---|---|
| every screen | press one of its bottom-bar buttons (Save, Run the tests, Merge…); open another screen |
| an application | deploy a tag; redeploy what runs; put the last release back; start a work space from what runs |
| Releases | tag a release branch's newest commit; create a release branch from main or a release branch |
| Commit changes | commit, with a message (or only put the message in the box) |
| Try in dev | publish the work space to an application |
| a domain's tables | add a rule; add a test case; change one cell; remove one rule (on screen, unsaved, in blue) |

Also:
- **Review my changes** (work space, commit, test, merge screens): the app reviews the uncommitted
  changes — or, with none, the commits not yet merged — rule by rule: what changed, test cases that
  fail, new or changed rules no test case reaches, and new or changed rules that never apply (an
  earlier rule takes their cases under first-match) or overlap another (under unique). The findings
  are shown as they are; the model only sums them up.
- **Write it for me** next to the commit message: the model writes the first line from what changed;
  the app lists the exact changes and the test result under it, and keeps what the person had written
  as the why.
- **DMN syntax** on a table: the cheat sheet — 153 entries in four tabs with a filter, every example
  run on this engine (Camunda 7.17, FEEL 1.13), and what it refuses or quietly gets wrong.

It talks to any server with the OpenAI chat-completions API (vLLM, llama.cpp, Ollama, LM Studio)
running Qwen; without a URL there is no assistant and no button.

| setting | env (docker) | |
|---|---|---|
| `dmn.assistant.url` | `ASSISTANT_URL` | e.g. `http://qwen:8000/v1` (`/chat/completions` is added) |
| `dmn.assistant.model` | `ASSISTANT_MODEL` | the model's name on that server, default `qwen2.5:7b` |
| `dmn.assistant.api-key` | `ASSISTANT_KEY` | sent as a bearer token, if the server wants one |
| `dmn.assistant.timeout-seconds` | | default 120 |
| `dmn.assistant.instructions-dir` | | a folder whose files replace the built-in instructions of the same name, re-read on every question |

How the model is kept to its job (`backend/.../assistant`, `controller/AssistantController`):

- **Instructions live on the server** (`backend/src/main/resources/assistant`): `system.md` (what the
  app is, how to answer), one guide per screen in `pages/`, `format.md` (the reply), `actions.md`
  (one section per action — a screen's prompt holds only the actions that screen allows), and on a
  table's screen `table-proposals.md` and `feel.md` (verified FEEL). A screen sends facts, never
  instructions; its one-sentence situation (`now`) and the lines of any rule the question names go
  with the question.
- **Actions are enforced, not only asked for** (`Actions`, `ProposalCheck`): an action the screen does
  not have is dropped; every action is checked against what the screen shows (the tag exists, the
  version is free, the button can be pressed, the branch's newest commit is the one shown). Every
  cell of a rule is evaluated by the engine, names that do not exist are refused (the engine reads
  `JP-LRG` as JP minus LRG and quietly gives nothing), and a new rule is placed in the table and run:
  under first-match one an earlier rule shadows is refused, under unique one that overlaps another. A
  test case is run and says what it gives today and which rule it reaches. What is refused goes back
  to the model with the reasons, up to twice.
- **The person confirms**: the card says what will happen in the app's words; destructive ones
  (deploy, tag, publish, put back) are marked. When confirmed, the screen checks once more that
  nothing moved since (the cell is still what the card showed, the branch's newest commit is the same).

To see exactly what the model is told and says:
`logging.level.limitium.art.camunda.backend.controller.AssistantController=DEBUG` and
`logging.level.limitium.art.camunda.backend.assistant.ChatModel=DEBUG`.

In the demo, with Ollama on the host (`ollama pull qwen2.5:7b`, served with `OLLAMA_CONTEXT_LENGTH=16384`
— the table screen's instructions are about 5,000 tokens):

    ASSISTANT_URL=http://host.docker.internal:11434/v1 docker compose up -d
