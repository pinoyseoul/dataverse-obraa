# dataverse-obraa

[![License: Apache-2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Dataverse](https://img.shields.io/badge/Dataverse-6.12%2B-orange.svg)](https://dataverse.org)
[![Java](https://img.shields.io/badge/Java-21-red.svg)](pom.xml)

An archiver plugin for **Harvard Dataverse 6.12+** that connects published datasets to [OBRAA](https://obraa.org) (`dx.obraa.org`) for automatic Internet Archive link-rot preservation, machine-readable AI scraping consent headers, and global metadata indexing.

It works with **any persistent identifier your Dataverse already mints**: DataCite DOIs, EZID DOIs, Crossref DOIs, ARKs (including [`gdcc/pids-ark`](https://github.com/gdcc/pids-ark)), and Handles.

---

## Why Use This Plugin

Dataverse manages local storage, versioning, and PID minting well, but repository administrators often need three additional layers after publication:

1. **Link-rot protection:** Automatically trigger an Internet Archive (SPN2/IAS3) snapshot of each dataset's public landing page so citations survive domain moves or server downtime.
2. **Per-dataset AI and TDM consent headers:** Serve machine-readable `TDM-Reservation`, `TDM-Policy`, IETF `Content-Usage`, `Content-Signal`, and `X-Robots-Tag: noai, noimageai` headers on the dataset's resolver record.
3. **External indexing and Chain of Title:** Publish dataset metadata into OAI-PMH (`oai_dc`, `oai_datacite`, `oai_openaire`), IndexNow, and an institutional roster on `obraa.org` without changing your existing PID provider or modifying Dataverse core code.

> [!NOTE]
> OBRAA is a metadata and PID resolution layer, not a file host. This plugin never uploads dataset files, PDFs, or BagIt archives to OBRAA. It sends a JSON metadata payload under 3 KB per published version.

---

## Architecture

`dataverse-obraa` implements `edu.harvard.iq.dataverse.engine.command.impl.AbstractSubmitToArchiveCommand` and attaches to Dataverse's built-in `PostPublishDataset` `"archiver"` workflow step.

```mermaid
flowchart LR
    DV["Harvard Dataverse 6.x<br/>(DOI, ARK, or Handle)"]
    WF["PostPublishDataset<br/>Built-in archiver step"]
    CMD["ObraaSubmitToArchiveCommand<br/>(WEB-INF/lib)"]
    DEL["Optional Delegate Archiver<br/>(S3 / Local / DuraCloud)"]
    API["dx.obraa.org<br/>POST /api/link/upsert"]
    IA["Internet Archive<br/>SPN2 + IAS3 Snapshot"]
    RES["dx.obraa.org Resolver<br/>AI Consent Headers + ?info"]
    IDX["obraa.org Portal<br/>OAI-PMH + IndexNow"]

    DV -->|"Dataset published"| WF
    WF -->|"Class.forName"| CMD
    CMD -.->|"1. Run first if configured"| DEL
    CMD -->|"2. Metadata JSON (< 3 KB)"| API
    API --> IA
    API --> RES
    API --> IDX
```

When a sync succeeds, Dataverse stores `https://dx.obraa.org/<pid>?info` in `DatasetVersion.archivalCopyLocation` with `status: "success"`. If a delegate archiver (such as `S3SubmitToArchiveCommand` or `LocalSubmitToArchiveCommand`) is configured, the delegate runs first and keeps ownership of `archivalCopyLocation`.

> [!IMPORTANT]
> **Fail-open by default:** If `dx.obraa.org` is unreachable or returns a `429` or `5xx` response after retries, the plugin logs a warning with a masked token (`ob_partner_***xxxx`) and returns `WorkflowStepResult.OK` so dataset publication is never blocked or rolled back.

---

## Data Privacy Boundary

| Sent to `dx.obraa.org` | Stays on Your Dataverse Server |
| :--- | :--- |
| Canonical PID (`10.xxxx/...`, `ark:...`, `hdl:...`) | All dataset files, tables, and binaries |
| Public landing page URL (`/dataset.xhtml?persistentId=...`) | Unpublished drafts and private datasets |
| Title, authors, primary author ORCID (if present), plain-text abstract | Restricted or embargoed file names and download links |
| Release date, license / rights status, collection and publisher name | User accounts, Dataverse API keys, and database credentials |
| AI consent policy (`tdm_reservation`, `ai_disclosure`) | BagIt archive zips |
| Optional v1.0 SHA-256 digest hashed from file checksums only (no filenames) | Raw file contents |

---

## Installation

### 1. Obtain a Partner Token

Sign in to [obraa.org/organization](https://obraa.org/organization) and generate an institutional Partner Bearer token (`ob_partner_...`).

### 2. Build and Place the JAR in `WEB-INF/lib`

> [!IMPORTANT]
> Dataverse's `ArchiverUtil` loads `:ArchiverClassName` via `Class.forName(...)` inside `dataverse.war`. Place `dataverse-obraa-1.0.0.jar` in `/opt/payara/deployments/dataverse/WEB-INF/lib/` (not Payara's `domain1/lib/`, which cannot see `WEB-INF/classes`).

Build directly against `gdcc/dataverse:latest` (Java 21) in a multi-stage Dockerfile:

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

### 3. Configure Environment Variables

`dataverse-obraa` follows Dataverse 6.x MicroProfile Config naming (`-Ddataverse.archiver.obraa.<option>` or Docker env `dataverse_archiver_obraa_<option>` with hyphens mapped to `__`):

| Docker Environment Variable | JVM System Property | Default | Description |
| :--- | :--- | :--- | :--- |
| `dataverse_archiver_obraa_api__url` | `dataverse.archiver.obraa.api-url` | `https://dx.obraa.org` | OBRAA Resolver API base URL |
| `dataverse_archiver_obraa_api__token` | `dataverse.archiver.obraa.api-token` | `""` (disabled) | Partner Bearer token (`ob_partner_...`) |
| `dataverse_archiver_obraa_tdm__reservation` | `dataverse.archiver.obraa.tdm-reservation` | `true` | `true` reserves TDM/AI rights; `false` allows TDM |
| `dataverse_archiver_obraa_ai__disclosure` | `dataverse.archiver.obraa.ai-disclosure` | `none` | `none`, `editorial_assist`, `computational_tool`, `synthetic` |
| `dataverse_archiver_obraa_timeout__ms` | `dataverse.archiver.obraa.timeout-ms` | `6000` | HTTP timeout in milliseconds (`1000` to `30000`) |
| `dataverse_archiver_obraa_fail__on__error` | `dataverse.archiver.obraa.fail-on-error` | `false` | Keep `false` so remote errors never block publication |
| `dataverse_archiver_obraa_delegate__archiver__class` | `dataverse.archiver.obraa.delegate-archiver-class` | `""` | Optional secondary `AbstractSubmitToArchiveCommand` to run first |
| `dataverse_archiver_obraa_site__url` | `dataverse.archiver.obraa.site-url` | `DATAVERSE_SITEURL` | Override public base URL for dataset landing links |

<details>
<summary>Example <code>docker-compose.yml</code> snippet</summary>

```yaml
services:
  dataverse:
    image: your-org/dataverse-with-obraa:latest
    environment:
      - dataverse_archiver_obraa_api__url=https://dx.obraa.org
      - dataverse_archiver_obraa_api__token=${OBRAA_API_TOKEN}
      - dataverse_archiver_obraa_tdm__reservation=true
      - dataverse_archiver_obraa_ai__disclosure=none
      - dataverse_archiver_obraa_fail__on__error=false
      # Optional: keep your existing S3 or Local BagIt archiver running too
      # - dataverse_archiver_obraa_delegate__archiver__class=edu.harvard.iq.dataverse.engine.command.impl.S3SubmitToArchiveCommand
```

</details>

### 4. Register the Archiver and Workflow

Run [`install-workflow.sh`](install-workflow.sh) against your Dataverse admin API. On production servers where `/api/admin` is protected by `:BlockedApiKey`, pass `DATAVERSE_UNBLOCK_KEY`:

```bash
DATAVERSE_URL=http://127.0.0.1:8080 \
DATAVERSE_UNBLOCK_KEY="<your_:BlockedApiKey>" \
./install-workflow.sh
```

---

## Admin CLI (Verification, Backfill, and Deaccession Sync)

The compiled JAR is also an executable CLI (`ObraaReconcileCli`) with zero external dependencies.

<details>
<summary>Show CLI commands (<code>--check</code>, <code>--backfill</code>, <code>--reconcile-deaccessions</code>, <code>--tombstone</code>)</summary>

```bash
# 1. Verify Partner API token inside the container
java -jar /opt/payara/deployments/dataverse/WEB-INF/lib/dataverse-obraa-1.0.0.jar --check

# 2. Backfill existing published datasets via Dataverse's native Admin Archive API
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --backfill \
  --dataverse-url https://repo.example.edu \
  --dataverse-token <ADMIN_API_KEY> \
  --delay-ms 600 \
  --limit 100

# 3. Reconcile deaccessioned datasets (run on a daily cron; Dataverse has no PostDeaccession workflow)
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --reconcile-deaccessions \
  --dataverse-url https://repo.example.edu \
  --dry-run

# 4. Manually tombstone a single withdrawn PID
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --tombstone 10.7910/DVN/EXAMPLE \
  --reason "Deaccessioned by repository administrator."
```

</details>

---

## Operational Notes

- **Local and staging environments:** Landing URLs pointing to `localhost`, `.local`, `.internal`, or RFC1918 private IPs (`10.x`, `192.168.x`, `172.16-31.x`) are skipped cleanly with an `INFO` log.
- **PermaLinks (`perma:...`):** Skipped cleanly because OBRAA resolves DOIs, ARKs, and Handles.
- **Dataset revisions (v1.1, v2.0+):** Initial v1.0 SHA-256 fingerprints are immutable in OBRAA. Subsequent versions send the updated numeric `version` without overwriting `sha256`, and automatically retry without `sha256` if `409 IMMUTABLE_INITIAL_FINGERPRINT` is returned during a backfill.
- **JPA transaction safety:** `DataverseMetadataMapper` guards all JPA relationship reads and falls back to the materialized OAI-ORE `JsonObject` when `performArchiveSubmission` runs outside a transaction.

---

## License

Apache License, Version 2.0. See [LICENSE](LICENSE).
