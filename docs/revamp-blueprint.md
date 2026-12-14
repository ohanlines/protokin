### protokin **Revamp Blueprint: Serverless Pedestal \+ Bring-Your-Own-Sheet (Model 1\)**

This specification turns protokin from a single-user polling script into a **\$0/month, stateless, multi-user Clojure service** on Google Cloud Run (deps.edn \+ Pedestal 0.8 \+ http-kit), where every user owns their private Google Sheet.

### **1\. Target Google Sheet Schema (Master Template)**

Consolidate your three 2025 files (RAB, Expense, Summary) into **one master template workbook** with 5 tabs. Users click **File → Make a copy**, share it as **Editor** with your Service Account email, and link it via /connect \<url\>.

| Tab Name | Purpose | Columns / Structure |
| :---- | :---- | :---- |
| Transactions | Single flat ledger for all planned and actual expenses (never place totals at the bottom) | A: Timestamp \| B: Date (YYYY-MM-DD) \| C: Month (=TEXT(B2,"yyyy-mm")) \| D: Entry\_Type (Plan / Actual) \| E: Transaksi \| F: Biaya \| G: Category \| H: Payment (Cash / Debit / Credit) \| I: Dah Bayar? (Checkbox) \| J: Info \| K: Msg\_ID |
| Raw\_Log | Write-ahead append log so raw Telegram messages are never lost even if parsing fails | A: Timestamp \| B: Telegram\_User\_ID \| C: Msg\_ID \| D: Raw\_Text \| E: Parse\_Status |
| RAB\_Templates | Recurring monthly bills and planned credit commitments | A: Active (Checkbox) \| B: Transaksi \| C: Biaya \| D: Category \| E: Payment \| F: Info |
| CC\_&\_Cashflow | Payment method breakdown and unpaid credit card liability tracker | Monthly rows (Jan–Dec) with SUMIFS for Cash, Debit, Credit, plus a live **Unpaid CC Bill** cell: \=SUMIFS(Transactions\!F:F, Transactions\!H:H, "Credit", Transactions\!I:I, FALSE) |
| Dashboard | Plan vs. Actual category breakdown \+ monthly trend line chart | Category rows (Family Needs, Food & Snack, for biypink, etc.) comparing Plan vs. Actual via SUMIFS |

#### **Embedded Apps Script (**Generate Next Month RAB**)**

Include a 20-line bound Apps Script inside the Master Template that adds a custom menu (**Budget Tools → Generate Next Month RAB**) to copy all Active \= TRUE rows from RAB\_Templates into Transactions with Entry\_Type \= "Plan", Dah Bayar? \= FALSE, and next month's date.

### **2\. Clojure Project Structure (**deps.edn**)**

#### **Dependencies (**deps.edn**)**

* **Core & Web:** org.clojure/clojure (1.12.5), io.pedestal/pedestal.service (0.8.3), io.pedestal/pedestal.http-kit (0.8.3)  
* **JSON & HTTP Client:** com.cnuernber/charred (already pulled by Pedestal 0.8) \+ hato/hato (JDK 21 java.net.http wrapper for Telegram & Google APIs)  
* **Google Auth:** com.google.auth/google-auth-library-oauth2-http (generates and refreshes OAuth2 access tokens from Service Account JSON)  
* **Build:** io.github.clojure/tools.build (0.10.6) under :build alias

#### **Namespace Layout**

```
src/protokin/
├── config.clj        # Env var loading & validation (BOT_TOKEN, WEBHOOK_SECRET, REGISTRY_SHEET_ID, SA_JSON)
├── registry.clj      # Model 1 user_id -> spreadsheet_id store (Registry Sheet + in-memory atom cache)
├── sheets.clj        # Google Sheets v4 REST client (append-rows!, get-values, delete-by-msg-id!, verify-sheet!)
├── parser.clj        # Pure functions: bot commands + multi-line expense parser + optional LLM fallback
├── telegram.clj      # Telegram Bot API client (sendMessage, reply formatting)
├── interceptors.clj  # Pedestal interceptors (error-boundary, verify-secret, resolve-user-sheet)
├── handler.clj       # Orchestrates command routing, write-ahead Raw_Log, and Transactions append
└── server.clj        # Pedestal 0.8 connector setup (binding 0.0.0.0:PORT) + -main
build.clj             # tools.build uberjar packaging
Dockerfile            # Multi-stage Alpine JRE 21 build
```

### **3\. Pedestal Interceptor Pipeline & Core Flows**

Model /webhook as a linear Pedestal interceptor chain so authentication, error isolation, and tenant resolution stay decoupled from business logic:

