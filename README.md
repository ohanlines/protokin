# Protokin

Serverless, stateless Telegram expense bot built with Clojure (`deps.edn`), Pedestal 0.8 (`http-kit`), and Bring-Your-Own-Google-Sheet storage for Google Cloud Run (`$0/month` idle scale-to-zero).

## Architecture

- **No database, no polling, no VM:** Telegram sends updates via HTTPS `POST /webhook` with `X-Telegram-Bot-Api-Secret-Token`.
- **Bring-Your-Own-Sheet:** Each user copies the Master Template Google Sheet, shares it with the bot's Service Account as Editor, and links it via `/connect <url>`.
- **Registry Cache:** A 1-tab Registry Google Sheet maps `telegram_user_id -> spreadsheet_id`, cached in-memory per instance for up to 60 seconds.
- **Owner Approval:** `/start` adds a pending Registry row. Nobody can connect a sheet or log expenses until the owner ticks `approved?` on that row; unticking it blocks the user again within about a minute.
- **Write-Ahead Safety:** Every expense message is appended to `Raw_Log` before batch-appending parsed rows to `Transactions`.

## Environment Variables

See [`.env.example`](.env.example):

- `BOT_TOKEN`: Telegram Bot token from `@BotFather`
- `WEBHOOK_SECRET`: Secret token verified against `X-Telegram-Bot-Api-Secret-Token`
- `REGISTRY_SHEET_ID`: Spreadsheet ID of the admin-owned Registry Sheet
- `SA_JSON`: Google Service Account JSON string (with Google Sheets API enabled)
- `TEMPLATE_SHEET_URL`: Shareable URL to the Master Template Google Sheet
- `ADMIN_CHAT_ID`: Optional. Your Telegram user ID: the bot messages you when someone new sends `/start`
- `DEFAULT_TIMEZONE`: Defaults to `Asia/Jakarta`
- `PORT`: HTTP port (defaults to `8080`)
- `STARTUP_CHECKS`: Set to `false` to skip the live startup checks (defaults to `true`)
- `APP_VERSION` / `APP_COMMIT`: Set by `scripts/deploy.sh` from the release tag; reported by `/health` (`version` is `dev` when unset)

On startup the system runs three live checks: Telegram `getMe` (bot token), a Service Account token fetch (`SA_JSON`), and a Registry Sheet read (`REGISTRY_SHEET_ID` shared with the Service Account). If any check fails, the process exits with code 1 and logs which component failed, so a misconfigured Cloud Run revision never becomes ready.

## Code Layout

- `src/protokin/system/` — plumbing: `config` (env loading/validation), `sheets` (HTTP client + Sheets API), `telegram` (Bot API), `server` (Pedestal routes + HTTP server), `core` (Component system map and `-main`)
- `src/protokin/app/` — bot logic: `handler`, `interceptors`, `parser`, `registry`

Lifecycle is managed with [Component](https://github.com/stuartsierra/component): `config -> http-client -> sheets / telegram -> registry -> http-server`.

## Commands & Expense Syntax

- `/start` — First time: requests access (adds a pending Registry row and alerts the owner). Once approved: Master Template link, Service Account email, and setup instructions
- `/connect <sheet-url-or-id>` — Verify Editor access and link your Google Sheet
- `/undo` — Delete rows from your last recorded message in `Transactions`
- `/summary [YYYY-MM]` — Monthly Cash, Debit, Credit totals and unpaid CC balance
- `/importrab [YYYY-MM]` — Copy active `RAB_Templates` rows into `Transactions` as `Plan` rows (defaults to next month; skips items already planned). Use `Payment` = `Budget` for allowances like `Uang Jajan`
- `/categories` — List the 19 canonical categories

Multi-line expense syntax:

```text
kopi susu 25k
grab ke kantor 45.000 transport cash
netflix 186000 ent cc
by.u paket 100k cc paid
```

Defaults: `Date` = today (`Asia/Jakarta`), `Entry_Type` = `Actual`, `Category` = keyword-inferred or `Other`, `Payment` = `Debit`, `Paid?` = `FALSE` if `Credit` else `TRUE`.

## Local Development & Testing

Start a REPL with the `:dev` alias (`clojure -M:dev`, or add `:dev` to your editor's jack-in aliases). `dev/user.clj` loads `.env` (process env vars take precedence) and exposes:

```clojure
(env-check)  ; required/optional env vars: ok, MISSING or unset (values are never printed)
(go)         ; start the system
(reset)      ; stop, reload changed namespaces under src/, start again
(halt)       ; stop the system
com.stuartsierra.component.repl/system ; the running system map
```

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

A Bruno collection is in [`bruno/`](bruno/) with `local` and `cloud-run` environments and assertions for `/health`, unauthorized secret rejection (`401`), and all bot commands (`/start`, `/help`, `/categories`, `/connect`, multi-line expenses, `/summary`, `/importrab`, `/undo`, and unknown command).

1. Open `bruno/` in Bruno (or use `@usebruno/cli`) and fill in `webhookSecret`, `chatId`, `userId`, and `sheetUrl` in `bruno/environments/local.bru` (or `cloud-run.bru`).
2. Run the collection in sequence (`01` through `10` — `06` connects the sheet, `07` logs expenses, `08` summarizes, and `09` undoes `07`):

```bash
cd bruno && bru run --env local
```

## Setup & Deployment

- Google Sheets schema & RAB import: [docs/sheet-setup.md](docs/sheet-setup.md)
- Google Cloud Run deployment & `setWebhook`: [docs/deployment.md](docs/deployment.md)
