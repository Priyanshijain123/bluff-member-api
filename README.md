# Bluff member API

Java 21 REST API built with Spring Boot, Spring MVC and SQLite JDBC. Use synthetic exports only. See [scaling to five million records per tenant](ARCHITECTURE.md).

## Run

Use JDK 21 and Maven 3.9. In IntelliJ, open pom.xml as a Maven project, set the project SDK to 21 and run org.bluff.Application with TENANT_KEYS configured. Alternatively use a POSIX shell.

```sh
mvn clean verify
export API_KEY="$(openssl rand -hex 32)"
export TENANT_KEYS="{\"demo\":\"$API_KEY\"}"
java -jar target/member-api-1.0.0.jar &
export API_URL=http://127.0.0.1:8080
until curl -fsS "$API_URL/ready"; do sleep 1; done
java Load.java /path/to/exports
curl "$API_URL/status" -H "Authorization: Bearer $API_KEY"
curl "$API_URL/v1/search" -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' -d '{"limit":1}'
```

The loader posts members_page_N.json files and recent_claims.json if present. A single export file is also accepted. Use only a trusted API_URL. Metadata is a dictionary. Files stay outside source control. Add --replay to repeat in reverse order.

Alternatively, after setting TENANT_KEYS above, replace the server command with:

```sh
docker build -t bluff-api .
docker run -d --name bluff -p 127.0.0.1:8080:8080 -e TENANT_KEYS -v bluff-data:/data bluff-api
```

Run one replica with a persistent writable volume at /data. Configure PORT, HOST, DB_PATH and AS_OF as needed. Set TENANT_KEYS through a secret manager to a JSON map of tenant names to unique random keys of at least 32 characters. Restart to rotate. Terminate HTTPS at a trusted gateway, rate-limit requests and disable capture of URLs, bodies and headers. Back up SQLite using an online backup with tested recovery. Never commit keys, exports or database files.

## Today's 20

Send an authenticated `POST /v1/today-20` with just the care manager in the JSON body.

```sh
curl -fsS "$API_URL/v1/today-20" -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' -d '{"care_manager":"Example A"}'
```

The response includes `as_of`, `year_end_boost`, `total` (returned count) and up to 20 rows in `data`. Eligibility, manager matching and the 14-day appointment rule follow priority. Booked members come last. Within each group sort by descending `today_score`, then golden ID. Each row retains its original `score`.

Assume a calendar measure year. With 0–29 days remaining until December 31, multiply every eligible base score by 1.5 without rounding. This changes score magnitude and preserves ordering. Set `TODAY20_YEAR_END_BOOST=false` and restart to restore base scores. The original priority endpoint ignores both settings.

Today's 20 uses the Virginia calendar (America/New_York) at request time. It recomputes the panel on the first request each day and after member changes. This updates appointment windows, staleness and coverage without changing the AS_OF used by priority or ingestion. Keep AS_OF and imports current. A new calendar day cannot supply missing claims or contact updates.

Base score = risk tier × number of open gaps × days since last contact. Low, Moderate, High and Very High map to 1, 2, 3 and 4. Missing contact history uses 365 days. Within the same appointment group, a High member with one gap and 11 days scores 33, ahead of a High member with two gaps and five days scoring 30. The year-end scores are 49.5 and 45 respectively.

Optional tenant-specific leave coverage uses `TODAY20_COVERAGE` JSON. Example for a single synthetic tenant:

```json
{"demo":{"away":"Example A","first":"Example B","second":"Example C","start":"2026-12-07","end":"2026-12-13","first_percent":50}}
```

Start and end are inclusive. Configure roles using values from the feed. The current golden care_manager determines ownership on each request. The absent manager gets zero calls. Take the first eight hex digits of the golden ID digest modulo 100. Buckets below first_percent (1–99, default 50) belong to the first colleague and all others to the second. This guarantees one assignment per covered ID, independent of other members, but panel sizes can vary. Combine each share with the caller's own panel before ranking and capping at 20. Overflow stays assigned outside today's shortlist. Update configuration and restart when leave roles change. Changes to identity or ownership can change routing.

The synthetic demo uses the service snapshot AS_OF (2026-12-11). Advance it with the daily refresh and restart. A stale snapshot can misstate urgency. No call reservations or automatic scheduling are included.

## Ingestion safeguards

Duplicate JSON properties and trailing documents return 422 before any write. Incompatible identities sharing one source key are split into distinct review records. Both key lookups return 409 until resolved. Review IDs now include the demographic block and identity. Use golden IDs for review.

