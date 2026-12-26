# Guest mode: share link requests and suggestions in the app

Date: 2026-11-13. Status: approved by the owner.

## Why

The owner wants the share link usable in the Android app, not only in the browser. Nothing is wrong with the
web share page; this is about having the same thing in the app. Guests (people like Sam who get the owner's
share link) install the app themselves and use it to send print requests and suggestions.

## Goals

- A guest can, on native screens, do everything the share page (`/share/{token}`) lets them do:
  - sign in with an emailed code or SSO
  - ask the owner for access when not on the requester list, and see whether that is pending or declined
  - send a print request: an STL from the phone or a link, up to 4 in-stock colours, notes
  - see the filament and cost estimate for a picked STL before sending
  - see their own requests with status, colours, estimate and the owner's reply; delete one
  - send a suggestion, follow its conversation, answer, delete it
- The owner side of the app (pairing, printer, catalog, spools) keeps working as it does.

## Non-goals

- The owner's inbox (handling incoming print requests, suggestions, access requests) in the app. The API for
  it exists, but that is a separate piece of work.
- Push notifications. Guests get emails from the server, as today.
- Offline use or caching in guest mode.
- One phone being owner and guest at the same time.

## Anti-goals

- A guest token reaching anything of the owner: spools, catalog prices, other guests' requests, private notes,
  `read_at`, the owner's email. Guest data comes only from the new `/share/{token}/…` endpoints.
- Leaking the requester list: answers about the email code stay the same whether or not an email is allowed.
- Rules drifting between web and app: the API reuses the share page's actions and checks, it does not copy them.

## Constraints found in the web project

- The share page lives behind the **web** IP allow-list (`ALLOWED_IPS_WEB`); the API behind the **API** list.
  The guest API uses the web list, so guests reach it from the same networks as the share page.
- Guest identity is session-based today (`App\Support\PrintRequester` in the session). An app has no session,
  so the guest API needs its own token.
- The emailed code is only sent to emails the owner allows (on purpose: no probing, no mail flooding). So a
  person not on the list can only become "signed in" through SSO, and only then ask for access.
- Every guest action checks `allowsPrintRequestsFrom($email)` at the time of the action; removing someone from
  the list takes effect immediately. The guest API must keep that per request, not only at sign-in.
- `SubmitPrintRequest` holds the request rules (STL or link, at most `PrintRequest::MAX_COLORS` = 4 colours from
  `inStockFor($owner)`, notes ≤ 2000, STL ≤ `access.print_request_max_upload_mb`, default 50 MB).
- The STL estimate shown before upload runs in the browser (`resources/js/stl-estimate.js`, mirroring
  `StlMeasurement` and `FilamentEstimate`) with settings the page passes in.

## Approaches

1. **Share page in a Chrome Custom Tab.** No server work; looks like the website. Not chosen.
2. **Native screens + a guest API in the web project.** Most work, two projects, feels like one app. **Chosen**
   by the owner.
3. **Share page in a WebView.** SSO providers refuse embedded WebViews. Dropped.

## How it works in the app (decided)

- **Welcome screen** on first start with two ways in: "I have a share link" (guest) and "Connect to my own
  server" (owner, today's pairing).
- **Getting the link:** tap the share link (the app registers an intent filter for `https://<host>/share/<token>`
  so Android offers to open it in the app), scan its QR code, or paste it. The app takes the server address and
  the 40-character token from it.
- **One mode at a time:** a phone is an owner or a guest. Switching means signing out.
- **Guest mode** shows two tabs, **Requests** and **Suggestions**, plus a small settings screen with the link's
  owner, the signed-in email and "Sign out".
- **Online only:** guest screens load fresh each time; nothing is stored but the guest session.

## What the API is missing

Everything below is new, in the web project, under `/api/v1/share/{token}` (`{token}` is the share token,
`[A-Za-z0-9]{40}`). Same JSON error format as the rest of the API (401, 403 JSON, 404, 422 with `errors`, 429 with
`Retry-After`). A share token that does not exist, or a link that takes no requests (`takesPrintRequests()` is
false), answers 404 everywhere, as on the web.

### Guest tokens

- New: a guest token, issued after the email code (or SSO), tied to **the owner, the share token, and the
  verified email and name**. Not a `User`; for example a `ShareGuest` model (owner_id, email, name) using
  Sanctum's `HasApiTokens`, with one ability, `share:guest`.
- A guest token only works under `/share/{token}/…` for the share token it was issued for. If the owner stops
  sharing or makes a new link, the token stops working (401).
- Owner endpoints (`/me`, `/spools`, `/catalog`, `/print-requests`, …) reject guest tokens with 401. Today `/me`
  has no ability check, so this needs an explicit check on the tokenable type (or a separate guard).
- Every guest endpoint except the link info and the sign-in ones checks `allowsPrintRequestsFrom($email)` and
  answers 403 `{"message": "...", "access": "none" | "pending" | "declined"}` when not allowed.
- Lifetime: 1 year, like device tokens. Sign-out deletes it.
- Throttles: the existing `share`, `print-request`, `suggestion` and `print-request-code` limiters, keyed by the
  guest's email instead of the session's requester.

### Endpoints

