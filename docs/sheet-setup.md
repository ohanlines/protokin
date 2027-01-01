# Google Sheets Setup Guide (Master Template & Registry)

## 1. Registry Sheet (Admin-Owned, 1 Tab)

Create a private Google Sheet and rename the first tab to `Registry`.

| Column | Header |
| :--- | :--- |
| A | `telegram_user_id` |
| B | `username` |
| C | `spreadsheet_id` |
| D | `connected_at` |
| E | `provider` |
| F | `approved?` (checkbox) |

`/start` from someone new appends a row with their ID and username, blank `spreadsheet_id` and `connected_at`, `provider` = `tg`, and `approved?` = `FALSE`, and puts a checkbox on that row's F cell. Tick it to let that user in; untick it to block them again (takes effect within about a minute). A blank `approved?` counts as not approved. The bot never writes column E or F of an existing row, so users cannot approve themselves.

Leave column F **blank below the last row**: no checkboxes, no data validation. **Insert → Checkbox** fills every cell with `FALSE`, which counts as data, so new rows would land below the last checkbox instead of the next empty row. For a row you add by hand, insert its checkbox on that one cell.

Share this sheet as **Editor** with your Service Account `client_email`, and set its spreadsheet ID as `REGISTRY_SHEET_ID`.

---

## 2. Master Template Sheet (6 Tabs)

Create the Master Template workbook with these tabs. Tab names must match exactly; header text in row 1 can be renamed, since the bot uses column positions. Users click **File → Make a copy**, share their copy as **Editor** with your Service Account email, and send `/connect <sheet-url>`.

### Tab 0: `README`
A read-me for users of the copy (in Indonesian): what each tab holds, what the bot writes, how `Plan` bills and `Budget` rows count, and what not to edit. Nothing reads it; keep it in step with this guide.

### Tab 1: `Transactions`
Never place totals at the bottom of `Transactions`.

| Col | Header | Notes |
| :--- | :--- | :--- |
| A | `Timestamp` | ISO-8601 Asia/Jakarta timestamp |
| B | `Date` | `YYYY-MM-DD` |
| C | `Month` | `YYYY-MM` (text string, or `=TEXT(B2,"yyyy-mm")` for manual rows) |
| D | `Entry_Type` | `Plan` or `Actual` (dropdown) |
| E | `Transaksi` | Item description |
| F | `Nominal` | Numeric IDR amount |
| G | `Category` | One of the 19 canonical categories (dropdown) |
| H | `Payment` | `Cash`, `Debit`, `Credit`, or `Budget` (Plan rows only) |
| I | `Paid?` | Checkbox (`TRUE` / `FALSE`), blank on `Budget` rows. The bot adds the checkbox to each row it writes; keep empty rows below the data blank (no checkboxes) |
| J | `Info` | Optional notes |
| K | `Msg_ID` | Telegram message ID (used by `/undo`) |

#### Plan rows: bills vs budgets
A `Plan` row is one of two kinds, set by its `Payment`:

| Kind | Example | `Payment` | `Paid?` | Counts as spending |
| :--- | :--- | :--- | :--- | :--- |
| Bill | `Bulanan Keluarga`, `Netflix` | `Cash` / `Debit` / `Credit` | `FALSE` until paid; tick it when paid (for `Credit`: when the CC is paid off) | Once ticked. No separate `Actual` row is logged for it |
| Budget | `Uang Jajan` | `Budget` | Blank: does not apply | Never. The `Actual` rows in its category are compared against it |

`Paid?` always means "the money has left the bank": a paid bill, a settled CC charge. Unticked `Credit` rows (`Actual` or `Plan`) make up the Unpaid CC Bill. A `Budget` row is never `Credit`, so it never counts as CC debt.

Data validation: the `Payment` dropdown (`H2:H1000`, `RAB_Templates!E2:E1000`) on `Transactions` and `RAB_Templates` lists `Cash`, `Debit`, `Credit`, `Budget`. Conditional formatting: `Paid?` = `FALSE` (`I2:I1000`) is filled red, so unpaid bills stand out while `Budget` rows (blank) stay plain.

### Tab 2: `Raw_Log`
Write-ahead append log written before `Transactions`.

| Col | Header |
| :--- | :--- |
| A | `Timestamp` |
| B | `Telegram_User_ID` |
| C | `Msg_ID` |
| D | `Raw_Text` |
| E | `Parse_Status` |

### Tab 3: `RAB_Templates`
Recurring monthly bills and budgets.

