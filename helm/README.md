# camunda-eval on Kubernetes

One chart for every tier, and one values file per tier on top of it, in the same shape as
grafascope's `values/<env>.yaml`, without the umbrella releases and subcharts. A camunda-eval
instance is a single service, so it gets a single chart.

```
helm/
  camunda-eval/          the chart: the defaults shared by every tier (values.yaml) and the templates
  values/
    dev.yaml             authoring, releases, and drafts tried on dev; for now alone (no git server, no Kafka)
    stg.yaml             deploys release tags only
    prod.yaml            deploys release tags only
  deploy.sh              install or upgrade one tier
```

## Deploy

```sh
helm/deploy.sh dev                                          # namespace and release: camunda-eval
helm/deploy.sh prod --kube-context prod --dry-run=server    # any helm flag can follow
NAMESPACE=rules helm/deploy.sh stg
```

`deploy.sh` runs `helm upgrade --install camunda-eval helm/camunda-eval -f helm/values/<env>.yaml --wait`.
`make helm-check` lints the chart and renders it for every file in `values/`.

## dev first, on its own

dev starts without a git server and without Kafka:
- **The rules repository lives on dev's volume.** It is the only copy, so the chart refuses to
  render with `persistence.enabled: false` while `git.remoteUrl` is blank, and the PVC is kept on
  uninstall.
- **Nothing is deployed.** The Applications screen is empty, and authoring, testing, merging and
  release tags all work.

Before `helm/deploy.sh dev`, only the image is needed:
1. Push the image to a registry the dev cluster pulls from. Build it for the cluster's architecture:
   `make image` on an Apple-silicon Mac builds arm64, while most clusters run amd64.

   ```sh
   docker buildx build --platform linux/amd64 -t <registry>/camunda-eval:<tag> --push .
   ```
2. Set `image.registry` and `image.tag` in `values/dev.yaml`.

No secret is needed yet. The route uses the gateway's listener host names, under `/camunda-eval/`.

**Adding them later:**
- **Git server.** Create an empty repository and uncomment `git.remoteUrl` and `secret` in
  `values/dev.yaml`, with `GIT_USER` and `GIT_TOKEN` in the secret. The first sync sends it
  everything made on dev: `main`, the release branches and tags, and every work space.
- **Kafka.** Uncomment `kafka.bootstrap` and `kafka.apps`, with `KAFKA_PROPERTIES` in the secret,
  after the topics exist (step 3 below).

## Before a tier's first deploy with git and Kafka

1. **Fill in the `set:` lines** in `values/<env>.yaml`: the image registry and tag, the brokers, the
   applications and their rule files, the git remote, and the gateway and host name. The values there
   now are placeholders (`*.example.internal`).
2. **Make the secret** the values file names (`camunda-eval-env`). Each key becomes an environment
   variable:

   ```sh
   kubectl -n camunda-eval create secret generic camunda-eval-env \
     --from-literal=GIT_USER=svc-rules \
     --from-literal=GIT_TOKEN=... \
     --from-file=KAFKA_PROPERTIES=kafka-dev.properties     # one key=value per line: security.protocol, sasl.*
   ```

   Add `ASSISTANT_KEY` if the assistant's server needs a token. To have the chart make the secret
   instead, use `secret.values` (with `existingSecret` blank) and pass it with `-f` from outside git.
   A change to an existing secret takes effect at the next pod restart
   (`kubectl rollout restart deployment/camunda-eval`).
3. **Create the topics** `dmn-<app>-<tier>`, each compacted with one partition. camunda-eval never
   creates one. With ACLs, the service's principal needs Write on each topic and on the transactional
   id `camunda-eval-<topic>`. See [docs/consuming-rules.md](../docs/consuming-rules.md).
4. **Set identity at the gateway.** The service takes the user from `X-Forwarded-User`
   (`auth.userHeader`) and refuses an API request without it. Whatever authenticates people in front
   of the route (an OIDC filter, oauth2-proxy) must set this header and drop any value a client sends.
   The NetworkPolicy, on in every tier's values, admits only the gateway's namespace, so nothing else
   can reach the pod and claim to be someone.