Rejected safety signals also hold exact demographic candidates across the tenant, without attaching rejected clinical data. Earlier quarantines lack candidate fingerprints and need source replay to add them. A valid replacement key for the same matched person within a source confirms roster membership. Every complete roster at the latest cutoff must agree, unless a later incremental event confirms membership. Conflicts return 207. All clean completed snapshots supply historical events, even when superseded. Only the newest cutoff controls membership.

## Contract

GET /health and GET /ready are public. All other calls require Authorization: Bearer <key>. Each key selects one tenant and grants read and ingest permissions. Request fields cannot select a tenant. POST JSON only, no query strings. Keep identifiers in request bodies. The access filter logs time, event and HTTP status only. Framework logging is disabled.

| Route | Input and result |
|---|---|
| GET /status | Tenant counts, snapshot and last successful ingestion time, including replay |
| POST /v1/imports | Authenticated execution history, newest first. Send {} or use limit (1–100) and offset |
| GET /metrics | Tenant counts in Prometheus text format |
| POST /v1/ingest/members | Original page with snapshot_date and data array of full member rows. Returns inserted and duplicates |
| POST /v1/ingest/claims | Original data array with member_key, code, service_date, received_date |
| POST /v1/lookup | {"id":"SYN-M-001","source_id":"ehr"} or {"id":"<golden ID>"} |
| POST /v1/search | {"q":"Example","care_manager":"Example A"} optional substring on winning name, phone digits or alias and optional exact manager |
| POST /v1/priority | {"care_manager":"Example A"} required, case insensitive. Only callable members with open gaps |

Search and priority accept limit (1–100, default 50) and offset (default 0), returning total and data. Lookup and search expose can_contact and reasons. Use priority for phone outreach.

### Assignment review and merge history

At the latest valid event time, distinct manager names after trimming and case normalisation result in a null care_manager, care_manager_candidates, and a care_manager_conflict hold. Neither manager receives the member in priority results. POST /v1/search with `{"care_manager_conflict":true}` to review. Resolve by ingesting a newer verified assignment. Existing consent restrictions remain effective. Status and metrics count care_manager_conflicts.

POST /v1/audit with a golden ID in the JSON body, for example `{"id":"<golden ID>","limit":20,"offset":0}`. The authenticated tenant receives decision revisions newest first with has_more. The limit is 1–100. Each revision records the selected source and fingerprint, matching rule, latest manager evidence, aliases, safety evidence, holds and appointment prioritisation. Automatic decisions are written in the ingestion transaction. Unchanged replay creates no revisions. Retired IDs retain history. Existing records start with a baseline on upgrade, without inventing prior decisions. This is a tenant-level merge history. It does not identify individual operators or provide tamper-proof storage. Protect audit responses and the database as member data.

Event and contact comparisons use UTC instants through nanosecond precision. Millisecond-aligned timestamps retain legacy fingerprints. For older databases with truncated sub-millisecond inputs, rebuild from original labelled exports to recover precision. The stored values cannot recover lost digits.

### Source identity and migration

Send a distinct, stable `source_id` per key namespace on the page or each row of both member and claim feeds. For example, use `veridian` and `practice-17-ehr`. The alias `source` is accepted. Values are trimmed, lowercased and checked against `[a-z0-9][a-z0-9_.-]{0,63}`. Conflicting row and page labels quarantine that row. An invalid page label rejects the request. Unlabelled input defaults to Veridian for compatibility. Label all other feeds before loading them.

Identity uses tenant, source and member key. Reusing a key in another feed does not link people by itself. Compatible demographics can still link them. Event deduplication, claims and rejected safety holds also respect source. A hold follows verified matching aliases on the same golden record.

Use the returned `id` (SYN-G- prefix) alone for golden lookup. It is derived from the tenant and normalised matching fields, or the qualified key and demographics for identities under review. Adding compatible aliases preserves the ID. A change in identity grouping or review status can change it. The winning row supplies `source_id` and `member_key`. Use `source_aliases` for all qualified keys. The legacy `aliases` array lists distinct raw keys. Bare member keys still work when they resolve to one person. Multiple people return HTTP 409 with `source_id_required`. Retry with the correct source or golden ID.

Back up SQLite before upgrading. Startup migrates old events and quarantine entries together under `veridian`, retaining their fingerprints. If a legacy database mixed sources, rebuild from labelled originals because the old schema did not retain their origin.

