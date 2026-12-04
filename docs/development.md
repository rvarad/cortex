# Development

How to run Cortex on your machine, test it, and change the schema. Read
[architecture.md](architecture.md) first: this page assumes you know the parts.

## What you need

- JDK 21 and Maven 3.9. Each module also has a Maven wrapper (`mvnw`).
- Node.js 20 and npm, for the frontend.
- Docker, for Postgres, Redis and Kafka, and for the Testcontainers tests.
- ffmpeg and ffprobe on your `PATH`: media processing runs them as processes.
- Real cloud accounts. There are no local fakes for these:
  - a Google Cloud project with a dev bucket, Vertex AI enabled, and a service-account key
    file with the roles Storage Object Admin and Vertex AI User;
  - a Gemini API key (embeddings) and a Groq API key (speech to text);
  - a Google OAuth client with `http://localhost:8080/login/oauth2/code/google` as a
    redirect URI.

The browser uploads straight to the dev bucket, so the bucket needs a CORS rule for
`http://localhost:3000`. [`gcs-cors.json`](../gcs-cors.json) has one:
`gcloud storage buckets update gs://<bucket> --cors-file=gcs-cors.json`.

## Start the local infrastructure

```bash
docker compose up -d postgres redis kafka
```

| Container | Port | Notes |
|---|---|---|
| `postgres-db` | 5432 | Postgres 15 with pgvector. User, password and database are in [`docker-compose.yaml`](../docker-compose.yaml). |
| `redis` | 6379 | Sign-in sessions only. |
| `kafka-server` | 9092 | One broker. Topics are created on first use, with 3 partitions. |

Two optional UIs: `docker compose up -d kafka-console db-admin` starts Redpanda Console on
http://localhost:8090 (topics and messages) and Adminer on http://localhost:8978 (the
database; the server is `postgres-db`).

The database files live in `../cortex_data/postgres`, outside the repo. To start from an
empty database, stop the container and delete that folder. The same compose file also
defines containers for the apps, but day to day they run on the host.

## Configure the services

Each service reads a git-ignored file next to its `application.properties`:
`application-dev.properties` (the gateway: `application-dev.yaml`). The repo has no copy, so
create them from this table. Search tools that respect `.gitignore` won't find them.