```
POST /webhook
  │
  ├─► [1. error-boundary]      Catches any exception, logs it, and ALWAYS returns HTTP 200 to Telegram
  │                            (prevents Telegram webhook retry storms on malformed input)
  ├─► [2. verify-secret]       Validates X-Telegram-Bot-Api-Secret-Token against WEBHOOK_SECRET
  ├─► [3. body-params]         Parses Telegram Update JSON into :json-params
  ├─► [4. resolve-tenant]      Looks up :spreadsheet-id in registry atom (falls back to Registry Sheet)
  └─► [5. dispatch-update]     Routes command (/start, /connect, /undo, /summary) or expense lines
```

#### **Multi-User Onboarding & Command Spec**

1. /start: Replies with a link to your Master Template Sheet, the Service Account email to share it with, and instructions to run /connect \<url\>.  
2. /connect \<sheet-url-or-id\>:  
   * Extracts spreadsheetId via regex \#"/spreadsheets/d/(\[a-zA-Z0-9-\_\]+)".  
   * Calls sheets/verify-sheet\! to confirm the Service Account has write access and the Transactions tab exists.  
   * Persists \[telegram\_user\_id, username, spreadsheet\_id, connected\_at\] to your private Registry Google Sheet and updates the in-memory atom.  
3. **Multi-Line Expense Capture (Default Message)**:  
   * Immediately appends raw message text to Raw\_Log (zero data loss).  
   * Splits message by \\n; parses each line with deterministic shorthand first:  
   * \<item\> \<amount (supports 50k / 125.000 / 125000)\> \[category\_alias\] \[payment\_alias\] \[paid\]  
   * **Smart Defaults:** Date \= today (Asia/Jakarta), Entry\_Type \= "Actual", Category \= "Others" (or matched via keyword map like gopay \-\> Transportation, by.u \-\> Mobile, Data, & Internet, pentol/thaigreen \-\> for biypink), Payment \= "Debit" (unless cash or cc/credit is specified), Dah Bayar? \= FALSE if Credit else TRUE.  
   * Appends all parsed rows in a single batch spreadsheets.values.append call (valueInputOption=USER\_ENTERED).  
   * Replies in Telegram with a formatted receipt table \+ current unpaid Credit Card total.  
4. /undo: Deletes rows matching the user's last recorded Msg\_ID from Transactions.  
5. /summary: Reads key cells from CC\_&\_Cashflow and replies with current month Cash, Debit, Credit, and unpaid CC balance.

### **4\. Container & Zero-Cost Cloud Run Deployment**

```
FROM clojure:temurin-21-tools-deps-alpine AS builder
WORKDIR /app
COPY deps.edn .
RUN clojure -P
COPY . .
RUN clojure -T:build uber

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=builder /app/target/protokin.jar /app/protokin.jar
ENV JAVA_TOOL_OPTIONS="-XX:+UseSerialGC -Xmx256m -XX:TieredStopAtLevel=1"
CMD ["java", "-jar", "/app/protokin.jar"]
```

* **Deploy flags:** \--min-instances 0 \--max-instances 1 \--memory 512Mi \--region asia-southeast2  
* **Webhook registration:** POST \[https\://api.telegram.org/bot\](https\://api.telegram.org/bot)\<BOT\_TOKEN\>/setWebhook with url and secret\_token.

### **5\. Execution Phases (Ready for Your Agentic AI Workflow)**

1. **Phase 1 — Master Sheet & Registry Setup:** Create the 5-tab Master Template Sheet (with SUMIFS formulas and Generate Next Month RAB Apps Script) and a 1-tab Registry Sheet; share both with your Google Cloud Service Account.  
2. **Phase 2 — Pure Parser & Unit Tests (**protokin.parser**):** Implement and test command parsing, multi-line shorthand extraction (50k, 125.000, category/payment aliases), and edge cases in clojure.test without network calls.  
3. **Phase 3 — Google Sheets & Registry Clients (**protokin.sheets**,** protokin.registry**):** Implement Service Account token caching, batch values.append, verify-sheet\!, and the atom-cached Registry lookup.  
4. **Phase 4 — Pedestal 0.8 Webhook Server (**protokin.interceptors**,** protokin.handler**,** protokin.server**):** Wire up the interceptor chain, Telegram sendMessage replies, and /start, /connect, /undo, /summary handlers; verify locally via curl payloads.  
5. **Phase 5 — Uberjar Packaging & Cloud Run Cutover:** Add build.clj and Dockerfile, deploy to Cloud Run (min-instances=0), switch Telegram from polling to setWebhook, and verify cold-start round-trip latency.