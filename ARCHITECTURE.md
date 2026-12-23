# Five million records per tenant

SQLite WAL gives a single node transactions and durable replay with little administration. It serialises writers, lacks native row-level tenant policies and has no managed failover. Today's cached projection rebuild scans tenant history and blocks other store calls. It should be replaced before this scale.

Store encrypted files in object storage. Validate manifests, then enqueue bounded pages containing tenant, object reference and checksum. Use an outbox to avoid losing work between database commit and queue publication. Acknowledge messages only after committing event IDs, alias changes and projections together.

Partition PostgreSQL by tenant and hash bucket, with row-level security and tenant-prefixed unique keys. Route work by identity block, lock affected old and new blocks in stable order, and re-evaluate only changed identities. Keep safety holds synchronous with writes. Index aliases and manager worklists by tenant, eligibility, appointment band, descending score and ID. Use keyset pagination. Recompute staleness daily and recheck consent on the primary before outreach.

Apply per-tenant concurrency limits and weighted fair scheduling. Scale workers on oldest message age within database connection limits. Pause pulls and return 429 with Retry-After when queue depth or database latency crosses a tested threshold. Retry transient errors with capped exponential backoff and jitter. Route invalid or exhausted messages to an access-controlled dead-letter queue (DLQ) containing opaque references and reason codes. Alert on lag and DLQ growth. Track reconciliation counts, test restores and replay corrected pages through the same idempotent path.

PostgreSQL adds operational cost, index maintenance and partition management. Load-test hot tenants, crash recovery and out-of-order replay before cutover.

