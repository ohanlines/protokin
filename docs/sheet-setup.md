# Google Sheets Setup Guide (Master Template & Registry)

## 1. Registry Sheet (Admin-Owned, 1 Tab)

Create a private Google Sheet and rename the first tab to `Registry`.

| Column | Header |
| :--- | :--- |
| A | `telegram_user_id` |
| B | `username` |
| C | `spreadsheet_id` |
| D | `connected_at` |

Share this sheet as **Editor** with your Service Account `client_email`, and set its spreadsheet ID as `REGISTRY_SHEET_ID`.

---

## 2. Master Template Sheet (5 Tabs)

Create the Master Template workbook with these exact tab names and headers. Users click **File → Make a copy**, share their copy as **Editor** with your Service Account email, and send `/connect <sheet-url>`.

### Tab 1: `Transactions`
Never place totals at the bottom of `Transactions`.

| Col | Header | Notes |
| :--- | :--- | :--- |
| A | `Timestamp` | ISO-8601 Asia/Jakarta timestamp |
| B | `Date` | `YYYY-MM-DD` |
| C | `Month` | `YYYY-MM` (text string, or `=TEXT(B2,"yyyy-mm")` for manual rows) |
| D | `Entry_Type` | `Plan` or `Actual` |
| E | `Transaksi` | Item description |
| F | `Biaya` | Numeric IDR amount |
| G | `Category` | One of the 19 canonical categories |
| H | `Payment` | `Cash`, `Debit`, or `Credit` |
| I | `Dah Bayar?` | Checkbox (`TRUE` / `FALSE`) |
| J | `Info` | Optional notes |
| K | `Msg_ID` | Telegram message ID (used by `/undo`) |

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
Recurring monthly bills and planned commitments.

| Col | Header | Notes |
| :--- | :--- | :--- |
| A | `Active` | Checkbox (`TRUE` / `FALSE`) |
| B | `Transaksi` | Item description |
| C | `Biaya` | Planned amount |
| D | `Category` | Canonical category label |
| E | `Payment` | `Cash`, `Debit`, or `Credit` |
| F | `Info` | Optional notes |

### Tab 4: `CC_&_Cashflow`
Put an **Unpaid CC Bill** summary row at the top and monthly `YYYY-MM` rows below:

* Row 1: `A1`: `Unpaid CC Bill` | `B1`: `=SUMIFS(Transactions!F:F, Transactions!H:H, "Credit", Transactions!I:I, FALSE)`
* Row 3 headers: `Month` (`YYYY-MM`) | `Cash` | `Debit` | `Credit` | `Total`
* Row 4+ (e.g. `A4 = "2026-12"`):
  * `B4` (Cash): `=SUMIFS(Transactions!$F:$F, Transactions!$C:$C, $A4, Transactions!$D:$D, "Actual", Transactions!$H:$H, "Cash")`
  * `C4` (Debit): `=SUMIFS(Transactions!$F:$F, Transactions!$C:$C, $A4, Transactions!$D:$D, "Actual", Transactions!$H:$H, "Debit")`
  * `D4` (Credit): `=SUMIFS(Transactions!$F:$F, Transactions!$C:$C, $A4, Transactions!$D:$D, "Actual", Transactions!$H:$H, "Credit")`
  * `E4` (Total): `=SUM(B4:D4)`

### Tab 5: `Dashboard`
List the 19 canonical category labels in column A (`Food & Drink`, `Groceries`, `Transport`, `Travel`, `Shopping`, `Bills`, `Utilities`, `Health`, `Personal Care`, `Entertainment`, `Toys & Hobbies`, `Sports & Fitness`, `Gift & Donations`, `Family & Kids`, `Education`, `Savings & Investments`, `Tools & Software`, `Work Expenses`, `Other`) and compare `Plan` vs `Actual` via `SUMIFS` against `Transactions`.

---

## 3. Monthly RAB import (`/importrab`)

No Apps Script is needed. The bot copies recurring bills into `Transactions` itself:

* `/importrab` plans **next month**; `/importrab 2027-01` plans a specific month.
* Every `RAB_Templates` row with `Active` ticked and a `Transaksi` becomes a `Transactions` row with `Date` = the 1st of that month, `Entry_Type` = `Plan`, `Dah Bayar?` = `FALSE`, and `Msg_ID` = the command's Telegram message ID.
* Items already planned for that month (same `Transaksi`, `Entry_Type` = `Plan`) are skipped, so running it twice adds nothing. Edit the existing row instead of re-importing it.
* Each import is logged in `Raw_Log` (`Raw_Text` = the command, `Parse_Status` = `RAB`).
* `/undo` right after removes the whole imported batch.

If an older copy of the Master Template still has the bound `Generate Next Month RAB` script, delete it via **Extensions → Apps Script**: it is no longer used and asks every user for OAuth consent.
