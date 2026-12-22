# OBRAA for Harvard Dataverse

**Automatic Internet Archive preservation, machine-readable AI scraping consent, and global indexing for every dataset your Dataverse publishes — without moving a single file or changing your existing DOIs, ARKs, or Handles.**

---

## Why Repository Managers Install This

If you run a Harvard Dataverse installation for a university, research institute, or government agency, three operational headaches keep coming up:

1. **Link rot breaks citations.** Servers migrate, domains expire, and grants end. When a dataset landing page goes dark, every paper citing that DOI or ARK hits a dead end.
2. **Researchers are asking for AI scraping controls.** Dataverse does not natively serve per-dataset machine-readable Text and Data Mining (TDM) or AI opt-out headers (`TDM-Reservation`, IETF `Content-Usage`, `Content-Signal`, `X-Robots-Tag: noai`).
3. **Datasets stay trapped in local silos.** Getting every published dataset into OAI-PMH crosswalks (`oai_dc`, `oai_datacite`, `oai_openaire`), IndexNow search engines, and an institutional Chain of Title usually requires custom scripts or migrating PID providers.

**`dataverse-obraa`** solves all three on every dataset publication via a single `< 3 KB` metadata push to **OBRAA** (`dx.obraa.org` / `obraa.org`).

- **Keep your existing PIDs:** Works identically with **DataCite DOIs**, **EZID DOIs**, **Crossref DOIs**, **ARKs** (`gdcc/pids-ark` or any NAAN), and **Handles**.
- **Keep your existing files on your own server:** OBRAA is **not** a file host. No dataset files, PDFs, or BagIt zips are ever uploaded to OBRAA.
- **Keep your existing BagIt archiver:** Already archiving to S3, DuraCloud, or local disk? Set `delegate-archiver-class` and run both simultaneously.
- **Never blocks a researcher from publishing:** Fails open by default (`fail-on-error=false`). Even if `dx.obraa.org` is unreachable, dataset publication completes normally.

---

## What Leaves Your Server (and What Never Does)

| Sent to `dx.obraa.org` (Public Metadata Only, `< 3 KB` JSON) | Never Leaves Your Dataverse Server |
| :--- | :--- |
| Canonical PID (`10.xxxx/...`, `ark:...`, or `hdl:...`) | Dataset files, data tables, PDFs, or binaries |
| Public Dataverse landing URL (`/dataset.xhtml?persistentId=...`) | Private or unpublished draft datasets |
| Title, authors, primary author ORCID (if present), plain-text abstract | Restricted or embargoed file names and download URLs |
| Publication date, license / rights status, collection & publisher name | User accounts, API keys, or Dataverse database credentials |
| AI consent policy (`tdm_reservation`, `ai_disclosure`) | BagIt archive zips |
| Optional v1.0 SHA-256 digest computed from file checksums only (no filenames) | Raw file contents |

---

## How It Works

`dataverse-obraa` implements Harvard Dataverse's official `AbstractSubmitToArchiveCommand` and attaches to Dataverse's built-in `PostPublishDataset` `"archiver"` workflow step — requiring **zero changes to Dataverse core source code**.

```text
Researcher clicks "Publish Dataset" (DOI, ARK, or Handle)
        │
        ▼
Dataverse PostPublishDataset ("archiver" step)
        │
        ├── (Optional) Existing S3 / Local / DuraCloud Archiver runs first
        │
        └── ObraaSubmitToArchiveCommand (< 3 KB JSON) ──► https://dx.obraa.org/api/link/upsert
                                                                   │
                          ┌────────────────────────────────────────┼────────────────────────────────────────┐
                          ▼                                        ▼                                        ▼
                  Internet Archive                         dx.obraa.org Resolver                      obraa.org Portal
             (SPN2 / IAS3 landing-page               (AI consent headers + ?info record)        (OAI-PMH, IndexNow,
               link-rot snapshot)                                                                Chain of Title)
```

On success, Dataverse records `https://dx.obraa.org/<pid>?info` in the dataset version's `archivalCopyLocation` (`ARCHIVAL_STATUS_SUCCESS`), giving data stewards a verifiable audit trail directly inside Dataverse.

---

## 5-Minute Production Quickstart (Docker / Dataverse 6.12+)

### 1. Get Your Institutional Partner Token
Sign in to [`obraa.org/organization`](https://obraa.org/organization) and copy your Partner Bearer token (`ob_partner_...`).

### 2. Compile & Bake Into `dataverse.war`'s `WEB-INF/lib/`
Because Dataverse's `ArchiverUtil` loads `:ArchiverClassName` via `Class.forName(...)` inside `dataverse.war`, the JAR must live in `WEB-INF/lib/` (not Payara's `domain1/lib/`). The cleanest way is a 2-stage Dockerfile build directly against `gdcc/dataverse:latest` (JDK 21):

