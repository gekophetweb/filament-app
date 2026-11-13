# Guest Share-Link API Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Give share-link guests their own API under `/api/v1/share/{token}` (sign-in by email code or SSO, access
requests, print requests, suggestions), so the Android app can offer the share page natively.

**Architecture:** A new `ShareGuest` model (owner + verified email + name) holds Sanctum tokens with the single
ability `share:guest`. Guest routes sit in their own group behind the **web** IP allow-list; middleware ties each
guest token to the share link it was issued for and checks the requester list on every call. All business rules
stay in the existing actions (`SubmitPrintRequest`, plus new actions extracted from the web share controllers), so
web and app cannot drift.

**Tech Stack:** Laravel (PHP 8.5), Sanctum, Socialite, Pest.

**Repository:** `F:\Personal Projects\AI\filament.gekophetweb.nl`. Work on a new branch `feat/guest-share-api` from
`develop`. Run tests with `php artisan test --filter=<name>`; the whole suite with `composer test`.
The plan lives in the app repository because the web project only takes docs on request.

**Spec:** `F:\Personal Projects\AI\filament app\docs\superpowers\specs\2026-11-13-guest-share-link-design.md`
(section "What the API is missing" is the contract).

## Global Constraints

- Before editing, read `.ai/rules/index.md` in the web project and every rule it maps to the paths you touch (CLAUDE.md).
- Follow sibling files: Pest feature tests in `tests/Feature/Api/`, resources in `app/Http/Resources/`, actions in `app/Actions/`.
- No new dependencies.
- Share token pattern: `[A-Za-z0-9]{40}`. Unknown token, or `takesPrintRequests()` false → 404 everywhere.
- Guest routes use `ip:web`, never `ip:api`.
- Guest tokens: ability `share:guest`, lifetime 1 year (`now()->addYear()`), only valid for the share token they were issued for.
- Guests never receive `private_note`, `read_at`, `requester_email` of others, prices per spool, stock counts or the owner's email.
- Emails are compared lower-cased (`Str::lower`), as everywhere in the share code.
- Limits from the existing code: `PrintRequest::MAX_COLORS` (4), notes ≤ 2000, `Suggestion::MAX_LENGTH` (2000),
  `AccessRequest::MAX_MESSAGE_LENGTH` (500), code length 6, code minutes 15, 5 attempts,
  `access.print_request_max_upload_mb` (50).
- SSO one-time exchange code: works once, for 2 minutes. App redirect: `filamentspools://share-sign-in?code=<code>`
  (scheme from new `config('access.app_scheme')`, default `filamentspools`).
- Error JSON as the rest of the API: 401, 403 JSON, 404, 422 with `errors`, 429 with `Retry-After`.

## Review Focus

- **A guest who already signed in on the web share page in Chrome** starts SSO from the app: the Custom Tab shares
  Chrome's cookies, so `PrintRequesterSignInController::redirect` short-circuits today. With `app=1` it must still
  end in the app with an exchange code. Test in Task 6.
- **The owner makes a new share link or stops sharing:** every guest token for the old link answers 401. Test in Task 2.
- **A guest token on owner endpoints**, `/me` above all (it has no ability check): 401. Test in Task 1.
- **Email letter case:** a guest who signed in as `Sam@Example.com` sees requests stored for `sam@example.com` and
  passes an allow-list entry `sam@example.com`. Test in Task 4.
- **A broken upload** (no STL and no link, a `.obj` file, too large): 422 JSON with field errors, no file left on
  disk. Test in Task 4.

---

### Task 1: Guest model, and owner endpoints refuse guest tokens

**Files:**
- Create: `database/migrations/2026_11_13_150000_create_share_guests_table.php`
- Create: `app/Models/ShareGuest.php`, `database/factories/ShareGuestFactory.php`
- Create: `app/Http/Middleware/EnsureOwnerToken.php`
- Modify: `bootstrap/app.php` (alias `owner`), `routes/api.php` (add `owner` to the authenticated owner group, after `auth:sanctum`)
- Modify: `app/Support/PrintRequester.php` (`current()` also recognises a `ShareGuest`)
- Test: `tests/Feature/Api/GuestApiTest.php` (new; later tasks add to it)