### Incremental updates, retries and full refreshes

The default is incremental. Each row is a complete version. Omissions have no effect. Use full mode only for an authoritative, complete roster within one source. A filtered worklist is not a full roster.

```sh
java Load.java /path/to/exports --replay
java Load.java /path/to/full-roster --full roster-20261211
curl "$API_URL/v1/imports" -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' -d '{"limit":20}'
```

The full loader adds X-Refresh-Id to member pages. Claims remain incremental. Alternatively send mode=full and import_id in each member page body without the header. Use a non-sensitive batch identifier of 1–80 letters, digits, underscores or hyphens, source_id (defaults to veridian), snapshot_date, page and total_pages (one-based). Use snapshot_at with offset for a more precise cutoff on the same UTC day. The default cutoff is midnight UTC. Empty full pages and snapshots beyond AS_OF are rejected.

* Reuse the same ID and unchanged files after interruption. Changing contents, cutoff or page count under that ID returns 409. Ordinary changes are refused. Safety signals are committed separately from the refused changes as quarantine holds on identifiable source keys, including linked aliases. Never ignore a conflict.
* Full pages stage ordinary events until every page is clean. Only then are the roster and golden updates published together. Counts of stored events include staged versions. Pending means pages are missing. Blocked means invalid or future events, an unusable phone or repeated keys within a page. Repeated content or overlapping member keys across page numbers return duplicate_page (207). Replaying the same page number in a different row order is safe. Correct and resubmit under a new batch ID. Older snapshots cannot replace a later roster. Competing rosters require agreement. Use a later verified cutoff to supersede it. Explicit snapshot_at also supplies the event time when event_at is missing.
* Safety restrictions can take effect while a batch is pending or blocked. Review pending_safety before outreach. A person missing from a source stays on hold until confirmed in a later complete roster or an independent incremental event strictly after the cutoff confirms it. A staged digest resubmitted as incremental counts as a duplicate event but registers independent evidence. Other safety holds remain. Status and metrics count missing_from_refresh.
* Upgrade note: prior versions did not store import mode per event. Existing records stay visible but cannot independently override a missing-roster hold. Replay original, labelled incremental exports to restore that evidence. Rebuild from original inputs if old data contains incomplete batches or replay original rows to recover discarded wrong-number reports. Undated wrong-number warnings are stored separately to preserve legacy event fingerprints.
* Each page attempt reaching the store has a separate receipt. History records times, source (null for incremental pages without a page label), kind, mode, batch, page progress, state and counts. Committed receipts share the transaction with events, quarantine and audit. Failed attempts are recorded after rollback if SQLite is writable. Pre-validation HTTP errors and transport failures that never reach the store have no receipt. History starts at upgrade. Use the original export and the response indexes to correct rows.
* Load.java retries transport failures and HTTP 408, 425, 429, 500, 502, 503 and 504 with exponential backoff and jitter, up to five attempts. It honours Retry-After seconds or HTTP dates up to 120 seconds. Longer waits, TLS handshake failures and exhausted retries stop the run. Resume with the same inputs. The loader writes structured retry and retry_exhausted events with a reason code and attempt count, without payloads or tokens. Direct HTTP clients must implement their own retries. Never put identifiers or credentials into import IDs or filenames.

### Partial ingestion and consent

Pages are limited to 1,000 rows and 2 MiB. A malformed envelope or unreadable JSON cannot be processed. Within a valid page, the service validates each row independently. It commits valid events and rejection records in one transaction. A storage failure rolls back both. Retry 503 with backoff.

| HTTP | Meaning |
|---|---|
| 200 | No rejected rows |
| 207 | Partial acceptance, blocked refresh or competing cutoff. Inspect state and rejection indexes |
| 422 | No valid rows or invalid request. Rejected rows can still create safety holds |

For a processed page, inserted + duplicates + rejected equals the input size. The indexes, safety_review and unlinked_safety arrays contain zero-based positions in the original page. Correct rejected rows and resubmit. Load.java continues through later pages on 207 and 422, then exits unsuccessfully to signal review.

Quarantine stores a tenant-scoped fingerprint, feed kind, first-seen time, safety indicator and, for a safety hold, the source key. Keep the original export for correction. Replaying the same rejected row does not increase quarantine counts. Status and metrics report cumulative distinct quarantined rows, safety_review and unlinked_safety. Rejection log entries contain aggregate counts only.

