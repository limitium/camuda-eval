# Consuming deployed rules

For the teams whose applications run the rules camunda-eval deploys. The application's Kafka
topic is the whole interface. It holds everything a client needs, and nothing else is needed:
no calls to camunda-eval's API, no git, no copies of the rules shipped with the application.

A working client that follows every rule below is in [`client-example`](client-example)
(`RuleFeed`, about 300 lines, Java 8).

## How a deploy reaches the topic

Each tier (dev, stg, prod) runs its own camunda-eval instance. Each instance is configured with the
applications it deploys to: the application's name, the rule files it reads, and its topic. An
instance writes only to its own topics. If another instance declares the same topic, deploying is
refused.

- **What can be deployed.** A release tag (`v1.0.0`) on any tier. A draft (the last commit of a
  work space) only where the instance allows drafts: dev in the demo, never prod.
- **The tests come first.** Every test at the commit being deployed must pass, or nothing is sent.
- **So does the topic.** It must exist, have one partition and be compacted, and no other instance
  may declare it (or have a declaration that cannot be read); otherwise nothing is sent
  (`TOPIC_NOT_READY`, `NOT_EXCLUSIVE`, `EXCLUSIVITY_UNKNOWN`). camunda-eval never creates a topic.
- **Then, for the application, in this order:**
  1. one record per rule file the application reads, all from that one commit;
  2. a stop record (a key with no value) for each file on the topic the application no longer
     reads.

  All of it is **one Kafka transaction** (transactional id `camunda-eval-<topic>`), sent with
  `acks=all`: a client reading committed records sees every record of a deploy at once, or none of
  it. The deploy is reported done only when the transaction is committed.
- **Redeploy** sends the same version again: same commit, new `publishedAt`. **Put back** deploys
  the application's last release tag again (to undo a draft).
- **A deploy that fails** is aborted, so no committed record of it exists, and the failure is reported
  to the person deploying; redeploying repeats it. A deploy left open by an instance that died is
  aborted by the next deploy to the topic.
- **The topic is the record of what runs.** camunda-eval keeps no list of its own. The Applications
  screen and its history are read back from the topic every time.

## The topic

| | |
|---|---|
| name | `dmn-<application>-<tier>`, e.g. `dmn-emea-street-prod`. An instance can name another (`RULES_APPS=name=files@topic`, `RULES_TOPIC_TEMPLATE`) |
| partitions | 1, so the records have one order |
| `cleanup.policy` | `compact`: the newest record per file is kept, and nothing expires with time |
| created by | whoever runs the brokers, before the first deploy (the demo uses `docker/create-topics.sh`). camunda-eval shows a problem if the topic has more than one partition or is not compacted |
| written by | that tier's camunda-eval instance only. On a cluster with ACLs its principal needs Write on the topic and on the transactional id `camunda-eval-<topic>` |
| read by | every replica of the application on that tier |

## A record

- **Key:** the rule file's name, UTF-8. `fee` is `dmn/fee.dmn`.
- **Value:** the envelope as UTF-8 JSON, or no value (a tombstone), meaning the application no longer
  runs that file.
- **Headers:** none. The timestamp is the broker's create time.

The envelope, as it was published by the demo's dev instance:

```json
{
  "name": "fee",
  "dmnXml": "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" …",
  "commit": "8c2f9cd426ea980fc775da4a50d0b9029891a886",
  "release": "v1.0.0",
  "line": "release/1.0",
  "workspace": null,
  "owner": null,
  "baseline": null,
  "replaces": null,
  "publishedAt": "2026-11-30T21:41:02.101318803Z",
  "publishedBy": "alice",
  "env": "dev"
}
```

| field | |
|---|---|
| `name` | the rule file, the same as the key |
| `dmnXml` | the DMN file itself, as it is at `commit` |
| `commit` | the git commit the file is from. Every file of one deploy has the same one |
| `release` | the release tag deployed, or `null` for a draft |
| `line` | the release branch of the tag (`release/1.0`), or for a draft the branch its work space targets |
| `workspace`, `owner`, `baseline` | for a draft: the work space it came from, its owner, and what it was started from. `null` for a release |
| `replaces` | for a draft: the release tag it displaced, which "put back" deploys again. `null` for a release |
| `publishedAt` | when it was deployed (ISO-8601, UTC). Every file of one deploy has the same value |
| `publishedBy` | who deployed it |
| `env` | the tier whose camunda-eval instance deployed it |

## What a client must do

1. **Read the whole topic from the beginning, on every start, committed records only.** Assign the
   topic's partitions, seek to the beginning and set `isolation.level=read_committed`. Use no
   `group.id` and never commit offsets. The compacted topic *is* the state.
   Replicas that share a consumer group split the topic between them, and with one partition only
   one replica would get any rules. A client that resumes from a saved offset can miss a stop
   record that compaction has since removed (after `delete.retention.ms`, 24 hours by default).
2. **Fold the records by key.** A value means "this file, at this version". No value means "this file
   no longer runs". Ignore a record without a key.
3. **Read to the end before switching for the first time.** Take the end offset when you start, and
   apply nothing until you reach it. Otherwise an older deploy further back in the topic runs for a
   moment.
4. **Switch only to a whole deploy.** A whole deploy means:
   - every file your code evaluates is there;
   - all files are at one `commit`;
   - every `env` is your tier;
   - every record reads as an envelope;
   - every decision parses.

   If any of these fails, keep running what you run and report why. Reading committed records, a
   deploy is never seen in part, so files at two commits mean something wrote to the topic outside
   a deploy; camunda-eval then shows the application as not in step, and a redeploy fixes it.
