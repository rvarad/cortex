# Cortex

**Multimodal RAG over your own video and audio.** Upload a file, and Cortex transcribes it,
describes what is on screen with Gemini, and indexes every minute for hybrid search. An AI
agent then answers questions about your library, with citations that seek the player to the
exact second.

**Live demo: [cortex-media.in](https://cortex-media.in).** Sign in with Google. Files can be
up to 2 GB and 15 minutes long.

## See it work

**Upload and the live pipeline.** Progress shows on the file's tile, then every step streams
to its timeline: playback copy, chunks, transcripts, embeddings.

https://github.com/user-attachments/assets/105398a4-fc08-439d-b67b-27cf2a8effd5

**Chat with citations.** The agent reads the attached video and summarises it. Each citation
jumps the player to its second.

https://github.com/user-attachments/assets/77e80cfe-00af-4013-8aac-794ec61bd5fc

**Ask the whole library.** With no file attached, the agent searches every file and cites its source.

https://github.com/user-attachments/assets/2288eabc-59d7-4374-bd4f-f973e136ef6c

## Features

- **Live processing timeline.** Each pipeline step streams to the file page over SSE:
  probing, chunking, uploads, vision, transcription, embedding.
- **Hybrid search.** Semantic search (pgvector) and keyword search (Postgres full-text)
  across every file, merged with Reciprocal Rank Fusion.
- **Agentic chat with citations.** A tool-calling agent searches and reads your files,
  streams a cited answer, and remembers the conversation. A citation click plays that moment.
- **Plays anything you upload.** iPhone HEVC video, WAV, and MP4s with their index at the
  end get a browser-playable copy. Everything else plays as uploaded.

## Architecture

```mermaid
flowchart LR
    Browser([Browser])
    Edge["Cloudflare + nginx"]
    FE["Frontend<br/>Next.js"]
    GW["Gateway<br/>Spring Cloud Gateway"]
    RD[("Redis<br/>sessions")]
    ING["Ingestion<br/>Spring Boot"]
    MED["Media processing<br/>Spring Boot + ffmpeg"]
    RAG["RAG orchestration<br/>Spring Boot + Spring AI"]
    K{{"Kafka"}}
    PG[("PostgreSQL<br/>+ pgvector")]
    GCS[("Google Cloud Storage")]
    AI["Gemini on Vertex AI<br/>Whisper on Groq"]

    Browser -->|HTTPS| Edge
    Edge --> FE
    Edge --> GW
    GW --- RD
    GW -->|"REST + JWT, gRPC"| ING
    GW -->|"REST + JWT, SSE"| RAG
    Browser <-->|"signed URLs"| GCS
    GCS -->|"Pub/Sub push"| Edge
    ING -->|"file ingested"| K
    K -->|"job"| MED
    MED -->|"chunk uploaded"| K
    K -->|"chunk"| RAG
    MED & RAG -.->|"pipeline events"| K
    K -.->|"pipeline events"| ING
    ING & MED & RAG --- PG
    MED & RAG --- GCS
    RAG --> AI
```

| Service | Built with | Does |
|---|---|---|
| Frontend | Next.js 16, React 19, Tailwind, shadcn/ui | Dashboard, uploads, live timeline, search, chat, floating media player |
| Gateway | Spring Cloud Gateway (MVC), Spring Security, Spring Session on Redis | Google OIDC sign-in, sessions, JWT relay, routing |
| Ingestion | Spring Boot, JPA, Flyway, Kafka, gRPC server | Signed URLs, Pub/Sub webhook, file lifecycle, timeline over SSE, the sweep; owns the schema |
| Media processing | Spring Boot, ffmpeg and ffprobe, virtual threads | Probing, validation, 60-second segmentation, playback normalization |
| RAG orchestration | Spring Boot, Spring AI, Google GenAI SDK | Vision, transcription, embeddings, hybrid search, the chat agent |

## Design and internals

### Media pipeline

- ffmpeg reads the upload straight from a signed GCS URL, and its segment muxer cuts it into
  60-second chunks: video copied without re-encoding, audio as WAV for Whisper. Chunks upload
  while ffmpeg still runs, 5 at a time.
- ffprobe picks the playback path from the real codec and the MP4 box order (it reads the
  first 4 MB to find `moov`): play as is, lossless `+faststart` remux, H.264 transcode, or
  WAV to AAC ([ADR-0006](docs/adr/0006-normalize-only-what-browsers-cannot-play.md)).
- Normalization runs on a virtual thread beside chunking, so AI work never waits for a
  transcode ([ADR-0007](docs/adr/0007-normalization-runs-parallel-to-chunking.md)). A
  semaphore plus `-threads 2` keep transcodes from starving the 4-core box
  ([ADR-0004](docs/adr/0004-cpu-isolation-semaphore-and-ffmpeg-threads.md)).

### AI pipeline and search

- For each chunk, Gemini 2.5 Flash on Vertex AI reads the video straight from GCS and
  describes it, while Whisper large-v3 on Groq transcribes the audio, in parallel.
- Both texts become one 768-dimension embedding (`gemini-embedding-001`), stored in pgvector
  with an HNSW index.
- Search runs vector similarity and Postgres full-text search side by side, then merges them
  with Reciprocal Rank Fusion. Transcripts are indexed with the spoken language's dictionary
  (29 languages).

### Agentic chat

- A tool-calling agent on Spring AI with three tools: `search_library`, `read_file` and
  `recall_conversation`. Our code runs the loop, caps it at 5 rounds, then forces an answer
  with no tools ([ADR-0009](docs/adr/0009-agent-loop-on-tool-calling-manager-with-our-round-limit.md)).
- Answers are structured JSON. Every citation is checked against the chunks the tools really
  returned, and renumbered, before it reaches the browser.
- The SSE stream shows a step for each tool call, and sends each source just before the first
  segment that cites it ([ADR-0013](docs/adr/0013-stream-step-events-not-reasoning.md),
  [ADR-0008](docs/adr/0008-stream-sources-just-in-time.md)).
- Chats persist as jsonb rows. Follow-ups replay earlier tool calls but never their results,
  so the model searches again instead of trusting stale chunks
  ([ADR-0012](docs/adr/0012-conversations-in-one-relational-table.md),
  [ADR-0010](docs/adr/0010-replay-tool-calls-never-results.md)).

### Reliability

- Every failure travels to a named boundary (HTTP request, Kafka record, background task,
  gRPC call, SSE stream) and is logged once, with the file id in the MDC
  ([ADR-0014](docs/adr/0014-exceptions-propagate-to-named-boundaries.md)).
- Kafka sends wait for the broker's acknowledgement. Unreadable records are skipped instead
  of blocking the consumer forever.
- File statuses change only through conditional updates, so services writing in any order can
  never move a finished or failed file
  ([ADR-0015](docs/adr/0015-failed-files-and-terminal-statuses.md)).
- A scheduled sweep fails files that go silent, completes files whose last event was lost,
  and removes the data of failed and deleted files once nothing writes to them
  ([ADR-0016](docs/adr/0016-sweep-fails-silent-files-and-removes-data.md)).

### Security

- Google OIDC at the gateway, with sessions in Redis. The gateway adds a 1-hour, HMAC-signed
  JWT to every call it forwards, and each service checks it.
- Every query is scoped to the signed-in user: another user's file or chat answers 404. Media
  goes through short-lived signed URLs, issued only after an ownership check
  ([ADR-0001](docs/adr/0001-playback-via-signed-gcs-url.md)).
- Of the actuator endpoints, only `/actuator/health` is public: nginx answers 404 for the
  rest, so metrics stay inside the box. nginx reads the real client IP from Cloudflare, so
  fail2ban never bans the CDN.

### Production

- 15 containers on one Oracle Cloud ARM VM (4 OCPU), each with a memory limit: 10.9 GB of a
  12 GB budget.
- Prometheus, Grafana, cAdvisor and node-exporter, with datasources, 3 dashboards and 7
  alert rules provisioned from the repo. Alerts and UptimeRobot checks arrive by email.
- Every model call reports its tokens or audio seconds, and Prometheus turns them into
  dollars per model and per completed file.
- Tempo holds a trace for every upload and chat question, across all four services, found
  by the file's id. Logs carry the trace id and go to the host's journal, so they outlive a
  deploy.
- One service owns all 14 Flyway migrations. Every service that uses the database validates
  the schema at startup.
- How it is deployed, watched and fixed: [docs/operations.md](docs/operations.md).

### How it's built

- 16 [ADRs](docs/adr/) record each decision with its evidence. A
  [findings log](docs/findings/README.md) records facts learned by running things, such as a
  Spring AI bean-ordering bug traced with a stack trace taken inside the bean method.
- Tests run against a real Postgres (Testcontainers) and an embedded Kafka. GitHub Actions
  runs `mvn verify` on pushes to the main branches and on pull requests.

## Tech stack

| Layer | Technology |
|---|---|
| Frontend | Next.js 16, React 19, TypeScript, Tailwind CSS 4, shadcn/ui, Framer Motion |
| Backend | Java 21, Spring Boot 3.5, Spring Cloud Gateway, Spring AI 1.1, Spring Kafka, Spring gRPC, Spring Session |
| Data | PostgreSQL 15 + pgvector, Redis 8, Google Cloud Storage, Kafka (Aiven, mTLS) |
| AI | Gemini 2.5 Flash (Vertex AI), `gemini-embedding-001`, Whisper large-v3 (Groq) |
| Infra | Docker Compose, Oracle Cloud ARM, nginx (SWAG), Cloudflare, Prometheus, Grafana, Tempo, GitHub Actions |

## Read next

If you have 5 minutes, this page is enough. To go deeper, read in this order:

| Read | To learn |
|---|---|
| [docs/architecture.md](docs/architecture.md) | How it works: the parts, sign-in, one upload, chat, limits |
| [CONTEXT.md](CONTEXT.md) | The words that mean something specific here |
| [docs/development.md](docs/development.md) | How to run and test it on your machine |
| [AGENTS.md](AGENTS.md) | How work is done here: commands, traps, and where each kind of doc goes |

Then, when you need them:

| Read | Holds |
|---|---|
| [docs/operations.md](docs/operations.md) | How production runs: deploys, alerts, fixes |
| [docs/adr/](docs/adr/) | Decisions, one per file, with their reasons |
| [docs/findings/](docs/findings/README.md) | Facts learned by running things |
| [docs/plans/](docs/plans/) | Plans for features, each with its status at the top |
| [docs/parked/](docs/parked/README.md) | Work set aside for later |