```dockerfile
FROM gdcc/dataverse:latest AS dvbase

FROM eclipse-temurin:21-jdk AS obraa-builder
WORKDIR /build
COPY --from=dvbase /opt/payara/deployments/dataverse/WEB-INF/classes /dv-classes
COPY --from=dvbase /opt/payara/deployments/dataverse/WEB-INF/lib /dv-lib
COPY --from=dvbase /opt/payara/appserver/glassfish/modules /payara-modules
COPY src/main/java /build/src
RUN mkdir -p /build/classes && \
    find /build/src -name "*.java" > /build/sources.txt && \
    javac -cp "/dv-classes:/dv-lib/*:/payara-modules/*" -d /build/classes @/build/sources.txt && \
    jar cfe /build/dataverse-obraa-1.0.0.jar org.obraa.dataverse.archiver.ObraaReconcileCli -C /build/classes .

FROM dvbase
USER root
COPY --from=obraa-builder /build/dataverse-obraa-1.0.0.jar /opt/payara/deployments/dataverse/WEB-INF/lib/dataverse-obraa-1.0.0.jar
RUN chown payara:payara /opt/payara/deployments/dataverse/WEB-INF/lib/dataverse-obraa-1.0.0.jar
USER payara
```

### 3. Add Standard Dataverse MicroProfile Environment Variables
Add these to your `dataverse` container (see [`docker-compose.example.yml`](docker-compose.example.yml)):

```yaml
environment:
  - dataverse_archiver_obraa_api__url=https://dx.obraa.org
  - dataverse_archiver_obraa_api__token=${OBRAA_API_TOKEN}
  - dataverse_archiver_obraa_tdm__reservation=true
  - dataverse_archiver_obraa_ai__disclosure=none
  - dataverse_archiver_obraa_fail__on__error=false
```

### 4. Activate the Archiver & `PostPublishDataset` Workflow
Run [`install-workflow.sh`](install-workflow.sh) (passing your Dataverse `:BlockedApiKey` if `/api/admin` is locked down, which is standard in production):

```bash
DATAVERSE_URL=http://127.0.0.1:8080 \
DATAVERSE_UNBLOCK_KEY="<your_:BlockedApiKey>" \
./install-workflow.sh
```

---

## Configuration Reference

Follows Dataverse 6.x MicroProfile Config conventions (`-Ddataverse.archiver.obraa.<option>` or Docker env `dataverse_archiver_obraa_<option>` with `-` mapped to `__`):

| Docker Env Var | JVM System Property | Default | Purpose |
| :--- | :--- | :--- | :--- |
| `dataverse_archiver_obraa_api__url` | `dataverse.archiver.obraa.api-url` | `https://dx.obraa.org` | OBRAA Resolver API base URL |
| `dataverse_archiver_obraa_api__token` | `dataverse.archiver.obraa.api-token` | `""` (no-op) | Institutional Partner Bearer token (`ob_partner_...`) |
| `dataverse_archiver_obraa_tdm__reservation` | `dataverse.archiver.obraa.tdm-reservation` | `true` | `true` = reserve rights / opt out of AI training; `false` = allow TDM |
| `dataverse_archiver_obraa_ai__disclosure` | `dataverse.archiver.obraa.ai-disclosure` | `none` | `none`, `editorial_assist`, `computational_tool`, `synthetic` |
| `dataverse_archiver_obraa_timeout__ms` | `dataverse.archiver.obraa.timeout-ms` | `6000` | HTTP timeout in milliseconds (`1000`–`30000`) |
| `dataverse_archiver_obraa_fail__on__error` | `dataverse.archiver.obraa.fail-on-error` | `false` | Keep `false` so OBRAA outages never roll back dataset publication |
| `dataverse_archiver_obraa_delegate__archiver__class` | `dataverse.archiver.obraa.delegate-archiver-class` | `""` | Optional existing Dataverse archiver to run first (e.g., `S3SubmitToArchiveCommand`) |
| `dataverse_archiver_obraa_site__url` | `dataverse.archiver.obraa.site-url` | `DATAVERSE_SITEURL` | Override public base URL for landing links |

---

## Day-2 Operations CLI (Pre-Flight, Backfill & Deaccession Sync)

The same JAR doubles as a zero-dependency admin CLI (`java -jar dataverse-obraa-1.0.0.jar ...`):

```bash
# 1. Test your Partner API token before enabling live sync
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar --check

# 2. Backfill existing published datasets (rate-limit safe, uses Dataverse's native Admin Archive API)
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --backfill --dataverse-url https://repo.example.edu --dataverse-token <ADMIN_API_KEY> --delay-ms 600 --limit 100

# 3. Tombstone deaccessioned datasets (recommended as a daily cron, since Dataverse has no PostDeaccession workflow)
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --reconcile-deaccessions --dataverse-url https://repo.example.edu --dry-run

# 4. Manually tombstone a single PID
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --tombstone 10.7910/DVN/EXAMPLE --reason "Deaccessioned by repository administrator."
```

---

## Troubleshooting

- **Staging / localhost installs:** `dataverse-obraa` automatically skips `localhost`, `.local`, and RFC1918 private IPs (`10.x`, `192.168.x`, `172.16–31.x`) with an `INFO` log instead of failing with `400 INVALID_URL`.
- **PermaLinks (`perma:...`):** Datasets using `perma:` are skipped cleanly (`INFO` log) because OBRAA resolves DOIs, ARKs, and Handles.
- **Version 2+ updates:** Initial v1.0 SHA-256 fingerprints are immutable in OBRAA. On v1.1 / v2.0+, `dataverse-obraa` automatically sends the updated `version` number without overwriting `sha256` (and automatically retries if `409 IMMUTABLE_INITIAL_FINGERPRINT` is encountered during backfill).
- **Security:** Bearer tokens are always masked in Payara logs (`ob_partner_***xxxx`).

---

## License

Apache License, Version 2.0. See [`LICENSE`](LICENSE).
