#!/usr/bin/env bash
set -euo pipefail
name=$(python scripts/version.py)
IFS=. read -r major minor patch <<< "$name"
code=$((10#$major * 1000000 + 10#$minor * 1000 + 10#$patch))
if [[ "$GITHUB_EVENT_NAME" == workflow_dispatch || "$GITHUB_REF" == refs/heads/ci/cold-build ]]; then
  name="0.0.${GITHUB_RUN_NUMBER}"
  code=1
fi
(( code >= 1 )) || code=1
echo "VERSION=$name" >> "$GITHUB_ENV"
echo "VERSION_CODE=$code" >> "$GITHUB_ENV"
