# Operations

How production runs: where it runs, how to deploy it, how to watch it, and how to fix the
known problems. Account details, such as plans and renewal dates, are not kept in the repo.

## Where it runs

- **Cloudflare** runs the DNS for `cortex-media.in` and proxies every request to the box.
- **The box** is one Oracle Cloud Ampere VM (arm64, 4 OCPUs, 24 GB RAM, Ubuntu). Docker
  Compose runs everything in [`docker-compose.prod.yaml`](../docker-compose.prod.yaml): SWAG,
  the frontend, the four services, Postgres, Redis, and the monitoring containers.
- Every container has a `mem_limit`, and together they stay under 12 GB. Each JVM may use 75%
  of its limit for heap (`-XX:MaxRAMPercentage=75.0` in each Dockerfile).
- **SWAG** is the only container open to the internet, on ports 80 and 443. It runs nginx
  ([`nginx/cortex.conf`](../nginx/cortex.conf)), renews a Let's Encrypt certificate by
  itself, and runs fail2ban ([`swag/jail.local`](../swag/jail.local)).
- Adminer, Dozzle and Grafana listen on `127.0.0.1` only. Everything else is reachable only on
  the Docker network.
- Outside the box: Google Cloud Storage and Pub/Sub, Vertex AI, the Gemini API, Groq, Aiven
  (Kafka) and UptimeRobot. How each service signs in to them:
  [architecture.md](architecture.md#how-the-services-sign-in-to-other-systems).

## Files on the box

The repo sits in a folder that also holds its secrets. `deploy.sh` reads them with `../`
paths:

```text
<folder>/
├── .env                  every secret and setting; deploy.sh prints a template if it is missing
├── gcp-credentials.json  the service-account key (Storage Object Admin, Vertex AI User)
├── certs/raw/            Aiven's ca.pem, service.cert and service.key
├── certs/                truststore.jks and keystore.jks, built by deploy.sh
└── cortex/               this repo, on master
    └── swag_config/      SWAG's state: the certificate, and nginx and fail2ban config (git-ignored)
```

## Deploy

On the box, in the repo folder:

```bash
git pull && ./deploy.sh
```

[`deploy.sh`](../deploy.sh):

1. Stops if `../.env`, the GCP key or one of Aiven's certificates is missing.
2. Builds the Java truststore and keystore from Aiven's certificates.
3. Copies `swag/jail.local` into SWAG's config, so fail2ban never bans Cloudflare.
4. Builds the images on the box and starts them (`up -d --build --remove-orphans`).
5. Recreates SWAG, Prometheus and Grafana, so they read their changed config files.

To try a branch on the box before you merge it (a **box check**), check out the branch there
and deploy it. After the merge, check out `master` and deploy again.

## First-time setup

Beyond the files above, a new box or a new Google Cloud project needs:

1. The bucket's CORS rule:
   `gcloud storage buckets update gs://<bucket> --cors-file=gcs-cors.prod.json`
2. A bucket notification for each finished upload. It also creates the topic:
   ```bash
   gcloud storage buckets notifications create gs://<bucket> --topic=cortex-file-ingested \
     --event-types=OBJECT_FINALIZE --object-prefix=uploads/ --payload-format=json
   ```
3. A push subscription that calls the webhook:
   ```bash
   gcloud pubsub subscriptions create cortex-file-ingested-push --topic=cortex-file-ingested \
     --push-endpoint=https://cortex-media.in/api/v1/webhook/notify-upload \
     --ack-deadline=600 --min-retry-delay=10s --max-retry-delay=600s --expiration-period=never
   ```
   Without `--expiration-period=never`, Pub/Sub deletes the subscription after 31 days with no
   uploads ([finding](findings/README.md)). The 600-second ack deadline keeps a short Kafka
   outage from delivering one upload twice.
4. The OAuth client's redirect URI: `https://cortex-media.in/login/oauth2/code/google`.
5. In Cloudflare, an A record from the domain to the box, proxied.

## Watch it

- **UptimeRobot** checks the site, `/actuator/health` and the Kafka broker's port, and sends
  an email when one fails.
- **Grafana** runs on the box at `127.0.0.1:8087`. To open it, add port 8087 in VS Code's Ports
  panel (Remote SSH). It has three dashboards: "Box", "Pipeline" (how files end, what fails)
  and "AI" (what the model calls cost). It sends these alerts by email:

| Alert | What it means | What to do |
|---|---|---|
| Container or service down | A service stopped answering Prometheus, or a container stopped | `docker ps -a`, then read that container's log |
| Container restarted or OOM-killed | A restart outside a deploy, or a kill for memory | If `docker inspect -f '{{.State.OOMKilled}}' <name>` says `true`: [Out of memory](#out-of-memory) |
| Container memory above 90% of its limit | 10 minutes above 90% of its `mem_limit` | An OOM kill comes next: [Out of memory](#out-of-memory) |
| Disk above 85% | The box's root disk is filling up | [Disk full](#disk-full) |
| Service has no connection to the Kafka broker | No broker connection for 5 minutes; `/actuator/health` stays UP | [Kafka lost](#kafka-lost) |
| AI spend above 1 dollar in 24 hours | The model calls cost more than usual, at list price | The "AI" dashboard shows which calls. Nothing stops them by itself |
| A file failed | The sweep cleaned a failed file, about 50 minutes after it failed | The "Pipeline" dashboard shows the root cause: `Unauthorized` is a wrong key, `TooManyRequests` a model's rate limit |

- **Logs:** Dozzle at `127.0.0.1:8086`, or `docker logs <container>`, for the current
  container. Every container logs to the host's journal, which keeps lines from before a
  deploy: `journalctl CONTAINER_NAME=<container>`. Ingestion, media and RAG put the file id
  and the trace id on every line: search for either to follow one file.
- **Traces:** Grafana, Explore, Tempo. `{span.fileId="<id>"}` finds an upload's trace, from
  the webhook to the last chunk's embedding. Tempo keeps 7 days.
- **Database:** Adminer at `127.0.0.1:8085`.

## Fix known problems

### The site is down

Cloudflare's error page gives a code:

- **521:** nothing answered on the box. Check that `swag` runs (`docker ps -a`), and read its
  log. If fail2ban banned Cloudflare's addresses: `docker exec swag fail2ban-client unban --all`.
- **522:** the box itself doesn't answer. Check the VM in the Oracle console.
- **526:** the box's certificate expired or is invalid. Cloudflare checks it on every request.
  Check its dates, then test a renewal, which saves nothing:
  ```bash
  docker exec swag openssl x509 -noout -dates -in /config/keys/cert.crt
  docker exec swag certbot renew --dry-run --config-dir /config/etc/letsencrypt \
    --logs-dir /config/log/letsencrypt --work-dir /tmp/letsencrypt
  ```

### Uploads never start

The file stays `PENDING` and its timeline stays empty, until the sweep deletes it after 2
hours. The webhook was never called:

1. Check the subscription: `gcloud pubsub subscriptions describe cortex-file-ingested-push`.
   `pushEndpoint` must be the webhook, and `expirationPolicy` must be `{}` (never). If the
   subscription is gone, create it again ([First-time setup](#first-time-setup), step 3).
2. Check ingestion's log for `Received notification`: each webhook call logs one. A failed
   call answers 500, and Pub/Sub sends it again later.

### Kafka lost

Files stop moving between the services. The sweep fails each one after 45 minutes of silence
(2 hours while `UPLOADED`). Check in the Aiven console that the service runs. If Kafka is gone
for good, see the parked entry
["Move Kafka off Aiven"](parked/README.md#move-kafka-off-aiven-to-self-hosted-redpanda-on-the-box).

### Disk full

Each deploy builds images on the box and leaves the old ones behind:

```bash
docker system df          # what uses the space
docker image prune -f     # dangling images: earlier builds whose tag moved on
docker builder prune -f   # the build cache
```

### Out of memory

Raise the container's `mem_limit` in `docker-compose.prod.yaml`, keep the total under 12 GB,
and deploy. A JVM's heap grows with its limit.

### A stuck or failed file

The sweep fails a file that goes silent: after 45 minutes, or 2 hours while `UPLOADED`
([ADR-0016](adr/0016-sweep-fails-silent-files-and-removes-data.md)). The file page's timeline
shows the last step it reached. For the reason, search the logs for the file id.

## Backups

There are none. If the box is lost, the database and the monitoring history are lost. The
files in GCS stay, but nothing lists them ([parked](parked/README.md#back-up-the-database)).

## Read next

- [architecture.md](architecture.md): the parts, and how a file moves through them.
- [development.md](development.md): running and testing it on your machine.
- [findings](findings/README.md): facts learned by running it, such as the Pub/Sub
  subscription that expired.
