# Cortex — Domain Language

Words that mean something specific here, or that collide with another meaning
elsewhere in this repo. Use these; avoid the listed alternatives.

Not a tutorial. General concepts (embedding, token, hallucination) aren't defined —
any reader already knows them, and defining them dilutes the entries that matter.

Update it when you catch yourself, or a session, using two words for one thing or
one word for two things. Not on a schedule.

## Terms

**chunk**
A ~60-second slice of one media file: transcript, visual summary, embedding,
start/end timestamps, one row in `media_chunk`.
_Not_: a read boundary in an HTTP or SSE stream. That's a **frame**.

**segment**
One piece of a generated answer, with its citation numbers — `AnswerSegmentDTO`.
_Not_: Whisper's per-~3s units in `verbose_json` (always say **transcription
segment**), and not ffmpeg's `-f segment` muxer (always say **the segment muxer**).

**source**
A chunk that an answer cites — `SourceRefDTO`: file display name, timestamp, chunk
index.
_Avoid_: reference.
_Not_: the original uploaded file (the **original**, or **master** when contrasting
with derivatives), and not a library's source code.

**citation**
The pointer inside an answer (`[1]`).
_Avoid_: chip (that's the UI affordance that renders a citation).

**original** / **derivative**
The uploaded file as it arrived is the **original** (or **master**). The normalized
playback copy and the chunks are **derivatives**. Multiple copies is the intended
design, not a smell.

**failed**
A file that can never reach `COMPLETED` unless a person acts (a retry, a new
upload). We find this in one of two ways: an error stops its processing, or it
makes no progress for too long. Status `FOR_CLEANUP` until the sweep removes
its data, then `FAILED`. The UI shows both as failed.
_Not_: **rejected** — the user's input was bad (too big, too long, corrupted);
the pipeline did its job. _Not_: a file without a playback copy — it is still
searchable and ends `COMPLETED` with playback `UNAVAILABLE`. _Not_: a file whose
work is all done but whose completion check never ran again — that file is stuck,
and running the check again completes it.

**terminal**
A file status the pipeline never changes: `COMPLETED`, `REJECTED`, `FOR_CLEANUP`, `FAILED`,
`FOR_DELETION` (`FileStatusEnum`). Only the sweep and Delete move a file out of one (ADR-0015).

**glass box**
The live timeline of a file's processing, shown on its page. Every service sends events to
it. A lost event leaves a gap in the timeline; it never fails the file.
_Not_: the file's status. The `file_metadata` row is the truth about a file.

**completion trigger**
An event after which ingestion checks whether a file is complete: `CHUNKING_COMPLETE`,
`EMBEDDING_COMPLETE`, `NORMALISATION_COMPLETE` or `NORMALISATION_FAILED`. If one is lost, the
sweep runs the check later (ADR-0014, 2026-10-30 amendment).

**boundary**
A place where work enters a service: an HTTP request, a Kafka record, a background task we
start, a gRPC call, an SSE stream. The only place a failure is logged as an error (ADR-0014).

**sweep**
Ingestion's scheduled job (`Sweep`). Rule 1 fails a file that has been silent too long, rule
2 removes a failed file's data, rule 3 removes a deleted file. **Silence** is the time since
a file's last pipeline event (ADR-0016).
_Avoid_: sweeper, cleanup job.

**normalization**
Making a copy of an upload that browsers can play, when the original can't play as it is
(ADR-0006). Code spells it `normalisation` (`NORMALISATION_*`, `normalisationSlots`). The
event names are stored in the database, so the code keeps that spelling.

**context window**
The model's input limit. Always two words.
_Not_: `MediaProcessingContext`, the per-job state object in media-processing —
always written as the full type name.

**slice**
One planning pass over part of a feature — the chunk broken into bricks in a single
planning session. Not a shipping boundary; merges are decided separately.

**brick**
One unit of work inside a slice, and one commit. Sized by what you can review in one
sitting. Leaves the system working.
_Avoid_: step. `MEDIA-PLAYBACK-PLAN.md` used "Step" for this; **brick** wins.

**parked**
Work seen while building something and set aside, that may be done later. Kept in
`docs/parked/` until someone takes it up.
_Avoid_: follow-up, backlog.
_Not_: a plan's Not doing item that will never be done. That one goes with its plan.

**the box**
The one production server, an Oracle Cloud ARM machine that runs every container. A **box
check** is a check run there with the working branch deployed, before the merge: for that
time, the box is the staging server.

## Flagged ambiguities

- "step" meant both a unit of work and an SSE status event. Resolved: a unit of
  work is a **brick**; what the user sees while the agent works is a **step event**.
- "source" meant both the original upload and a cited chunk. Resolved: the upload
  is the **original**; a cited chunk is a **source**.
- "sweeper" (ADR-0014) and "sweep" (ADR-0016) named one job. Resolved: **sweep**.
