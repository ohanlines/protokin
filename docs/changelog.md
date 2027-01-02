# Version 1.4.0
Released: 2027-01-02

Features:
 - Owner approval: a new `approved?` checkbox column in the Registry. Users can only `/connect` a sheet and log expenses once the owner ticks their row; unticking blocks them again
 - `/start` from someone new adds a pending Registry row (ID, username, `provider` = `tg`, `approved?` = `FALSE`) and replies "Access requested" with their ID. Setup instructions (template link, Service Account email) are only shown after approval
 - Unapproved users get "Still waiting for approval"; users with no row are told to send `/start` first. Neither ever triggers a Google Sheets call on their behalf
 - Optional `ADMIN_CHAT_ID`: the bot messages the owner when someone new sends `/start`. A failed alert never breaks the user's reply

Internals:
 - Registry cache expires after 60 seconds, so changes to `approved?` take effect without a restart (before, known users were cached until the instance restarted)
 - Registry reads `A2:F` and keeps pending rows without a `spreadsheet_id`. `/connect` writes only columns B-D, never `provider` or `approved?`
 - New `registry/lookup-user` and `registry/ensure-pending-user!`; `sheets/truthy-checkbox?` is public
 - `sheets/append-rows!` takes `{:checkbox-col "I"}`: after the append, one `batchUpdate` puts a checkbox (`BOOLEAN` data validation) on that column for every appended row holding `TRUE`/`FALSE` (blank cells, e.g. `Budget` rows, are skipped). Used for Transactions `Paid?` (I) and Registry `approved?` (F). Pre-formatted checkbox columns hold `FALSE`, which counts as data and pushes appends below them, so the bot adds checkboxes per row instead. The tab's `sheetId` is cached per spreadsheet; a failed checkbox step is logged and never fails the append. Costs one extra write request per append (Sheets quota: 60 writes/min for the Service Account)

Release process:
 - Versions are given at deploy time: PRs add notes under `# Unreleased`; a release commit renames it to `# Version X.Y.Z` with a `Released:` date, tags it `vX.Y.Z` and deploys that tag. Older entries' `Pushed:` dates are now `Released:`, and `v1.0.0`-`v1.3.0` are tagged on their commits
 - `scripts/deploy.sh [--dry-run]`: deploys the tag at `HEAD` to Cloud Run. Refuses a dirty tree, an untagged `HEAD`, a tag missing from `origin` or pointing elsewhere, or a missing changelog section. Sets `APP_VERSION` / `APP_COMMIT`, names the revision after the tag, then checks `/health`
 - `/health` returns `{"status":"ok","version":"vX.Y.Z","commit":"abc1234"}` (`version` is `dev` locally), and the startup log includes both
 - `.DS_Store` is git-ignored, so macOS folders do not block the clean-tree check

Upgrade (do this BEFORE deploying, or every existing user is blocked):
 - Registry: add headers `provider` (E) and `approved?` (F), put `tg` in E and add a ticked checkbox in F for every user who should keep access, including yourself. Do not turn the whole column into checkboxes: leave F blank below the last row (no checkboxes, no data validation), or new `/start` rows land below the last `FALSE`
 - Transactions (Master Template and existing copies): clear any checkboxes or `FALSE` left in column I below the data, for the same reason
 - Optional: set `ADMIN_CHAT_ID`

Tests:
 - `/health` reports `dev` by default and `APP_VERSION` / `APP_COMMIT` when set; config reads both
 - Approval flow: unknown user, first `/start` (row + admin alert), repeat `/start`, pending user blocked from `/connect` and expenses, approval, `/connect` writes B-D only, unticking blocks after cache expiry
 - Failed admin alert still answers the user
 - `append-rows!` checkboxes: only boolean rows get one (contiguous rows share a range), `sheetId` cached after the first lookup, no `batchUpdate` when no row has a boolean, a failed checkbox step still returns the append
 - Registry rows: pending rows kept, blank `approved?` blocks, other providers skipped; cache TTL; `ensure-pending-user!` never touches existing rows

---

# Version 1.3.0
Released: 2026-12-24