| Purpose | Keys | Set in |
|---|---|---|
| Port and bind address | `server.port`: ingestion 8081, media 8082, RAG 8083 (the gateway's 8080 is in its main config). `server.address`: `127.0.0.1` keeps the service on this PC. | all four |
| Google sign-in | `spring.security.oauth2.client.registration.google.client-id`, `.client-secret`, `.scope` (`openid, profile, email`) | gateway |
| Sessions | `spring.data.redis.host`, `.port`; `spring.session.timeout`; `spring.session.redis.namespace` (`cortex:sessions`, as in prod) | gateway |
| Service JWT | `app.jwt.secret`: 32 bytes or more, the same in all three. The gateway also sets `app.jwt.expiration-seconds` (3600). | gateway, ingestion, RAG |
| CORS | `app.cors.allowed-origins`: `http://localhost:3000` | gateway |
| Google Cloud | `spring.cloud.gcp.project-id`, `spring.cloud.gcp.storage.enabled` (`true`), `spring.cloud.gcp.credentials.location` (`file:` plus the key file's path), `gcs.bucket` | ingestion, media, RAG |
| Vertex AI region | `spring.cloud.gcp.location`, for example `asia-south1` | RAG |
| Database | `spring.datasource.url` (`jdbc:postgresql://localhost:5432/postgres`), `.username`, `.password` | ingestion, media, RAG |
| Kafka | `spring.kafka.bootstrap-servers`: `localhost:9092` | ingestion, media, RAG |
| Groq | `spring.ai.openai.api-key` (the Groq key: Groq speaks the OpenAI API), `spring.ai.openai.base-url` (`https://api.groq.com/openai`) | RAG |
| Gemini API | `spring.ai.google.genai.embedding.api-key` | RAG |

Media's code calls no AI model, but its dev and prod configs still set the Groq and Gemini
keys (and `gemini.api-key`): leftovers from when it did. Set them the same as for RAG.

The frontend reads `NEXT_PUBLIC_API_URL` from `cortex-frontend/.env.development`. It is
optional: the default is `http://localhost:8080`.

## Run it

Start ingestion first: it runs the Flyway migrations, which the other services check at
startup, and it answers the gRPC call that sign-in makes. Then the gateway, media and RAG.

From the repo root, build a service with its dependencies, then run its jar from its own
folder:

```bash
mvn -B -DskipTests package -pl cortex-ingestion -am
cd cortex-ingestion
java -Dspring.profiles.active=dev -jar target/cortex-ingestion-0.0.1-SNAPSHOT.jar
```

- Run from the module folder when `credentials.location` is a relative path: it resolves
  from the working directory.
- No `mvn` on your `PATH`? From the module folder, use its wrapper:
  `./mvnw -f ../pom.xml -B -DskipTests package -pl cortex-ingestion -am`.
- Or start each `…Application` class from your IDE with the `dev` profile.

Then the frontend, on http://localhost:3000:

```bash
cd cortex-frontend
npm install
npm run dev
```

## Upload a file locally

In prod, Google Pub/Sub calls the webhook when an upload lands. It can't reach your machine,
so you make that call yourself after each upload. Take the object name from ingestion's log
(`Generated objectName: uploads/media/…`) or from `file_metadata.object_name`:

```bash
curl -X POST http://localhost:8080/api/v1/webhook/notify-upload \
  -H "Content-Type: application/json" \
  -d '{"message": {"attributes": {"objectId": "uploads/media/<uuid>.mp4", "eventType": "OBJECT_FINALIZE"}}}'
```

This is the body Pub/Sub sends (see `WebhookResponsesTest`). From here on, the pipeline runs
as it does in prod.

## Look inside

- **Logs:** each line of ingestion, media and RAG carries `[fileId=…]`, and RAG's lines carry
  `conversationId` too. Grep for a file's id to follow it across services.
- **Database:** `docker exec -it postgres-db psql -U <user> -d postgres`, or Adminer.
- **Times:** `created_at` holds the JVM's local time, but Postgres's `now()` is UTC. In psql,
  compare with `now() AT TIME ZONE '<your time zone>'`
  ([finding, 2026-11-23](findings/README.md)).
- **Kafka:** Redpanda Console shows each topic's messages, partitions and consumer groups.

## Tests

```bash
mvn -B verify                    # every module: what CI runs
mvn -pl cortex-ingestion test    # one module
```

- Docker must be running: five ingestion test classes use Testcontainers (a real Postgres),
  among them the repository tests and the sweep's cleanup tests.
- The Kafka boundary tests use `@EmbeddedKafka` with a small Spring context.
- The `contextLoads` tests of ingestion, media and RAG are disabled: they need real Google
  Cloud and AI credentials.
- Media's tests build their schema from the entities (H2, `create-drop`), so a green build
  doesn't prove a migration exists. Start the services against Postgres to check.

How tests are written here:

- Test first: the test fails on the old code, then the change makes it pass.
- Failures come from Mockito mocks that throw. Nothing in `src/main` exists only for tests.
- "Logged once" is checked by capturing logback events in a `ListAppender`, with their MDC.
- Names read as a sentence: `<condition>_<expected behaviour>_<why it matters>`.
- A brick's tests are written in a fresh session, with the
  [`test-brick`](../.claude/skills/test-brick/SKILL.md) skill.

## CI

GitHub Actions ([`ci.yaml`](../.github/workflows/ci.yaml)) runs `mvn -B verify` on JDK 21:
on pushes to `master`, `production-hardening` and `development`, and on pull requests to
`master`. It doesn't build or lint the frontend, so run `npm run lint` and `npm run build`
yourself. Lint reports one known error today ([parked](parked/README.md)).

## Changing the schema

Ingestion owns every Flyway migration, also for tables that only other services use. Add
`V<n>__<name>.sql` to `cortex-ingestion/src/main/resources/db/migration/` in the same commit
as the entity change. The full rules: [`.claude/rules/db-schema.md`](../.claude/rules/db-schema.md).

## Read next

- [`AGENTS.md`](../AGENTS.md): how work happens here: plans, bricks, ADRs, findings, parked
  work, and the traps.
- [`operations.md`](operations.md): how prod runs: deploys, alerts, and fixes for known
  problems.
