# Discounteer

Discounteer watches the mailbox you use for newsletter sign-ups and pulls out the deals sent only to subscribers: coupon codes, welcome and birthday offers, gift-card bonuses, early-access and private sales. It keeps you in good standing with each sender by opening their emails and occasionally clicking a product link, and it emails you a round-up of new deals on whatever schedule you choose.

- **Self-hosted**: Kotlin (Ktor) backend, SvelteKit web UI, PostgreSQL 17, all in one `docker compose up`.
- **Multi-user**: each person connects their own mailboxes and gets their own deals, senders and round-ups.
- **Low memory**: a GraalVM native image (default) or a tuned JVM, plus a small-footprint Postgres configuration. No container limits needed.

## Quick start

```bash
cp .env.example .env
# Fill in APP_SECRET (openssl rand -base64 32) and POSTGRES_PASSWORD
docker compose up -d --build
open http://localhost:8080
```

The first account you create becomes the admin. After that, sign-ups are closed; admins can reopen them or add people under **Admin**.

The native image takes a few minutes to compile. For a faster build, set `DISCOUNTEER_TARGET=jvm` in `.env`.

### Unraid

Discounteer runs fine on Unraid 6.12+ / 7 with the **Docker Compose Manager** plugin (Apps tab), which also provides the `docker compose` command.

1. Copy the project to `/mnt/user/appdata/discounteer/src`, e.g. over the `appdata` SMB share or by unzipping it there in the Unraid terminal.
2. In that folder, `cp .env.example .env` and set:
   - `APP_SECRET` and `POSTGRES_PASSWORD` (`openssl rand -base64 32` works in the Unraid terminal)
   - `POSTGRES_DATA=/mnt/user/appdata/discounteer/postgres`
   - `DISCOUNTEER_SRC=/mnt/user/appdata/discounteer/src`
   - `PUBLIC_URL=http://<your-unraid-ip>:8080` (or your reverse-proxy URL, with `COOKIE_SECURE=true`)
   - `PORT=` something free if 8080 is already taken by another container
3. Start it, either way:
   - **Terminal:** `cd /mnt/user/appdata/discounteer/src && docker compose up -d --build`
   - **Compose Manager UI:** *Add New Stack* → name it `discounteer` → *Edit Stack*. Paste `docker-compose.yml` as the compose file and your `.env` contents as the ENV file, then *Compose Up*. The absolute `DISCOUNTEER_SRC` is what lets the plugin find the source, because it keeps stack files on the flash drive.

Notes:

- The first native build takes several minutes and needs roughly 4 GB of free RAM while compiling. Once running, the app is small. If the build is too heavy for your server, set `DISCOUNTEER_TARGET=jvm`.
- Keep the `appdata` share on a pool (cache/SSD), set to **Exclusive** if your Unraid version offers it. Postgres on the array or through the FUSE layer is noticeably slower.
- The Appdata Backup plugin stops the stack and backs up `appdata/discounteer`, which gives a consistent copy of the database.
- **Ollama in another Unraid container:** use `http://<your-unraid-ip>:11434/v1` as the base URL (or `http://host.docker.internal:11434/v1`). If both containers share a custom Docker network, `http://ollama:11434/v1` works too.
- To try the demo mail server from another machine, point the mailbox at that machine's LAN IP instead of `127.0.0.1`.

### Connect a mailbox

Create a fresh address only for sign-ups and connect it under **Mailboxes**:

- **Gmail and Outlook.com / Hotmail**: these no longer accept passwords from mail apps, so use **Sign in with Google** or **Sign in with Microsoft**. An admin sets up each provider once (see below). Discounteer then stores a refresh token, encrypted, and logs in to IMAP and SMTP with short-lived access tokens (XOAUTH2).
- **Fastmail, iCloud, Yahoo and other IMAP servers**: use an **app password**. Presets are included.

Reading uses `BODY.PEEK`, so fetching never marks anything read; mail is only marked read when Discounteer "opens" it. Round-ups are sent through the same mailbox's SMTP, *from* the burner address *to* your main address.

