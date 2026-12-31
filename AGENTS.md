# Cortex

Java 21 / Spring Boot 3.5.x (differs per module; check its `pom.xml`) / Spring AI 1.1.2. Five Maven modules plus a Next.js
frontend. `README.md` says what it does. `docs/architecture.md`: how the services, data and
sign-in fit together. `docs/development.md`: running and testing locally. `docs/operations.md`:
the prod box: deploys, alerts and fixes.

## Commands

```bash
docker compose up -d postgres redis kafka  # local infra only
cd cortex-frontend && npm run dev | build | lint
```

### Maven

**`mvn` is not on the dev machine's `PATH`, and the repo root has no wrapper.** Each module has
one, and any of them builds the whole repo. Run it from the repo root, in PowerShell:

```powershell
.\cortex-ingestion\mvnw.cmd -B verify                          # what CI runs: build + tests, all modules
.\cortex-ingestion\mvnw.cmd -B -pl <module> -am test-compile   # after touching one module
.\cortex-ingestion\mvnw.cmd -B -pl <module> -am test           # one module's tests, and cortex-common's
.\cortex-ingestion\mvnw.cmd -B -pl <module> -am test "-Dtest=<TestClass>" "-Dsurefire.failIfNoSpecifiedTests=false"
.\cortex-ingestion\mvnw.cmd -B -pl <module> -am -DskipTests package   # the jar, in <module>/target
```

- In Git Bash: `sh ./cortex-ingestion/mvnw`, with the same arguments.
- Where these docs say `mvn`, use the wrapper. CI has a real `mvn`.
- Keep `-am` ("also make"). Without it, Maven takes `cortex-common` from `~/.m2`, an old copy
  that lacks your change.
- Keep the quotes around `-D` arguments that contain a dot: PowerShell splits them otherwise.
- `compile` does not compile test sources. Use `test-compile` or `verify`.

## Things that will surprise you

- **`cortex-ingestion` owns the schema.** Every Flyway migration lives there, for
  every table and column, including ones only rag-orchestration queries (e.g.
  `media_chunk.search_vector`). All three JPA services
  run `ddl-auto=validate`, so a missing migration breaks services you didn't touch.
  See `.claude/rules/db-schema.md`.
- **The root `pom.xml` aggregates but does not parent.** Each module parents to
  `spring-boot-starter-parent` directly, so versions are set per module, not
  inherited from the root.
- **CI runs on `master`, `production-hardening` and `development` and PRs to `master` only.** Pushes to a feature branch run
  nothing. Run `mvn -B verify` locally or open the PR. CI runs only the Maven build: after a
  frontend change, run `npm run lint` and `npm run build` yourself.
- **ripgrep respects `.gitignore`, which excludes every `application-dev.properties`
  and `application-dev.yaml`.**
  A search that finds no occurrence of a config key proves nothing. Open the file.
- **A new worktree has no dev config.** All of it is gitignored, so `git worktree add` leaves
  it out. When you create a worktree, copy it from the main worktree:

  ```bash
  main=$(git worktree list --porcelain | sed -n '1s/^worktree //p')
  (cd "$main" && cp --parents cortex-*/src/main/resources/application-dev.* \
    cortex-frontend/.env.development "<absolute path of the new worktree>")
  ```

## How work happens here

- Explore, then plan, then code. Don't edit during exploration.
- **Decisions** live in `docs/adr/`, **facts learned by running things** in
  `docs/findings/`, **the feature in flight** in `docs/plans/`, **parked work** in
  `docs/parked/`. Read the relevant ADRs before proposing an architecture change;
  several were expensive to reach. Before writing an ADR, a finding or a parked entry,
  read its template: `docs/adr/0000-template.md`, `docs/findings/TEMPLATE.md`,
  `docs/parked/TEMPLATE.md`.
- Vocabulary is in `CONTEXT.md`. Use those words; don't drift to the synonyms it
  lists under `_Avoid_`.
- If a reader would think a line is a mistake, the comment saying why goes on that
  line, in the same edit. Not in a doc.
- **Instructions persuade, code enforces.** If something must hold — a budget, a
  scope, an ownership check — it goes in the code, not in a prompt or a comment.
- **When behaviour and code disagree, instrument.** Turn on a debug setting, log a
  stack trace, timestamp the stream. Reasoning from config files has produced about
  ten wrong theories in this repo and solved nothing.
- **One run is not evidence** for anything involving a model. Sampling varies. Run
  it five times before concluding the behaviour changed.
- **Before believing a measurement, know what it measures.** Postman renders SSE
  only on close; Chrome strips cookies from HAR exports; `mvn compile` skips test
  sources. Each has cost an afternoon here.