**Interfaces:**
- Produces: table `share_guests` (`id`, `user_id` FK cascade, `share_token_hash` string(64), `email`, `name`, timestamps; unique `user_id`+`email`+`share_token_hash`).
- Produces: `ShareGuest` (uses `HasApiTokens`, `HasFactory`), `owner(): BelongsTo<User>` on `user_id`,
  `static hashShareToken(string $token): string` (sha256), `static for(User $owner, string $email, string $name): self`
  (firstOrNew on owner + lower-cased email + current share token hash, updates the name, saves),
  `issueToken(string $deviceName): string` (plain text token, ability `share:guest`, expires in 1 year).
- Produces: `ShareGuestFactory` with `for(User)` support; default email lower-case, hash of the owner's share token.
- Produces: `PrintRequester::current()` returns `new self($guest->email, $guest->name)` when `Auth::user()` is a `ShareGuest`,
  so the `print-request` and `suggestion` limiters key by the guest's email.

- [ ] **Step 1: Write the failing tests**

```php
it('refuses guest tokens on every owner endpoint', function (string $method, string $url) {
    $owner = user(['share_token' => str_repeat('a', 40)]);
    Sanctum::actingAs(ShareGuest::factory()->for($owner, 'owner')->create(), ['share:guest']);

    $this->json($method, $url)->assertUnauthorized();
})->with([
    ['GET', '/api/v1/me'], ['GET', '/api/v1/spools'], ['GET', '/api/v1/catalog'],
    ['GET', '/api/v1/print-requests'], ['GET', '/api/v1/suggestions'], ['GET', '/api/v1/access-requests'],
]);

it('keeps owner tokens working', function () {
    Sanctum::actingAs(user(), ['spools:read']);
    $this->getJson('/api/v1/me')->assertOk();
});
```

- [ ] **Step 2: Run** `php artisan test --filter=GuestApiTest` → FAIL (class `ShareGuest` not found).
- [ ] **Step 3: Implement** the migration, model, factory, `EnsureOwnerToken::handle()` (401 JSON
  `{"message": "Unauthenticated."}` unless `$request->user() instanceof User`), the alias and the route change,
  and the `PrintRequester::current()` branch.
- [ ] **Step 4: Run** `php artisan test --filter=GuestApiTest` → PASS; then `composer test` → all PASS.
- [ ] **Step 5: Commit** `feat: add share guests and keep their tokens off owner endpoints`

---

### Task 2: Guest route group, link info, me, sign-out, access request

**Files:**
- Create: `routes/api-share.php` (required from `routes/api.php`, so the `api/v1` prefix applies)
- Create: `app/Http/Middleware/EnsureShareGuest.php`, `app/Http/Middleware/EnsureGuestAllowed.php`
- Create: `app/Support/GuestAccess.php`
- Create: `app/Actions/RequestAccess.php` (extracted from `App\Http\Controllers\AccessRequestController::store`)
- Create: `app/Http/Controllers/Api/Share/LinkController.php`, `.../Share/GuestController.php`
- Modify: `app/Http/Controllers/AccessRequestController.php` (uses `RequestAccess`), `bootstrap/app.php` (aliases `share-guest`, `guest-allowed`)
- Test: `tests/Feature/Api/GuestApiTest.php`

**Interfaces:**
- Consumes: `ShareGuest` from Task 1.
- Produces: route group prefix `share/{token}`, `where('token', '[A-Za-z0-9]{40}')`, middleware `ip:web`, `auth-failures`, `throttle-ip:api-ip`.
  Authenticated sub-group adds `auth:sanctum`, `abilities:share:guest`, `share-guest`. Allowed sub-group adds `guest-allowed`.