| Col | Header | Notes |
| :--- | :--- | :--- |
| A | `Active` | Checkbox (`TRUE` / `FALSE`) |
| B | `Transaksi` | Item description |
| C | `Nominal` | Planned amount |
| D | `Category` | Canonical category label (dropdown) |
| E | `Payment` | `Cash`, `Debit`, `Credit`, or `Budget` (a spending allowance, see Plan rows above) |
| F | `Info` | Optional notes |

### Tab 4: `CC_&_Cashflow`
Put an **Unpaid CC Bill** summary row at the top and monthly `YYYY-MM` rows below:

* Row 1: `A1`: `Unpaid CC Bill` | `B1`: `=SUMIFS(Transactions!F:F, Transactions!H:H, "Credit", Transactions!I:I, FALSE)`
* Row 3 headers: `Month` (`YYYY-MM`) | `Cash` | `Debit` | `Credit` | `Total`
* Row 4+ (`2026-12` to `2027-12` in the template):
  * Spending = `Actual` rows + ticked `Plan` bills, so each cell adds two `SUMIFS`:
  * `B4` (Cash): `=SUMIFS(Transactions!$F:$F, Transactions!$C:$C, $A4, Transactions!$D:$D, "Actual", Transactions!$H:$H, "Cash") + SUMIFS(Transactions!$F:$F, Transactions!$C:$C, $A4, Transactions!$D:$D, "Plan", Transactions!$H:$H, "Cash", Transactions!$I:$I, TRUE)`
  * `C4` (Debit): same as `B4` with `"Debit"` in both `SUMIFS`
  * `D4` (Credit): same as `B4` with `"Credit"` in both `SUMIFS`
  * `E4` (Total): `=SUM(B4:D4)`

### Tab 5: `Dashboard`
`A1`: `Month`, `B1`: `=TEXT(TODAY(),"yyyy-mm")` (type a month to look at another). Row 3 headers: `Category` | `Plan` | `Actual` | `Remaining`. List the 19 canonical category labels in `A4:A22` (`Food & Drink`, `Groceries`, `Transport`, `Travel`, `Shopping`, `Bills`, `Utilities`, `Health`, `Personal Care`, `Entertainment`, `Toys & Hobbies`, `Sports & Fitness`, `Gift & Donations`, `Family & Kids`, `Education`, `Savings & Investments`, `Tools & Software`, `Work Expenses`, `Other`) and compare `Plan` vs `Actual` via `SUMIFS` against `Transactions` (month in `$B$1`, category in `$A4`):

* `B4` Plan: `=SUMIFS(Transactions!$F:$F, Transactions!$C:$C, $B$1, Transactions!$D:$D, "Plan", Transactions!$G:$G, $A4)`
* `C4` Actual (`Actual` rows + ticked `Plan` bills; `Budget` rows are excluded even if ticked by mistake): `=SUMIFS(Transactions!$F:$F, Transactions!$C:$C, $B$1, Transactions!$D:$D, "Actual", Transactions!$G:$G, $A4) + SUMIFS(Transactions!$F:$F, Transactions!$C:$C, $B$1, Transactions!$D:$D, "Plan", Transactions!$G:$G, $A4, Transactions!$I:$I, TRUE, Transactions!$H:$H, "<>Budget")`
* `D4` Remaining: `=B4-C4`
* Row 23: `Total` | `=SUM(B4:B22)` | `=SUM(C4:C22)` | `=B23-C23`

---

## 3. Monthly RAB import (`/importrab`)

No Apps Script is needed. The bot copies recurring bills into `Transactions` itself:

* `/importrab` plans **next month**; `/importrab 2027-01` plans a specific month.
* Every `RAB_Templates` row with `Active` ticked and a `Transaksi` becomes a `Transactions` row with `Date` = the 1st of that month, `Entry_Type` = `Plan`, `Paid?` = `FALSE` (blank for `Budget` rows), and `Msg_ID` = the command's Telegram message ID.
* Items already planned for that month (same `Transaksi`, `Entry_Type` = `Plan`) are skipped, so running it twice adds nothing. Edit the existing row instead of re-importing it.
* Each import is logged in `Raw_Log` (`Raw_Text` = the command, `Parse_Status` = `RAB`).
* `/undo` right after removes the whole imported batch.

If an older copy of the Master Template still has the bound `Generate Next Month RAB` script, delete it via **Extensions → Apps Script**: it is no longer used and asks every user for OAuth consent.
