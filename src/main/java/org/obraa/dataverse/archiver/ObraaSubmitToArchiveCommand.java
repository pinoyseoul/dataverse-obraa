package org.obraa.dataverse.archiver;

import edu.harvard.iq.dataverse.DatasetVersion;
import edu.harvard.iq.dataverse.authorization.Permission;
import edu.harvard.iq.dataverse.authorization.users.ApiToken;
import edu.harvard.iq.dataverse.engine.command.Command;
import edu.harvard.iq.dataverse.engine.command.DataverseRequest;
import edu.harvard.iq.dataverse.engine.command.RequiredPermissions;
import edu.harvard.iq.dataverse.engine.command.impl.AbstractSubmitToArchiveCommand;
import edu.harvard.iq.dataverse.util.ArchiverUtil;
import edu.harvard.iq.dataverse.util.json.JsonLDTerm;
import edu.harvard.iq.dataverse.util.json.JsonUtil;
import edu.harvard.iq.dataverse.workflow.step.Failure;
import edu.harvard.iq.dataverse.workflow.step.WorkflowStepResult;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;

import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * PID-agnostic Harvard Dataverse 6.x Archiver plugin for OBRAA (dx.obraa.org / obraa.org).
 *
 * Works for all supported Dataverse PIDs (DOIs from DataCite/EZID/Crossref, ARKs, and Handles)
 * via Dataverse's built-in PostPublishDataset "archiver" workflow step and native Admin Archive API.
 *
 * Sends metadata-only JSON (< 3 KB) and never builds BagIt zips or uploads dataset files to OBRAA.
 * Optionally chains a secondary AbstractSubmitToArchiveCommand (such as S3SubmitToArchiveCommand
 * or LocalSubmitToArchiveCommand) when dataverse.archiver.obraa.delegate-archiver-class is set.
 */
@RequiredPermissions(Permission.PublishDataset)
public class ObraaSubmitToArchiveCommand extends AbstractSubmitToArchiveCommand implements Command<DatasetVersion> {

    private static final Logger logger = Logger.getLogger(ObraaSubmitToArchiveCommand.class.getName());

    private final DataverseRequest dataverseRequest;
    private final ObraaConfig config;

    /**
     * Standard reflective constructor invoked by Dataverse's ArchiverUtil.createSubmitToArchiveCommand().
     */
    public ObraaSubmitToArchiveCommand(DataverseRequest aRequest, DatasetVersion version) {
        this(aRequest, version, ObraaConfig.fromEnvironment());
    }

    /**
     * Package-private constructor for unit tests with explicit configuration.
     */
    ObraaSubmitToArchiveCommand(DataverseRequest aRequest, DatasetVersion version, ObraaConfig config) {
        super(aRequest, version);
        this.dataverseRequest = aRequest;
        this.config = config != null ? config : ObraaConfig.fromEnvironment();
    }

