# Observability

**Status:** Slice 1 done and merged to `master` (`11ef061`); Slice 2 done and merged to `master` (2026-12-07, merge "Merge observability-slice-2"); Slice 3 merged to `master` (2027-01-01, merge "Merge observability-slice-3"), with brick 14's tests still to write. Drafted 2026-11-28 after a read of the code on
`master` (`f549e33`), then checked against the code and the library jars the same day
and revised: the broker is watched too, logs move to the host's journal and get a GUI
(Dozzle), the cost and failure counts were corrected, and a memory budget was added.
2026-11-29: Dozzle moved from brick 2 to brick 1, so containers can be stopped and
restarted from a GUI before anything else lands.
The Decisions below are proposals until Varad confirms them. Next: brick 14's
tests (14a, the counters).
Decisions are made in a separate session from the building: a
brick that needs one this plan doesn't make stops there, and the question goes to Open
questions.
**Branch:** production-hardening (Slice 1); observability-slice-2 (Slice 2); observability-slice-3 (Slice 3)
**Started:** 2026-11-28

## Goal

Three questions get answered without anyone reading logs by hand. **Is it up?** When the
site, a service, a container, the Kafka broker or the box gets into trouble, a
notification arrives.
**What happened to this file?** One upload is one trace in Tempo, from the gateway
through ingestion and media to rag, with every chunk's model calls as spans, and every
log line carries its trace id. **What does it cost, and where does it fail?** One
dashboard shows model calls, latency, errors and spend, per model, per day and per
completed file; another shows how files finish and which exceptions each Kafka boundary
sees.

This is the step the failure-boundaries work prepared for (ADR-0014): every failure
already ends in one ERROR line at a named boundary, with its ids in MDC. This plan makes
those failures countable and traceable.

## Not doing

- **Loki, and JSON log lines.** Logs stay on the box, in the host's journal, each line
  with its trace id (brick 12). On one box, `journalctl` and `grep` find a trace's
  lines; JSON lines pay off only once something indexes them.
- **Removing signed URLs from INFO lines.** Carried over unchanged from
  failure-boundaries' Not doing: it matters once logs leave the machine, and this plan
  keeps them on it. What this plan does promise is in Decisions: no signed URL on a span
  or a metric tag.
- **An OpenTelemetry Collector.** Each service sends traces straight to Tempo. A
  collector earns its place with tail sampling, fan-out or a second backend, and none of
  those exist.
- **The OpenTelemetry Java agent.** Zero code, but it hides the context propagation
  that bricks 7–10 build by hand, and that is the part worth understanding: it is where
  a trace breaks. It is also a second instrumentation model next to Micrometer
  Observation, which Spring MVC, Spring Kafka, `RestClient` and Spring AI already speak,
  and it costs memory in four JVMs.
- **Spans for Postgres queries and GCS calls.** Their time shows inside the span that
  made them. More instrumentation for detail nobody has asked for yet.
- **Exceptions on HTTP spans, if they don't appear by themselves.** Both
  `ApiExceptionHandler`s answer the exception. If the HTTP span then shows the 500
  without it, recording it means changing both copies, which is failure-boundaries'
  trigger for extracting them (brick 9 there). Not worth it: the boundary's one ERROR
  line has the exception, and from Slice 2 on it carries the trace id.
- **The `/api/v1/chats` endpoints** (`ChatController`, `ChatService`,
  `VertexAnswerGenerator`). Deprecated, and the frontend doesn't call them. They get the
  automatic HTTP span and nothing more.
- **Moving vision onto Spring AI.** It would get Spring AI's observations for free, but
  it changes the pipeline's critical path, and that needs its own evidence (five runs).
  Vision gets a hand-written observation (brick 10).
- **Frontend tracing and browser monitoring.** The frontend's coverage is the uptime
  monitor on the site root (brick 1).
- **Per-user cost, quotas and rate limits.** Deferred in media-playback's Not doing. The
  spend alert (brick 16) tells you; it doesn't stop anyone.
- **Retries, backoff, dead-letter topics.** ADR-0014 still defers them. This plan
  produces the evidence that ADR waits for (brick 14); deciding is separate.
- **Exemplars, SLOs, error budgets, burn-rate alerts.** There is no traffic to set
  objectives against yet.
- **Alertmanager.** Grafana's own alerting covers a handful of rules and one contact
  point.
- **Portainer.** Dozzle covers logs and start, stop and restart (brick 1) in a fraction
  of the memory. Portainer's stack editor would also let a container's config drift
  from the repo.
- **Exporters for Postgres and Redis.** Container metrics cover their memory and
  restarts.
- **The broker's own metrics (disk, CPU, memory, messages in).** Aiven's free tier has
  no Prometheus integration (checked 2026-11-29, brick 4). The broker is watched from
  outside by UptimeRobot's port monitor (brick 1) and from inside by the services'
  Kafka connections (brick 5). Its disk filling up goes unseen until produces fail and
  the boundaries log it. Revisit on a paid Aiven plan or on Redpanda (parked).
- **Tracing the login user sync over gRPC.** If Spring gRPC instruments it once a
  registry exists, fine. Not checked, not a DoD.
- **Docker healthchecks.** They feed `depends_on` ordering, not alerts. Prometheus and
  the uptime monitor do the noticing.