5. **Swap the whole set at once.** Keep one reference to an immutable, parsed rule set. A request
   takes it once and evaluates everything against it, so no request ever sees two deploys.
6. **Take no traffic until the first whole deploy is loaded.** Make it your readiness check. Do not
   ship a copy of the rules in the application as a fallback: it would run rules nobody deployed to
   this tier.
7. **Evaluate with camunda-eval's evaluator library** (`evaluator/`, Java 8). It runs the engine and
   version the tests passed on before the deploy was allowed (Camunda DMN 7.17), so it answers every
   tested row the same way, and it runs FEEL only: a file naming another expression language (JUEL,
   a script engine) is refused, because those can run arbitrary code inside your application. If you
   use Camunda's engine directly instead, refuse such files yourself and build the engine with JUEL
   and scripting switched off (see `DmnSafety` for both).
8. **Ignore fields you do not know.** The envelope may gain fields.
9. **Report what runs.** On every switch, log and expose the release (or "draft"), commit, files and
   `publishedAt` in health or metrics, so they can be compared with the Applications screen. Alarm
   when a refusal from rule 4 lasts.
10. **On prod you may also refuse drafts** (`release` is `null`). camunda-eval's prod instance never
    deploys one, so a draft there means a topic is wired wrong.

Never write to the topic, never read another tier's topic, and never fetch rules from camunda-eval's
HTTP API.

## Evaluating

- **Address a decision by file and decision id**, e.g. `fee` / `FeeCalculator`. The id is the
  `<decision id>` in the DMN. The decisions it requires in the same file run too.
- **Variables** are named after the tables' input expressions (`country`, `market`, `amount`, `qty`
  in the demo). Pass numbers as Java numbers, not strings.
- **Results** come as an `Evaluation`; `result()` is Camunda's `DmnDecisionResult`.
  - For a single-hit table (FIRST, UNIQUE, ANY), use `result().getSingleResult()` or `getSingleEntry()`.
  - For COLLECT, RULE ORDER and OUTPUT ORDER, use `result().getResultList()`, in rule order.
  - **No rule matched** is `matched() == false` with an empty result list. This is an answer, not an
    error (the tests write it as `~`), and your code must handle it.
  - A UNIQUE table where several rules match throws `DmnHitPolicyViolationException`, naming them.
- **One parsed rule set serves every thread.** Checked: 16 threads × 20,000 trades priced against one
  shared set, 0 wrong answers.
- **Warnings at parse time.** The demo's tables declare `typeRef="number"`, which engine 7.17 does not
  convert, so parsing logs `DMN-01006 Unsupported type 'number'`. Values pass through as given,
  exactly as in camunda-eval's tests.
- **Nothing is logged per evaluation.** `Evaluation.toJson()` gives what was evaluated and which
  rules matched, when you want it; at DEBUG the library logs it itself. Inputs may be personal data,
  so keep that off in production.

## Dependencies (Java 8)

```groovy
implementation 'limitium.art.camunda:evaluator:1.0-SNAPSHOT'   // from your artifact repository
implementation 'org.apache.kafka:kafka-clients:3.6.1'          // 3.x: 4.0 needs Java 11
implementation 'com.fasterxml.jackson.core:jackson-databind:2.17.1'
```

The evaluator brings Camunda DMN 7.17 without `com.lihaoyi:fastparse_2.13`. That jar comes with
`feel-engine`'s POM although its shaded jar carries its own copy; when the plain one comes first on
the classpath, every FEEL expression fails with `NoSuchMethodError: fastparse.ParserInputSource…`.
If you depend on `camunda-engine-dmn` directly, exclude `com.lihaoyi` yourself.

## The reference client

[`client-example/src/main/java/example/RuleFeed.java`](client-example/src/main/java/example/RuleFeed.java)
does all of the above:

```java
Properties kafka = new Properties();
kafka.put("bootstrap.servers", "kafka-prod:9093");      // plus security.protocol, sasl.* as the brokers need
RuleFeed feed = new RuleFeed(kafka, "dmn-emea-street-prod", "prod", Collections.singleton("fee")).start();

feed.ready();                                           // readiness: a whole deploy is loaded
feed.status();                                          // health: "running v1.0.0 at 8c2f9cd (fee), deployed …"
                                                        //   or "still running …: the files are at 2 commits: …"
RuleFeed.RuleSet rules = feed.rules();                  // once per request
Evaluation fee = rules.evaluate("fee", "FeeCalculator", trade);
feed.close();                                           // on shutdown
```

Run it against the demo. It follows the topic and prices one trade each time what runs changes:

```sh
./gradlew -p docs/client-example run                                              # dev, emea-street
./gradlew -p docs/client-example run --args='localhost:29092 dmn-emea-street-prod prod'
```

It was checked on a fresh `camunda-e2e` stack (2026-11-30):

- it priced the trade as the tests expect (US-LRG, TIERED, 700);
- it switched when a draft was published and again when `v1.0.0` was put back;
- it kept `v1.0.0` running while records sat at two commits, came from the prod tier, or could not be
  read;
- it picked up a file deployed in step and dropped it at its stop record;
- restarted over all of that, it went straight to the final state.

Run again on 2026-12-02, after deploys became transactions, against the topics a full e2e run left:
it loaded `v1.0.0` on dev and on prod and priced the trade the same, and pointed at prod's topic as
a dev client it refused to run anything ("deployed by the prod instance, and this is dev").
