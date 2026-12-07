# Parked

Work seen while building something and set aside, that may be done later. Each entry
says where it came from and why it was not done then. Use `TEMPLATE.md`.

When you take one up, or decide never to do it, delete its entry. Git history keeps it.

## Retry a failed chunk or job, with backoff and a dead-letter topic

**From:** failure-boundaries, 2026-10-05 (ADR-0014)
**Why not then:** The right retry depends on which failures pass on their own, and the
boundary logs did not show that yet. A retry of bad input only costs money.
**What would bring it back:** ADR-0014, What would change our mind.

## Add timeouts to the outbound calls that have none

**From:** failure-boundaries, 2026-10-05 (ADR-0014); failed-states, 2026-11-04
**Why not then:** Deferred with retries (ADR-0014). The sweep fails a file whose call
hangs, but the thread stays hung and keeps its slot. Media has two.

## Stop the media job when rag fails its file

**From:** failed-states, 2026-11-04
**Why not then:** Rag's skip already stops the model cost. What is left is the job's CPU
and one of media's two executor slots, until the job ends.

## Remove the `chunks/…` objects of completed files

**From:** failed-states, 2026-11-04
**Why not then:** Separate work, for example a GCS lifecycle rule. Only rag reads these
objects, minutes after upload, but they stay for every completed file.

## Make the webhook idempotent

**From:** failed-states, 2026-11-04
**Why not then:** Out of scope. A webhook delivered twice for a file still processing
starts a second job. The plan only stopped it from changing a terminal file.

## Check what the agent does with an attached file that later failed

**From:** failed-states, 2026-11-04
**Why not then:** Out of scope, and not checked. After cleanup, the file's chunks are
gone.

## Delete `pipeline-status.tsx`

**From:** failed-states, 2026-11-04
**Why not then:** Nothing imports it (`src/components/files/`), so it is a separate
cleanup.

## An upload progress tracker, and a better upload toast

**From:** failed-states, 2026-11-19
**Why not then:** Separate frontend work.

## Clear a cleaned file's object names

**From:** failed-states, 2026-11-19
**Why not then:** Low priority. After rule 2, a `FAILED` row keeps `object_name` and
`playback_object_name`, though the objects are gone. Clearing them needs a migration
that drops `object_name`'s `NOT NULL` (V1), the entity's `@NonNull @NotBlank` and
`nullable = false` removed, and a null check in every reader of `objectName`
(`deleteObject` fails on a null). Harmless meanwhile: a late webhook for the object
finds a `FAILED` row, logs INFO and starts nothing.

## Empty media's temp directory at startup

**From:** failed-states, 2026-11-19
**Why not then:** Low priority. The job's `finally` deletes its directory under
`/tmp/media-processing-service-chunks/` on success and on failure, but not when the
process is killed (container stopped, JVM crash). At startup no job runs, so everything
under that directory is left over.

## Log a 404 on the events stream once

**From:** failed-states, 2026-11-22
**Why not then:** Not that brick's work. Opening the event stream of a deleted file
logs two WARN lines: `ApiExceptionHandler` ("answered 404: null"), then Spring's
`ExceptionHandlerExceptionResolver` ("Resolved [ResponseStatusException: 404
NOT_FOUND]").

## Test the `fileId` in the upload response

**From:** failed-states, 2026-11-23
**Why not then:** The fix was one line (`361491a`), checked by hand in the browser.
Without the `fileId`, a finished upload's card shows only once its webhook marks it
`UPLOADED`.

## Fix the dashboard's lint error

**From:** failed-states, 2026-11-23
**Why not then:** It was there before this work. `npm run lint` reports
`react-hooks/set-state-in-effect` on the dashboard's effect that calls `fetchFiles`.
CI does not lint the frontend.

## Move Kafka off Aiven to self-hosted Redpanda on the box

**From:** keeping Kafka up as the Aiven trial lapses.
**Why not then:** not now, by choice; the Aiven broker is still up. A migration, not a fix.
**What would bring it back:** The broker is powered off, or the free tier's limits get in
the way. It now runs on Aiven's free tier, with no end date (125 KB/s each way, 5 topics);
the paid floor is ~$200/mo.