- **Counting rejected uploads.** Rejected means the user's input was bad and the
  pipeline did its job (`CONTEXT.md`). The glass box and the log show it.
- **Backups or high availability for the stack itself.** If the box dies, the uptime
  monitor still says so. Losing the metrics history with it is acceptable.
- **A staging server, a separate prod branch, or images built in CI.** One box, one
  person, and deploys by hand: merging to `master` deploys nothing until `deploy.sh`
  runs. The box runs the working branch while a box check runs (Decisions). Worth
  revisiting with a second person or a second server.

## Decisions

- **Which stack** — Prometheus, Grafana and Tempo, self-hosted on the box, arm64 images.
  The usual open-source set: no new account or bill, Grafana reads both Prometheus and
  Tempo, and each is one container on the box next to the services it watches.
- **What order** — Dozzle first: it is the tool every later box check uses to stop and
  start containers. Then infra (uptime, host, containers, alerts), then traces, then
  app dashboards and cost. The worst outage so far, fail2ban banning Cloudflare for 17
  days (`deploy.sh`, `nginx/cortex.conf`), never reached the services, so nothing inside
  them could have seen it. Cost rides inside this plan, not after it: once a metrics
  registry exists, spend per model is a few counters away.
- **How code is instrumented** — through Micrometer Observation: one observation is
  both a metric and a span. Spring MVC, `RestClient`, Spring Kafka and Spring AI already
  emit observations once a registry and a tracer are present. Hand-written ones only
  where nothing emits one: vision's raw `genai` call, the media job and its stages.
- **How traces leave a service** — OTLP, straight to Tempo. The endpoint is set per
  environment: `localhost` in dev, the `tempo` container in prod.
- **How much is sampled** — everything (`management.tracing.sampling.probability` =
  1.0). A handful of files a day. Boot's default is 10%, which would fail "one upload is
  one trace" nine times in ten. Except `/actuator/**`: Prometheus's scrapes and
  UptimeRobot's polls would otherwise be thousands of empty traces a day (brick 6).
- **How a trace crosses threads** — the way MDC does. `BackgroundTask` carries it into
  every fire-and-forget task. The tasks that are waited for carry it explicitly:
  media's watcher and dispatcher (`FutureTask`s on raw virtual threads, ADR-0014
  2026-10-16) and rag's `OrchestrationService` executor. `SearchService`'s executor
  needs nothing: it runs two Postgres queries, which get no span (Not doing), and the
  search's embedding call runs on the caller's thread. The standard tool is Micrometer
  Context Propagation: capture a snapshot on the caller's thread, restore it in the
  task. That is the shape `BackgroundTask` already uses for MDC.
- **Where spans are opened** — in the services, where an `ObservationRegistry` can be
  injected. `cortex-common` carries trace context but holds no beans and no registry
  (ADR-0014, 2026-10-12).
- **What goes on metrics, what on spans** — ids (`fileId`, `chunkId`,
  `conversationId`, `userId`) on spans and in logs, never as metric tags: each distinct
  value is a new time series. No signed URL on either. An exception event on a span
  carries what the log line carries, and stays on the box like the logs.
- **The cost of one file** — read off its trace: each model-call span carries its token
  counts. Metrics give the totals: spend per model per day, and the average per
  completed file.
- **Where pipeline numbers come from** — Prometheus. Files completed and failed are
  counted in ingestion: the completion check (`PipelineEventsService`), the only place a
  file becomes `COMPLETED`, and the sweep's `markCleaned`, the only place a failed file
  becomes `FAILED` (ADR-0016). Two limits, accepted because one place beats
  `markForCleanup`'s four callers in three services: a failure counts when the sweep
  cleans the file, 45 minutes or more after it failed (rule 2 waits for that much
  silence), and a failed file that is deleted first never counts. Grafana does not
  read Postgres. That would put database credentials in Grafana, needs a read-only role
  that a rebuild doesn't recreate, couples panels to a schema ingestion owns, and walks
  into the `created_at` zone trap (finding 2026-11-23). psql and Adminer stay the tools
  for digging into one file.
- **Who can reach the UIs** — Varad, through an SSH tunnel. Grafana and Dozzle are
  bound to `127.0.0.1`, like Adminer; Prometheus and Tempo aren't published at all. No
  public route and no new login page on the internet. Grafana's admin password comes
  from `.env`. Dozzle holds the Docker socket, which is root on the box: the tunnel is
  its only door.
- **What stays public** — only `/actuator/health`, which the uptime monitor polls.
  nginx's `actuator` route narrows to that one path. The services keep permitting
  `/actuator/**`, because Prometheus scrapes them inside the Docker network; their ports
  aren't published, so nginx is the only way in from outside. Postgres's port stops
  being published too (brick 3): Adminer reaches it from inside, and nothing else needs
  it.
- **Where the stack runs** — prod runs all of it. Dev runs only Tempo and Grafana:
  Slice 2 is built against the local Kafka and the hand-called webhook, and the rest
  watches the box, so it only means something there. A DoD that needs a metric in dev
  reads the service's `/actuator/prometheus` directly.