Features:
 - `Budget` payment type for `RAB_Templates` / `Plan` rows: a spending allowance (e.g. `Uang Jajan`) rather than a bill. `/importrab` leaves its `Paid?` blank, so it no longer reads as an unpaid bill
 - Ticked `Plan` bills count as spending: `/summary` (when it falls back to `Transactions`) adds `Plan` rows with `Paid?` = `TRUE` and `Payment` other than `Budget` to the monthly Cash, Debit, Credit totals, since a paid bill has no separate `Actual` row
 - `/start` mentions that the copy's **Folder** can be changed in the **Make a copy** dialog

Docs:
 - `sheet-setup.md`: bills vs budgets, `Budget` in the `Payment` dropdowns, new `CC_&_Cashflow` and `Dashboard` formulas, the `README` tab, and headers synced with the Master Template (`Biaya` → `Nominal`, `Dah Bayar?` → `Paid?`)
 - `README.md`: `/importrab` line mentions `Payment` = `Budget`

Master Template:
 - `Budget` added to the `Payment` dropdowns (`Transactions!H`, `RAB_Templates!E`)
 - `CC_&_Cashflow` monthly Cash/Debit/Credit and `Dashboard` Actual add ticked `Plan` bills (`Dashboard` excludes `Budget` rows)
 - `README` tab rewritten in Indonesian and explains bills vs budgets
 - Existing copies keep their old dropdowns and formulas: update them by hand

Tests:
 - `plan-rows` leaves `Paid?` blank for `Budget` rows
 - Monthly summary from `Transactions`: ticked bills count, unticked bills and `Budget` rows do not, unpaid CC only from unticked `Credit` rows

---

# Version 1.2.0
Released: 2026-12-23

Features:
 - `/importrab [YYYY-MM]`: copies every active `RAB_Templates` row into `Transactions` as a `Plan` row dated the 1st of the month (defaults to next month, `Asia/Jakarta`). Items already planned for that month are skipped, and `/undo` removes the imported batch
 - Duplicate check reads `Transactions` (not `Raw_Log`), so a batch removed with `/undo` can be imported again. An item counts as planned when a row has the same `Month`, `Entry_Type` = `Plan` and the same `Transaksi` (trimmed, case-sensitive)
 - `/start` lists `/importrab`
 - Each import is recorded in `Raw_Log` with `Parse_Status` = `RAB` (written before `Transactions`, like expenses). Nothing is logged when every item was already planned
 - Replaces the bound "Generate Next Month RAB" Apps Script, so copies of the Master Template no longer need OAuth consent. Delete the script from existing copies

Internals:
 - `sheets/get-values` takes `{:unformatted? true}` to read raw numbers and checkbox booleans
 - New pure namespace `protokin.app.rab`

Tests:
 - `protokin.app.rab` row filtering, Plan row shape, duplicate detection
 - `/importrab` webhook flow: `Raw_Log` before `Transactions`, import, skip duplicates, nothing to add, invalid month
 - Bruno request `11-cmd-importrab.bru`

---

# Version 1.1.1
Released: 2026-12-23

Fixes:
 - Sheet appends (`Transactions`, `Raw_Log`) use `insertDataOption=OVERWRITE` instead of `INSERT_ROWS`: rows fill the existing empty rows below the data, keeping their formatting and data validation, instead of inserting new rows that grow the sheet and copy the header's formatting. Any value pre-filled in empty rows (e.g. a `FALSE` checkbox) still counts as data, so keep the template's empty rows blank
 - Telegram startup check tells failures apart: `401`/`404` from `getMe` reports a rejected `BOT_TOKEN`, other HTTP errors report the status and description, and no response reports that `api.telegram.org` cannot be reached

Tests:
 - `append-rows!` request shape (URL, `OVERWRITE`, body) and no request for an empty batch
 - Telegram startup-check messages for token, HTTP and network failures

---

# Version 1.1.0
Released: 2026-12-19

Component lifecycle, startup checks and a REPL workflow. No change to bot commands or sheet layout.