Shape when taken up: Redpanda is Kafka wire-compatible, so it is config, not code — point
`spring.kafka.bootstrap-servers` at a single-node Redpanda in compose, create the topics,
done; ADR-0014's boundary handlers are untouched. It is also a net deletion — the internal
Docker network drops the mTLS keystores (the JKS generation and `changeit` passwords in
`deploy.sh`). Single node has no replication, which matches the in-flight loss ADR-0014
already accepts: do not add replication.

## Authenticate the upload webhook

**From:** docs-update, 2026-12-04
**Why not then:** Low risk. The gateway and ingestion let anyone post to
`/api/v1/webhook/**` (both `SecurityConfig` files). An object name holds a random UUID, so a
forged call can't guess one. With a known name, it can start a second job for a file still
processing (see "Make the webhook idempotent").

Shape when taken up: a Pub/Sub push subscription can attach a Google-signed OIDC token for a
service account. The webhook then checks its signature, audience and email.

## Remove media's unused AI libraries, settings and keys

**From:** docs-update, 2026-12-04
**Why not then:** Harmless. Media's code has called no model since the AI work moved to rag
(`6943c9b`). But its `pom.xml` still has `google-genai` and two Spring AI starters, its
properties files set their models and keys, and the prod compose passes it the Groq and
Gemini keys. Remove them in one change, then check that media starts: a starter left
behind may fail without its key. Then drop the note in `docs/development.md`.

## Remove the unused document topic

**From:** docs-update, 2026-12-04
**Why not then:** Harmless. `KafkaProducerService.determineTopic` sends any upload that is
not video or audio to `cortex.file.ingested.document`. Uploads accept only video and audio
(`GcsStorageService.ALLOWED_CONTENT_TYPES`), and nothing listens on that topic. It doesn't
exist on the broker, so the change is code and config only.

## Build and lint the frontend in CI

**From:** docs-update, 2026-12-04
**Why not then:** Fix the dashboard's lint error (above) first, or the new lint step fails
at once. Today `ci.yaml` runs only `mvn -B verify`, so a change that breaks
`npm run build` reaches `master` unseen.

## Back up the database

**From:** docs-update, 2026-12-04
**Why not then:** Never set up. Postgres keeps everything in one Docker volume on the box
(`postgres-data`), with no copy anywhere else. If the box or its disk is lost, the users,
file rows, transcripts, embeddings and chats go with it. The media files stay in GCS, but
nothing lists them.

## Let rag process 3 chunks at once in prod

**From:** docs-update, 2026-12-04
**Why not then:** Found while writing the docs, and the gain is not measured. Rag's
listener runs 3 threads (`OrchestrationService`, `concurrency = "3"`), but on Aiven
`media-chunk-uploaded` has one partition, so only one thread gets work. Locally the topic
has 3 partitions.

Seen in traces (observability brick 10). In dev, with 3 partitions and no key, all 5 chunks
of one file went to partition 0 (trace `3a3e0145`, offsets 4–8): about 40 s each, 3.5
minutes in rag, while media had finished in 16 s. On the box (2026-12-07), 11 chunks ran
in rag from +19 s to +204 s; media had finished at +20 s. Three calls in flight have not
been checked against the model quotas.

Shape when taken up: give the topic 3 partitions on Aiven, and have media send each chunk
event with its `chunkId` as the key (the `media-chunk-uploaded` send in
`MediaProcessingService`). Without a key, the producer sends about 16 KB of records to one
partition before it switches, so one file's chunks still land together. Rag's rate
limiters already cap vision at 1 call a second and transcription at 20 a minute
(`VisionService`, `TranscriptionService`). Check Groq's audio-seconds limits too.

## Log a lost completion trigger as a WARN, not a failed job

**From:** observability Slice 2, 2026-12-07 (`mvn -B verify` before the box check)
**Why not then:** It was there before Slice 2, and it is not about tracing. A lost
trigger is no failure (ADR-0015): the sweep completes the file. The `media.job` span now
says so, but media's boundary (`BackgroundTask`) logs every exception that reaches it as
`ERROR [media job] failed`, `CompletionTriggerLostException` too. ADR-0014 gave it its
own type so a boundary could tell it apart; media's does not. A false alarm only.
**What would bring it back:** An alert or panel that counts ERROR lines (Slice 3), or
someone chasing a "failed" file that completed.
