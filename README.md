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

**Payment flow:** the user buys on Lemon Squeezy → Lemon Squeezy calls `POST /api/webhook/lemon-squeezy` → the user is created or upgraded to `PAID` with a `tsk_...` API key → the user gets the key from the landing page's "Find your API key" box (`GET /api/account/key-lookup`) → the user pastes it into the extension's ⚙ settings, which send it as `X-Api-Key`.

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
| AI / LLM | Anthropic Claude | claude-opus-4-6 |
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

### `GET /api/account/key-lookup?email=...`
Self-serve key retrieval used by the landing page. Returns the API key for a **paid** account with that purchase email.

**Response:** `200 {"apiKey": "tsk_..."}`, or `404 {"error": "..."}` if there's no paid account for that email.

---

### `GET /actuator/health`
Liveness check. Returns `{"status":"UP"}`. This is the only actuator endpoint exposed, and details are hidden.

---

### `POST /api/webhook/lemon-squeezy`
Receives payment events from Lemon Squeezy. Verified by HMAC-SHA256 signature.

**Headers:** `X-Signature: <hmac>`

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
| `LLM_API_KEY` | Anthropic API key |
| `LEMON_SQUEEZY_WEBHOOK_SECRET` | From Lemon Squeezy webhook settings |
