# How Cortex works

This page explains how Cortex works, without code. Most sections link to an **ADR**
(architecture decision record): a short note that says why that part was built that way.
Words with a fixed meaning here are defined in [`CONTEXT.md`](../CONTEXT.md).

## The parts

Cortex is a website and four services. Each service is a Java (Spring Boot) program in its
own Docker container. A fifth Java module, `cortex-common`, is not a service: it holds the
code that the services share.

| Part | What it does | Port |
|---|---|---|
| Frontend | The website (Next.js). | 3000 |
| Gateway | The front door for the API. It signs users in, then forwards each call to the right service. | 8080 |
| Ingestion | Owns files and users. It gives out upload links, hears when an upload lands, keeps each file's timeline, and runs the **sweep**. It also owns the database schema. | 8081, and 9090 for gRPC |
| Media processing | Cuts each upload into 60-second chunks with ffmpeg, and makes a playable copy when a browser can't play the original. | 8082 |
| RAG orchestration | Sends each chunk to AI models, and runs search and chat. RAG (retrieval-augmented generation) means the AI answers from your own files. | 8083 |

The services share four things:

- **Postgres** with **pgvector**: the database. pgvector lets it search by meaning.
- **Kafka**: a message queue. One service leaves a message; another picks it up when it is ready.
- **Redis**: keeps sign-in sessions.
- **Google Cloud Storage** (GCS): holds the media files themselves.

```mermaid
flowchart LR
    Browser([Browser])
    subgraph box["One server"]
        Nginx["nginx"]
        FE["Frontend"]
        GW["Gateway"]
        ING["Ingestion"]
        MED["Media processing"]
        RAG["RAG orchestration"]
        PG[("Postgres + pgvector")]
        RD[("Redis")]
    end
    GCS[("Google Cloud Storage")]
    K{{"Kafka (Aiven)"}}
    AI["AI models: Gemini, Groq"]

    Browser -->|"HTTPS, through Cloudflare"| Nginx
    Nginx --> FE
    Nginx --> GW
    GW --- RD
    GW -->|"files, sign-in"| ING
    GW -->|"search, chat"| RAG
    Browser <-->|"upload and play, by signed link"| GCS
    GCS -->|"a file landed (Pub/Sub)"| Nginx
    ING -->|"start a file"| K
    K --> MED
    MED -->|"a chunk is ready"| K
    K --> RAG
    ING & MED & RAG --- PG
    ING & MED & RAG --- GCS
    RAG --> AI
```