Startup:
 - Runtime is a Stuart Sierra Component system: config -> http-client -> sheets / telegram -> registry -> http-server
 - Live startup checks: Telegram `getMe` (`BOT_TOKEN`), Service Account token fetch (`SA_JSON`), Registry Sheet read (`REGISTRY_SHEET_ID`)
 - A failed check stops the partly started system and exits with code 1, logging the failing component, so a misconfigured Cloud Run revision never becomes ready
 - New optional env var `STARTUP_CHECKS` (default `true`); set `false` to skip the live checks

Dev:
 - `:dev` alias: `dev/user.clj` with `(env-check)`, `(go)`, `(reset)`, `(halt)` via `component.repl`
 - `dev/user.clj` loads `.env`; process env vars take precedence
 - `(env-check)` lists required/optional env vars as ok, MISSING or unset, never printing values
 - Log level comes from `LOG_LEVEL` (default `INFO`); the `:dev` alias sets `-DLOG_LEVEL=DEBUG`

Internals:
 - Namespaces split into `protokin.system.*` (config, sheets, telegram, server, core) and `protokin.app.*` (handler, interceptors, parser, registry)
 - Main class moves from `protokin.server` to `protokin.system.core` (uberjar and Dockerfile unchanged)
 - `config/load-config` accepts an env map; new `read-dotenv` and `env-report`
 - Tests: config loading, `.env` parsing, env report, system start/stop and startup-check failure

---

# Version 1.0.0
Released: 2026-12-15

Full rewrite: serverless, stateless, multi-user bot on Google Cloud Run with Bring-Your-Own-Google-Sheet storage.

Breaking changes:
 - Postgres, migrations and the polling bot are removed; Telegram now calls `POST /webhook` (checked against `X-Telegram-Bot-Api-Secret-Token`)
 - Each user's data lives in their own copy of the Master Template Google Sheet, linked in a Registry Sheet; existing Postgres data is not migrated
 - Config moves from `config.edn` / `configs/*.edn` to env vars: `BOT_TOKEN`, `WEBHOOK_SECRET`, `REGISTRY_SHEET_ID`, `SA_JSON`, `TEMPLATE_SHEET_URL`, `DEFAULT_TIMEZONE`, `PORT`
 - Removed commands: `/setpass`, `/unlock`, `/lock`, `/changepass`, `/deleteaccount`, `/add`, `/review`, `/reviewcsv`, `/delete`
 - Categories replaced by 19 canonical labels

Commands:
 - `/start` and `/help`: Master Template link, Service Account email and setup steps
 - `/connect <sheet-url-or-id>`: verify Editor access and link your sheet
 - `/undo`: delete rows from your last recorded message
 - `/summary [YYYY-MM]`: monthly Cash, Debit, Credit totals and unpaid CC balance
 - `/categories`: list the 19 canonical categories
 - Plain messages log expenses, one per line: `<item> <amount> [category] [payment] [paid]`, with `50k` / `125.000` / `125000` amounts, category and payment aliases, and keyword-inferred categories

Internals:
 - Pedestal 0.8 (http-kit) interceptor chain: error boundary (always 200 to Telegram), secret check, tenant lookup, dispatch
 - Write-ahead `Raw_Log` append before the batch append to `Transactions`
 - Registry lookups cached in memory per instance
 - Uberjar via `tools.build`, Alpine JRE 21 Dockerfile, Cloud Run scale-to-zero
 - Tests: parser unit tests, webhook integration tests, Bruno API collection

Docs:
 - `docs/sheet-setup.md`: Registry and Master Template schema, plus the "Generate Next Month RAB" Apps Script
 - `docs/deployment.md`: Cloud Run deploy and `setWebhook`

---

# Version 0.0.1
Released: 2026-03-14

Rename commands:
 - /set-passphrase to /setpass
 - /change-passphrase to /changepass
 - /delete-account to /deleteaccount
 - /review-csv to /reviewcsv

Update /start help text with /setpass

Add categories: groceries, travel, utilities, beauty, sport, tools, work

---

# Version 0.0.0
Released: 2026-03-05

- Initial bot commands:
 - `/start`
 - `/set-passphrase`
 - `/unlock`
 - `/lock`
 - `/change-passphrase`
 - `/delete-account`
 - `/add`
 - `/categories`
 - `/review`
 - `/reviewcsv`
 - `/delete`