- **How it is configured** — from the repo. Datasources, dashboards, alert rules and the
  contact point are provisioned files, so a rebuild reproduces them (the same rule as
  `swag/jail.local`). Images pinned to versions. Each tool's config lives in its own
  top-level directory, as `nginx/` and `swag/` do (`prometheus/`, `grafana/`, `tempo/`).
  Config mounted as directories, never single files: `git pull` replaces a file, and a
  single-file bind mount keeps the old one until the container restarts
  (`nginx/cortex.conf` is one; it works because `deploy.sh` restarts swag). A changed
  config needs a container restart; `up -d` doesn't notice a changed mounted file, so
  `deploy.sh` recreates these containers too (recreate, not restart: a restart fires the
  restart alert). Prometheus and Tempo keep their data in named volumes, or every
  recreate wipes the history. Grafana does too: its database holds the alert states,
  and without it a deploy forgets firing alerts, which then never send their resolved
  email (seen 2026-11-30). Tempo keeps traces for 7 days, set
  in its config; brick 12 makes the logs reach back further.
- **Alerts** — Grafana-managed rules and one contact point. Few rules, each with
  something to do when it fires. The contact point is email, where UptimeRobot's alerts
  already arrive (brick 1), so every alarm lands in one inbox. Grafana sends through
  Gmail's SMTP with a Gmail app password (sends mail only, revocable, never the account
  password); the password and both addresses live in `../.env`, not in the repo.
  Decided 2026-11-29.
