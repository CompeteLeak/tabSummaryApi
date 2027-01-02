# tabSummaryApi

**Created:** 2026-04-05

Spring Boot REST API powering the Tab & Research Summarizer Chrome extension. Accepts raw page text, summarizes it via the Anthropic Claude API, and enforces a free/paid usage tier model with Lemon Squeezy subscription handling.

- **Live:** https://tabsummaryapi-production.up.railway.app (health: `/actuator/health`)
- **Chrome extension (repo):** https://github.com/CompeteLeak/tabSummaryExtension
- **Chrome Web Store:** https://chrome.google.com/webstore/detail/eplmdgallkccpngebiogplfblfihkndo
- **Landing page + privacy policy:** https://competeleak.github.io/Webpage_Alpha_React/privacy.html

---

## Product Map

The product is three pieces in three repos, and each ships differently:

| Piece | Repo | Runs on | How it ships |
|---|---|---|---|
| **API** (this repo) | `CompeteLeak/tabSummaryApi` | Railway (+ PostgreSQL) | PR → CI (`mvn clean verify`) → merge to protected `main` → Railway auto-deploys |
| **Chrome extension** | [`CompeteLeak/tabSummaryExtension`](https://github.com/CompeteLeak/tabSummaryExtension) | Users' browsers | Zip → manual upload in the Chrome Web Store dashboard → review |
| **Landing page** | [`CompeteLeak/Webpage_Alpha_React`](https://github.com/CompeteLeak/Webpage_Alpha_React), file `public/privacy.html` | GitHub Pages | PR merged / push to `main` → GitHub Actions (`deploy.yml`) builds and deploys to GitHub Pages in about 2 minutes |

The **API contract with the extension** is `POST /api/summarize` (below). The extension hard-codes the production URL in `popup.js` and `background.js`. Any breaking change to the request or response shape, or to the `401`/`429` status codes the extension branches on, needs a matching extension release, and that release goes through Web Store review. Deploy API changes so they stay backward-compatible.

**Payment flow:** the user buys on Lemon Squeezy → Lemon Squeezy calls `POST /api/webhook/lemon-squeezy` → the user is created or upgraded to `PAID` with a `tsk_...` API key → the user enters their email in the landing page's "Find your API key" box (`POST /api/account/key-request`) and the key is emailed to them → the user pastes it into the extension's ⚙ settings, which send it as `X-Api-Key`.

**Moving to Stripe (in progress):** Lemon Squeezy stops processing payments on **2027-03-31**, so payments are moving to **Stripe Managed Payments**. Stripe calls `POST /api/webhook/stripe`; on a paid checkout the user is created or upgraded to `PAID` and **the API key is emailed immediately** (Managed Payments does not deliver license keys, so this email is the fulfillment). Both webhooks run side by side until every subscriber has moved; after that the Lemon Squeezy endpoint, `WebhookService` and the `lemonSqueezySubscriptionId` column can be removed.

---

## Architecture

```
Chrome Extension
      │
      │  POST /api/summarize  (X-Api-Key header, optional)
      ▼
┌─────────────────────────────────────────────────────┐
│                  Spring Boot API                     │
│                                                     │
│  ApiKeyAuthFilter  ──►  SummarizeController         │
│                               │                     │
│                         SummarizeService            │
│                          ├── Rate limit check       │
│                          ├── Claude API call        │
│                          └── Usage recording        │
│                                                     │
│  WebhookController  ──►  WebhookService             │
│                          └── UserService            │
│                                                     │
│  AccountController  ──►  UsageRepository            │
└─────────────┬───────────────────────────────────────┘
              │
      PostgreSQL (Railway)
```


---

## Tech Stack

| Layer | Technology | Version |
|---|---|---|
| Language | Java | 17 (LTS) |
| Framework | Spring Boot | 3.4.1 |
| ORM | Spring Data JPA / Hibernate | (managed by Spring Boot) |
| Security | Spring Security | (managed by Spring Boot) |
| Database (prod) | PostgreSQL | Railway-provisioned |
| Database (local) | H2 in-memory | (managed by Spring Boot) |
| AI / LLM | Anthropic Claude | `claude-haiku-5-5` by default (set `CLAUDE_MODEL` to change) |
| Payments | Lemon Squeezy | webhook-based |
| Hosting | Railway | — |
| Build tool | Maven | 3.13+ |
| CI/CD | GitHub Actions | — |

---

## API Endpoints

### `POST /api/summarize`
Summarizes the content of a web page.

**Headers:**
- `X-Api-Key: tsk_...` — optional for free tier, required for paid

**Body:**
```json
{
  "url": "https://example.com/article",
  "content": "raw visible text from the page"
}
```

**Response:**
```json
{
  "title": "Article title",
  "summary": "2-3 sentence summary.",
  "keyPoints": ["Point 1", "Point 2", "Point 3"]
}
```

**Error responses:**
- `429` — free tier monthly limit reached
- `401` — API key provided but invalid
- `400` — missing required fields

---

### `POST /api/summarize/stream`
Same request, headers and limits as `/api/summarize`, but the answer streams as [server-sent events](https://developer.mozilla.org/en-US/docs/Web/API/Server-sent_events) while Claude writes it. Extension 1.2+ uses this; older versions keep using `/api/summarize`, so both must stay.

```
event: delta
data: {"field":"title","index":-1,"text":"Gothic Arch"}

event: delta
data: {"field":"point","index":0,"text":"Pointed arches"}

event: done
data: {"title":"...","summary":"...","keyPoints":["..."]}
```

- `delta` arrives many times. `field` is `title`, `summary` or `point`; `index` is the key point's position (`-1` otherwise). Append `text` to that part.
- `done` arrives once, with the complete summary (same shape as `/api/summarize`).
- `error` (`{"message": "..."}`) replaces `done` if Claude fails midway. The real cause is only in the logs.
- Errors found **before** streaming starts are ordinary JSON responses with the same status codes as `/api/summarize` (`400`, `401`, `429`), so the client checks `response.ok` first. `503` means too many streams at once (the limit is 32).

How it works: Claude is asked for a plain `TITLE:` / `SUMMARY:` / `POINTS:` line format instead of JSON (JSON can't be shown until it's complete), and `SummaryStreamParser` splits the text into parts as it arrives. Usage counts once Claude has produced text, even if the user closes the popup early.

---

### `GET /api/account/status`
Returns the current user's tier and usage.

**Headers:** `X-Api-Key: tsk_...` (required)

**Response:**
```json
{
  "tier": "free",
  "usageCount": 12,
  "limit": 20
}
```

---

### `POST /api/account/key-request`
Self-serve key recovery, used by the landing page's "Find your API key" box. If the email belongs to a **paid** account, the API key is **emailed** to that address (through Brevo). The key is never returned in the response.

**Body:** `{"email": "buyer@example.com"}`

**Responses:**
- `202 {"message": "If that email has a Pro account, we've sent its API key there. ..."}`: the same response whether or not the email is a customer's, so the endpoint can't reveal who is a customer
- `400`: missing or malformed email
- `429`: more than 3 requests for one email, or 10 from one IP, within an hour (in-memory limit, per replica)

The email is sent in the background (`@Async`), so the response time doesn't reveal whether an email went out either.

### `GET /api/account/key-lookup` *(retired)*
Returns `410 Gone` with a message to refresh the page. It used to return the key directly to anyone who knew the email.

---

### `GET /actuator/health`
Liveness check. Returns `{"status":"UP"}`. This is the only actuator endpoint exposed, and details are hidden.

---

### `POST /api/webhook/lemon-squeezy`
Receives payment events from Lemon Squeezy. Verified by HMAC-SHA256 signature.

**Headers:** `X-Signature: <hmac>`

---

### `POST /api/webhook/stripe`
Receives events from Stripe (Managed Payments). Verified with the `Stripe-Signature` header: HMAC-SHA256 over `<timestamp>.<raw body>` with the endpoint's signing secret, rejected if the timestamp is more than 5 minutes off (blocks replayed requests). Implemented without the Stripe SDK in `StripeSignatureVerifier`.

**Headers:** `Stripe-Signature: t=<unix time>,v1=<hmac>`

| Event | Effect |
|---|---|
| `checkout.session.completed`, `checkout.session.async_payment_succeeded` | If `payment_status` is `paid`: create/upgrade the user to `PAID`, store Stripe customer + subscription ids, email the API key the first time |
| `customer.subscription.created`, `customer.subscription.updated` | `active` / `trialing` / `past_due` → `PAID`; `canceled` / `unpaid` / `incomplete_expired` / `paused` → `FREE`. Falls back to matching by Stripe customer id (how migrated subscriptions get linked) |
| `customer.subscription.deleted` | → `FREE` |

**Stripe dashboard setup:** Developers → Webhooks → Add endpoint → `https://tabsummaryapi-production.up.railway.app/api/webhook/stripe`, select the five events above, then copy the endpoint's **Signing secret** (`whsec_...`) into `STRIPE_WEBHOOK_SECRET`. The sandbox and live mode each have their own endpoint and secret. Until the secret is set, Stripe webhooks get a `500` and Stripe retries them for up to 3 days, so no purchase is lost.

---

## Project Structure

```
src/main/java/com/competeleak/summarizer/
├── SummarizerApplication.java
├── config/
│   ├── LlmConfig.java          — Claude RestClient bean
│   └── SecurityConfig.java     — stateless filter chain, CORS
├── controller/
│   ├── SummarizeController.java
│   ├── WebhookController.java
│   └── AccountController.java
├── exception/
│   ├── RateLimitExceededException.java
│   └── GlobalExceptionHandler.java
├── filter/
│   └── ApiKeyAuthFilter.java   — reads X-Api-Key, attaches User to request
├── model/
│   ├── User.java               — FREE / PAID tier, apiKey, email
│   └── UsageRecord.java        — per-request log with billingMonth key
├── repository/
│   ├── UserRepository.java
│   └── UsageRepository.java
└── service/
    ├── SummarizeService.java   — rate limit → Claude call → usage record
    ├── UserService.java        — create / upgrade / downgrade users
    └── WebhookService.java     — HMAC verify + Lemon Squeezy event handling
```

---

## Running Locally

**Prerequisites:**
- Java 17
- Maven 3.8+
- An Anthropic API key

**1. Clone the repo**
```bash
git clone https://github.com/CompeteLeak/tabSummaryApi.git
cd tabSummaryApi
```

**2. Set environment variables**

No PostgreSQL needed locally — the `local` profile uses an H2 in-memory database.

Create a `.env` file or export these in your shell:
```bash
export LLM_API_KEY=your_anthropic_api_key
export LEMON_SQUEEZY_WEBHOOK_SECRET=dev-secret
```

**3. Run with the local profile**
```bash
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

The API will be available at `http://localhost:8080`.

H2 console (for inspecting the in-memory DB) at `http://localhost:8080/h2-console`
- JDBC URL: `jdbc:h2:mem:summarizer`
- Username: `sa` / Password: *(blank)*

**4. Test the summarize endpoint**
```bash
curl -X POST http://localhost:8080/api/summarize \
  -H "Content-Type: application/json" \
  -d '{"url":"https://example.com","content":"Your page text here"}'
```

---

## CI/CD Pipeline

- Every push and pull request runs `mvn clean verify` via GitHub Actions
- Railway auto-deploys whenever a commit lands on `main`
- The `main` branch is protected — CI must pass before any push or PR merge is allowed
- Combined effect: Railway only ever deploys code that has passed the build and tests

No GitHub secrets required for CI — Railway watches the repo directly.

### Security checks in the pipeline

| Workflow / config | Runs on | What it does |
|---|---|---|
| `ci.yml` | push + PR to `main` | `mvn clean verify`: unit tests plus `ApiIntegrationTest`, which boots the whole app on H2 and checks CORS, auth, validation, size limits, error handling, the webhook signature check, and that keys never leak |
| `codeql.yml` | push + PR + weekly | GitHub CodeQL static analysis (`security-extended` queries). Results under **Security → Code scanning** |
| `dependency-review.yml` | PR | Fails the PR if it adds a dependency with a known **high or critical** vulnerability |
| `.github/dependabot.yml` | weekly | Opens PRs for Maven dependency and GitHub Action updates |

All workflows run with read-only `permissions` by default, check out without persisting the token, and **pin every action to a full commit SHA** (version in a comment). That way a hijacked or moved tag can't run code in the pipeline. Dependabot bumps the SHAs.

**Repo settings to turn on** (Settings → Code security), which the files above can't enable themselves: Dependabot alerts, Dependabot security updates, Secret scanning, and Push protection. In the branch protection rule for `main`, also require the **CodeQL** and **Dependency Review** checks.

### Built-in request protections
- **Body size:** requests over 256 KB get `413` before the body is read (`RequestSizeLimitFilter`). `url` ≤ 2,048 chars, `content` ≤ 20,000 chars (the extension sends ≤ 8,000).
- **Client errors stay 4xx:** malformed JSON or a missing header returns `400`, the wrong content type returns `415`, and the wrong method returns `405`. None of these log a server error.
- **Client IP:** taken from `X-Forwarded-For`. This is safe **on Railway's public edge**, which replaces any client-supplied value; I verified this on Dec 28, 2026 by sending forged headers. If you ever move hosts or put another proxy in front, re-check this, because otherwise the free-tier limit could be dodged with a fake header.

---

## Operations Notes

- **Is it up?** Check `GET /actuator/health`, not the Railway log viewer. The app logs only on webhooks and errors, so **Deploy Logs are normally almost empty**. Spring Boot's startup output appears only once per deploy, and the log viewer's default "Last 7 days" filter hides it after a week. Empty logs don't mean the service is down.
- **Real crashes or restarts** show up in Railway's **Deployments** tab, not in Logs.
- **Swagger UI is disabled in production** (`springdoc.*.enabled=false` in `application.properties`). It's on only under the `local` profile, at `http://localhost:8080/swagger-ui/index.html`.
- **Runtime:** the code targets Java 17. Railway's builder currently runs it on JDK 21 (as of Dec 2026).
- **Model:** set by `claude.model` in `application.properties`.

---

## Environment Variables (Production — Railway)

| Variable | Description |
|---|---|
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://...` from Railway PostgreSQL service |
| `SPRING_DATASOURCE_USERNAME` | PostgreSQL username |
| `SPRING_DATASOURCE_PASSWORD` | PostgreSQL password |
| `LLM_API_KEY` | Anthropic API key. Calls are paid from **prepaid API credits** (console.anthropic.com → Billing), separate from any claude.ai subscription; at $0 every summary returns 500. Turn on auto-reload. |
| `CLAUDE_MODEL` | *(optional)* Model ID. Default `claude-haiku-5-5` (~0.04¢ per summary). `claude-opus-4-6` was the original (~2¢). |
| `CLAUDE_THINKING` | *(optional)* Thinking mode sent with each request. Default `disabled` (works on Haiku 5.5 and Opus 4.6). Use `between_tools` for `claude-sonnet-5-5`, which rejects `disabled`. |
| `LEMON_SQUEEZY_WEBHOOK_SECRET` | From Lemon Squeezy webhook settings (remove after the Stripe migration) |
| `STRIPE_WEBHOOK_SECRET` | Signing secret (`whsec_...`) of the Stripe webhook endpoint `/api/webhook/stripe` |
| `BREVO_API_KEY` | Brevo API key (Brevo → SMTP & API → API Keys). Used to email API keys. If unset, key emails are skipped with a warning. |
| `MAIL_FROM_ADDRESS` | Sender address for those emails. Must be a **verified sender** in Brevo. |
| `MAIL_FROM_NAME` | *(optional)* Sender display name. Defaults to `Tab Summarizer`. |

Email goes through Brevo's **HTTPS API**, not SMTP, because Railway blocks outbound SMTP ports on the Hobby plan.

## Comparing models

`scripts/compare-models.ps1` runs the same pages (`scripts/urls.txt`) through the real `/api/summarize` code path on a local API, once per model, and builds a side-by-side report. Each page is a real, billed Claude call.

```powershell
# Window 1: start the API on one model
$env:CLAUDE_MODEL = "claude-haiku-5-5"
mvn spring-boot:run "-Dspring-boot.run.profiles=local"

# Window 2: summarize every page in urls.txt with it
.\scripts\compare-models.ps1 -Label haiku-5-5

# Stop the API, set $env:CLAUDE_MODEL = "claude-opus-4-6", start it again, then:
.\scripts\compare-models.ps1 -Label opus-4-6
.\scripts\compare-models.ps1 -Report     # writes compare-results\report.md
```

The local database is in memory, so the 20-per-month free limit resets on every restart; keep `urls.txt` under 20 pages per run.

