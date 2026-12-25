# Marking a Hermes session for Hermes Voice (`created_source`)

This guide is for the person who administers the Hermes install. It shows how to make a session that was started somewhere else, such as in the terminal, Desktop or Discord, available in Hermes Voice. The app has no import or picker for existing sessions, and it never changes `created_source` on the server. Nothing here is run by the app, and the commands below name placeholders, not a real session.

## What you are changing

| Column | Meaning | Who changes it |
| --- | --- | --- |
| `sessions.source` | where the session is routed now (`discord`, `tui`, `gui`, ...) | Hermes and its clients, any time |
| `sessions.created_source` | where the session began; written once at insert and kept | nobody, normally |

Hermes Voice lists and uses a session in two cases:

- **`created_source` is `recorder-phone` (the marker).** This is what you set here. The app adds a marked session by itself on the next refresh or launch.
- **The app made the conversation itself.** It creates conversations with `source=gui`, which the server stores as `created_source=desktop`. Other clients share that value, so `desktop` counts only for a conversation this install created and still has in its local registry.

`source` is neither a permission nor a veto. An empty `created_source` is never accepted.

Setting the column by hand **overrides the record of where the session began**. Keep the old value so you can put it back. Leave `source`, `session_key`, the Discord peer or mapping and all message rows alone.

## Do not mark these

- Scheduled-job (`cron`), Kanban (`kanban`), sub-agent or other internal sessions.
- The app's own routing session. Its title is `Hermes Voice interactive router`, or the same with a number such as `Hermes Voice interactive router #2`; the older kind is titled `Hermes Voice router`. The app creates it hidden, with no tools (`toolsets=[]`), as `source=gui` and `created_source=desktop`. If the server refuses that on first use, the app falls back to a hidden `tool` session. Builds before that used `recorder-phone-router`. The app recognizes its routing session by its registered ID together with this value, so marking it makes the app reject it and stops voice routing.

## Conversations that need marking again

A conversation made by this app has to be marked by hand when the app can no longer tell that it is its own:

- the app's local registry is gone, for example after its data was cleared or it was reinstalled without a restored backup. The old value is then usually `desktop`;
- an earlier build made it and its `created_source` is empty (NULL) or different.

The steps below apply unchanged.

## Compression: mark the root

When Hermes compresses a conversation, the dashboard list shows it under the ID of its newest part. The app reads the marker from the root of the compression chain, so mark the root, not a later part. The query in step 2 finds it.

## Steps

You need the `sqlite3` command-line tool. Set the placeholders for your install (the state database lives in the Hermes home of the profile the dashboard serves):

```bash
DB="$HERMES_HOME/state.db"          # the profile's state database
ID='SESSION_ID_FROM_THE_DASHBOARD'  # exact ID; letters, digits, . _ : -
MARKER='recorder-phone'
[[ "$ID" =~ ^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$ ]] || echo "bad ID: stop here"
```

In the commands below, keep the double quotes around each quoted value (`"'$ID'"`). Without them, `sqlite3` evaluates the value as an expression, and an ID such as `20250101_120000_123456` turns into a number that matches nothing.

1. **Back up first** (safe while Hermes runs). This also keeps the original value of the row:

   ```bash
   BACKUP="$DB.before-marker-$(date +%Y%m%d%H%M%S)"
   sqlite3 "$DB" ".backup '$BACKUP'" && sqlite3 "$BACKUP" 'PRAGMA integrity_check;'
   ```

2. **Look at the row and find the compression root** (read only):

   ```bash
   sqlite3 -header -column "$DB" <<SQL
   .parameter init
   .parameter set :id "'$ID'"
   WITH RECURSIVE up(id, depth) AS (
     SELECT id, 0 FROM sessions WHERE id = :id
     UNION ALL
     SELECT p.id, up.depth + 1
     FROM up JOIN sessions c ON c.id = up.id JOIN sessions p ON p.id = c.parent_session_id
     WHERE p.end_reason = 'compression' AND p.ended_at IS NOT NULL AND c.started_at >= p.ended_at AND up.depth < 64)
   SELECT s.id, s.source, s.created_source, s.end_reason, s.parent_session_id, s.title, up.depth AS steps_from_given_id
   FROM up JOIN sessions s ON s.id = up.id ORDER BY up.depth;
   SQL
   ```

   The last row (largest `steps_from_given_id`) is the root. Use its ID as `ROOT` below, and note its current `created_source` as `OLD` (empty means NULL). Stop if the session is one of those listed under [Do not mark these](#do-not-mark-these).

3. **Set the marker.** The update touches at most one row, and only if the value is still what you saw:

   ```bash
   ROOT='ROOT_ID_FROM_STEP_2'; OLD=''   # OLD='' for NULL, else the exact old text
   sqlite3 "$DB" <<SQL
   .timeout 10000
   .parameter init
   .parameter set :root "'$ROOT'"
   .parameter set :marker "'$MARKER'"
   .parameter set :old "'$OLD'"
   BEGIN IMMEDIATE;
   UPDATE sessions SET created_source = :marker
    WHERE id = :root AND source NOT IN ('cron', 'kanban', 'tool', 'recorder-phone-router')
      AND COALESCE(title, '') NOT LIKE 'Hermes Voice%router%'
      AND COALESCE(created_source, '') = :old;
   SELECT changes() AS rows_changed;   -- 1: marked, 0: nothing was written
   COMMIT;
   SQL
   ```

   If it prints `0`, nothing was written: go back to step 2 and check `ROOT` and `OLD`.

4. **Check.** `GET /api/sessions/ROOT` on the dashboard shows `created_source` as `recorder-phone` and `source` unchanged. In the app, **Refresh** (or a relaunch) shows the session with its existing history and makes it a voice destination. Its voice alias is made from the title. The app does not add archived sessions, and it stops at 100 active conversations.

## Roll back

Take the marker off again:

```bash
sqlite3 "$DB" <<SQL
.timeout 10000
.parameter init
.parameter set :root "'$ROOT'"
.parameter set :marker "'$MARKER'"
.parameter set :old "'$OLD'"
BEGIN IMMEDIATE;
UPDATE sessions SET created_source = NULLIF(:old, '') WHERE id = :root AND created_source = :marker;
SELECT changes() AS rows_changed;   -- 1: restored, 0: nothing was written
COMMIT;
SQL
```

The next send, voice request or refresh no longer accepts the session. The phone keeps its entry, which holds its place among the 100 and its voice alias until the marker is back. A turn the app already accepted is not cancelled.

Restoring the whole backup is the last resort, because it also drops everything written to the database since.

## Limits

- `created_source` is not an access right and not proof that the phone app created the session; it only makes the session eligible here.
- On a server whose sessions have no `created_source` value the app shows no conversation at all, including ones made in this app, and nothing can be marked there.
- An ID selected on the phone before a compression is not moved to the newer part automatically.
