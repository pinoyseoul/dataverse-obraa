# dataverse-obraa

An archiver plugin for Harvard Dataverse 6.12+ that connects published datasets to [OBRAA](https://obraa.org) (`dx.obraa.org`).

When a dataset is published, the plugin sends a small JSON metadata record (under 3 KB) to OBRAA. That single request does three things for the dataset:

1. Requests an Internet Archive snapshot of the dataset's public page so citations still work if your server moves or goes offline.
2. Serves AI and TDM consent headers (`TDM-Reservation`, `TDM-Policy`, `Content-Usage`, `Content-Signal`, and `X-Robots-Tag: noai, noimageai`) on the OBRAA resolver page so researchers can opt out of AI training crawlers.
3. Indexes the dataset metadata in OAI-PMH (`oai_dc`, `oai_datacite`, `oai_openaire`), IndexNow, and your organization's page on `obraa.org`.

It works with whatever persistent identifier your Dataverse already uses: DataCite DOIs, EZID DOIs, Crossref DOIs, ARKs (including [`gdcc/pids-ark`](https://github.com/gdcc/pids-ark)), and Handles. It does not upload dataset files, PDFs, or BagIt zips to OBRAA, and it does not require any changes to Dataverse core code.

## How It Works

The plugin implements `edu.harvard.iq.dataverse.engine.command.impl.AbstractSubmitToArchiveCommand` and runs through Dataverse's built-in `PostPublishDataset` `"archiver"` workflow step.

```mermaid
flowchart LR
    DV["Harvard Dataverse 6.x<br/>(DOI, ARK, or Handle)"]
    WF["PostPublishDataset<br/>Built-in archiver step"]
    CMD["ObraaSubmitToArchiveCommand<br/>(WEB-INF/lib)"]
    DEL["Optional Existing Archiver<br/>(S3 / Local / DuraCloud)"]
    API["dx.obraa.org<br/>POST /api/link/upsert"]
    IA["Internet Archive<br/>SPN2 + IAS3 Snapshot"]
    RES["dx.obraa.org Resolver<br/>AI/TDM Headers + ?info"]
    IDX["obraa.org Portal<br/>OAI-PMH + IndexNow"]

    DV -->|"Dataset published"| WF
    WF -->|"Class.forName"| CMD
    CMD -.->|"Runs first if set"| DEL
    CMD -->|"Metadata JSON (< 3 KB)"| API
    API --> IA
    API --> RES
    API --> IDX
```

When the sync succeeds, Dataverse saves `https://dx.obraa.org/<pid>?info` in `DatasetVersion.archivalCopyLocation` with `status: "success"`.

If your repository already uses another Dataverse archiver (such as `S3SubmitToArchiveCommand` or `LocalSubmitToArchiveCommand`), you can set `delegate-archiver-class`. Your existing archiver runs first and keeps its `archivalCopyLocation` record, and OBRAA runs right after.

If `dx.obraa.org` is temporarily down or returns `429` or `5xx`, the plugin retries up to two times, logs a warning with a masked token (`ob_partner_***xxxx`), and still returns `WorkflowStepResult.OK` by default so dataset publication is never blocked or rolled back.

## What Is Sent and What Stays on Your Server

| Sent to `dx.obraa.org` | Stays on your Dataverse server |
| :--- | :--- |
| Persistent identifier (`10.xxxx/...`, `ark:...`, or `hdl:...`) | All dataset files, tables, and binaries |
| Public dataset page URL (`/dataset.xhtml?persistentId=...`) | Unpublished drafts and private datasets |
| Title, authors, primary author ORCID (if set), plain-text abstract | Restricted or embargoed file names and download links |
| Release date, license, rights status, collection and publisher name | User accounts, Dataverse API keys, and database credentials |
| AI consent settings (`tdm_reservation`, `ai_disclosure`) | BagIt archive zips |
| Optional v1.0 SHA-256 hash built from file checksums only (no filenames) | Raw file contents |

## Installation

### 1. Get a Partner Token

Sign in to [obraa.org/organization](https://obraa.org/organization) and create an institutional Partner Bearer token (`ob_partner_...`).

### 2. Build the JAR and Put It in `WEB-INF/lib`

> [!IMPORTANT]
> Dataverse loads `:ArchiverClassName` with `Class.forName(...)` inside `dataverse.war`. Put `dataverse-obraa-1.0.0.jar` in `/opt/payara/deployments/dataverse/WEB-INF/lib/`, not in Payara's `domain1/lib/`.

If you build Dataverse with Docker, compile the plugin in a second build stage against `gdcc/dataverse:latest` (Java 21):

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

### 3. Add Configuration

Settings follow Dataverse 6.x MicroProfile Config names (`-Ddataverse.archiver.obraa.<option>` for JVM flags, or `dataverse_archiver_obraa_<option>` for Docker environment variables with hyphens written as `__`):

| Docker Environment Variable | JVM System Property | Default | Description |
| :--- | :--- | :--- | :--- |
| `dataverse_archiver_obraa_api__url` | `dataverse.archiver.obraa.api-url` | `https://dx.obraa.org` | OBRAA API base URL |
| `dataverse_archiver_obraa_api__token` | `dataverse.archiver.obraa.api-token` | `""` (disabled) | Partner Bearer token (`ob_partner_...`) |
| `dataverse_archiver_obraa_tdm__reservation` | `dataverse.archiver.obraa.tdm-reservation` | `true` | `true` opts out of AI/TDM scraping; `false` allows TDM |
| `dataverse_archiver_obraa_ai__disclosure` | `dataverse.archiver.obraa.ai-disclosure` | `none` | `none`, `editorial_assist`, `computational_tool`, or `synthetic` |
| `dataverse_archiver_obraa_timeout__ms` | `dataverse.archiver.obraa.timeout-ms` | `6000` | HTTP timeout in milliseconds (`1000` to `30000`) |
| `dataverse_archiver_obraa_fail__on__error` | `dataverse.archiver.obraa.fail-on-error` | `false` | Leave `false` so remote errors do not block publishing |
| `dataverse_archiver_obraa_delegate__archiver__class` | `dataverse.archiver.obraa.delegate-archiver-class` | `""` | Optional existing `AbstractSubmitToArchiveCommand` to run first |
| `dataverse_archiver_obraa_site__url` | `dataverse.archiver.obraa.site-url` | `DATAVERSE_SITEURL` | Override the public base URL used for dataset links |

Example `docker-compose.yml` environment block (see also [`docker-compose.example.yml`](docker-compose.example.yml)):

```yaml
environment:
  - dataverse_archiver_obraa_api__url=https://dx.obraa.org
  - dataverse_archiver_obraa_api__token=${OBRAA_API_TOKEN}
  - dataverse_archiver_obraa_tdm__reservation=true
  - dataverse_archiver_obraa_ai__disclosure=none
  - dataverse_archiver_obraa_fail__on__error=false
  # Optional: keep an existing S3 or Local BagIt archiver running too
  # - dataverse_archiver_obraa_delegate__archiver__class=edu.harvard.iq.dataverse.engine.command.impl.S3SubmitToArchiveCommand
```

### 4. Register the Archiver and Workflow

Run [`install-workflow.sh`](install-workflow.sh) against your Dataverse admin API. If `/api/admin` is locked behind `:BlockedApiKey`, pass `DATAVERSE_UNBLOCK_KEY`:

```bash
DATAVERSE_URL=http://127.0.0.1:8080 \
DATAVERSE_UNBLOCK_KEY="<your_:BlockedApiKey>" \
./install-workflow.sh
```

## Admin CLI

The same JAR can be run from the command line (`ObraaReconcileCli`) to test your token, backfill older published datasets, or mark deaccessioned datasets as withdrawn in OBRAA (since Dataverse does not have a `PostDeaccession` workflow trigger):

```bash
# Test the Partner API token inside the container
java -jar /opt/payara/deployments/dataverse/WEB-INF/lib/dataverse-obraa-1.0.0.jar --check

# Backfill existing published datasets through Dataverse's admin archive endpoint
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --backfill \
  --dataverse-url https://repo.example.edu \
  --dataverse-token <ADMIN_API_KEY> \
  --delay-ms 600 \
  --limit 100

# Check for deaccessioned datasets and tombstone them in OBRAA (good for a daily cron)
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --reconcile-deaccessions \
  --dataverse-url https://repo.example.edu \
  --dry-run

# Manually tombstone a single withdrawn PID
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --tombstone 10.7910/DVN/EXAMPLE \
  --reason "Deaccessioned by repository administrator."
```

## Edge Cases and Behavior

- Local and staging URLs (`localhost`, `.local`, `.internal`, `127.x`, `::1`, `10.x`, `192.168.x`, `172.16-31.x`) are skipped with an `INFO` log instead of failing with `400 INVALID_URL`.
- Datasets using PermaLink (`perma:...`) are skipped cleanly because OBRAA supports DOIs, ARKs, and Handles.
- When a dataset is edited and published again as v1.1 or v2.0, the plugin sends the updated version number without overwriting the sealed v1.0 `sha256` hash. If OBRAA returns `409 IMMUTABLE_INITIAL_FINGERPRINT` during a backfill, the plugin retries once without `sha256`.
- When Dataverse calls `performArchiveSubmission` outside a database transaction, `DataverseMetadataMapper` catches detached JPA reads and falls back to the OAI-ORE `JsonObject` already passed into the archiver.

## License

Apache License, Version 2.0. See [LICENSE](LICENSE).