- Produces: `EnsureShareGuest` resolves the owner by share token (404 if missing or `! takesPrintRequests()`),
  401 unless the user is a `ShareGuest` with that `user_id` and `share_token_hash`; puts the owner on the request as
  attribute `shareOwner` (`$request->attributes->get('shareOwner')`).
- Produces: `GuestAccess::of(User $owner, string $email): array{access: 'allowed'|'pending'|'declined'|'none', access_requested_at: ?string}`.
  Rule as in `resources/views/share/requester-access.blade.php`: allowed if `allowsPrintRequestsFrom`; else pending if a
  pending access request exists; else declined if any other access request exists; else none.
- Produces: `EnsureGuestAllowed` → 403 `{"message": "<owner> does not take requests from <email>.", "access": ..., "access_requested_at": ...}` when not allowed.
- Produces: `RequestAccess::handle(User $owner, string $email, string $name, ?string $message): ?AccessRequest`
  (null when allowed already or one exists; else creates and notifies, as today).
- Produces routes: `GET /` (no auth, throttle `share`), `GET /me`, `DELETE /session`, `POST /access-request` (throttle `suggestion`).

- [ ] **Step 1: Write the failing tests**

```php
it('describes the link without signing in', function () {
    $owner = user(['name' => 'Jaap', 'share_token' => str_repeat('a', 40), 'print_requester_emails' => 'sam@example.com']);

    $this->getJson('/api/v1/share/'.str_repeat('a', 40))->assertOk()
        ->assertJsonPath('data.owner_name', 'Jaap')
        ->assertJsonPath('data.limits.max_colors', 4)
        ->assertJsonPath('data.estimate.spool_grams', 1000)
        ->assertJsonPath('data.estimate.currency', 'EUR')
        ->assertJsonMissingPath('data.owner_email');
    $this->getJson('/api/v1/share/'.str_repeat('b', 40))->assertNotFound();
});

it('stops a guest token when the owner makes a new link', function () { /* rotate share_token → GET /me 401 */ });
it('does not accept a guest token on another owner\'s link', function () { /* 401 */ });
it('reports access as allowed, pending, declined or none', function () { /* one case each via GET /me */ });
it('lets a guest who is not on the list ask for access once', function () { /* 201, then 200, owner notified once */ });
it('refuses an access request from a guest who is already allowed', function () { /* 422 */ });
it('answers 403 with the access state on allowed-only routes', function () { /* GET /colors as "none" guest → 403, access none */ });
it('signs out by deleting only this token', function () { /* DELETE /session 204, token gone, other token kept */ });
```

The link info fields are exactly those in the spec table row `GET /`; `sso` is `filled(config('services.sso.provider'))`.
Estimate settings come from `FilamentEstimate::FILL_LOW`, `FILL_HIGH`, `densityOf('PLA')`, `'PLA'`,
`config('access.print_request_spool_price')`, `FilamentEstimate::SPOOL_GRAMS`, currency `'EUR'`.

- [ ] **Step 2: Run** `php artisan test --filter=GuestApiTest` → the new tests FAIL (404 on the routes).
- [ ] **Step 3: Implement** the route file, middleware, `GuestAccess`, `RequestAccess` (and switch the web controller to it), and the two controllers.
- [ ] **Step 4: Run** `php artisan test --filter="GuestApiTest|AccessRequestTest"` → PASS.
- [ ] **Step 5: Commit** `feat: add the guest share API group with link info, access and sign-out`

---

### Task 3: Email code sign-in

**Files:**
- Create: `app/Support/RequesterCode.php` (code generation, hashing and the constants, moved from `PrintRequesterEmailCodeController`)
- Create: `app/Http/Controllers/Api/Share/EmailCodeController.php`
- Modify: `app/Http/Controllers/Auth/PrintRequesterEmailCodeController.php` (uses `RequesterCode`; keeps its constants as aliases so views keep working)
- Test: `tests/Feature/Api/GuestApiTest.php`

