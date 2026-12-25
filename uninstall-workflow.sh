#!/usr/bin/env bash
# Cleanly removes the OBRAA Archiver setting and default PostPublishDataset workflow
# from Harvard Dataverse before removing dataverse-obraa.jar from WEB-INF/lib.
#
# Usage:
#   DATAVERSE_URL=http://127.0.0.1:8080 DATAVERSE_UNBLOCK_KEY=<your_:BlockedApiKey> ./uninstall-workflow.sh

set -euo pipefail

DATAVERSE_URL="${DATAVERSE_URL:-http://127.0.0.1:8080}"
UNBLOCK_QUERY=""
if [ -n "${DATAVERSE_UNBLOCK_KEY:-}" ]; then
  UNBLOCK_QUERY="?unblock-key=${DATAVERSE_UNBLOCK_KEY}"
fi

echo "1/2 Clearing default PostPublishDataset workflow..."
curl -fsS -X DELETE \
  "${DATAVERSE_URL}/api/admin/workflows/default/PostPublishDataset${UNBLOCK_QUERY}" || true
echo ""

echo "2/2 Clearing :ArchiverClassName setting..."
curl -fsS -X DELETE \
  "${DATAVERSE_URL}/api/admin/settings/:ArchiverClassName${UNBLOCK_QUERY}" || true
echo ""

echo "Done. You can now safely remove dataverse-obraa-1.0.0.jar from /opt/payara/deployments/dataverse/WEB-INF/lib/ and restart Payara."
