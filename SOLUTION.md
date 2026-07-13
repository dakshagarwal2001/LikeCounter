# Solution Notes

## Assumptions

- PostgreSQL is the single source of truth; no external cache layer exists.
- `like_count` on `posts` is a denormalized counter kept in sync with `post_likes` rows. Reads return this column directly rather than computing `COUNT(*)` each time.
- Users and posts are pre-existing records. The service does not create them; foreign-key violations on unknown IDs surface naturally as 500s (acceptable per the stated scope).
- The test harness runs against a real database, not mocks.

## Changes

### `schema.sql` — add unique constraint

```sql
UNIQUE (post_id, user_id)
```

Added to `post_likes`. This is the single most important change: it makes the uniqueness invariant a database-enforced fact rather than an application-level hope. It also creates the index that `ON CONFLICT` relies on.

### `PostLikeService.java` — three fixes

**1. `likePost`: replace check-then-act with `INSERT … ON CONFLICT DO NOTHING`**

The original code does a `SELECT COUNT(*)` followed by a separate `INSERT`. Between those two statements, a concurrent request on another thread (or app server) can also see count=0, also insert, and both will increment `like_count` — producing duplicate rows and an inflated counter.

The fix collapses existence-check and insert into a single atomic statement:

```sql
INSERT INTO post_likes (post_id, user_id)
VALUES (:postId, :userId)
ON CONFLICT (post_id, user_id) DO NOTHING
```

`update()` returns the number of rows actually inserted (1 or 0). We increment `like_count` only when that value is 1. Because the conflict detection happens inside a single row-level lock acquisition, two concurrent inserts with the same key cannot both succeed.

**2. `unlikePost`: guard the decrement on rows actually deleted**

The original code decrements `like_count` unconditionally, even when no `post_likes` row existed (DELETE deleted 0 rows). This drives the counter negative.

The fix checks the DELETE row count:

```sql
UPDATE posts SET like_count = GREATEST(like_count - 1, 0) WHERE id = :postId
```

`GREATEST(…, 0)` is a defense-in-depth floor — the logic above it should already prevent the update from running when nothing was deleted, but the floor ensures the column can never go negative even under an unexpected code path.

**3. `@Transactional` on both mutating methods**

Each mutating method now has `@Transactional`. This ensures the `post_likes` write and the `posts.like_count` update are committed together or rolled back together. Without it, a crash between the two statements would leave the counter out of sync with the actual row count.

## Tests

The existing test suite covers all the key scenarios:

| Test | What it proves |
|---|---|
| `incrementsVisibleLikeCountWhenUserLikesPost` | Basic happy path |
| `doesNotIncrementTwiceForSequentialDuplicateLikes` | Idempotent sequential likes |
| `doesNotDecrementWhenUserHasNotLikedPost` | Unlike on un-liked post leaves count at 0 |
| `handlesConcurrentDuplicateLikesFromSameUser` | 20 concurrent likes → exactly 1 row, count = 1 |
| `handlesConcurrentUnlikesFromSameUser` | 20 concurrent unlikes after one like → 0 rows, count = 0 |

All five tests pass with the fixed implementation. The concurrent tests fail deterministically with the original code because the race window is wide enough for threads to interleave on every run.

## Exact vs Eventual Consistency

This implementation is **exactly consistent**: `like_count` always reflects the true number of distinct `post_likes` rows for a post, read-your-own-writes guarantees hold, and there is no lag.

That comes at a cost: every like/unlike acquires a row-level lock on the `posts` row while it updates `like_count`. Under low-to-moderate traffic this is fine. Under very high write concurrency (see below) the lock becomes a serialization bottleneck.

An eventual-consistency design would remove `like_count` from `posts` entirely, accept writes into an append-only events table (or a queue), and compute/cache the count asynchronously. The displayed number might lag by seconds, but write throughput scales horizontally. That tradeoff is worth making only when lock contention is actually measured to be the bottleneck.

## What Breaks for a Viral Post

When a post goes viral, thousands of concurrent requests hit `likePost` for the same `post_id`. Every one of them tries to update the same `posts` row to increment `like_count`. PostgreSQL serializes these updates because they all take a row-level lock on that one row. The result:

- **Throughput degrades sharply** — requests queue behind each other on the lock, turning what should be parallel work into serial work.
- **Latency spikes** — p99 latency grows proportionally to the depth of the queue.
- **Connection pool exhaustion** — threads holding locks block JDBC connections, which are finite. Once the pool is full, new requests are rejected.
- The `post_likes` insert (`ON CONFLICT DO NOTHING`) is fine because the unique index is a B-tree; concurrent inserts for *different* users do not conflict and proceed in parallel. The bottleneck is exclusively the `like_count` counter row.

## How to Scale Further

**Short term — batch / buffer the counter updates**

Instead of incrementing `like_count` on every request, accumulate increments in Redis (`INCR post:<id>:likes_delta`) and flush them to Postgres periodically (e.g., every second via a background job). Reads serve the Postgres value plus the in-memory delta. This converts N row-lock acquisitions per second into 1 bulk UPDATE per flush interval, reducing contention by orders of magnitude.

**Medium term — drop the denormalized counter, use a materialized view or scheduled rollup**

Keep `post_likes` as the source of truth and remove `like_count` from `posts`. A scheduled job (or Postgres materialized view refresh) computes counts and stores them in a `post_like_counts` read table. Reads are fast (single row lookup); writes are append-only (`INSERT … ON CONFLICT DO NOTHING` with no subsequent `UPDATE`). The displayed count is eventually consistent by the refresh interval.

**Long term — shard writes, serve reads from cache**

- Partition `post_likes` by `post_id` hash to distribute write load across shards.
- Front `GET /posts/:id` with a read-through cache (Redis, Memcached). TTL of a few seconds is imperceptible to users but cuts read load on Postgres by 99%+ for hot posts.
- For extreme virality, publish like events to a stream (Kafka) and let a consumer maintain counts in a purpose-built counter store (e.g., Redis sorted set or a CRDT-backed service) that is designed for high write fan-out.