**Interfaces:**
- Consumes: `ShareGuest::for()`, `issueToken()` (Task 1); route group (Task 2).
- Produces: `RequesterCode::LENGTH = 6`, `MINUTES = 15`, `MAX_ATTEMPTS = 5`, `generate(): string`, `hash(string $code): string`.
- Produces routes: `POST /email-code` (throttle `print-request-code`) → 202 `{"challenge": "<40 random chars>", "expires_at": ISO8601}`;
  `POST /email-code/verify` (throttle `login`) → 201 `{"token", "guest": {"name", "email"}, "access": "allowed"}`.
  Pending codes live in the cache under `share-code:{challenge}` for 15 minutes, with the same fields the web keeps in the session.

- [ ] **Step 1: Write the failing tests**

```php
it('answers the same for allowed and unknown emails, and mails only allowed ones', function () {
    Notification::fake();
    // POST email-code for sam@example.com (allowed) and eve@example.com (not):
    // both 202 with a challenge and the same JSON keys; PrintRequesterCode sent only to sam.
});
it('issues a guest token for the right code', function () { /* capture code from the notification; verify → 201, token works on GET /me */ });
it('refuses a wrong code and stops after five attempts', function () { /* 422 on code ×5, then 422 with "expired" message even for the right code */ });
it('refuses an expired challenge', function () { /* travel 16 minutes → 422 */ });
it('never verifies a challenge for an email that is not allowed', function () { /* any code → 422 */ });
```

- [ ] **Step 2: Run** `php artisan test --filter=GuestApiTest` → new tests FAIL.
- [ ] **Step 3: Implement** `RequesterCode`, the API controller, and switch the web controller to `RequesterCode`.
- [ ] **Step 4: Run** `php artisan test --filter="GuestApiTest|PrintRequestTest"` → PASS.
- [ ] **Step 5: Commit** `feat: let guests sign in to the share API with an emailed code`

---

### Task 4: Colours and print requests

**Files:**
- Create: `app/Http/Controllers/Api/Share/PrintRequestController.php`
- Create: `app/Http/Resources/GuestPrintRequestResource.php`, `app/Http/Resources/GuestColorResource.php`
- Modify: `app/Http/Resources/PrintRequestResource.php` (extract the estimate block to `public static function estimateOf(PrintRequest $printRequest): ?array`, used by both resources)
- Test: `tests/Feature/Api/GuestApiTest.php`

**Interfaces:**
- Consumes: allowed sub-group and `shareOwner` attribute (Task 2); `SubmitPrintRequest::handle(User $owner, array $input, string $requesterEmail)`.
- Produces routes (allowed sub-group): `GET /colors` (throttle `share`), `GET /print-requests` (throttle `share`),
  `POST /print-requests` (throttle `print-request`, multipart), `DELETE /print-requests/{uuid}` (throttle `share`).
- Produces: `GuestColorResource` fields `id`, `article_name`, `article_number`, `material`, `color_hex`, `color_hex_2`.
- Produces: `GuestPrintRequestResource` fields exactly as the spec row `GET /print-requests`; `stl` without `download_url`.
- `POST` passes `$request->except('requester_contact', 'requester_name') + ['requester_name' => $guest->name]` to `SubmitPrintRequest`; answers 201.

- [ ] **Step 1: Write the failing tests**

```php
it('lists only in-stock colours, without prices or counts', function () { /* product with an active spool listed, one without not; no "price" keys */ });
it('sends a print request with an STL and colours', function () {
    Storage::fake('local'); Notification::fake();
    // POST multipart: stl = UploadedFile::fake()->createWithContent('cube.stl', <ascii cube>), colors[] = [$inStock->id], notes
    // → 201, data.stl.name 'cube.stl', data.colors.0.id, no data.private_note; owner notified; file on disk
});
it('refuses a request without an STL or link, a non-STL file, or a colour that is not in stock', function () {
    // three 422s with errors on stl / model_url / colors.0; Storage::disk('local')->allFiles() empty
});
it('shows a guest only their own requests, matching email case-insensitively', function () {
    // guest email Sam@Example.com, request stored for sam@example.com and one for eve → only Sam's; no private_note, read_at
});
it('deletes only the guest\'s own request', function () { /* own 204 and gone; someone else's 404 */ });
```

