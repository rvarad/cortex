# Evals for the chat agent

**Status:** Slice 1 is planned (2026-12-31); nothing is built yet. Next: brick 1.
**Branch:** evals
**Started:** 2026-12-31

## Goal

One command asks the chat agent about 50 fixed questions on a frozen library, and a
report shows which answers are wrong and which step broke first: the stored text, the
search, the answer, the source or the refusal. The biggest group gets fixed first, and
the same questions prove the fix.

## Not doing

- **An eval framework.** One test class and one file of questions cover what this needs.
- **A judge model, until it agrees with the grades made by hand.** Slice 3.
- **Evals in CI.** A run needs the frozen database and costs about $0.50 to $1.
- **Changing what the app does with an empty answer.** By design, the question stays and
  nothing is saved (chat.md, Decisions). The run counts it as "no answer".

## Decisions

- **Which database?** — A separate one, `cortex_eval`, in the same `postgres-db`
  container, so the library stays frozen while dev changes. The account is the same; its
  library starts empty there. Only code moves to dev and prod, never this database.
- **Which path does a run take?** — The chat's own: `ConversationService.ask`, which
  streams. Not `AgentService.answer`: the frontend never calls it, and it gets each reply
  whole. Each answer is also a stored chat, so it opens in the browser with its
  citations.
- **What is a wrong answer blamed on?** — The first step that broke: wrong stored text; no
  search, or a bad one; the right minute not found; a wrong answer from the right minute;
  something added that the recording doesn't say; a wrong or missing source; a wrong
  refusal; no answer.
- **Fix the known problems first?** — No. Nothing is fixed before the first full run, so
  every fix has a number to beat.
- **What proves a fix?** — The affected questions five times before and five times after,
  then all questions once. Answers vary, so one run proves nothing.

## Slices

### Slice 1 — the first numbers

**When this slice is done:** every golden question has an answer, a grade and a cause, and
the biggest group is known.

#### 1. The eval library — 🚧

A section in `docs/development.md`: create `cortex_eval`, start ingestion, media and RAG
on it (`SPRING_DATASOURCE_URL`), sign in again so that the account exists there, and go
back to dev. And one command that sends the upload webhook for every waiting file; today
that is one `curl` per file.

**DoD:** one recording completes in `cortex_eval`, and dev's library hasn't changed.

#### Between 1 and 2: the upload and the freeze (Varad)

15 to 20 recordings, about 200 minutes in total, 15 minutes each at most. Dev's 27 minutes
are too few: one search returns up to 15 of them, so it can hardly miss. The mix: 8
normal, 4 on one topic, 3 with code or slides that nobody reads aloud, 2 with several
speakers, 2 not in English. The backend, malware, migrations and Lebowski recordings are
among them, because the questions from real chats need them.

It costs about $2 and takes about 2.5 hours, estimated from one upload (2026-12-29). The $1
spend alert (observability brick 16) doesn't see it: it watches only the prod box, and dev
has no Prometheus. Check Groq's hourly audio limit first and upload in batches:
`TranscriptionService` fails a file after 3 tries.

When every file is complete, the database is dumped to `../cortex_data/evals/`, outside
git. That is the frozen library.

#### 2. Golden questions — ⬜

`golden.yaml`, in RAG's test resources. Each entry has the question, what a right answer
must say, and the file and time it comes from. The file is in git, so nothing in it comes
from a private recording.

About 50: 14 from the chats stored in dev (8 answered wrong, 4 whose recordings are gone,
2 unclear), 15 that Varad writes before reading any stored text, and about 21 that Claude
drafts. They cover one fact, code or a slide on screen, two recordings, a follow-up, a
vague question, an attached file, another language, who said what (a known limit, chat.md),
and at least 10 with no answer in the library.

**DoD:** Varad has checked every expected answer against its recording.

#### 3. The run — ⬜

`AgentEval`, a test class that `mvn verify` doesn't pick up. It asks every question and
saves each search, its results, the answer and Gemini's raw replies. The raw replies come
from a wrapper around the agent's `ChatModel`, in test code only. Without them, a lost
search or a cut-off answer looks like an ordinary bad answer (Footnote).

It always uses `cortex_eval`, and stops if the stored text has changed since the freeze.
Kafka listeners stay off, so a run can't take chunks from a running RAG. It needs the dev
config in this worktree; `AGENTS.md` has the command.

**DoD:** 3 questions run, and the file shows their searches and raw replies. With one
stored word changed, the run refuses to start.

#### 4. The report and the first reading — ⬜

By code: was the right minute found, at which place, and was it cited; empty answers,
seconds, cost. By hand: is the answer right and complete, does it add anything, did it
refuse correctly. Claude grades first, Varad checks. The report also lists what changed
since the run before.

**DoD:** one full run gives one page with every group and its size.

### Slice 2 — fix the biggest group

Planned from Slice 1's numbers. Known candidates, each waiting for its number:

- Questions are embedded as documents: one `task-type`, `RETRIEVAL_DOCUMENT`, serves both.
  The stored vectors can stay.
- Keyword search wants every word in the same minute (`websearch_to_tsquery` in
  `MediaChunkRepository`).
- Keyword search assumes English (`SearchService` falls back to `"en"`).
- The prompt's rules on searching and citing (`AgentService`).
- Code on screen is described, not copied: `VisionService` asks for "a single, highly
  descriptive paragraph". A change here needs a second library from the same recordings.
- Reranking and overlapping chunks, which wait for this harness (chat.md, Not doing).

### Slice 3 — a judge model, and a comparison of Gemini models

Not planned yet. `gemini-2.5-flash` is past its listed retirement date (2026-10-20), so the
comparison may have to come first.

### Slice 4 — real chats

Not planned yet. Each bad answer in a real chat becomes a golden question.

## Done when

1. One command asks all the questions and writes the report.
2. Change one prompt rule and run it again.
3. The report shows which answers got better and which got worse.

## Footnote: bugs to watch for

Found 2026-12-31 by running the agent against a fake Gemini. Only the last one was seen in
a real chat. Each is fixed only if a run shows it, and the ones that never show up are
removed before this plan closes.

- **Lost search.** When Gemini sends two searches in separate chunks,
  `AgentService.streamRound` keeps only the last (`toolCall = response;`). Sign: two
  searches in the raw reply, one in the results.
- **Cut-off answer saved as complete.** `AgentService.answerStream` takes any round without
  a tool call as the answer (`if (toolCall == null)`) and never checks why the reply ended.
  Sign: the raw JSON never closes.
- **Search error read as a result.** When `LibraryTools.searchLibrary` throws, Spring AI
  hands the error to the model as the search result, for example `503`. Sign: an error
  where the passages should be.
- **Search dropped next to text.** When text and a search share a chunk, Spring AI 1.1.2
  drops the search (`allMatch` in `GoogleGenAiChatModel.responseCandidateToGeneration`,
  spring-ai issue 5007). Sign: no answer, and an empty text where the search should be.
- **Sentence stops before a quoted word.** Four times in the answer of 2026-11-27 14:35.
  Its question is one of the 14 from real chats.
