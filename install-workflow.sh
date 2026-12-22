#!/usr/bin/env bash
# Registers ObraaSubmitToArchiveCommand as Dataverse's Archiver and attaches
# Dataverse's built-in "archiver" step to the PostPublishDataset workflow.
#
# Usage:
#   DATAVERSE_URL=http://127.0.0.1:8080 DATAVERSE_UNBLOCK_KEY=<your_:BlockedApiKey> ./install-workflow.sh

set -euo pipefail

DATAVERSE_URL="${DATAVERSE_URL:-http://127.0.0.1:8080}"
UNBLOCK_QUERY=""
if [ -n "${DATAVERSE_UNBLOCK_KEY:-}" ]; then
  UNBLOCK_QUERY="?unblock-key=${DATAVERSE_UNBLOCK_KEY}"
fi

echo "1/3 Setting :ArchiverClassName to org.obraa.dataverse.archiver.ObraaSubmitToArchiveCommand..."
curl -fsS -X PUT \
  "${DATAVERSE_URL}/api/admin/settings/:ArchiverClassName${UNBLOCK_QUERY}" \
  -d "org.obraa.dataverse.archiver.ObraaSubmitToArchiveCommand"
echo ""

echo "2/3 Creating OBRAA PostPublishDataset workflow..."
WORKFLOW_RESPONSE=$(curl -fsS -X POST \
  -H "Content-Type: application/json" \
  "${DATAVERSE_URL}/api/admin/workflows${UNBLOCK_QUERY}" \
  -d '{
    "name": "OBRAA Preservation, Indexing & AI Consent",
    "steps": [
      {
        "provider": ":internal",
        "stepType": "archiver",
        "parameters": {}
      }
    ]
  }')
echo "${WORKFLOW_RESPONSE}"

WORKFLOW_ID=$(echo "${WORKFLOW_RESPONSE}" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
if [ -z "${WORKFLOW_ID}" ]; then
  echo "ERROR: Could not parse workflow id from response. Check DATAVERSE_UNBLOCK_KEY if /api/admin is blocked." >&2
  exit 1
fi

echo "3/3 Setting workflow ID ${WORKFLOW_ID} as default PostPublishDataset workflow..."
curl -fsS -X PUT \
  "${DATAVERSE_URL}/api/admin/workflows/default/PostPublishDataset${UNBLOCK_QUERY}" \
  -d "${WORKFLOW_ID}"
echo ""
echo "Done. Newly published Dataverse datasets (DOI, ARK, Handle) will now sync to OBRAA."
