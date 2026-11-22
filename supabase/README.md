# Vamus Cloud Sync — setup

Keeps playlists, liked songs, theme, listening history and the playhead the same
on the phone and on the PC. Storage is a Supabase project you own: no Vamus
server exists, and nothing is shared with anyone.

This is a one-time, ten-minute setup on the first device. The second device is
one paste.

## 1. Create the project

1. Sign in at [supabase.com](https://supabase.com) and create a new project.
   The free tier is far more than enough — a large library is a few hundred KB
   of JSON against a 500MB allowance.
2. Note the database password it asks you to set. You will not need it for
   Vamus, but you will need it if you ever want to inspect the table by hand.

A free project is paused after about a week with no requests, and resumes on the
next one. In practice a device that syncs on every launch keeps it awake; if you
do not open Vamus for a week, the first sync afterwards takes a few seconds
longer while it wakes.

## 2. Apply the schema

Open the project's **SQL Editor**, paste the whole of
[`schema.sql`](./schema.sql), and run it.

That creates two tables and four functions. The important part is what it does
*not* create: any way to reach those tables directly. Row-level security is on
with no policies, the `anon` role is granted nothing on the tables, and every
read and write goes through a `security definer` function that takes your sync
code as an argument.

This matters because the anon key is public by design — it ships in the app, so
everyone who installs Vamus has it. A conventional `using (true)` policy would
let any holder of that key read every row in the table. Here, knowing a sync
code gets you exactly one row, and not knowing one gets you nothing; there is no
query that lists them. The code itself is never stored, only its SHA-256, so a
dump of the table cannot be turned back into working codes.

## 3. Point Vamus at it

In Supabase: **Project Settings → API**, and copy

- the **Project URL** (`https://xxxxxxxx.supabase.co`), and
- the **anon public** key (the long `eyJ…` string — *not* `service_role`, which
  bypasses all of the above).

In Vamus: **Settings → Cloud Sync → Set it up**, paste both, press
**Generate** for a sync code, then **Save and start syncing**.

The first sync uploads this device's library. Watch for "In sync" in the status
line.

## 4. Pair the other device

On the configured device, **Settings → Cloud Sync → Add another device** shows a
`vamus1:…` string carrying the URL, the key and the code together. Copy it,
then on the other device paste it into **Settings → Cloud Sync → Pair this
device**.

Nothing else to type — no retyping a JWT on a phone keyboard.

## The sync code is the password

Anyone holding your project URL, the anon key and a sync code can read and
change that library. The URL and key are not secrets, so the code is what
protects it. The **Generate** button produces 26 random characters (~130 bits)
from `crypto.getRandomValues`; that is worth using instead of inventing
something memorable.

To revoke access, generate a new code on one device and re-pair the other. The
old row is orphaned rather than deleted — remove it from the Supabase table
editor if you want it gone.

## What syncs, and what does not

| | Synced |
|---|---|
| Playlists, and the tracks in them | yes |
| Liked songs | yes |
| Theme and wallpaper settings | yes |
| Recently played | yes |
| Autoplay / crossfade settings | yes |
| Now playing and position | yes, for the resume prompt |
| Offline downloads | **no** — hundreds of MB of audio; per-device on purpose |
| Search and stream caches | no — per-device, and they expire anyway |

## How conflicts are resolved

Each device remembers the state as of its last successful sync, and merges
three ways: that ancestor, its own state, and the server's. This is what lets it
tell "the phone added a song" apart from "the PC deleted it" — the two look
identical if you only compare two sides, which is how naive sync loses
playlists.

- Added on one device → kept.
- Deleted on one device, untouched on the other → stays deleted.
- The same playlist edited on both → track additions from both survive;
  deletions from either are honoured; a renamed field takes whichever side
  changed it.
- Both changed the same setting → the device you are on wins.
- A device that has never synced has no ancestor, so nothing can be attributed
  and everything is unioned rather than subtracted.

The cases are pinned as tests: `node tests/test_sync_merge.js` from the repo
root.

Two devices saving in the same instant is handled by a revision check rather
than a lock: the second write is rejected, the client re-merges against what
landed, and retries. Nothing is silently overwritten.

## Costs and limits

Each device polls while its window is visible (every 20s) and writes the
playhead while music plays (every 15s), so expect on the order of 5,000 tiny
requests per device per day. The free tier's constraint is egress (5GB/month);
this traffic is measured in megabytes.

## If it goes wrong

| Status line | Cause |
|---|---|
| `Sync functions not found — run supabase/schema.sql` | The schema was never applied, or was applied to a different project. |
| `Supabase rejected the key` | Wrong key, or the `service_role` key was pasted where the `anon` one belongs. |
| `Offline — will sync when reconnected` | No connectivity. Local editing continues; the next poll picks it up. |
| Stuck on "Waiting for first sync…" | The project is paused (free tier, a week idle). Open it in the Supabase dashboard to resume it. |

Turning sync off, or clearing the app's data, never deletes the server copy:
re-pair with the same code and it comes back.