### HTTPS (e.g. Caddy) and Google/Microsoft sign-in

Google and Microsoft only redirect to **HTTPS addresses on a real domain**. Discounteer does **not** need to be reachable from the internet: the redirect happens in your own browser, so an internal-only site behind Caddy works fine.

```caddyfile
discounteer.example.com {
    reverse_proxy 192.168.1.10:8080   # your Unraid/Docker host
}
```

In `.env`:

```
PUBLIC_URL=https://discounteer.example.com
COOKIE_SECURE=true
```

Then, as an admin, open **Admin → Mailbox sign-in**. It shows the exact redirect URI to register, plus step-by-step instructions for each provider. In short:

- **Google**: create a Google Cloud project, enable the Gmail API, and configure the consent screen (External) with the scope `https://mail.google.com/`. **Publish the app**, because while it's in "Testing" Google expires sign-ins after 7 days; unverified is fine for personal use, so choose *Advanced → Go to …* at the warning. Finally, create a **Web application** OAuth client with the redirect URI.
- **Microsoft**: register an app in Entra that supports personal Microsoft accounts and has a **Web** redirect URI. Create a client secret and copy its **Value** straight away; Entra hides it afterwards, and the Secret ID is not the secret. The client ID is the **Application (client) ID** on the app's Overview page. Under *API permissions → Add a permission → **Microsoft Graph** → Delegated permissions*, add `IMAP.AccessAsUser.All`, `SMTP.Send`, `offline_access`, `openid` and `email`. There's no separate Exchange API to pick; Graph's IMAP and SMTP permissions cover Outlook mail.

If a provider revokes access (password change, security review), the mailbox shows **Reconnect**.

### Try it without a real mailbox

```bash
./gradlew demoMailServer
```

This starts a throwaway IMAP/SMTP server (ports 3143/3025) with ten sample newsletters from fictional shops: welcome codes, a personalised birthday code, a members-only gift card, a public Black Friday sale, a shipping notice, a double opt-in confirmation, and one VIP email sitting in Junk. Add a mailbox with:

| Field | Value |
|---|---|
| IMAP server | `127.0.0.1` (or `host.docker.internal` from Docker) |
| IMAP port / security | `3143` / None |
| Username / password | `demo@discounteer.test` / `demo` |
| SMTP port / security | `3025` / None |

Round-ups "sent" by Discounteer are printed in the demo server's console.

## How it works

```
IMAP mailbox ──poll──▶ MIME parser ──▶ rules engine ──▶ PostgreSQL ◀── web UI / API
     ▲    ▲                               │      ▲              │
     │    └── move out of spam, mark read │      └── LLM backfill (optional)
     │                                    ▼                     ▼
     └──────────── engagement worker (opens, safe clicks)   round-up scheduler ──SMTP──▶ you
```

### Finding deals

Every email goes through a deterministic rules engine (`extract/HeuristicExtractor.kt`):

- **Codes**: "use code X", "code: X", "enter X at checkout", plus visually styled code boxes (dashed borders, letter-spacing, monospace). Common words, currencies and years are rejected, and mixed-case codes are normalised.
- **Offers**: percentage and money off, gift cards and store credit, free shipping, multi-buys, free gifts, and private, early-access or VIP sales. Each code is paired with the offer in its own line first, then the nearest one.
- **Expiry**: "ends Sunday", "valid until 5 Dec", "expires 12/31 at 11:59pm", "48 hours only", "today only", "this weekend"... Dates are interpreted in your time zone. Numeric dates are day-first unless your zone is in the US or Canada.
- **Exclusivity score (0–100)**: signals such as subscribers-only, email-exclusive, personal or single-use codes, welcome or birthday offers, VIP and early access push the score up. Public-sale signals ("no code needed", "sitewide", "in stores and online") push it down. A deal counts as exclusive at 40 or above, and the reasons are shown on hover.
- Transactional mail (orders, receipts, password resets) is ignored. Double opt-in confirmations are detected.

### Optional language model, with backfill

