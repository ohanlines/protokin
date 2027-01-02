#!/usr/bin/env bash
# Deploy the release tag checked out at HEAD to Cloud Run.
#
#   git checkout v1.4.0
#   scripts/deploy.sh            # checks, deploys, then verifies /health
#   scripts/deploy.sh --dry-run  # checks and prints the gcloud command only
#
# Refuses to deploy unless:
#   - the working tree is clean (no modified or untracked files)
#   - HEAD is exactly on a vX.Y.Z tag
#   - that tag is pushed to origin and points at the same commit there
#   - docs/changelog.md has a "# Version X.Y.Z" section
#
# The service keeps its existing settings (secrets, env vars, scaling); this
# only uploads the code and sets APP_VERSION / APP_COMMIT, which /health reports.
#
# Override the target with SERVICE=... REGION=... (defaults: protokin, asia-southeast2).

set -euo pipefail

SERVICE="${SERVICE:-protokin}"
REGION="${REGION:-asia-southeast2}"
DRY_RUN=false

die() { echo "deploy: $*" >&2; exit 1; }

for arg in "$@"; do
  case "$arg" in
    -n|--dry-run) DRY_RUN=true ;;
    -h|--help) sed -n '2,17p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown argument: $arg (try --help)" ;;
  esac
done

cd "$(git rev-parse --show-toplevel)"

# 1. Clean working tree: gcloud uploads the folder, so stray changes would ship.
if [ -n "$(git status --porcelain)" ]; then
  git status --short >&2
  die "working tree is not clean; commit, stash or remove the files above"
fi

# 2. HEAD must be a release tag.
TAG="$(git describe --exact-match --tags --match 'v[0-9]*' HEAD 2>/dev/null)" \
  || die "HEAD is not on a release tag; check one out first: git checkout vX.Y.Z"
[[ "$TAG" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "tag '$TAG' is not in vX.Y.Z form"
HEAD_SHA="$(git rev-parse HEAD)"
COMMIT="$(git rev-parse --short HEAD)"

# 3. The tag must be on GitHub, pointing at this commit (^{} peels annotated tags).
REMOTE_SHA="$(git ls-remote origin "refs/tags/${TAG}^{}" | cut -f1)" \
  || die "could not reach origin to check the tag"
[ -n "$REMOTE_SHA" ] || die "tag $TAG is not on origin; push it: git push origin $TAG"
[ "$REMOTE_SHA" = "$HEAD_SHA" ] || die "origin's $TAG points at ${REMOTE_SHA:0:7}, not $COMMIT"

# 4. The release commit must have its changelog section.
grep -qx "# Version ${TAG#v}" docs/changelog.md \
  || die "docs/changelog.md has no '# Version ${TAG#v}' section; make the release commit first"

# Revision names must be unique, so a redeploy of the same tag gets a new timestamp.
SUFFIX="$(echo "$TAG" | tr '.' '-')-$(date +%m%d%H%M)"

CMD=(gcloud run deploy "$SERVICE"
     --source .
     --region "$REGION"
     --revision-suffix "$SUFFIX"
     --update-env-vars "APP_VERSION=${TAG},APP_COMMIT=${COMMIT}")

echo "deploy: $TAG ($COMMIT) -> $SERVICE in $REGION, revision $SERVICE-$SUFFIX"
if $DRY_RUN; then
  echo "deploy: dry run, would run: ${CMD[*]}"
  exit 0
fi

"${CMD[@]}"

# 5. Confirm the new revision is the one answering.
URL="$(gcloud run services describe "$SERVICE" --region "$REGION" --format 'value(status.url)')"
HEALTH="$(curl -fsS "$URL/health")" || die "deployed, but $URL/health did not answer"
echo "deploy: $URL/health -> $HEALTH"
case "$HEALTH" in
  *"\"version\":\"$TAG\""*) echo "deploy: $TAG is live" ;;
  *) die "deployed, but /health does not report $TAG" ;;
esac
