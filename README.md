# dataverse-obraa

A plugin for Harvard Dataverse 6.12+ that connects your published datasets to [OBRAA](https://obraa.org) (`dx.obraa.org`).

When a researcher publishes a dataset, this plugin sends a small JSON metadata record to OBRAA. It works with whatever persistent IDs your Dataverse already uses: DataCite DOIs, EZID DOIs, Crossref DOIs, ARKs (including [gdcc/pids-ark](https://github.com/gdcc/pids-ark)), and Handles.

## What this plugin does

Once installed, every published dataset automatically gets three things:

1. **Internet Archive backup** of the dataset landing page (via SPN2/IAS3), so links do not break if your server moves or goes offline.
2. **AI scraping opt-out headers** (`TDM-Reservation`, `Content-Usage`, `Content-Signal`, `X-Robots-Tag: noai, noimageai`) served on the dataset's resolver page.
3. **Global indexing** through OAI-PMH (`oai_dc`, `oai_datacite`, `oai_openaire`), IndexNow, and your organization page on `obraa.org`.

OBRAA does not store your files. Only public metadata (under 3 KB of JSON) is sent. Your dataset files, PDFs, drafts, restricted file names, and user accounts stay on your Dataverse server.

## How it works

The plugin extends Dataverse's `AbstractSubmitToArchiveCommand` and runs during the built-in `PostPublishDataset` workflow. You do not need to edit Dataverse core code.

```mermaid
flowchart LR
    DV[Harvard Dataverse] -->|Dataset published| WF[PostPublishDataset workflow]
    WF --> CMD[ObraaSubmitToArchiveCommand]
    CMD -.->|Optional: runs first| DEL[Existing S3 / Local Archiver]
    CMD -->|Metadata JSON| API[dx.obraa.org]
    API --> IA[Internet Archive]
    API --> IDX[obraa.org Index + AI Headers]
```

If you already use another Dataverse archiver (like S3, Local, or DuraCloud), you can keep it running by setting `delegate-archiver-class`. Your existing archiver runs first and keeps its archive record.

If `dx.obraa.org` is temporarily unreachable, the plugin logs a warning and still lets the dataset publish normally.

## Setup

### 1. Get a partner token

Sign in to [obraa.org/organization](https://obraa.org/organization) and copy your Partner API token (`ob_partner_...`).

### 2. Build the JAR into `WEB-INF/lib`

Dataverse loads archiver classes from `dataverse.war`, so the JAR must be placed in `/opt/payara/deployments/dataverse/WEB-INF/lib/` (not Payara's `domain1/lib/`).

The easiest way is a two-stage Docker build against `gdcc/dataverse:latest` (Java 21):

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

### 3. Add environment variables

Add these variables to your `dataverse` service in `docker-compose.yml` (see [docker-compose.example.yml](docker-compose.example.yml)):

```yaml
environment:
  - dataverse_archiver_obraa_api__url=https://dx.obraa.org
  - dataverse_archiver_obraa_api__token=${OBRAA_API_TOKEN}
  - dataverse_archiver_obraa_tdm__reservation=true
  - dataverse_archiver_obraa_ai__disclosure=none
  - dataverse_archiver_obraa_fail__on__error=false
```

### 4. Turn on the workflow

Run [install-workflow.sh](install-workflow.sh) to set `:ArchiverClassName` and attach the `PostPublishDataset` workflow. If your server protects `/api/admin` with `:BlockedApiKey`, pass `DATAVERSE_UNBLOCK_KEY`:

```bash
DATAVERSE_URL=http://127.0.0.1:8080 \
DATAVERSE_UNBLOCK_KEY="<your_:BlockedApiKey>" \
./install-workflow.sh
```

## Configuration

Settings follow Dataverse 6.x naming (`dataverse.archiver.obraa.<name>` for JVM flags, or `dataverse_archiver_obraa_<name>` with `__` for hyphens in Docker):

| Docker Env Variable | Default | What it does |
| :--- | :--- | :--- |
| `dataverse_archiver_obraa_api__url` | `https://dx.obraa.org` | OBRAA API base URL |
| `dataverse_archiver_obraa_api__token` | *(empty)* | Partner token (`ob_partner_...`). Leave empty to disable sync. |
| `dataverse_archiver_obraa_tdm__reservation` | `true` | `true` opts out of AI scraping; `false` allows it |
| `dataverse_archiver_obraa_ai__disclosure` | `none` | `none`, `editorial_assist`, `computational_tool`, or `synthetic` |
| `dataverse_archiver_obraa_timeout__ms` | `6000` | Request timeout in milliseconds (`1000` to `30000`) |
| `dataverse_archiver_obraa_fail__on__error` | `false` | Keep `false` so remote errors never block publishing |
| `dataverse_archiver_obraa_delegate__archiver__class` | *(empty)* | Optional existing archiver class to run first (e.g. `S3SubmitToArchiveCommand`) |
| `dataverse_archiver_obraa_site__url` | `DATAVERSE_SITEURL` | Public URL used to build dataset links |

## Admin CLI

The same JAR includes a small CLI for testing your token, syncing older datasets, and marking deaccessioned datasets as withdrawn (since Dataverse has no post-deaccession workflow):

```bash
# Test your token inside the container
java -jar /opt/payara/deployments/dataverse/WEB-INF/lib/dataverse-obraa-1.0.0.jar --check

# Sync already-published datasets
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --backfill --dataverse-url https://repo.example.edu --dataverse-token <ADMIN_API_KEY>

# Check for deaccessioned datasets and tombstone them in OBRAA (good for a daily cron)
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --reconcile-deaccessions --dataverse-url https://repo.example.edu --dry-run

# Manually mark one PID as withdrawn
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --tombstone 10.7910/DVN/EXAMPLE --reason "Deaccessioned by repository admin."
```

## Good to know

- Local and private URLs (`localhost`, `.local`, `127.0.0.1`, `10.x`, `192.168.x`) are skipped automatically so staging servers do not produce errors.
- PermaLinks (`perma:...`) are skipped because OBRAA supports DOIs, ARKs, and Handles.
- On version 1.0, the plugin sends a SHA-256 fingerprint built only from file checksums (never file names). On version 2.0 and later, it updates the metadata and version number without changing the original fingerprint.
- Partner tokens are always masked in logs (`ob_partner_***xxxx`).

## License

Apache License 2.0. See [LICENSE](LICENSE).