Under **Admin → Language model**, point Discounteer at any OpenAI-compatible endpoint: Ollama (`http://host.docker.internal:11434/v1`), LM Studio, llama.cpp server, vLLM or LocalAI. The model re-reads each email, judges whether each offer is really subscriber-only, and tidies titles and dates.

The model **doesn't need to be running all the time**. Every minute Discounteer checks whether the endpoint is reachable. When it is, it works through every email the model hasn't seen yet, newest first, within the backfill window (30 days by default). If the endpoint disappears mid-batch it stops without penalising any email. Safeguards:

- Codes the model returns must appear verbatim in the email; anything else is dropped as a hallucination.
- Links are offered to the model as numbered ids (`[L1]`) and mapped back, so it can never invent a URL.
- Deals you've already marked used or dismissed, or that went out in a round-up, are kept. Only untouched rules-based deals are replaced.

### Optional jev decision model

[jev](https://github.com/feder-cr/jev) is a small CPU-only model that answers yes/no questions about a text with a probability, in well under a second. Discounteer asks it two questions about each deal:

- **Is the offer subscriber-only?** The probability becomes the deal's exclusivity score, and the "exclusive" cut-off is configurable (50% by default).
- **Is it something the reader can actually redeem?** Doubtful offers lose confidence, so they drop out of round-ups.

All of an email's deals go in one request. jev checks new deals within ~30 seconds and backfills older ones whenever it's reachable. Deals the LLM rewrites are re-checked. Coupons show jev's verdict, e.g. "jev 93%".

**Easiest: run it from the compose file.** There's no official jev image, so `jev/Dockerfile` builds one from the upstream release (binary and model, checksum-verified; x86-64 only):

```bash
docker compose --profile jev up -d --build
```

Discounteer then finds it at `http://jev:8017`, which is pre-filled in Admin. To run jev as its own stack instead, see `jev/README.md`.

Or run the release binary yourself where Discounteer can reach it. It listens on `127.0.0.1:8017` by default, so start it with `./jev serve --host 0.0.0.0`. It needs about 1–1.4 GB of RAM of its own. Then enable it under **Admin → jev decision model**; the default URL `http://host.docker.internal:8017` works when jev runs on the Docker host (e.g. Unraid). Set `JEV_API_KEY` on jev and the same key in Admin if you want requests authenticated.

### OzBargain watches

Besides your own newsletters, Discounteer can watch [OzBargain](https://www.ozbargain.com.au)'s public deals feed. On the **OzBargain** page, each person creates **watches** that combine:

- **Products and keywords**: whole words or phrases in the title, description or tags (`4tb ssd`, `air fryer`).
- **Websites or stores**: a domain matches the deal's merchant link, including subdomains (`amazon.com.au`); anything else matches the store name after the "@" in the title (`JB Hi-Fi`).
- **OzBargain brands, products and tags**: as OzBargain classifies them (`Breville`, `Robotic Vacuum Cleaner`, `Gaming`).
- **Exclusions** and a **minimum net vote count**. Deals that gain votes later still match.

A deal must match every group you fill in, and any entry within a group. The live preview shows what a watch would have caught over the last two weeks. Matches show the price, store, votes and expiry, and appear in a separate section of the round-up (switchable on the Round-up page).

**Deals from the past.** The main feed only holds OzBargain's latest posts, so Discounteer looks back in two ways:

- **Find past deals**: for the brands, products and tags in a watch, Discounteer reads OzBargain's own feed for that page (the page URL + `/feed`), which reaches much further back. This runs automatically when you save a watch, or from **Find past deals** in the watch editor. It makes at most 12 requests, with a pause between each, and doesn't re-fetch a page within 6 hours. Keyword-only and store-only watches have no such feed, so they rely on ongoing collection.
- **Keep collecting** (Admin): fetches the main feed even when nobody has a watch, so later watches can match deals collected earlier.

Past (expired) deals count as matches but stay hidden unless you tick **Show past deals**, and they never go into round-ups. How long deals are kept is set in Admin (60 days by default, up to a year).

The feed is fetched once for the whole server, and only while someone has an active watch (or "keep collecting" is on). It runs every 10 minutes by default (adjustable under **Admin → OzBargain feed**), with an honest user agent and conditional requests. 

### Engagement

Senders prune or spam-filter addresses that never engage. For each marketing email from a sender with engagement switched on, Discounteer:

1. **Opens** it a few minutes to ~1.5 hours after arrival by loading its remote images (including tracking pixels), then marks it read in the mailbox. A backlog from first sync is spread over several hours.
2. **Clicks** one (sometimes two) content links in a configurable share of emails, preferring calls to action like "Shop now".
3. **Confirms** double opt-in subscriptions by clicking the confirm link.
4. **Rescues** wanted newsletters from the spam folder (detected via `\Junk` or common names), which teaches the provider they're wanted.

Safety rules:

- **Never clicked**: unsubscribe, opt-out, preference, profile, account, login, password, privacy/terms, "report spam" and "forward" links, any URL in the `List-Unsubscribe` header, social media and app-store links.
- **Redirects are followed one hop at a time**, and the click stops if any hop lands on an unsubscribe-style URL.
- **Private addresses are blocked**: Discounteer won't fetch private, loopback, link-local, CGNAT or ULA addresses, so a malicious email can't make the server poke your router or other containers. Set `ALLOW_PRIVATE_NETWORK_FETCH=true` only for testing.
- Engagement can be switched per sender (**Senders**), per user (**Settings**) or globally (`ENGAGEMENT_ENABLED=false`).

Viewing an email in the web UI does **not** load remote images unless you tick "Load remote images", so reading doesn't distort engagement.

### Round-ups

Each user picks a schedule under **Round-up**: every N hours, daily, weekly, monthly, or **custom**. Custom means any set of weekdays at one or more times, e.g. weekdays at 07:00 and 18:30. Times are in the user's own time zone (DST-safe). Each deal is sent once. Deals that will expire before the next round-up get a reminder section. You can limit the email to exclusive deals and set a minimum confidence, and there's a live preview and a "Send one now" button.

## Mobile app

Discounteer is an installable web app. On Android (Chrome), use **Install app** from Settings or the browser menu. On iPhone/iPad, open it in Safari, then **Share → Add to Home Screen**. It needs your HTTPS address (e.g. via Caddy).

- Opens full-screen with its own icon, with bottom tabs (Deals, Emails, Round-up, More) on phones.
- Home-screen shortcuts for exclusive deals, deals expiring soon, and the round-up.
- **Works offline**: a service worker caches the app and your latest deals and stats, so codes still show in a shop with no reception. Signing out clears the saved data on that device.
- Deals have a **Share** button that uses the phone's share sheet.

## Data protection

- **Email content is encrypted at rest.** HTML and text bodies, plus the List-Unsubscribe header (which carries personal tokens), are compressed and then sealed with AES-256-GCM in a single column. The key is derived from `APP_SECRET`, separately from the credentials key, and each row is bound to its owner, so ciphertext can't be swapped between users. Emails stored by older versions are encrypted automatically on the next start; the old plaintext is cleared and the table vacuumed.
- **Mailbox passwords, OAuth refresh/access tokens and API keys** are encrypted the same way (AES-256-GCM).
- **What stays readable in the database**: subjects, sender names and addresses, dates, and the extracted deals (titles, codes, descriptions), so search, sorting, filtering and round-ups work in SQL. To protect those too, put Postgres's data directory on an encrypted disk, e.g. an encrypted Unraid pool.
- **Keep `APP_SECRET` safe and stable.** Anyone with both the database and the secret can read the content; losing or changing the secret makes stored email bodies and saved passwords unreadable (deals and metadata are unaffected). Back it up alongside your database backups, but not in the same place.

## Configuration

| Variable | Default | |
|---|---|---|
| `APP_SECRET` | *(required)* | Encrypts email content, mailbox passwords, OAuth tokens and API keys (AES-256-GCM). Keep it stable and backed up. |
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/discounteer` | JDBC or `postgres://user:pass@host:port/db`. |
| `PUBLIC_URL` | `http://localhost:8080` | Used for links in round-up emails. |
| `COOKIE_SECURE` | `false` | Set `true` behind HTTPS. |
| `PUBLIC_URL` (HTTPS) | | Must be your HTTPS address for Google/Microsoft sign-in; the OAuth redirect URI is `<PUBLIC_URL>/api/oauth/<provider>/callback`. |
| `POLL_INTERVAL_SECONDS` | `300` | How often mailboxes are checked (minimum 30). |
| `ENGAGEMENT_ENABLED` | `true` | Global switch for opens, clicks and confirmations. |
| `ALLOW_PRIVATE_NETWORK_FETCH` | `false` | Allow engagement to fetch private IPs (testing only). |
| `DATABASE_POOL_SIZE` | `4` | JDBC connections. |
| `PORT`, `HOST` | `8080`, `0.0.0.0` | |

## Memory

Memory is kept low through the application and Postgres configuration, not container limits:

- **App**: one small JDBC pool (4 connections, tiny statement cache), at most four worker threads, mail processed one message at a time with size caps (8 MB messages, 1.5 MB HTML), and the UI served from a cached ~0.8 MB bundle. The native image uses the serial GC with a 96 MB heap ceiling. The JVM image uses SerialGC, `-Xmx96m`, C1 only and capped metaspace/code cache; measured at ~135 MB RSS with real traffic.
- **Postgres**: `shared_buffers=32MB`, `work_mem=2MB`, 20 connections, no parallel workers, JIT off, one autovacuum worker.
- **Storage**: email bodies older than each user's retention setting (90 days by default) are pruned; deals are kept.

## Development

```bash
# Backend (needs JDK 21 and a Postgres)
APP_SECRET=dev-secret-0123456789 DATABASE_URL=postgres://postgres:postgres@localhost:5432/discounteer ./gradlew run

# Frontend with hot reload, proxying /api to the backend on :8080
cd web && npm install && npm run dev
```

`./gradlew build` bundles `web/build` into the jar, so run `npm run build` in `web/` first.

### Tests

The suite uses **Kotest**, with GreenMail as an in-process IMAP/SMTP server and real PostgreSQL:

```bash
./gradlew test   # unit specs only
DISCOUNTEER_TEST_DATABASE_URL="jdbc:postgresql://localhost:5432/discounteer_test?user=postgres&password=postgres" ./gradlew test
```

The database specs (`@EnabledIf(DatabaseAvailable::class)`) wipe the `public` schema of that database, so point them at a throwaway one. They cover:

- IMAP sync, including incremental UIDs, rescuing mail from Junk and setting `\Seen` only after an open
- SMTP round-ups
- Engagement against a local HTTP server, including a redirect to an unsubscribe URL that must never be requested
- LLM backfill against a fake OpenAI-compatible server that is off, then on
- The full HTTP API through Ktor's test host

### Native image notes

`src/main/resources/META-INF/native-image/…` holds the reflection and resource configuration for Angus Mail (IMAP/SMTP providers and handlers), migrations and the bundled UI, and the GraalVM reachability-metadata repository covers pgjdbc and HikariCP. The app avoids reflection elsewhere: no ORM, kotlinx.serialization, and hand-written static serving and MIME parsing.

If a native build ever misbehaves at runtime, regenerate the metadata with the tracing agent while the test suite runs (`./gradlew -Pagent test`, then `./gradlew metadataCopy`), or use `DISCOUNTEER_TARGET=jvm`.

## Project layout

```
src/main/kotlin/com/discounteer/
  extract/   rules engine, expiry parser, link classifier, LLM client + parser
  mail/      IMAP connect/poll, MIME parsing, SMTP
  engage/    engagement planner, SSRF-safe fetcher, worker
  roundup/   schedule maths, email renderer
  service/   ingest, deal merge, LLM backfill, round-up sending, settings
  repo/ db/  JDBC repositories and migrations
  web/       Ktor routes, DTOs, SPA serving
web/         SvelteKit SPA (static adapter)
```
