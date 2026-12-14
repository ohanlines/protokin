# Protokin

Serverless, stateless Telegram expense bot built with Clojure (`deps.edn`), Pedestal 0.8 (`http-kit`), and Bring-Your-Own-Google-Sheet storage for Google Cloud Run (`$0/month` idle scale-to-zero).

## Architecture

- **No database, no polling, no VM:** Telegram sends updates via HTTPS `POST /webhook` with `X-Telegram-Bot-Api-Secret-Token`.
- **Bring-Your-Own-Sheet:** Each user copies the Master Template Google Sheet, shares it with the bot's Service Account as Editor, and links it via `/connect <url>`.
- **Registry Cache:** A 1-tab Registry Google Sheet maps `telegram_user_id -> spreadsheet_id`, cached in-memory per instance.
- **Write-Ahead Safety:** Every expense message is appended to `Raw_Log` before batch-appending parsed rows to `Transactions`.

## Environment Variables

See [`.env.example`](.env.example):

- `BOT_TOKEN`: Telegram Bot token from `@BotFather`
- `WEBHOOK_SECRET`: Secret token verified against `X-Telegram-Bot-Api-Secret-Token`
- `REGISTRY_SHEET_ID`: Spreadsheet ID of the admin-owned Registry Sheet
- `SA_JSON`: Google Service Account JSON string (with Google Sheets API enabled)
- `TEMPLATE_SHEET_URL`: Shareable URL to the Master Template Google Sheet
- `DEFAULT_TIMEZONE`: Defaults to `Asia/Jakarta`
- `PORT`: HTTP port (defaults to `8080`)

## Commands & Expense Syntax

- `/start` — Master Template link, Service Account email, and setup instructions
- `/connect <sheet-url-or-id>` — Verify Editor access and link your Google Sheet
- `/undo` — Delete rows from your last recorded message in `Transactions`
- `/summary [YYYY-MM]` — Monthly Cash, Debit, Credit totals and unpaid CC balance
- `/categories` — List the 19 canonical categories

Multi-line expense syntax:

```text
kopi susu 25k
grab ke kantor 45.000 transport cash
netflix 186000 ent cc
by.u paket 100k cc paid
```

Defaults: `Date` = today (`Asia/Jakarta`), `Entry_Type` = `Actual`, `Category` = keyword-inferred or `Other`, `Payment` = `Debit`, `Dah Bayar?` = `FALSE` if `Credit` else `TRUE`.

## Local Development & Testing

Run unit & webhook integration tests:

```bash
clojure -M:test
```

Build the uberjar:

```bash
clojure -T:build uber
java -jar target/protokin.jar
```

Test `/health` and `/webhook` locally:

```bash
curl http://localhost:8080/health

curl -X POST http://localhost:8080/webhook \
  -H "Content-Type: application/json" \
  -H "X-Telegram-Bot-Api-Secret-Token: $WEBHOOK_SECRET" \
  -d '{"update_id":1,"message":{"message_id":10,"from":{"id":123,"username":"alice"},"chat":{"id":123,"type":"private"},"text":"/start"}}'
```

## API Tests (Bruno)

A Bruno collection is in [`bruno/`](bruno/) with `local` and `cloud-run` environments and assertions for `/health`, unauthorized secret rejection (`401`), and all bot commands (`/start`, `/help`, `/categories`, `/connect`, multi-line expenses, `/summary`, `/undo`, and unknown command).

1. Open `bruno/` in Bruno (or use `@usebruno/cli`) and fill in `webhookSecret`, `chatId`, `userId`, and `sheetUrl` in `bruno/environments/local.bru` (or `cloud-run.bru`).
2. Run the collection in sequence (`01` through `10` — `06` connects the sheet, `07` logs expenses, `08` summarizes, and `09` undoes `07`):

```bash
cd bruno && bru run --env local
```

## Setup & Deployment

- Google Sheets schema & Apps Script: [docs/sheet-setup.md](docs/sheet-setup.md)
- Google Cloud Run deployment & `setWebhook`: [docs/deployment.md](docs/deployment.md)