- **What gets a test** — logic gets a red-first test: `BackgroundTask` carrying the
  trace, the file counters, the root-cause counter. Wiring gets a live check instead, a
  trace you can see or an alert that arrives. Whether Spring Kafka copies a header is
  framework behaviour (`test-brick`: don't test it).
- **Who writes tests** — as in failure-boundaries: Claude, in a fresh session with
  `test-brick`; Varad reviews and runs them.
- **How much memory** — every container's `mem_limit` together stays within 12 GB of
  the box's 24 GB; the rest is the OS, Docker and the deploy's image builds. (The box
  predates Oracle's smaller free tier. Until 2026-11-30 this said 10 of 12 GB, with cuts
  to the frontend and gateway that needed days of data first.) Budget with the limits,
  not today's use: every JVM may grow its heap to 75% of its limit
  (`-XX:MaxRAMPercentage=75.0` in each Dockerfile). After bricks 1–5 the limits add up
  to 9.1 GB, with Postgres and Adminer unlimited; Tempo adds 512 MB in brick 6. Nothing
  is cut. Brick 4 gives Postgres 1 GB and Adminer 64 MB, and raises Grafana to 512 MB
  (77% of 256 MB with alerting on, before Slices 2 and 3 add Tempo and two dashboards):
  about 10.9 GB in all once Tempo arrives. Postgres is never the one squeezed: a
  database that hits its limit is killed, and every service fails with it. Kafka on
  Redpanda (parked) would need about 1 GB more: it fits, just.
- **When it merges** — the box deploys `master`, and a box check needs the code on the
  box. So the box runs the working branch while its checks run, and goes back to
  `master` after the merge: for that time it is the staging server. A brick checked on
  the box is committed, deployed, checked, then ticked in the next commit (as brick 1
  is ticked in brick 2's). Slice 1 merges to `master` on its own: it earns its keep the
  day it lands. Slice 2 goes to the box once, after its last brick: every Slice 2 box
  check runs then, in one sitting (Slice 2's box check), and the slice merges on its own
  (decided 2026-11-30). Slice 3 merges
  to `development` first, where CI runs, and to `master` after its Done when (decided
  2026-12-28). Meanwhile the box may run
  the branch for days (brick 15 compares a full day against billing); a fix needed on
  `master` in that time is merged into the branch.

## Open questions

None.

## Slices

### Slice 1 — know when it breaks

**When this slice is done:** a service, a container, the Kafka broker or the box in
trouble sends a notification without anyone looking, and Grafana shows the box and
every container on it.

#### 1. Dozzle, then prove the uptime monitors and add the broker — ✅

Done 2026-11-29. Dozzle on `127.0.0.1:8086->8080/tcp`, 27.66 MiB of 64 MiB with the UI
in use, `RestartCount` 0 and not OOM-killed before brick 2's commit. Restarting
`db-admin` from Dozzle works. Gateway, frontend and broker port monitors each alerted
and recovered, all by email.

Dozzle is the GUI for logs and containers. One service in `docker-compose.prod.yaml`,
a pinned arm64 image, `mem_limit` 64 MB, published on `127.0.0.1:8086` only (Adminer has 8085)
and reached through the SSH tunnel. It reads every container's log through the Docker
socket, searches it (for a trace id, from Slice 2 on), and, with actions turned on
(`DOZZLE_ENABLE_ACTIONS`), starts, stops and restarts containers. It has no login of
its own; the tunnel is its only door (Decisions). It shows the current container's
lines; older ones are in the journal (brick 12).

Then the uptime monitors, stopping and starting containers from Dozzle. No code for
this part. UptimeRobot already has two monitors. The one on
`https://cortex-media.in/actuator/health` passes only when the gateway answers through
Cloudflare and nginx with its Redis up (permitted since `547cf94`, 2026-10-03). The one
on the site root fails when the frontend is down, because nginx then answers 502; no
keyword check is needed. Nothing in the repo shows either alert was ever tested: prove
that both do. Then add a third, a port monitor on the Aiven broker's host and port (from
`KAFKA_BOOTSTRAP_SERVERS`): it says the broker accepts connections, even when the box is
down. Dozzle is committed and deployed; the brick is ticked in brick 2's commit.

**DoD:** `docker ps` shows Dozzle's port as `127.0.0.1:8086->8080/tcp`, not `0.0.0.0`:
one missing `127.0.0.1:` would leave only Oracle's cloud firewall between the internet
and a root-level GUI with no login. Through the SSH tunnel, Dozzle lists every container
with its live log, and restarting `db-admin` from it works. With the UI in use (a busy
log open and searched), `docker stats` shows it below 90% of its limit: its memory
follows use, not site traffic. Before the next commit, `docker inspect -f
'{{.RestartCount}} {{.State.OOMKilled}}'` prints `0 false`. Not "under its limit": a
container can't pass its limit, and an OOM kill shows only as a restart, which
`restart: always` makes quiet. At a quiet moment, stop `cortex-gateway` from Dozzle → the
health monitor's
alert arrives within its interval; start it → the recovery notice. The same for
`cortex-frontend` and the root monitor. The port monitor, pointed once at a
closed port, alerts; then it points back. Write down where the alerts arrived: that is
the suggested contact point for brick 5.

#### 2. Prometheus and Grafana on the box — ✅

Done 2026-11-29. Grafana on `127.0.0.1:8087`; datasource tests green,
`up{job="prometheus"}` is 1, and the provisioned `timeInterval: 15s` showed up after a
deploy (restart path proven). Prometheus 34.84 MiB of 512 MiB. Grafana 13 downloads and
runs 19 plugins at every start: at 256 MiB it sat at 94.5% with 93 PIDs and restarted
twice. Disabling all but `prometheus` and `tempo` (`GF_PLUGINS_DISABLE_PLUGINS`)
brought it to 214.2 MiB (83.7%), 33 PIDs, no restarts. Brick 4 decides whether 256 MiB
holds once dashboards and alert rules arrive.

Two services in `docker-compose.prod.yaml`, pinned arm64 images, a `mem_limit` each
like every other service, within the budget in Decisions. Prometheus scrapes itself for
now. Grafana gets its Prometheus datasource from a provisioned file and its admin
password from `.env`. The `.env` template in `deploy.sh` lists every new variable.

**DoD:** through the SSH tunnel, Grafana loads and its Prometheus datasource tests
green. `up{job="prometheus"}` is 1. Both pass brick 1's memory check: below 90% of
their limits in use, and `0 false` before the next commit. Edit the provisioned datasource file, deploy, and see the change in
Grafana: that proves the restart path, not just the first start.

#### 3. The four services expose metrics; only health stays public — ✅

Done 2026-11-29. All four services UP in Prometheus, with JVM metrics, and ingestion,
media and rag with Kafka client metrics. From outside, `/actuator/prometheus`,
`/actuator/env` and `/actuator/` answer 404, `/actuator/health` 200 `{"status":"UP"}`.
5432 refuses TCP from outside; Adminer still logs in.

Actuator is already in the gateway, ingestion, media and rag, with nothing exposed but
health. Add the Prometheus registry (`micrometer-registry-prometheus`) to each and
expose `health,prometheus` in its committed config; Prometheus scrapes them over the
Docker network, each on its own port (gateway 8080, ingestion 8081, media 8082, rag
8083). In the same commit, narrow nginx's `actuator` route to exactly
`/actuator/health`. Today nginx sends every `/actuator/` path to the gateway, which
permits all of them (`547cf94`), so exposing `prometheus` without the narrowing would
publish it. No deploy may have one without the other. Spring AI's model-call metrics
for chat and embedding start flowing here, and so do the Kafka client metrics of the
consumers and producers Boot builds: consumer lag, and each service's connections to
the broker.

Postgres's port goes too. `docker-compose.prod.yaml` publishes `5432:5432` on every
interface, a leftover from the first deploy setup (`babb26c`): Docker's own iptables
rules pass it by the host firewall, so only Oracle's cloud firewall keeps the database
off the internet. Nothing uses it: the services and Adminer reach `postgres-db` over the
Docker network. Delete the mapping. The deploy recreates the container; the data stays
in the `postgres-data` volume.

**DoD:** Prometheus's targets page shows all four services UP, `jvm_memory_used_bytes`
has a series for each, and ingestion, media and rag show Kafka client metrics. From
outside the box, `/actuator/prometheus` on the public domain answers anything but 200,
and `/actuator/health` still answers 200 with `UP`. The box's public IP doesn't answer
on 5432 (`Test-NetConnection <ip> -Port 5432` fails), and Adminer, through the tunnel,
still logs in to `postgres-db`. `mvn -B verify` green.

#### 4. Host and container metrics — ✅

Done 2026-11-30. Every container listed by name; a restart of
`cortex-rag-orchestration` showed as 1; media read 14.4% of 3 GB at rest. node-exporter
8.2 MiB of 64, cAdvisor 162.9 MiB of 256, neither restarted. Peaks over a 7–8 minute
video upload and chat questions (`max_over_time` of the working set over 2 h): media
1008 MiB (33% of 3 GB), rag 458 (30%), ingestion 422 (41%), gateway 333 (33%),
cAdvisor 172 (67%), Grafana 167 (65% of 256), Prometheus 102 (20%), Postgres 91,
frontend 42 (4%), Dozzle 41 (65%), swag 40 (16%), node-exporter 10, Adminer 8, Redis 7.
None within 10% of its limit. Postgres got 1 GB, Adminer 64 MB, Grafana 512 MB: 14
limits, 10.44 GiB, 10.94 GiB with Tempo. Also on the box, outside this repo:
`hos-trip-planner-backend-1`, 188 MiB, no limit; it uses box memory beyond the budget.

node-exporter and cAdvisor, scraped by Prometheus. cAdvisor needs host mounts and
privileges; pick a version whose image has an arm64 build. One dashboard, provisioned
from the repo: host CPU, memory and disk; per container, memory against its
`mem_limit`, restarts and OOM kills. The box's Docker uses the containerd image store
(`Storage Driver: overlayfs`), so cAdvisor reads each container from containerd's
socket, mounted next to Docker's.

The broker is left out: Aiven's free tier has no Prometheus integration (checked
2026-11-29; see Not doing). If Kafka moves to Redpanda on the box (parked), a scrape job
here and a broker row on the dashboard add it back.

Then the budget (Decisions). Nothing is cut, so there are no days of data to wait for,
and with one user an idle week shows only idle peaks. Peaks come from work, so make the
work happen: upload a 2–3 minute video with speech and ask a chat question, then read
every container's peak on the Box dashboard. Postgres gets 1 GB and Adminer 64 MB,
Grafana goes to 512 MB, and any container whose peak came within 10% of its limit goes
up too. The new limit recreates Postgres (seconds down; the data stays in its volume),
so deploy with no upload in flight.

**DoD:** every container in `docker-compose.prod.yaml` appears by name.
`docker restart cortex-rag-orchestration` shows on the restarts panel within a minute.
Media's memory reads against its 3g limit. After the upload and the chat question,
every container has a `mem_limit`, they add up to 12 GB or less with Tempo's 512 MB
counted, and no container's peak is within 10% of its limit.

#### 5. Alerts — ✅

Done 2026-11-30. Five rules provisioned, email through Gmail SMTP. Stopping
`cortex-rag-orchestration` and `db-admin` sent the down email and, on start, the
resolved one; a restart from Dozzle sent the restart email. Memory, disk and broker
rules each fired once with lowered thresholds (`2f6c937`, reverted in `12b9c02`).
Broker metric: ingestion's `kafka_consumer_connection_count` 3 → 0 with the local
Kafka stopped, and back above 0 when it started. Found on the way: recreating Grafana without a volume forgot firing
alerts, so no resolved email came; `grafana-data` fixed it, proven by a deploy while
`db-admin`'s alert fired. Grafana 198.4 MiB of 256 MiB with alerting on.

Grafana-managed rules and the contact point, provisioned from the repo. Five rules: a
service or container down for 2 minutes (a failed scrape for the four services, cAdvisor
no longer seeing it for the rest); a container restarted or OOM-killed; a container's
memory above 90% of its limit for 10 minutes; disk above 85%; a service with no
connection to the broker for 5 minutes (Boot has no Kafka health check, so
`/actuator/health` stays UP when the broker goes; the trial ending looks like this
too). Two traps: a stopped container's cAdvisor
series vanishes, and Grafana doesn't fire on a series that is gone, so compare against
the expected names; and a container without a limit has no ratio to compare.

**DoD:** `docker stop cortex-rag-orchestration` → the alert arrives within 3 minutes;
`docker start` → resolved. `docker stop db-admin` (harmless to stop) → the
container-down alert. A restart → the restart alert. The broker-connection metric is
chosen in dev: stop the local Kafka and see which client metric drops to 0. The memory,
disk and broker-connection rules each fire once with a temporarily changed threshold,
and then the threshold goes back.

### Slice 2 — follow one file

**When this slice is done:** one upload is one trace in Tempo, gateway → ingestion →
media → rag, with each chunk's vision, transcription and embedding calls as spans, and
it can be found from the file's id. A chat question is one trace too. Every log line
carries its trace id.

#### 6. Tempo, and the first hop — ✅ in dev (2026-11-30); box check at the slice's end

Tempo in both compose files, Grafana's Tempo datasource provisioned, and Grafana in the
dev compose on a port other than 3000 (Next's); in dev, Tempo publishes its OTLP port
(4318) to localhost, because the services run on the host. The tracing bridge and the
OTLP exporter (`micrometer-tracing-bridge-otel`, `opentelemetry-exporter-otlp`) in the
gateway and ingestion, sampling at 1.0. The endpoint (`management.otlp.tracing.endpoint`)
is set per environment: the localhost one in the committed `application.properties`,
the `tempo` one in `application-prod.properties`. The dev files are gitignored, so
nothing goes only there. Requests to `/actuator/**` get no observation (an
`ObservationPredicate`), or every scrape and health poll becomes a trace.

The gateway hop should need nothing: Spring Cloud Gateway MVC 4.3.4 builds its proxy
client from Boot's `RestClient.Builder`
(`GatewayServerMvcAutoConfiguration.restClientProxyExchange`), the builder that carries
the tracing customizer. The hand call is `POST /api/v1/webhook/notify-upload` on the
gateway (`:8080`); `WebhookResponsesTest` shows the body Pub/Sub sends.

**DoD:** in dev, call the webhook by hand through the gateway (Pub/Sub can't reach
localhost). One trace in Tempo holds a gateway span and an ingestion span, and
ingestion's log line for that request shows the same trace id. If the gateway hop
breaks anyway, write a finding and let the trace start at ingestion: the pipeline's own
hops (ingestion → media → rag) are still covered, and fixing the gateway hop is its own
decision. In prod, at Slice 2's box check: the Box dashboard shows no container's peak within
10% of its limit with tracing on, and a Tempo search shows no `/actuator` traces. No
day of waiting: peaks come from work (brick 4), and scrapes come every 15 seconds.

#### 7. The Kafka hop to media — ✅ in dev (2026-12-01); box check at the slice's end

Media and rag get brick 6's tracing setup: the bridge, the exporter, sampling, the
endpoint and the `/actuator` exclusion. Producer and listener observation on in
ingestion, media and rag (`spring.kafka.template.observation-enabled`,
`spring.kafka.listener.observation-enabled`). Failure-boundaries already chose this
over a listener of our own. Every service uses Boot's own `KafkaTemplate` and listener
container factory, so this is two properties per service, not code.

**DoD:** the webhook's trace now holds ingestion's send and media's listener span: one
trace, not two. In Redpanda Console (`localhost:8090`), the record on
`cortex.file.ingested.media` carries a `traceparent` header. That header is the whole
mechanism; look at it.

#### 8. The trace crosses media's threads — ✅ in dev (2026-12-01); box check at the slice's end

`BackgroundTask` carries the current observation the way it carries MDC: captured on
the caller's thread, restored in the task, and the thread's own put back afterwards
(Micrometer Context Propagation, `io.micrometer:context-propagation`, in `cortex-common`,
which still needs no registry for it). The watcher and dispatcher carry it too. They
don't go through `BackgroundTask`, so they are easy to miss, and every upload worker the
dispatcher starts would lose the trace.

**DoD:** `BackgroundTaskTest` gains, red first: a task created inside an observation
runs with that observation current, and afterwards the thread's own is back (mirroring
the MDC tests). Live, in dev: the webhook's trace holds media's `media-chunk-uploaded`
sends, and an upload worker's log line carries the trace id. `mvn -B verify` green.

#### 9. Spans worth looking at in media — ✅ in dev (2026-12-03); box check at the slice's end

An observation for the media job, and one for each of its stages as `processMedia`
actually divides them (probe, chunking, normalisation, uploads, cleanup, or whatever the
code says), with low-cardinality names. Every span carries the `fileId` as a span
attribute, so Tempo finds a file's trace from its id; MDC already holds the id wherever
these spans are made. A failure is recorded on the span it escapes from.

**DoD:** the media job's span shows its stages as children, with their durations. A job
made to fail (for example, Kafka stopped mid-chunking, failure-boundaries Done when step
4) marks its span as an error, with the exception. A Tempo search for the `fileId` finds
the trace. Media's `/actuator/prometheus` has a timer per stage, free from the same
observations.

#### 10. The Kafka hop to rag, and rag's model calls — ✅ in dev (2026-12-04); box check at the slice's end

Rag's `OrchestrationService` executor carries the trace context. Vision gets its own
observation, for latency, errors and its span. Transcription is already observed,
because `audioRestClient` is built from Boot's `RestClient.Builder`
(`AudioTranscriptionConfig`). Embedding is observed by Spring AI.

**DoD:** one upload is one trace. In dev, upload a real video with speech; a Tempo
search for its `fileId` returns exactly one trace. It spans the gateway (or ingestion,
see brick 6) → ingestion → media → rag, and every chunk has vision, transcription and
embedding spans. At Slice 2's box check, the same in prod. No screen capture for the
README (Varad, 2026-12-07).

#### 11. A chat question is one trace — ✅ in dev (2026-12-04), no code: free after brick 8; box check at the slice's end

The agent's path: `/conversations/{id}/messages` → `SseEvents.answering` (so
`BackgroundTask`) → each model round and tool call, observed by Spring AI → search's
embedding call, on the same thread. Probably free after brick 8, which would make this
brick only a check. If the rounds show up as separate traces, check this first: Spring
AI 1.1.2's Gemini stream takes its parent only from Reactor's context
(`Flux.deferContextual`), and Micrometer drops the thread's parent when it gets none
(Boot's `spring.reactor.context-propagation` switch).

**DoD:** one question in the browser → one trace, with a span per model round and per
tool call. The long silence before the answer (finding 2026-11-27) shows as the duration
of the last round's span.

#### 12. Logs outlive traces — ✅ in dev (2026-12-07); box check at the slice's end

Every log line carries `traceId` and `spanId`. Boot 3.5 adds them once a tracer is
present, in their own slot (`logging.pattern.correlation`), so the custom
`logging.pattern.level` lines don't affect them. A trace whose logs are gone is half a
trace, and json-file can't keep a log past a deploy: `deploy.sh` runs `up -d --build`,
a rebuilt service gets a new container, and Docker deletes the old container's log with
it. So every container logs to the host's journal (Docker's `journald` log driver),
which keeps lines across new containers: `journalctl CONTAINER_NAME=<name>` reads them,
and `docker logs` still reads the current container. `redis` and `swag`, which have no
rotation today, move too.

