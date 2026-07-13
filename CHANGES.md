# Change Explanation

---

## 1. `schema.sql` — Unique Constraint on `post_likes`

### What Was Already There

```sql
CREATE TABLE IF NOT EXISTS post_likes (
    id BIGSERIAL PRIMARY KEY,
    post_id TEXT NOT NULL REFERENCES posts(id),
    user_id TEXT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

No constraint prevented the same `(post_id, user_id)` pair from being inserted more than once. The only enforcement was in application code.

### The Problem

Without a uniqueness constraint at the database level, a user could end up with multiple like rows for the same post. This was purely a logical rule enforced by `if (existing > 0) return` in Java — which, as explained below, is not thread-safe. If that guard ever fails (race condition, retry, bug), the database would happily accept duplicate rows with no complaint.

### The Solution

Added a `UNIQUE` constraint on the `(post_id, user_id)` column pair:

```sql
CREATE TABLE IF NOT EXISTS post_likes (
    id BIGSERIAL PRIMARY KEY,
    post_id TEXT NOT NULL REFERENCES posts(id),
    user_id TEXT NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (post_id, user_id)
);
```

### How It Was Done

A single `UNIQUE (post_id, user_id)` clause was added inside the `CREATE TABLE` definition. PostgreSQL automatically creates a unique B-tree index to back this constraint, which also serves as the index that `ON CONFLICT` (explained next) uses to detect and handle collisions atomically.

---

## 2. `PostLikeService.java` — `likePost` Method

### What Was Already There

```java
public LikeResponse likePost(String postId, String userId) {
    Integer existing = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM post_likes
                    WHERE post_id = :postId AND user_id = :userId
                    """)
            .param("postId", postId)
            .param("userId", userId)
            .query(Integer.class)
            .single();

    if (existing > 0) {
        return new LikeResponse(postId, userId, false, false);
    }

    jdbcClient.sql("INSERT INTO post_likes (post_id, user_id) VALUES (:postId, :userId)")
            .param("postId", postId)
            .param("userId", userId)
            .update();

    jdbcClient.sql("UPDATE posts SET like_count = like_count + 1 WHERE id = :postId")
            .param("postId", postId)
            .update();

    return new LikeResponse(postId, userId, true, false);
}
```

The logic was: check if a like row exists, and if not, insert one and increment the counter.

### The Problem

This is a classic **check-then-act race condition**. The `SELECT COUNT` and the `INSERT` are two separate database round-trips with no lock held between them. When two requests from the same user arrive at the same time (or from two app servers), both can execute the `SELECT COUNT` before either has inserted anything. Both see `existing = 0`, both pass the `if` check, both insert a row, and both increment `like_count`. The result: two rows in `post_likes` for the same user and post, and `like_count` is 2 instead of 1.

This is not a theoretical edge case — under any real concurrent load, threads will interleave exactly this way.

### The Solution

Replace the two-step check-then-act with a single atomic SQL statement:

```java
@Transactional
public LikeResponse likePost(String postId, String userId) {
    int rowsInserted = jdbcClient.sql("""
                    INSERT INTO post_likes (post_id, user_id)
                    VALUES (:postId, :userId)
                    ON CONFLICT (post_id, user_id) DO NOTHING
                    """)
            .param("postId", postId)
            .param("userId", userId)
            .update();

    if (rowsInserted > 0) {
        jdbcClient.sql("UPDATE posts SET like_count = like_count + 1 WHERE id = :postId")
                .param("postId", postId)
                .update();
    }

    return new LikeResponse(postId, userId, rowsInserted > 0, false);
}
```

### How It Was Done

**`INSERT … ON CONFLICT (post_id, user_id) DO NOTHING`** collapses the existence check and the insert into a single database operation. PostgreSQL handles the conflict detection internally while holding a row-level lock on the unique index entry, so two concurrent inserts for the same `(post_id, user_id)` cannot both succeed — one wins, the other silently does nothing.

The `update()` call returns the number of rows actually inserted (1 or 0). `like_count` is only incremented when that value is 1, meaning a new like was genuinely created.

`@Transactional` was added so the insert into `post_likes` and the update to `like_count` happen inside a single database transaction. If anything fails between the two statements, both are rolled back together, keeping the tables in sync.

---

## 3. `PostLikeService.java` — `unlikePost` Method

### What Was Already There

```java
public LikeResponse unlikePost(String postId, String userId) {
    jdbcClient.sql("DELETE FROM post_likes WHERE post_id = :postId AND user_id = :userId")
            .param("postId", postId)
            .param("userId", userId)
            .update();

    jdbcClient.sql("UPDATE posts SET like_count = like_count - 1 WHERE id = :postId")
            .param("postId", postId)
            .update();

    return new LikeResponse(postId, userId, false, true);
}
```

The logic was: delete the like row, then decrement the counter. No checks.

### The Problems

**Problem 1 — Unconditional decrement.** The `UPDATE posts SET like_count = like_count - 1` runs regardless of whether the `DELETE` actually removed a row. If the user never liked the post (or already unliked it), the `DELETE` removes 0 rows but the counter still decrements. Repeated calls drive `like_count` arbitrarily negative.

**Problem 2 — No transaction.** The `DELETE` and `UPDATE` are separate statements with no wrapping transaction. A crash or error between them leaves the tables inconsistent: the like row is gone but the counter has not moved, or vice versa.

**Problem 3 — Concurrent unlikes.** Twenty threads all calling `unlikePost` for the same user and post: one `DELETE` removes the row, the other nineteen delete 0 rows. But all twenty then run the `UPDATE` and decrement by 20, leaving `like_count` at -19.

### The Solution

```java
@Transactional
public LikeResponse unlikePost(String postId, String userId) {
    int rowsDeleted = jdbcClient.sql("""
                    DELETE FROM post_likes
                    WHERE post_id = :postId AND user_id = :userId
                    """)
            .param("postId", postId)
            .param("userId", userId)
            .update();

    if (rowsDeleted > 0) {
        jdbcClient.sql("UPDATE posts SET like_count = GREATEST(like_count - 1, 0) WHERE id = :postId")
                .param("postId", postId)
                .update();
    }

    return new LikeResponse(postId, userId, false, rowsDeleted > 0);
}
```

### How It Was Done

The return value of `update()` — the number of rows deleted — is now captured. The `like_count` decrement only runs when `rowsDeleted > 0`, meaning a like row was actually removed.

`GREATEST(like_count - 1, 0)` is an additional safety floor in the SQL itself. Even if a bug or an unexpected code path bypasses the `if` guard, the database will not let the counter go below zero.

`@Transactional` ensures the `DELETE` and the conditional `UPDATE` are atomic — either both commit or both roll back.

---

## Summary of All Changes

| File | What Changed | Why |
|---|---|---|
| `schema.sql` | Added `UNIQUE (post_id, user_id)` to `post_likes` | Enforces the one-like-per-user rule at the DB level; backs `ON CONFLICT` |
| `PostLikeService.java` | Replaced `SELECT COUNT` + `INSERT` with `INSERT … ON CONFLICT DO NOTHING` | Eliminates the check-then-act race condition in `likePost` |
| `PostLikeService.java` | Guard `like_count` decrement on `rowsDeleted > 0` + `GREATEST(…, 0)` floor | Prevents counter going negative on duplicate or no-op unlikes |
| `PostLikeService.java` | Added `@Transactional` to `likePost` and `unlikePost` | Ensures `post_likes` and `like_count` always commit or roll back together |