Each service also sends progress events through Kafka back to ingestion (see
[The live timeline](#the-live-timeline)).

## Sign-in and access

Users sign in with Google. After that, the browser holds a cookie, and the services trust a
signed pass that the gateway adds to each call.

### Signing in

1. The **Sign in** button sends the browser to the gateway, which sends it on to Google.
2. The user signs in at Google. Google sends the browser back to the gateway with a
   one-time code, and the gateway trades it for the user's Google id, name, email and picture.
3. The gateway asks ingestion to create the user's row if the user is new (a gRPC call,
   `SyncUser`). If that fails, the sign-in fails, and the home page says "Sign-in failed".
4. The gateway saves the session in Redis, gives the browser a `SESSION` cookie, and opens
   the dashboard. The session ends after 24 hours without use.

```mermaid
sequenceDiagram
    participant B as Browser
    participant GW as Gateway
    participant G as Google
    participant ING as Ingestion
    participant R as Redis
    B->>GW: Sign in (/oauth2/authorization/google)
    GW-->>B: Go to Google
    B->>G: Sign in with Google
    G-->>B: Back to the gateway, with a one-time code
    B->>GW: /login/oauth2/code/google
    GW->>G: Trade the code for the user's id, name, email, picture
    GW->>ING: SyncUser (gRPC): create the user if new
    ING-->>GW: OK
    GW->>R: Save the session
    GW-->>B: SESSION cookie, then open /dashboard
```

### One API call

1. The website calls the API, and the browser sends the `SESSION` cookie with it.
2. The gateway finds the session in Redis. It then signs a short pass, a **JWT** (JSON Web
   Token): a small note that says "this is user X", valid for 1 hour. Only the gateway and
   the services know the secret that signs it.
3. The gateway forwards the call, with the pass, to the service that owns its path.
4. Ingestion or RAG checks the pass. They never see the cookie, and never talk to Google or
   Redis.

```mermaid
sequenceDiagram
    participant B as Browser
    participant GW as Gateway
    participant R as Redis
    participant S as Ingestion or RAG
    participant DB as Postgres
    B->>GW: GET /api/v1/files, with the SESSION cookie
    GW->>R: Find the session
    GW->>GW: Sign a pass (JWT, 1 hour)
    GW->>S: The same call, with the pass
    S->>S: Check the pass
    S->>DB: Read only this user's rows
    S-->>B: The answer, back through the gateway
```

| Path | Goes to |
|---|---|
| `/api/v1/files/…` | Ingestion |
| `/api/v1/webhook/…` | Ingestion, with no sign-in (see below) |
| `/api/v1/search/…`, `/api/v1/conversations/…` | RAG |
| `/api/v1/chats/…` | RAG: an old chat API that the website no longer uses |
| `/oauth2/…`, `/login/…`, `/auth/…` | The gateway itself |

The routes are in the gateway's
[`application.yaml`](../cortex-gateway/src/main/resources/application.yaml). Media
processing has no API: it only takes work from Kafka.

### Who checks what

| Question | Who checks | If the answer is no |
|---|---|---|
| Is the user signed in? | The gateway, from the session | The call is not forwarded |
| Did this call come through the gateway? | Ingestion and RAG, from the pass (`InternalJwtFilter`) | 401 |
| Does this file or chat belong to the user? | Every database query, by user id | 404, as if it did not exist ([ADR-0012](adr/0012-conversations-in-one-relational-table.md)) |

### Page loads and signing out

When the website opens, it asks the gateway who is signed in (`/auth/me`). With no
session, the answer is 401, and the signed-in pages send the user back to the home page.
**Sign out** (`/auth/logout`) deletes the session and the cookie.

### What needs no sign-in

- **The upload webhook** (`/api/v1/webhook/notify-upload`). Google calls it when a file lands
  in storage. Nothing checks who calls it: this is a known gap
  ([parked](parked/README.md#authenticate-the-upload-webhook)).
- **`/actuator/health`**, which the uptime monitor checks. Other `/actuator` paths, such as
  the metrics, answer 404 from outside. Prometheus reads them from inside the server.

### Files use signed links

Uploads and videos never pass through our servers. Instead, ingestion signs a link that
works for one file and one action, for a short time: 30 minutes to upload, 6 hours to watch.
It signs a playback link only after it checks that the file belongs to the user. Anyone who
has a link can use it until it ends ([ADR-0001](adr/0001-playback-via-signed-gcs-url.md)).

### In development

The website (port 3000) and the gateway (port 8080) are on two different addresses. So the
browser asks the gateway first (CORS), and the gateway accepts cookies only from the
website's address (`app.cors.allowed-origins`). In production, both are on cortex-media.in.

### How the services sign in to other systems

| System | How |
|---|---|
| Google Cloud Storage, Vertex AI | A service-account key file |
| Gemini API (embeddings) | An API key |
| Groq (speech to text) | An API key |
| Kafka (Aiven) | Client certificates (mutual TLS) |
| Postgres | A user name and password |
| Redis | No password |

Postgres and Redis can't be reached from the internet. Only the containers on the server
can reach them.

## One upload, start to end

1. The website asks ingestion for an upload link. Ingestion checks the file type (MP4, WebM,
   WAV or MP3), saves the file's row as `PENDING`, and signs a link that works for 30 minutes.
2. The browser uploads the file straight to Google Cloud Storage.
3. Storage tells Google Pub/Sub, which calls the webhook. Ingestion checks the size (2 GB at
   most), marks the file `UPLOADED`, and sends "start this file" on Kafka.
4. Media processing takes the job: 2 at a time, and up to 5 more wait. It reads the file
   with ffprobe and rejects it if it is longer than 15 minutes, or has no picture and no
   sound. A rejected file is deleted.
5. If a browser can't play the original, media makes a playable copy at the same time
   ([ADR-0006](adr/0006-normalize-only-what-browsers-cannot-play.md),
   [ADR-0007](adr/0007-normalization-runs-parallel-to-chunking.md)).
6. ffmpeg cuts the file into 60-second chunks: a video part and a sound part. Each chunk is
   uploaded to storage, saved as a row, and announced on Kafka.
7. RAG takes the chunks one at a time in prod (see [Limits](#limits)). Gemini describes the
   video while Groq writes down the speech. Then both texts become one **embedding** (see
   [AI models](#ai-models)), saved with the chunk.
8. After each step, ingestion checks: are all chunks done, and is the playable copy ready
   or given up? If yes, the file is `COMPLETED`.

```mermaid
sequenceDiagram
    participant B as Browser
    participant ING as Ingestion
    participant GCS as Cloud Storage
    participant PS as Pub/Sub
    participant K as Kafka
    participant MED as Media processing
    participant RAG as RAG orchestration
    B->>ING: Ask for an upload link
    ING-->>B: Signed link (30 minutes), file PENDING
    B->>GCS: Upload the file
    GCS->>PS: A file landed
    PS->>ING: Webhook, through the gateway
    ING->>K: Start this file (UPLOADED)
    K->>MED: The job
    MED->>MED: Check, cut into chunks, make a playable copy if needed
    MED->>GCS: Chunks, and the copy
    MED->>K: One message per chunk
    K->>RAG: A chunk
    RAG->>RAG: Describe the video and transcribe the speech, then embed
    RAG->>K: Chunk done
    K->>ING: Progress events
    ING->>ING: All done? Then COMPLETED
```

## File statuses

A file's status says where it is in its life. **Terminal** statuses never change again,
except by the sweep or a Delete
([ADR-0015](adr/0015-failed-files-and-terminal-statuses.md)).

```mermaid
stateDiagram-v2
    [*] --> PENDING: upload link signed
    PENDING --> [*]: never uploaded (the sweep deletes it)
    PENDING --> UPLOADED: the file landed
    PENDING --> REJECTED: too big
    UPLOADED --> REJECTED: too long, or no picture and no sound
    UPLOADED --> CHUNKED: media cut it into chunks
    CHUNKED --> PROCESSING: the first completion check
    PROCESSING --> COMPLETED: all chunks done, playback settled
    UPLOADED --> FOR_CLEANUP: failed
    CHUNKED --> FOR_CLEANUP: failed
    PROCESSING --> FOR_CLEANUP: failed
    FOR_CLEANUP --> FAILED: the sweep removed its data
```

- **Delete** moves a file from any status to `FOR_DELETION`. From then on, the file is gone
  from every list, and the sweep removes it later.
- The website shows `FOR_CLEANUP` and `FAILED` the same way: as failed.
- Playback has its own status: `PENDING`, then `READY` or `UNAVAILABLE`. A file can complete
  without a playable copy: it can still be searched, but not played.

## The live timeline

Every service sends small progress events on Kafka, such as "chunk 3 transcribed".
Ingestion stores them and streams them to the file's page as they arrive (server-sent
events). A page opened later first gets the stored history. This timeline is the **glass
box**: a lost event leaves a gap, but never breaks the file.

## When things fail

- Each failure is logged once, with the file's id, at the **boundary** where the work
  entered the service ([ADR-0014](adr/0014-exceptions-propagate-to-named-boundaries.md)).
- Three things can fail a file: an error in the media job, an error on a chunk in RAG, or
  the sweep, when a file has made no progress for 45 minutes (2 hours while it waits in
  the queue). The file becomes `FOR_CLEANUP`
  ([ADR-0015](adr/0015-failed-files-and-terminal-statuses.md)).
- The user sees one of two fixed messages, both saying to delete the file and upload it
  again. A failed file is never run again by itself.
- If a "done" message (a **completion trigger**) can't be sent, the file is not failed: its
  work is already saved. Once the file has been quiet for 45 minutes, the sweep runs the
  completion check again, and the file completes then
  ([ADR-0014](adr/0014-exceptions-propagate-to-named-boundaries.md)).
- The sweep runs every 5 minutes. It removes a failed file's data, and deletes upload rows
  whose file never arrived ([ADR-0016](adr/0016-sweep-fails-silent-files-and-removes-data.md)).

## Deleting a file

Delete answers at once, and the file disappears from every list. Its data stays until the
file has been quiet for 45 minutes, because a job may still be writing to it. Then the sweep
removes its files from storage, and then its rows
([ADR-0016](adr/0016-sweep-fails-silent-files-and-removes-data.md)).

## Search

Search finds moments, not just files. It looks at every chunk two ways: by meaning
(comparing embeddings with pgvector) and by keywords (Postgres full-text search). The two
lists of 100 are merged with Reciprocal Rank Fusion: a chunk ranked high in both lists wins.
The best 15 come back, each with its file, time, transcript and video description.

## Chat

1. The first question creates the chat. Its title is the first 80 characters of that
   question.
2. RAG loads the chat's last 8 messages, and any files the user attached (up to 128,000
   tokens) ([ADR-0010](adr/0010-replay-tool-calls-never-results.md),
   [ADR-0011](adr/0011-attachments-preloaded-search-unscoped.md)).
3. The agent (Gemini) can use three tools: search the library, read a whole file, and recall
   older parts of the chat. It gets up to 5 rounds of tool calls; then it must answer
   ([ADR-0009](adr/0009-agent-loop-on-tool-calling-manager-with-our-round-limit.md)).
4. The answer streams back: a step label for each tool call ("Searching library…"), then
   the answer in parts with numbered citations. Each source arrives just before the first
   part that cites it ([ADR-0008](adr/0008-stream-sources-just-in-time.md),
   [ADR-0013](adr/0013-stream-step-events-not-reasoning.md)).
5. The model cites chunk ids. Code checks each one, drops the ones that point at nothing, and
   numbers the rest 1, 2, 3 before they reach the browser.
6. The question is saved at once. The answer is saved only when it finishes, so a chat
   never holds half an answer. Chats live in two database tables
   ([ADR-0012](adr/0012-conversations-in-one-relational-table.md)).

## Playback and citations

- The player asks ingestion for a signed link and plays straight from storage. The browser
  fetches only the part it needs, so jumping to any moment is fast
  ([ADR-0001](adr/0001-playback-via-signed-gcs-url.md)).
- Clicking a citation opens the player at the cited moment.
- Some files can't play in a browser: iPhone (HEVC) video, WAV sound, or MP4 files with
  their index at the end. Media then makes a playable copy. It checks the file's real
  contents, not its name ([ADR-0006](adr/0006-normalize-only-what-browsers-cannot-play.md)).
- The copy is made while the chunks are cut, so the AI work does not wait for it
  ([ADR-0007](adr/0007-normalization-runs-parallel-to-chunking.md)).

## Where data lives

**Database tables.** Ingestion owns the schema of every table
([schema rule](../.claude/rules/db-schema.md)).

| Table | Holds | Written by |
|---|---|---|
| `users` | One row per user: Google id, name, email, picture | Ingestion, at the first sign-in |
| `file_metadata` | One row per file: name, status, size, length, playable copy | Ingestion, media, RAG |
| `media_chunk` | One row per chunk: start and end time, transcript, video description, embedding | Media creates it; RAG fills it in |
| `pipeline_events` | The timeline: one row per event | Ingestion |
| `conversation` | One row per chat | RAG |
| `conversation_message` | One row per question or answer, with its citations and tool calls | RAG |

**Storage folders** (Google Cloud Storage):

| Folder | Holds |
|---|---|
| `uploads/media/` | The originals, as uploaded |
| `chunks/media/<file>/` | The chunks: video `.mp4` and sound `.wav`. RAG reads each one once. |
| `playback/` | The playable copies, `.mp4` or `.m4a` |

**Kafka topics:**

| Topic | From → to | Carries |
|---|---|---|
| `cortex.file.ingested.media` | Ingestion → media | "Start this file" |
| `media-chunk-uploaded` | Media → RAG | "This chunk is ready" |
| `cortex.pipeline.events` | Ingestion, media, RAG → ingestion | Timeline events |

A fourth topic, `cortex.file.ingested.document`, is in the config, but nothing uses it.

**Redis** holds only sign-in sessions.

## AI models

| Job | Model | Runs at | Signs in with |
|---|---|---|---|
| Describe each video chunk | `gemini-2.5-flash` | Vertex AI (Google Cloud) | Service-account key |
| Chat agent | `gemini-2.5-flash` | Vertex AI | Service-account key |
| Speech to text | `whisper-large-v3` | Groq | `GROQ_API_KEY` |
| Embeddings | `gemini-embedding-001` | Gemini API | `GEMINI_API_KEY` |

An **embedding** is a list of 768 numbers that stands for what a text means. Texts with
similar meanings get similar numbers, and that is how search by meaning works.

## Limits

Each limit links to the file where it is set.

| Limit | Value | Set in |
|---|---|---|
| File types | MP4, WebM, WAV, MP3 | [`GcsStorageService`](../cortex-ingestion/src/main/java/com/cortex/cortex_ingestion/service/GcsStorageService.java) (`ALLOWED_CONTENT_TYPES`) |
| File size | 2 GB | [ingestion `application.properties`](../cortex-ingestion/src/main/resources/application.properties) (`cortex.media.max-file-size-bytes`) |
| File length | 15 minutes | [media `application.properties`](../cortex-media-processing-service/src/main/resources/application.properties) (`cortex.media.max-duration-seconds`) |
| Upload link | 30 minutes | [`GcsStorageService`](../cortex-ingestion/src/main/java/com/cortex/cortex_ingestion/service/GcsStorageService.java) (`expirationTime`) |
| Playback link | 6 hours | [ingestion `application.properties`](../cortex-ingestion/src/main/resources/application.properties) (`cortex.media.playback-url-expiry-hours`) |
| Chunk length | 60 seconds | [`MediaProcessingService`](../cortex-media-processing-service/src/main/java/com/cortex/cortex_media_processing_service/service/MediaProcessingService.java) (`AUDIO_CHUNK_DURATION_S`) |
| Media jobs at once | 2, and 5 more waiting | [`MediaProcessingConfig`](../cortex-media-processing-service/src/main/java/com/cortex/cortex_media_processing_service/config/MediaProcessingConfig.java) |
| Playable copies made at once | 2 | [`MediaProcessingService`](../cortex-media-processing-service/src/main/java/com/cortex/cortex_media_processing_service/service/MediaProcessingService.java) (`MAX_CONCURRENT_NORMALISATIONS`) |
| Chunk uploads at once | 5 | [`MediaProcessingService`](../cortex-media-processing-service/src/main/java/com/cortex/cortex_media_processing_service/service/MediaProcessingService.java) (`MAX_CONCURRENT_UPLOADS`) |
| Time limit for one ffmpeg run | 30 minutes | [`MediaProcessingService`](../cortex-media-processing-service/src/main/java/com/cortex/cortex_media_processing_service/service/MediaProcessingService.java) (`FFMPEG_PROCESSING_TIMEOUT_M`) |
| Chunks in RAG at once | 1 in prod, where the topic has one partition. Locally up to 3, but one file's chunks usually go one at a time. | [`OrchestrationService`](../cortex-rag-orchestration/src/main/java/com/cortex/cortex_rag_orchestration/service/OrchestrationService.java) (`concurrency`), and the topic's partition count |
| Video descriptions | 1 call per second | [`VisionService`](../cortex-rag-orchestration/src/main/java/com/cortex/cortex_rag_orchestration/service/VisionService.java) (`inferenceRateLimiter`) |
| Wait for description and transcript; for the embedding | 200 seconds; 45 seconds | [`OrchestrationService`](../cortex-rag-orchestration/src/main/java/com/cortex/cortex_rag_orchestration/service/OrchestrationService.java) (`INFERENCE_TIMEOUT_SECONDS`, `EMBED_TIMEOUT_SECONDS`) |
| Speech-to-text tries | 3 | [`TranscriptionService`](../cortex-rag-orchestration/src/main/java/com/cortex/cortex_rag_orchestration/service/TranscriptionService.java) (`maxRetries`) |
| Search | 100 per list, best 15 returned | [`SearchService`](../cortex-rag-orchestration/src/main/java/com/cortex/cortex_rag_orchestration/service/SearchService.java) (`CANDIDATE_LIMIT`), [`SearchRequestDTO`](../cortex-common/src/main/java/com/cortex/cortex_common/dto/SearchRequestDTO.java) (`maxResults`) |
| Agent rounds | 5 | [`AgentService`](../cortex-rag-orchestration/src/main/java/com/cortex/cortex_rag_orchestration/service/AgentService.java) (`MAX_ITERATIONS`) |
| Attached files per question | 128,000 tokens | [rag `application.properties`](../cortex-rag-orchestration/src/main/resources/application.properties) (`chat.context.token-budget`) |
| Chat history | 8 messages each turn, 20 per recall, 50 on reload | [rag `application.properties`](../cortex-rag-orchestration/src/main/resources/application.properties) (`chat.memory.*`, `chat.conversation.reload-rows`) |
| One chat answer | 180 seconds | [`ConversationController`](../cortex-rag-orchestration/src/main/java/com/cortex/cortex_rag_orchestration/controller/ConversationController.java) (`SseEmitter`) |
| Sign-in session | 24 hours without use | [gateway `application-prod.yaml`](../cortex-gateway/src/main/resources/application-prod.yaml) (`spring.session.timeout`) |
| Pass (JWT) | 1 hour | [gateway `application-prod.yaml`](../cortex-gateway/src/main/resources/application-prod.yaml) (`app.jwt.expiration-seconds`) |
| Sweep | Every 5 minutes. A file fails after 45 minutes without progress (2 hours while `UPLOADED`). An upload that never arrived is deleted after 2 hours. | [ingestion `application.properties`](../cortex-ingestion/src/main/resources/application.properties) (`cortex.sweep.*`) |
| Wait for Kafka to accept a message | 150 seconds | [`KafkaSends`](../cortex-common/src/main/java/com/cortex/cortex_common/kafka/KafkaSends.java) (`WAIT`) |

## Read next

- [`CONTEXT.md`](../CONTEXT.md): the words that mean something specific here.
- [`docs/development.md`](development.md): how to run and test it on your machine.
- [`docs/operations.md`](operations.md): how production runs: deploys, alerts and fixes.
- [`docs/adr/`](adr/): the decisions, one per file, with their reasons.
- [`docs/findings/`](findings/README.md): facts learned by running things.