**DoD:** in dev, a log line from each of the four services shows a trace id. The rest is
on the box, at Slice 2's box check. The journal is persistent (`/var/log/journal`
exists). After a service's container is recreated, its lines from before are still in
`journalctl`. Measure the box check's hour of logs (`journalctl --since "1 hour ago" -o
export | wc -c`; `--disk-usage` grows in megabyte steps, too coarse for an hour), scale
it to 7 days, check that the journal's size cap holds that with margin, and write the
numbers here. The hour holds an upload and a chat question, more than a normal hour, so
the estimate errs high. If the cap doesn't hold it, the setting goes in the repo with a
copy step in `deploy.sh`, like `swag/jail.local`.

Measured 2026-12-07: the cap is 4.0 GB (the default, 10% of the disk up to 4 GB; no
`SystemMaxUse` set). The box check's hour, with an upload and a question, was 6 MB as
`-o export`, so 1146 MB a week; the system's own logs add about 100 MB a week (32 MB on
2026-05-26 to 1.9 GB on 2026-10-15). About 1.25 GB a week against 4 GB: the journal holds
about three weeks, so no setting goes in the repo. No lines suppressed by the rate limit.

#### Slice 2's box check — ✅ (2026-12-07)

One sitting, after brick 12 passes in dev (Decisions: When it merges). In this order:

1. On the box, `/var/log/journal` exists (brick 12). Then deploy `observability-slice-2`.
2. Upload a 2–3 minute video with speech, and ask a chat question.
3. Bricks 10 and 11, on the box: the upload is one trace, and the question is one trace.
4. Brick 12: the upload's trace id is in the `journalctl` lines of each service that logs
   during it: ingestion, media and rag. The gateway logs nothing at INFO for a request it
   passes on (only dev's Security DEBUG lines did); its part is its span.
   Recreate one service's container (`docker compose -f docker-compose.prod.yaml
   --env-file ../.env up -d --force-recreate cortex-ingestion`); its old lines are still
   there.
5. Brick 6: no `/actuator` traces, and no container's peak within 10% of its limit.
6. Brick 12: the hour's logs, scaled to 7 days, against the journal's cap. And no lines
   dropped by journald's rate limit (`journalctl -u systemd-journald | grep -i
   suppressed`): every container's log reaches it through one sender, the Docker daemon.

Then `mvn -B verify` green (CI runs nothing on pushes to `observability-slice-2`; a PR to
`master` runs it), tick this check, merge to `master`, and put the box back on `master`.

### Slice 3 — what it costs, and where it fails

**When this slice is done:** two dashboards answer "what did today cost, per model and
per completed file?" and "how do files finish, and what fails where?", and two more
alerts watch spend and failed files. The panels below are a sketch until Slices 1 and 2
have run for a few days: a panel is designed from the metric names Prometheus actually
holds, not from this list.

#### 13. Every model call reports what it consumed — ✅ (2027-01-01)

Changed 2026-12-28, after reading Spring AI's source. Chat is counted by our own counter
(`rag.gemini.tokens`), not Spring AI's metric: that one drops cached input, which costs a
tenth of normal input. Embedding is left out: Vertex sends no token count for it (seen in a
trace, 2026-12-29: `total_tokens` 0). Groq is on the free tier: its audio seconds are
counted, its price is 0. `gemini-2.5-flash` passed its listed retirement date on Vertex
(2026-10-20) and still answered as itself on 2026-12-28.

Checked 2026-12-29 with an 11-minute video (11 chunks) and one question: the counters equal
the sums on the traces. Vision used 172,815 input, 16,525 audio and 15,178 output tokens,
about $0.11, or $0.01 a minute. The question took two rounds and $0.008; 8,848 of its 27,729
input tokens were cached.

Vision's token counts come from the response's usage metadata; transcription's audio
seconds from `verbose_json`'s `duration` (or the chunk's own length). Gemini bills
thinking tokens at the output price, and 2.5 Flash thinks by default. Spring AI 1.1.2
counts only `candidatesTokenCount` as output; thinking is only in its total. So chat's
output tokens are its total minus its input, from the metric Spring AI already records.
Vision counts its thinking (`thoughtsTokenCount`) and its input per modality
(`promptTokensDetails`): the chunk goes in with its audio track, which Gemini prices
higher than video or text. Check that Spring AI already reports chat and embedding
tokens. If embedding's don't come through, leave them out rather than estimate them:
they are small next to vision's. Prices live in one place, with the date they were
checked: a Prometheus recording-rule file in the repo, which turns token and
audio-second counts into dollars. Chat's tokens exist only in Spring AI's own metric,
so PromQL is the one place that sees every model; dashboards and alerts read the
recorded series. One trap: Micrometer's Prometheus registry rejects a second meter
under an existing name with different tag keys. Reusing Spring AI's metric name means
matching its tags exactly; otherwise use a name of our own.

**DoD:** after one test upload in dev, rag's `/actuator/prometheus` has tokens per model,
thinking included, and audio seconds for transcription. For that file, those totals
equal the sums on its trace's model-call spans.

#### 14. The pipeline dashboard — 🚧 (tests open)

Box check 2027-01-01: a normal upload and a wrong-key upload landed in the right panels, with
`Unauthorized` under rag's boundary. Still open: the three tests in the DoD.

Two commits (decided 2026-12-29): 14a, the counters; 14b, the dashboard.

Two counters in ingestion, both created at zero when the service starts: Prometheus's
`increase()` doesn't see the first count of a counter born at 1, and every deploy
restarts ingestion. A file completed (the completion check, counted after its
transaction commits) and a file failed (the sweep's `markCleaned`; Decisions has its
delay). Failures per Kafka boundary come from a third counter, in
`KafkaFailures.reportAndSkip`, tagged with the boundary and the root cause's class.
Spring Kafka's listener observation can't give this: it tags the exception the listener
method throws, and rag wraps every chunk failure in a `RuntimeException`. Each service's
`KafkaErrorHandlingConfig` hands it the registry, so `cortex-common` still holds none.
Media's job failures end at `BackgroundTask`, not at a Kafka boundary; brick 9's job
observation counts them. Then the panels: files completed and failed per day; failures
per Kafka boundary by root cause; chunks waiting (consumer lag on
`media-chunk-uploaded`); media's stage durations (brick 9); rag's time per chunk.

**DoD:** tests, red first: a completed file counts once, and not when its transaction
rolls back; a failed file counts once, when it is cleaned; a record that fails with a
wrapped exception counts under the root cause's class. Live, on the box: a normal
upload, and one made to fail with a wrong Groq key (as in failure-boundaries Done when
step 3), land in the right panels (the failed one about 50 minutes later, when the
sweep cleans it), and the 401's own exception type shows under rag's boundary.
ADR-0014's "What would change our mind" question, which exception types occur and how
often at each Kafka boundary, is now answered by a panel instead of a grep.

#### 15. The AI dashboard — ✅ (2027-01-01)

Billing check: Google charged 10.54 INR ($0.113) for 2026-12-29; the counters said $0.114.

Changed 2026-12-29. p95 needs buckets, so rag now records them for the model calls; it says
little below about 100 calls, so the average and the slowest call stand next to it. Groq is
read from our `rag.transcription` timer, not the HTTP metric: same calls, same times.
Dollars per completed file leave chat out. Groq is on the free tier, so the billing check is
Gemini only; its audio seconds are shown per hour and per day, because it limits both.

Per model: calls, p95 latency, error rate, tokens or audio seconds, dollars per day.
Groq's latency and errors come from the HTTP client metric. Plus dollars per completed
file: today's spend over today's completed files (brick 14).

**DoD:** the dashboard shows one test upload's calls, per model. The next day, its spend
for the day before is within 20% of GCP billing (the Gemini lines) plus Groq's console.
Further off, and the prices or the counting get fixed before anything else trusts it.
Then read the spend per file off the dashboard.

#### 16. Spend and failure alerts — ✅ (2027-01-01)

Both emails arrived from the box: the spend alert at a $0.01 threshold, and a failed file.

The spend threshold is $1 (Varad, 2026-12-29): there is no normal day to set it from yet.
Raise it when the evals run.

Two more rules. The last 24 hours' AI spend above a threshold, set from brick 15's real
numbers (say, three normal days): the bill alarm until a per-user quota exists, since
the per-file caps are not a quota (media-playback's Not doing). And a file failed in
the last hour, which means cleaned by the sweep: up to an hour after the failure.

**DoD:** with the spend threshold at $0.01, one upload fires the spend alert, and then
the threshold goes back. A file made to fail fires the failure alert, about 50 minutes
later.

## Done when

1. On the box, `docker stop cortex-rag-orchestration`. The alert arrives within 3
   minutes. `docker start` it, and the resolved notice arrives.
2. `docker stop cortex-gateway`. UptimeRobot's alert arrives. Start it, and the recovery
   notice arrives.
3. In Grafana (through the tunnel), Prometheus's targets are all UP: the four services,
   node-exporter and cAdvisor. The `mem_limit`s in `docker-compose.prod.yaml` add up to
   12 GB or less.
4. Upload a 2–3 minute video with speech in the browser, and take its `fileId` from the
   file page's URL.
5. In Grafana, search Tempo for that `fileId`. Exactly one trace comes back. It holds
   spans from `cortex-gateway` (unless brick 6 found otherwise), `cortex-ingestion`,
   `cortex-media-processing-service` and `cortex-rag-orchestration`, and every chunk has
   vision, transcription and embedding spans.
6. Take the trace id. `journalctl CONTAINER_NAME=<service> | grep <traceId>` returns
   lines from each of the four services, also after a deploy that rebuilt them.
7. The pipeline dashboard counts the file as completed and shows its media stage
   durations.
8. The AI dashboard shows the file's calls per model, and today's spend has moved by
   about the token total on its trace (thinking included) times the prices. Spend per
   completed file is shown.
9. Ask a chat question in the browser. It is one trace, with a span per model round and
   per tool call.
10. From any machine, `curl -s -o /dev/null -w "%{http_code}"` prints anything but 200
    for `https://cortex-media.in/actuator/prometheus`, and 200 for `/actuator/health`.
    The box's public IP doesn't answer on 5432.
11. On the box, remove the Grafana container and deploy again. Datasources, dashboards,
    alert rules and the contact point all come back without a click.
12. The README's architecture section names the observability stack.