If a rejected member row signals an opt-out, disabled phone, malformed explicit phone/opt-out flag or non-null death date, the exact source key and its linked aliases are withheld from priority results. The hold survives restarts and corrected replays. Clearing a hold requires manual review and an authorised database correction. There is no release endpoint. A missing or invalid key requires manual investigation even if a demographic candidate is held. Investigate unlinked_safety immediately before outreach.

Full and incremental pages append complete versions. Missing rows never imply deletion. Uniqueness uses tenant, source, kind and a normalised-content digest. Pages with at least one valid row update last_ingest even on replay. The tenant cache updates after commit.

### Phone safety

Only formatted North American numbers with ten digits after removing an optional country code 1, valid area and exchange prefixes, and no repeated-digit or sequence placeholders can participate in matching. Formatting permits spaces, parentheses, periods and hyphens. This checks syntax, not ownership. Unusable numbers are withheld from outreach and cannot link different source keys.

A wrong-number report takes precedence over another outcome at the same instant. Later voicemail, no answer or reached outcomes cannot clear it. A trusted source may supply phone_verified_at for the same number, strictly after the report and no later than the version timestamp and snapshot day. A source must verify ownership before supplying this timestamp. It cannot clear opt-outs, deaths or other holds. Undated, invalid-time and future wrong-number reports require manual review and never contribute to staleness.

### Future events and appointments

The cutoff is the end of AS_OF in UTC. Later member events remain in the event history for review and replay. They cannot establish aliases, change the winning record or update appointments. A future-only identity is absent from lookup (404), search, priority and golden counts. Status and metrics report future_events (distinct later member events) and future_only_keys (source keys with no valid-time version). The latter are excluded from source_keys. These counters are separate from invalid-row quarantine.

For a matching valid record, a future event still blocks outreach with reason future_event. Opt-outs and reported deaths carry through as safety restrictions. A future last_contact_at alone follows the separate contact warning rule below.

Each feed reports one next appointment per matched person. A missing or null next_appointment_date leaves the prior booking intact. A new date replaces the prior date from that feed. To cancel, send `"appointment_status":"cancelled"` (or `"canceled"`) in a newer member event. Optional statuses scheduled, booked and rescheduled require a date. Supply event_at for changes within a day. At identical event times the earliest upcoming booking wins over cancellation. The service chooses the earliest upcoming date across feeds, so one feed cannot cancel another feed's appointment. Dates from AS_OF through AS_OF + 14 days inclusive move eligible members down the list without removing them.

## Observed data and decisions

* 115 distinct keys, three nickname pairs and four informational claims. Replay inserted zero. At 2026-12-11 there are 112 golden records, 33 outreach holds and 79 actionable members. Two manager conflicts include one member already held for another reason.
* Assume compatible practice schemas and unique keys within a single source and tenant. Compare normalised last name, birth year and US phone with compatible sex and first name. Explicit aliases are Stan/Stanley, Walt/Walter and Pat/Patricia. Conflicting identities stay separate on hold. Changed identity blocks for a reused key within one source require review.
* No update timestamp in these pages. Use optional row event_at with timezone, else snapshot_date at midnight UTC. Never use arrival time or last_contact_at for record precedence. Latest complete open_gaps wins across COL-E, EED and BCS-E, including reopenings. Claims and reversals have no effect on gaps. Equal instants use ascending digest for ordinary fields. Conflicting managers require review. Hold tied gap conflicts and future events.
* Twenty-four missing contacts and two future contacts. Normalise offsets to UTC and retain latest valid contact across linked versions. Flag suspect timestamps. Without valid history assign 365 days. Any opt-out or death holds forever. A disabled phone at winning time or an unresolved wrong-number report also holds. No automatic override.
* Low, Moderate, High and Very High weigh 1–4. Multiply by open gap count and elapsed UTC calendar days. Sort descending within appointment bands, then ID. Optional next_appointment_date from day 0 through 14 inclusive moves to the second band. No appointments supplied.
* AS_OF defaults to 2026-12-11. Treat this as a fixed snapshot. Reimport originals into a fresh database to change it because suspect contacts are discarded during normalisation.

## Cut list

No live vendor polling, inferred claim closures, manual review console, personal email exports, automated deletions or multi-writer deployment. Before real data, add scoped user identity and access auditing, encrypted managed storage, approved retention, reviewed matching rules, stable master IDs, consent correction workflow, queue/DLQ and operational recovery exercises. Use synthetic data only.
