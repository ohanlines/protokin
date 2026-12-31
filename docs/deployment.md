# Deployments (Google Cloud Run)

Protokin runs as a stateless container on Google Cloud Run with scale-to-zero (`--min-instances 0`, `--max-instances 1`).

## 1. Prerequisites

1. Enable **Google Sheets API** in your GCP project.
2. Create a Service Account and download its JSON key (`SA_JSON`).
3. Set up the Registry Sheet and Master Template Sheet per [sheet-setup.md](sheet-setup.md).

## 2. Build & Deploy to Cloud Run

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
