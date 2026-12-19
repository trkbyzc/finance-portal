#!/usr/bin/env bash
# Publishes what is on origin/main to the Oracle server and waits until the stack reports healthy.
#
# The server builds the images itself from its own git checkout (~/finance-portal), so this script
# only refuses to run on unpublished work, pulls on the server, rebuilds and checks the result.
# Secrets live only in finance-portal-backend/.env.prod on the server; this script never touches it.
#
# Usage (Git Bash, from anywhere in the repo):
#   bash deploy/deploy.sh                 # rebuild every service that has a build step
#   bash deploy/deploy.sh app-backend     # rebuild only the listed services
set -euo pipefail

SERVER="${SERVER:-ubuntu@130.110.13.231}"
KEY="${KEY:-$HOME/.ssh/oracle_finance}"
REMOTE_REPO="finance-portal"
PUBLIC_URL="${PUBLIC_URL:-https://finance.turkbey.dev}"
HEALTH_TIMEOUT_SECONDS="${HEALTH_TIMEOUT_SECONDS:-600}"
SERVICES="$*"

ROOT="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
DC="docker compose -f docker-compose.prod.yml --env-file .env.prod"

ssh_cmd() { ssh -i "$KEY" -o BatchMode=yes "$SERVER" "$@"; }
fail() { echo "!! $*" >&2; exit 1; }

echo "==> Checking that everything is committed and pushed"
[ -z "$(git -C "$ROOT" status --porcelain --untracked-files=no)" ] \
  || fail "Uncommitted changes in the working tree; commit them first."
git -C "$ROOT" fetch --quiet origin main
LOCAL="$(git -C "$ROOT" rev-parse HEAD)"
REMOTE="$(git -C "$ROOT" rev-parse origin/main)"
[ "$LOCAL" = "$REMOTE" ] \
  || fail "Local HEAD ($(git -C "$ROOT" rev-parse --short HEAD)) is not origin/main; push or pull first."

echo "==> Checking the server checkout"
ssh_cmd "cd ~/$REMOTE_REPO && test -f finance-portal-backend/.env.prod" \
  || fail "Missing ~/$REMOTE_REPO/finance-portal-backend/.env.prod on the server."
[ -z "$(ssh_cmd "cd ~/$REMOTE_REPO && git status --porcelain --untracked-files=no")" ] \
  || fail "The server checkout has local edits; resolve them on the server before deploying."
BEFORE="$(ssh_cmd "cd ~/$REMOTE_REPO && git rev-parse HEAD")"

echo "==> Pulling on the server ($(git -C "$ROOT" rev-parse --short "$BEFORE" 2>/dev/null || echo "${BEFORE:0:7}") -> $(git -C "$ROOT" rev-parse --short HEAD))"
ssh_cmd "cd ~/$REMOTE_REPO && git pull --ff-only --quiet origin main"

echo "==> Building and starting ${SERVICES:-all services}"
ssh_cmd "cd ~/$REMOTE_REPO/finance-portal-backend && $DC up -d --build $SERVICES"

# Caddy mounts the Caddyfile as a single file; git replaces the file rather than editing it,
# so the running container keeps reading the old copy until it is restarted.
if ssh_cmd "cd ~/$REMOTE_REPO && ! git diff --quiet $BEFORE HEAD -- finance-portal-backend/Caddyfile"; then
  echo "==> Caddyfile changed; restarting caddy"
  ssh_cmd "cd ~/$REMOTE_REPO/finance-portal-backend && $DC restart caddy"
fi

echo "==> Waiting for every container to report healthy (up to ${HEALTH_TIMEOUT_SECONDS}s)"
STATUS_CMD="cd ~/$REMOTE_REPO/finance-portal-backend && docker inspect --format '{{.Name}} {{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' \$($DC ps -q)"
DEADLINE=$((SECONDS + HEALTH_TIMEOUT_SECONDS))
while :; do
  STATUS="$(ssh_cmd "$STATUS_CMD")"
  if ! grep -qvE ' (healthy|running)$' <<<"$STATUS"; then
    break
  fi
  if [ "$SECONDS" -ge "$DEADLINE" ]; then
    echo "$STATUS"
    fail "Not healthy in time; inspect with: ssh ... 'cd ~/$REMOTE_REPO/finance-portal-backend && $DC logs --tail 100 <service>'"
  fi
  sleep 10
done
sed 's/^\//   /' <<<"$STATUS"

echo "==> Checking the public site"
for path in "/" "/api/v1/meta/runtime"; do
  code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 20 "$PUBLIC_URL$path")"
  echo "   $code $PUBLIC_URL$path"
  [ "$code" = "200" ] || fail "$PUBLIC_URL$path answered $code"
done

echo "==> Live at $(ssh_cmd "cd ~/$REMOTE_REPO && git log -1 --format='%h %s'")"