    @Override
    public WorkflowStepResult performArchiveSubmission(
            DatasetVersion dv,
            String dataCiteXml,
            JsonObject ore,
            Map<String, JsonLDTerm> terms,
            ApiToken token,
            Map<String, String> requestedSettings
    ) {
        // 1. If a delegate archiver (e.g. S3/Local BagIt) is configured, run it first so its
        //    archivalCopyLocation URI is preserved.
        WorkflowStepResult delegateResult = null;
        boolean delegateRan = false;
        if (config.hasDelegateArchiver()) {
            String delegateClass = config.getDelegateArchiverClass();
            if (!delegateClass.equals(this.getClass().getName())) {
                AbstractSubmitToArchiveCommand delegate = ArchiverUtil.createSubmitToArchiveCommand(
                        delegateClass, dataverseRequest, dv
                );
                if (delegate != null) {
                    delegateRan = true;
                    logger.log(Level.INFO, "Running delegate archiver {0} before OBRAA sync.", delegateClass);
                    delegateResult = delegate.performArchiveSubmission(
                            dv, dataCiteXml, ore, terms, token, requestedSettings
                    );
                } else {
                    logger.log(Level.WARNING, "Could not instantiate delegate archiver class: {0}", delegateClass);
                }
            }
        }

        // 2. If no OBRAA token is configured, act as a safe no-op.
        if (!config.isEnabled()) {
            logger.fine("OBRAA archiver token not configured; skipping OBRAA sync.");
            return delegateResult != null ? delegateResult : WorkflowStepResult.OK;
        }

        // 3. Map Dataverse metadata to OBRAA payload and validate PID scheme (DOI / ARK / Handle).
        Map<String, Object> payload = DataverseMetadataMapper.toUpsertPayload(dv, ore, config);
        if (payload == null) {
            String rawPid = (dv.getDataset() != null && dv.getDataset().getGlobalId() != null)
                    ? dv.getDataset().getGlobalId().asString()
                    : "(null)";
            logger.log(Level.INFO,
                    "Skipping OBRAA sync for unsupported PID protocol (supported: doi, ark, hdl): {0}", rawPid);
            return delegateResult != null ? delegateResult : WorkflowStepResult.OK;
        }

        String pid = String.valueOf(payload.get("pid"));
        String landingUrl = String.valueOf(payload.get("url"));

        // 4. Skip non-public local/staging URLs so dev installs don't spam 400 INVALID_URL.
        if (!ObraaConfig.isPublicHttpUrl(landingUrl)) {
            logger.log(Level.INFO,
                    "Skipping OBRAA sync for non-public dataset landing URL: {0} (PID: {1})",
                    new Object[]{landingUrl, pid});
            return delegateResult != null ? delegateResult : WorkflowStepResult.OK;
        }

        // 5. Push lightweight JSON metadata to dx.obraa.org/api/link/upsert.
        ObraaApiClient client = new ObraaApiClient(config);
        try {
            ObraaApiClient.ApiResult result = client.upsertRecord(payload, false);
            if (result.isSuccess()) {
                String infoUrl = config.getApiUrl() + "/" + pid + "?info";
                logger.log(Level.INFO, "OBRAA sync succeeded for {0} (HTTP {1}) -> {2}",
                        new Object[]{pid, result.statusCode(), infoUrl});

                if (!delegateRan) {
                    setArchivalStatus(dv, DatasetVersion.ARCHIVAL_STATUS_SUCCESS, infoUrl);
                }
                return delegateResult != null ? delegateResult : WorkflowStepResult.OK;
            }

            String errMsg = "OBRAA upsert returned HTTP " + result.statusCode();
            logger.log(Level.WARNING, "{0} for PID {1} (token {2}): {3}",
                    new Object[]{errMsg, pid, config.getMaskedToken(), truncate(result.body(), 300)});
            return handleObraaFailure(dv, delegateRan, delegateResult, errMsg);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            String errMsg = "OBRAA sync interrupted for PID " + pid;
            logger.log(Level.WARNING, errMsg, ie);
            return handleObraaFailure(dv, delegateRan, delegateResult, errMsg);
        } catch (Exception e) {
            String errMsg = "OBRAA sync error for PID " + pid + ": " + e.getMessage();
            logger.log(Level.WARNING, errMsg + " (token " + config.getMaskedToken() + ")");
            return handleObraaFailure(dv, delegateRan, delegateResult, errMsg);
        }
    }

    private WorkflowStepResult handleObraaFailure(
            DatasetVersion dv,
            boolean delegateRan,
            WorkflowStepResult delegateResult,
            String message
    ) {
        if (!delegateRan) {
            setArchivalStatus(dv, DatasetVersion.ARCHIVAL_STATUS_FAILURE, message);
        }
        if (config.isFailOnError()) {
            return new Failure("OBRAA Sync Failed", message);
        }
        // Fail-open by default so transient OBRAA outages never roll back dataset publication.
        return delegateResult != null ? delegateResult : WorkflowStepResult.OK;
    }

    private static void setArchivalStatus(DatasetVersion dv, String status, String message) {
        JsonObjectBuilder statusObject = JsonUtil.createObjectBuilder();
        statusObject.add(DatasetVersion.ARCHIVAL_STATUS, status);
        statusObject.add(DatasetVersion.ARCHIVAL_STATUS_MESSAGE, message);
        dv.setArchivalCopyLocation(statusObject.build().toString());
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }
}
