# dataverse-obraa

[![License: Apache-2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Dataverse](https://img.shields.io/badge/Dataverse-6.12%2B-orange.svg)](https://dataverse.org)
[![Java](https://img.shields.io/badge/Java-21-red.svg)](pom.xml)

An archiver plugin for Harvard Dataverse 6.12+ that connects published datasets to [OBRAA](https://obraa.org) (`dx.obraa.org`) for **global discovery**, **AI scraper consent**, **permanent link archiving**, and **file authenticity**.

It works with any persistent identifier your Dataverse already uses: DataCite DOIs, EZID DOIs, Crossref DOIs, ARKs (including [`gdcc/pids-ark`](https://github.com/gdcc/pids-ark)), and Handles.

## Why Use This Plugin

Dataverse handles local storage, versioning, and PID minting well, but repository admins and researchers still face four everyday needs after a dataset goes live:

1. **Global Discovery**: Makes your published datasets discoverable across academic search engines, library catalogs, and open-science indexes (via OAI-PMH `oai_dc`/`oai_datacite`/`oai_openaire`, IndexNow, and your institution's catalog page on `obraa.org`), without changing your current PID provider or editing Dataverse core code.
2. **AI Scraper Consent**: Tells AI crawlers and scrapers whether your researchers' datasets may be used for AI training, serving standard machine-readable consent signals (`TDM-Reservation`, `TDM-Policy`, IETF `Content-Usage`, `Content-Signal`, and `X-Robots-Tag: noai, noimageai`) on each dataset's resolver page.
3. **Permanent Link Archiving**: Automatically saves a backup snapshot of every dataset's public landing page in the Internet Archive (SPN2/IAS3), so citations never turn into dead links if your server moves or goes offline.
4. **File Authenticity**: Records the exact SHA-256 fingerprint of published dataset files (when stored with `SHA-256`) so anyone can verify a downloaded file has not been altered — without ever uploading your data files to another server.

OBRAA is a metadata and PID resolver service, not a file host. This plugin never uploads dataset files, PDFs, or BagIt zips to OBRAA. It only sends a small JSON metadata payload (under 3 KB) when a version is published.

## Architecture

`dataverse-obraa` implements `edu.harvard.iq.dataverse.engine.command.impl.AbstractSubmitToArchiveCommand` and attaches to Dataverse's built-in `PostPublishDataset` `"archiver"` workflow step.

```mermaid
flowchart LR
    DV["Harvard Dataverse 6.x<br/>(DOI, ARK, or Handle)"]
    WF["PostPublishDataset<br/>Built-in archiver step"]
    CMD["ObraaSubmitToArchiveCommand<br/>(WEB-INF/lib)"]
    DEL["Optional Delegate Archiver<br/>(S3 / Local / DuraCloud)"]
    API["dx.obraa.org<br/>POST /api/link/upsert"]
    IA["Internet Archive<br/>Permanent Page Backup"]
    RES["dx.obraa.org Resolver<br/>AI Scraper Consent + ?info"]
    IDX["obraa.org Portal<br/>Global Discovery (OAI-PMH + IndexNow)"]

    DV -->|"Dataset published"| WF
    WF -->|"Class.forName"| CMD
    CMD -.->|"1. Run first if configured"| DEL
    CMD -->|"2. Metadata JSON (< 3 KB)"| API
    API --> IA
    API --> RES
    API --> IDX
```

When a sync succeeds, Dataverse saves `https://dx.obraa.org/<pid>?info` in `DatasetVersion.archivalCopyLocation` with `status: "success"`. If you also configure a delegate archiver (such as `S3SubmitToArchiveCommand` or `LocalSubmitToArchiveCommand`), the delegate runs first and keeps its own `archivalCopyLocation` value.

If `dx.obraa.org` is down or returns a `429` or `5xx` error after retries, the plugin logs a warning with a masked token (`ob_partner_***xxxx`) and still returns `WorkflowStepResult.OK`, so dataset publication is never blocked or rolled back.

## What Is Sent and What Stays Local

| Sent to `dx.obraa.org` | Stays on Your Dataverse Server |
| :--- | :--- |
| Dataset PID (`10.xxxx/...`, `ark:...`, `hdl:...`) | All dataset files, tables, and binaries |
| Public landing page URL (`/dataset.xhtml?persistentId=...`) | Unpublished drafts and private datasets |
| Title, authors, primary author ORCID (if present), plain-text abstract | Restricted or embargoed file names and download links |
| Release date, license / rights status, collection and publisher name | User accounts, Dataverse API keys, and database credentials |
| AI consent policy (`tdm_reservation`, `ai_disclosure`) | BagIt archive zips |
| Exact file SHA-256 (only for single-file datasets stored with `SHA-256`; left blank otherwise) | Raw file contents |

## Installation

### 1. Get a Partner Token

Sign in to [obraa.org/organization](https://obraa.org/organization) and create an institutional Partner Bearer token (`ob_partner_...`).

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

## Admin CLI

You can also run the same JAR from the command line (`ObraaReconcileCli`) to test your token, backfill older datasets, or sync deaccessioned datasets:

```bash
# 1. Verify Partner API token inside the container
java -jar /opt/payara/deployments/dataverse/WEB-INF/lib/dataverse-obraa-1.0.0.jar --check

# 2. Backfill existing published datasets via Dataverse's Admin Archive API
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --backfill \
  --dataverse-url https://repo.example.edu \
  --dataverse-token <ADMIN_API_KEY> \
  --delay-ms 600 \
  --limit 100

# 3. Sync deaccessioned datasets (run on a daily cron; Dataverse has no PostDeaccession workflow)
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --reconcile-deaccessions \
  --dataverse-url https://repo.example.edu \
  --dry-run

# 4. Manually tombstone a single withdrawn PID
OBRAA_API_TOKEN=ob_partner_... java -jar dataverse-obraa-1.0.0.jar \
  --tombstone 10.7910/DVN/EXAMPLE \
  --reason "Deaccessioned by repository administrator."
```

## Notes

- Landing URLs on `localhost`, `.local`, `.internal`, or private IPs (`10.x`, `192.168.x`, `172.16-31.x`) are skipped cleanly with an `INFO` log.
- Datasets using `perma:` links are skipped because OBRAA only resolves DOIs, ARKs, and Handles.
- `sha256` is only sent when a dataset version has a single file stored with Dataverse's `SHA-256` checksum. Multi-file, `MD5`, or `SHA-512` datasets leave `sha256` blank so the author can verify and seal the real file directly in `obraa.org` or `dx.obraa.org`. If you want automatic single-file sealing, set `:FileFixityChecksumAlgorithm` to `SHA-256` in Dataverse.
- Initial `sha256` hashes cannot be overwritten once sealed in OBRAA. If a later version (v2.0+) has a different file hash, the plugin automatically retries without `sha256` on `409 IMMUTABLE_INITIAL_FINGERPRINT` so metadata updates still succeed.
- `DataverseMetadataMapper` falls back to the OAI-ORE `JsonObject` if Dataverse runs archiving outside a database transaction.

## Institutional Background

Engineered by [OBRA Incorporated](https://obra.openscience.ph) as part of the **[OpenScience.ph](https://openscience.ph)** open scholarly infrastructure, alongside [`gdcc/pids-ark`](https://github.com/gdcc/pids-ark) and [`pubpub-ark`](https://github.com/pinoyseoul/pubpub-ark).

## License

Apache License, Version 2.0. See [LICENSE](LICENSE).