| Method and path (after `/api/v1/share/{token}`) | Auth | What it does |
|---|---|---|
| `GET /` | none | Link info: `owner_name`, `limits` (`max_colors`, `max_upload_mb`, `notes_max`, `suggestion_max`, `access_message_max`, `code_length`, `code_minutes`), `estimate` settings (`fill_low`, `fill_high`, `density`, `material`, `spool_price`, `spool_grams`, `currency`), and `sso` (whether SSO sign-in is available). |
| `POST /email-code` | none | Body `name`, `email`. Same as the web: a code is mailed only if the email is allowed. Always answers 202 with `{"challenge": "<opaque id>", "expires_at": ...}`, so the list cannot be probed. The pending code lives server-side (cache) under the challenge instead of the session. |
| `POST /email-code/verify` | none | Body `challenge`, `code`, `device_name`. Same checks as the web (expiry, 5 attempts). On success 201 `{"token": "...", "guest": {"name", "email"}, "access": "allowed"}`. Wrong code 422 on `code`; expired or too many attempts 422 with a message to ask for a new one. |
| `GET /me` | guest | `{"name", "email", "access": "allowed" \| "pending" \| "declined" \| "none", "access_requested_at"}`. Works for guests not on the list (needed after SSO). |
| `DELETE /session` | guest | Signs out: deletes this guest token. 204. |
| `POST /access-request` | guest | Body `message` (optional, ≤ 500). Same as the web: one per email; asking again while pending or after a decline changes nothing. 201 with the `/me` body, or 200 when it already existed. 422 if already allowed. |
| `GET /colors` | guest, allowed | The owner's in-stock filaments to pick from: `id`, `article_name`, `article_number`, `material`, `color_hex`, and whatever else `swatchCss()` needs for multi-colour swatches. No prices, no stock counts. |
| `GET /print-requests` | guest, allowed | The guest's own requests on this link, newest first, at most 50 (as the web). Fields: `uuid`, `status`, `model_url`, `stl` (`name`, `size`, `dimensions`, `volume`; no download), `estimate` (as in the owner API), `colors`, `notes`, `reply`, `created_at`, `updated_at`. Never `private_note`, `read_at` or `requester_email`. |
| `POST /print-requests` | guest, allowed | `multipart/form-data`: `stl` (file) or `model_url`, `colors[]`, `notes`. Runs `SubmitPrintRequest` with the guest's name and email. 201 with the request as above. |
| `DELETE /print-requests/{uuid}` | guest, allowed | Only the guest's own; anything else 404. 204. |
| `GET /suggestions` | guest, allowed | The guest's own suggestions, latest activity first, at most 50, each with `messages` (`from_owner`, `body`, `created_at`). Fields: `uuid`, `status`, `body`, `messages`, `created_at`, `updated_at`. |
| `POST /suggestions` | guest, allowed | Body `body` (≤ 2000). Same as the web, including the owner's email. 201 with the suggestion. |
| `POST /suggestions/{uuid}/messages` | guest, allowed | Body `body`. The guest's answer, as `SuggestionController::answer`. 201 with the message. |
| `DELETE /suggestions/{uuid}` | guest, allowed | Only the guest's own. 204. |

### SSO for the app

| Step | What happens |
|---|---|
| App makes a random `code_verifier` (43–128 chars) and opens `GET /share/{token}/sign-in?app=1&code_challenge=<base64url(SHA-256(verifier)), no padding>` in a Custom Tab | Starts the existing SSO round trip and remembers that it was for the app, with the challenge. Without a valid challenge: redirect with `error=invalid_request`. |
| SSO callback | Instead of returning to the share page, redirects to `filamentspools://share-sign-in?code=<one-time code>` (or `?error=failed` / `no_verified_email`); the code works once, for 2 minutes. |
| `POST /api/v1/share/{token}/sso/exchange` | Body `code`, `code_verifier`, `device_name`. 201 with the same body as `/email-code/verify`, but `access` can be anything. A wrong verifier answers 422 and uses the code up. |

PKCE (S256) was added after the final review: without it, another app that registers `filamentspools://`
could catch the redirect and trade the code for the guest's token.

### Docs and tests

- The new endpoints go into `App\Support\ApiDocumentation` under a "Share link (guests)" tag, and the README.
- Feature tests per endpoint, including: a guest token cannot read owner endpoints; a token for one link
  does not work on another; removal from the list gives 403 at once; another guest's request or suggestion
  answers 404; the email-code answers look the same for allowed and not-allowed emails.

## Calls made in writing this up (check these)

- **Link opening is for one host.** An Android intent filter cannot match "any host's `/share/…`" without
  catching every web link, so the app registers the owner's host, set at build time (`SHARE_HOST` in
  `BuildConfig`, default `filament.gekophetweb.nl`). Links on other hosts still work by QR or paste.
- **Uploads get their own timeouts.** The app's API client times out reads after 20 s; sending a request with
  an STL (up to 50 MB) uses a client with a longer write/read timeout and shows upload progress.
- **Guest API uses the web IP allow-list**, not the API one, so it matches who can open the share page.
- **Public endpoints** (`GET /`, `/email-code`, `/email-code/verify`, `/sso/exchange`) are throttled per IP with the
  existing `share`, `print-request-code` and `login` limiters.

## Left to the builder

- Names of the model, table, guard and resources.
- Whether shared logic moves into actions (as was done for replies) or the API calls the existing ones.
- The app's screen layouts, following the existing Compose screens; the STL estimate as a Kotlin port of
  `stl-estimate.js`, using the settings from `GET /`.

## Decided by the owner

- **SSO in the app: yes.** Without it, someone who is not on the list cannot sign in from the app (the code only
  goes to allowed emails), so cannot ask for access there. Built as in "SSO for the app" above.
