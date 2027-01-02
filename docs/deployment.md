# Deployments (Google Cloud Run)

Protokin runs as a stateless container on Google Cloud Run with scale-to-zero (`--min-instances 0`, `--max-instances 1`).

## 1. Prerequisites

1. Enable **Google Sheets API** in your GCP project.
2. Create a Service Account and download its JSON key (`SA_JSON`).
3. Set up the Registry Sheet and Master Template Sheet per [sheet-setup.md](sheet-setup.md).

## 2. First Deploy to Cloud Run

Run this once to create the service. Later releases use `scripts/deploy.sh` (section 4), which keeps these settings.

```bash
gcloud run deploy protokin \
  --source . \
  --region asia-southeast2 \
  --platform managed \
  --allow-unauthenticated \
  --min-instances 0 \
  --max-instances 1 \
  --memory 512Mi \
  --set-env-vars "DEFAULT_TIMEZONE=Asia/Jakarta,REGISTRY_SHEET_ID=...,TEMPLATE_SHEET_URL=..." \
  --set-secrets "BOT_TOKEN=protokin-bot-token:latest,WEBHOOK_SECRET=protokin-webhook-secret:latest,SA_JSON=protokin-sa-json:latest"
```

Optional: add `ADMIN_CHAT_ID=<your Telegram user ID>` to `--set-env-vars` to get a message when someone new sends `/start`.

## 3. Register Telegram Webhook

Replace `<SERVICE_URL>` with the Cloud Run HTTPS URL:

```bash
curl -X POST "https://api.telegram.org/bot${BOT_TOKEN}/setWebhook" \
  -H "Content-Type: application/json" \
  -d "{\"url\":\"https://<SERVICE_URL>/webhook\",\"secret_token\":\"${WEBHOOK_SECRET}\"}"
```

Verify webhook status:

```bash
curl "https://api.telegram.org/bot${BOT_TOKEN}/getWebhookInfo"
```

## 4. Releasing a New Version

Versions describe what is deployed, not what is merged. PRs add their notes under `# Unreleased` in [changelog.md](changelog.md), with no version number. `main` may be ahead of prod; the newest `vX.Y.Z` tag is what prod runs.

1. Merge the PRs to `main` and pull it locally.
2. Release commit: in `docs/changelog.md`, rename `# Unreleased` to `# Version X.Y.Z` and add `Released: YYYY-MM-DD` under it. Pick the number from what the section holds: fixes only → patch, any feature → minor, a change existing users must act on → major.
   ```bash
   git commit -am "release: vX.Y.Z"
   git tag -a vX.Y.Z -m vX.Y.Z
   git push origin main vX.Y.Z
   ```
3. Deploy the tag:
   ```bash
   git checkout vX.Y.Z
   scripts/deploy.sh --dry-run   # optional: run the checks, print the gcloud command
   scripts/deploy.sh
   git checkout main
   ```
   The script refuses to deploy unless the tree is clean, `HEAD` is exactly on the tag, the tag is on `origin` at the same commit, and the changelog has that version's section. It deploys with `APP_VERSION` / `APP_COMMIT` set and a revision named after the tag (e.g. `protokin-v1-4-0-01031530`), then checks that `/health` reports the new version.
4. Add a new empty `# Unreleased` section at the top of the changelog for the next PRs.

Useful commands:

```bash
curl https://<SERVICE_URL>/health          # {"status":"ok","version":"v1.4.0","commit":"abc1234"}
git describe --tags --abbrev=0             # newest release tag
git log "$(git describe --tags --abbrev=0)"..main --oneline   # merged but not deployed
```

If a deploy fails before the new revision serves traffic (auth, build error), fix the cause and run the script again on the same tag. If the code itself is broken, do not move the tag: roll back with `git checkout <previous tag> && scripts/deploy.sh`, then fix on `main` and release a patch version.