The git remote is reached over HTTPS with `GIT_USER` and `GIT_TOKEN`. Every tier uses the same remote.

## What differs per tier

| | dev | stg | prod |
|---|---|---|---|
| `role` | author | deployer | deployer |
| `allowDraft` (try a work space's commit) | yes | no | no |
| git remote, Kafka | not yet: alone | yes | yes |
| volume | 5Gi | 5Gi | 10Gi |
| memory request / limit | 768Mi / 1Gi | 768Mi / 1Gi | 1Gi / 1.5Gi |

Everything else comes from `camunda-eval/values.yaml`, where every setting is described. Settings
with no key there go through `extraEnv`; `dmn.git.author-email`, for example, is
`DMN_GIT_AUTHOREMAIL`.

## What the chart refuses to render

- A missing or upper-case `tier`, a `role` other than author or deployer, or a missing
  `kafka.bootstrap`.
- On prod: any role but deployer, or `auth.anonymousUser`.
- `allowDraft: true` on a deployer.
- An application without rule files, or with a name, file or topic Kafka or the entrypoint cannot take.
- Both `secret.existingSecret` and `secret.values` set, or a secret key that is not an environment
  variable name.
- A route without `parentRefs`, or a NetworkPolicy without `from`, which would admit everyone.

## The pod

- **One replica, always, with the Recreate strategy.** The instance keeps its work spaces' checkouts on
  its volume and runs the git sync timer, so a second replica would be a second writer.
- **Runs as the image's user** (uid 10001, `runAsNonRoot`) with a read-only root file system, no
  capabilities and no service account token. It writes only to the `/data` volume (`fsGroup` 10001)
  and to a `/tmp` scratch volume. `XDG_CONFIG_HOME=/tmp/.config` keeps JGit from writing under the
  read-only home. Without it, JGit logs an error on every start.
- **Probes** read Spring's liveness and readiness under `basePath`. A start may take up to 5 minutes,
  while the rules repository is cloned.
- **The route** sends `basePath` (`/camunda-eval`) to the service unchanged. The service serves the UI
  and the API under it (`BASE_URL`), so no rewrite is needed. Its request timeout is 300s, because the
  assistant may take up to 180s to answer.
- **The volume** survives `helm uninstall` (`helm.sh/resource-policy: keep`). It holds only checkouts
  and test runs. Anything already pushed to the remote is safe without it.

## Checked

On 2026-12-03:
- **Render checks.** `make helm-check` passes for dev, stg and prod, and every refusal above was
  rendered and refused.
- **The real image under the pod's constraints.** It ran under `docker run` with the environment
  rendered from `values/dev.yaml`: uid and gid 10001, read-only root, `/tmp` scratch, no
  capabilities, no new privileges, a 1 GiB limit and a group-10001 data volume.
  - Ready in 8 seconds, using 256 MiB, with no warnings or errors in the log.
  - The UI and its assets were served under `/camunda-eval/`.
  - The API answered 401 without the identity header and 200 with it.
  - A work space was created, and its branch reached the remote.
- **prod's environment.** It started as a deployer and refused authoring (`DEPLOY_ONLY`).

On 2026-12-03, dev as `values/dev.yaml` now renders it, with no remote and no Kafka. It ran on
`camunda-eval:local` under the same constraints:
- ready in 7 seconds, using 244 MiB;
- the only warning was "no applications configured";
- two work spaces were created and were still there after a restart on the same volume;
- with an empty git repository then set as the remote, the first sync sent it `main`, both
  work-space branches and their records.

The image's entrypoint still writes the same settings for the demo's dev and prod as before this
change.

Not checked yet: an install on a real cluster, so the HTTPRoute, the NetworkPolicy and the PVC have
not been seen by an API server.