- [ ] **Step 2: Run** `php artisan test --filter=GuestApiTest` → new tests FAIL.
- [ ] **Step 3: Implement** the controller, the two resources, and the `estimateOf` extraction.
- [ ] **Step 4: Run** `php artisan test --filter="GuestApiTest|RequestsApiTest|PrintRequestTest"` → PASS.
- [ ] **Step 5: Commit** `feat: let guests send and manage print requests through the API`

---

### Task 5: Suggestions

**Files:**
- Create: `app/Actions/SubmitSuggestion.php`, `app/Actions/AnswerSuggestion.php` (extracted from `App\Http\Controllers\SuggestionController::store` and `::answer`, including the owner's notification)
- Create: `app/Http/Controllers/Api/Share/SuggestionController.php`, `app/Http/Resources/GuestSuggestionResource.php`
- Modify: `app/Http/Controllers/SuggestionController.php` (uses the two actions)
- Test: `tests/Feature/Api/GuestApiTest.php`

**Interfaces:**
- Produces: `SubmitSuggestion::handle(User $owner, string $email, string $name, string $body): Suggestion`;
  `AnswerSuggestion::handle(User $owner, Suggestion $suggestion, string $body): SuggestionMessage`.
- Produces routes (allowed sub-group): `GET /suggestions` (throttle `share`, own, latest `updated_at` first, max 50, with messages),
  `POST /suggestions` (throttle `suggestion`, body ≤ 2000, 201), `POST /suggestions/{uuid}/messages` (throttle `suggestion`, 201),
  `DELETE /suggestions/{uuid}` (throttle `share`, 204).
- Produces: `GuestSuggestionResource` fields `uuid`, `status`, `body`, `messages` (`SuggestionMessageResource`), `created_at`, `updated_at`.

- [ ] **Step 1: Write the failing tests**

```php
it('sends a suggestion and notifies the owner', function () { /* 201, SuggestionReceived to owner */ });
it('lists own suggestions with their conversation', function () { /* owner reply from_owner true, oldest first; others' hidden */ });
it('answers in the conversation of an own suggestion only', function () { /* 201 from_owner false; someone else's uuid 404 */ });
it('deletes an own suggestion', function () { /* 204, gone */ });
it('requires a body', function () { /* 422 errors.body */ });
```

- [ ] **Step 2: Run** `php artisan test --filter=GuestApiTest` → new tests FAIL.
- [ ] **Step 3: Implement** the actions (switch the web controller to them), the API controller and the resource.
- [ ] **Step 4: Run** `php artisan test --filter="GuestApiTest|SuggestionTest"` → PASS.
- [ ] **Step 5: Commit** `feat: let guests send and follow suggestions through the API`

---

### Task 6: SSO sign-in for the app

**Files:**
- Modify: `app/Support/PrintRequester.php` (new `APP_SESSION_KEY = 'print_requester_app'`)
- Modify: `app/Http/Controllers/Auth/PrintRequesterSignInController.php` (`redirect()` honours `app=1`; `complete()` ends in the app when the flag is set)
- Modify: `app/Http/Controllers/Auth/SsoController.php` (failed callback with the app flag redirects to the app with `error=failed`)
- Create: `app/Support/GuestExchangeCode.php`, `app/Http/Controllers/Api/Share/SsoExchangeController.php`
- Modify: `config/access.php` (`'app_scheme' => env('APP_SCHEME', 'filamentspools')`)
- Test: `tests/Feature/Api/GuestSsoTest.php`

**Interfaces:**
- Produces: `GuestExchangeCode::issue(User $owner, string $email, string $name): string` (40 random chars, cache key
  `share-sso:{sha256(code)}`, 2 minutes); `GuestExchangeCode::redeem(User $owner, string $code): ?array{email: string, name: string}` (`Cache::pull`; null when unknown, expired or for another owner).
- Produces: `PrintRequesterSignInController::appRedirect(string $query): RedirectResponse` → `redirect()->away("{scheme}://share-sign-in?{query}")`.
- Produces route: `POST /sso/exchange` (public, throttle `login`) body `code`, `device_name` → 201 `{"token", "guest": {"name", "email"}, "access": <GuestAccess>}`; unknown code 422 on `code`.
- With `app=1`: if `PrintRequester::current()` is already known, issue a code for it and redirect to the app at once;
  otherwise store `APP_SESSION_KEY` and start SSO. `complete()` with the flag: verified email → code → app redirect;
  no verified email → app redirect with `error=no_verified_email`. Pull the flag in every path so a later web sign-in is not affected.

- [ ] **Step 1: Write the failing tests**

```php
it('ends an app sign-in in the app with a code that exchanges for a guest token', function () {
    Socialite::fake('oidc', ssoIdentity('sub-1', 'Sam@Example.com'));
    // GET /share/{token}/sign-in?app=1 → redirect to provider; GET /auth/callback → Location starts with 'filamentspools://share-sign-in?code='
    // POST /api/v1/share/{token}/sso/exchange with that code → 201, guest.email 'sam@example.com', access as GuestAccess
});
it('sends an already signed-in browser straight back to the app', function () { /* session has PrintRequester; ?app=1 → app redirect, no provider redirect */ });
it('uses an exchange code only once and only for its own link', function () { /* second exchange 422; other owner's link 422 */ });
it('expires the exchange code after two minutes', function () { /* travel 3 minutes → 422 */ });
it('reports a sign-in without a verified email to the app', function () { /* Location ends with error=no_verified_email */ });
it('leaves web sign-ins on the share page as before', function () { /* no app flag → redirect to route share */ });
```

`ssoIdentity()` is defined in `tests/Feature/SsoTest.php`; move it to `tests/Pest.php` so both files use it.

- [ ] **Step 2: Run** `php artisan test --filter=GuestSsoTest` → FAIL.
- [ ] **Step 3: Implement** as in Interfaces.
- [ ] **Step 4: Run** `php artisan test --filter="GuestSsoTest|SsoTest|PrintRequestTest"` → PASS.
- [ ] **Step 5: Commit** `feat: let the app sign guests in with SSO`

---

### Task 7: API docs and README

**Files:**
- Modify: `app/Support/ApiDocumentation.php` (tag "Share link (guests)" with every endpoint from Tasks 2–6, a `guestToken` bearer scheme, examples in the style of `examplePrintRequest()`)
- Modify: `README.md` (one section: what guests can do from the app, that guest tokens only work on their link, `APP_SCHEME`)
- Test: `tests/Feature/ApiDocsTest.php`

- [ ] **Step 1: Write the failing test**

```php
it('documents every guest share endpoint', function () {
    $paths = array_keys(app(ApiDocumentation::class)->spec()['paths']);
    expect($paths)->toContain('/share/{token}', '/share/{token}/email-code', '/share/{token}/email-code/verify',
        '/share/{token}/me', '/share/{token}/session', '/share/{token}/access-request', '/share/{token}/colors',
        '/share/{token}/print-requests', '/share/{token}/print-requests/{uuid}', '/share/{token}/suggestions',
        '/share/{token}/suggestions/{uuid}', '/share/{token}/suggestions/{uuid}/messages', '/share/{token}/sso/exchange');
});
```

- [ ] **Step 2: Run** `php artisan test --filter=ApiDocsTest` → FAIL.
- [ ] **Step 3: Implement** the documentation and README section.
- [ ] **Step 4: Run** `composer test` → all PASS.
- [ ] **Step 5: Commit** `docs: describe the guest share API`
