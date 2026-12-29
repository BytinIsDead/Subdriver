# Subdriver

Subdriver sits between an upstream Piped API and Backflow. It forwards Piped routes, filters responses per household profile, stores playback progress, serves a small admin page at `/admin`, and exposes a music API called Riff for YouTube Music, SoundCloud, and Bandcamp.

It does not scrape YouTube HTML by itself and does not include Piped or NewPipe code. It reaches Piped only through HTTP, and uses a small custom YouTube client for video and stream data (see [YouTube video parser](#youtube-video-parser)). That client opens the YouTube home page once per session to read cookies, visitor data, and the region.

License: Apple Public Source License 2.0. See `LICENSE.md`.

## Build and run

You need JDK 21. The first build downloads dependencies from Maven Central.

```bash
./gradlew build
SUBDRIVER_UPSTREAM_URLS="https://piped.example.com" \
  java -jar build/libs/subdriver-0.1.0-all.jar
```

Open <http://localhost:8080/admin>. Create the first account. It becomes the admin. Then add an upstream instance in **Instances** and add viewers in **Household**.

The build runs the tests and writes `build/libs/subdriver-0.1.0-all.jar`. That file contains the server, database driver, and admin files.

## Settings

| Variable | Default | Use |
| --- | --- | --- |
| `SUBDRIVER_HOST` | `0.0.0.0` | Bind address |
| `SUBDRIVER_PORT` | `8080` | HTTP port. `0` picks a free port |
| `SUBDRIVER_MDNS_ENABLED` | `true` | Advertise `_subdriver._tcp.local.` with mDNS so Backflow can find this server. `false` turns it off |
| `SUBDRIVER_DB_PATH` | `data/subdriver.db` | SQLite file. Parent folders are created |
| `SUBDRIVER_UPSTREAM_URLS` | empty | Comma-separated Piped base URLs. Used only when the instance table is empty |
| `SUBDRIVER_TOKEN_TTL_DAYS` | `30` | Bearer token lifetime |
| `SUBDRIVER_UPSTREAM_CONNECT_TIMEOUT_SECONDS` | `5` | Connect timeout for upstream calls |
| `SUBDRIVER_UPSTREAM_REQUEST_TIMEOUT_SECONDS` | `20` | Timeout for one upstream attempt |
| `SUBDRIVER_HEALTH_CHECK_TIMEOUT_SECONDS` | `5` | Timeout for `/healthcheck` |
| `SUBDRIVER_MAX_REQUEST_BYTES` | `2097152` | Largest request body |
| `RIFF_SOUNDCLOUD_CLIENT_ID` | empty | SoundCloud app client ID for Riff |
| `RIFF_SOUNDCLOUD_CLIENT_SECRET` | empty | SoundCloud app client secret for Riff |

Instances live in SQLite. Edit them in the admin page after the first run. `SUBDRIVER_UPSTREAM_URLS` only seeds an empty table.

## mDNS discovery

Subdriver advertises itself on the local network with multicast DNS when `SUBDRIVER_MDNS_ENABLED` is true (the default). The advertisement uses JmDNS (Apache-2.0), UDP port 5353, and the DNS-SD service type `_subdriver._tcp.local.`.

| Record | Value |
| --- | --- |
| Service instance | `Subdriver` (a second server on the same network gets a suffix such as `Subdriver (2)`) |
| SRV | HTTP port from `SUBDRIVER_PORT`, or the actual bound port when the setting is `0` |
| A / AAAA | Host name of the advertisement and the address of the bound network interface |
| TXT `version` | `0.1.0` (server version) |
| TXT `scheme` | `http` |
| TXT `api` | `/subdriver/api` |
| TXT `health` | `/healthz` |
| TXT `riff` | `/riff/v1` |
| TXT `admin` | `/admin` |

Backflow should browse `_subdriver._tcp` (FQDN `_subdriver._tcp.local.`), resolve host and port, and use `http://<host>:<port>` with the TXT paths. Check `GET /subdriver/api/status` and require `name == "Subdriver"` before use.

If `SUBDRIVER_HOST` is a loopback address, Subdriver does not advertise, because other devices cannot reach it. If the network does not allow multicast or mDNS setup fails, Subdriver logs a warning and keeps serving HTTP.

## Source layout

```
src/main/java/com/subdriver
  Main, SubdriverApp        startup and wiring
  config/                   environment settings
  db/                       SQLite pool and schema loader
  discovery/                mDNS advertisement for Backflow discovery
  model/                    records and enums
  repository/               SQL for each table
  security/                 password hashing, login, bearer tokens
  service/
    PipedPassthroughProxy   forwarding, failover, response filtering
    AgeRatingFilter         tier and blocklist checks
    QolFilter               Shorts, livestreams, watched videos
    VideoMetadata           readers for Piped JSON fields
    ProfileService          profile checks and policy assembly
    UpstreamService         instance checks and URL cleanup
  riff/                     Riff music API: service, Piped/SoundCloud/Bandcamp clients
  youtube/                  custom YouTube parser (player and next)
  web/                      routes, controllers, request helpers
src/main/resources
  schema.sql                SQLite tables
  admin/                    index.html, app.js, styles.css, favicon.svg
```

## Admin page

`/admin` has three tabs.

- **Overview**: account, profile, and instance counts; instance health; the age-tier table.
- **Instances**: add, edit, enable, disable, delete, and health-check upstream Piped instances.
- **Household**: create accounts, then create profiles with a type, age tier, optional PIN, optional Piped token, blocklists, and feed cleanup switches.

The page stores its admin token in `localStorage`. It never stores account passwords.

## API

JSON routes are under `/subdriver/api`. Errors look like this:

```json
{"error": "STABLE_CODE", "message": "What went wrong."}
```

### Public and auth

| Method | Path | Auth |
| --- | --- | --- |
| `GET` | `/subdriver/api/status` | none. Returns name, version, `setupRequired` |
| `GET` | `/healthz` | none |
| `POST` | `/subdriver/api/auth/register` | none for the first account; admin account token after that |
| `POST` | `/subdriver/api/auth/login` | none. Add `profileId` and `pin` to get a profile token |
| `GET` | `/subdriver/api/auth/me` | bearer token |
| `POST` | `/subdriver/api/auth/logout` | bearer token. Revokes it |

Usernames are 3–32 characters: letters, digits, `.`, `_`, `-`. Passwords are 8–200 characters. Passwords and PINs use PBKDF2-HMAC-SHA256. Tokens are random 256-bit values. The database stores only token hashes.

### Profiles

| Method | Path | Auth |
| --- | --- | --- |
| `GET` | `/subdriver/api/profiles` | bearer. Admin account sees all; other account tokens see their own; profile tokens see only that profile |
| `POST` | `/subdriver/api/profiles` | account token. Admins may set `accountId` |
| `GET` | `/subdriver/api/profiles/{id}` | bearer, if visible |
| `PATCH` | `/subdriver/api/profiles/{id}` | account token, admin or owner |
| `DELETE` | `/subdriver/api/profiles/{id}` | account token, admin or owner |

Profile tokens cannot change profiles. PINs, token hashes, and upstream tokens are never returned.

Create body:

```json
{
  "name": "Kid",
  "profileType": "KID",
  "ageTier": "EVERYONE",
  "pin": "1234",
  "qol": {"hideShorts": true, "hideLivestreams": true, "hideWatched": true},
  "blockedKeywords": ["prank", "spoiler"],
  "blockedChannels": ["https://www.youtube.com/channel/UCbad", "@SomeHandle"]
}
```

PATCH accepts any of `name`, `profileType`, `ageTier`, `pin`, `upstreamToken`, `qol`, `blockedKeywords`, and `blockedChannels`. Send an empty string for `pin` to remove the PIN, or for `upstreamToken` to remove the Piped token. Sending one blocklist replaces that list and keeps the other. Limits: 200 keywords of 100 characters, 200 channels of 200 characters.

### Progress

Progress routes need a profile token.

| Method | Path | Notes |
| --- | --- | --- |
| `GET` | `/subdriver/api/progress?limit=200` | Newest first. `limit` is 1–1000 |
| `GET` | `/subdriver/api/progress/{videoId}` | One item |
| `PUT` | `/subdriver/api/progress/{videoId}` | Body: `positionSeconds`, optional `durationSeconds`, optional `completed` |
| `DELETE` | `/subdriver/api/progress/{videoId}` | Returns 204 even if no row exists |

If `completed` is omitted, an item counts as complete when `durationSeconds > 0` and `positionSeconds` is at least 90% of it. Feed cleanup treats a video as watched when `completed` is true or the 90% rule holds.

### Admin

These routes need an account token for an `ADMIN` account.

| Method | Path | Notes |
| --- | --- | --- |
| `GET` | `/subdriver/api/admin/overview` | Counts, health summary, version |
| `GET` | `/subdriver/api/admin/accounts` | Accounts with their profiles |
| `POST` | `/subdriver/api/admin/accounts` | Body: `username`, `password`, optional `role` |
| `GET` | `/subdriver/api/admin/instances` | Ordered by priority |
| `POST` | `/subdriver/api/admin/instances` | Body: `name`, `baseUrl`, optional `priority`, `enabled` |
| `PATCH` | `/subdriver/api/admin/instances/{id}` | Partial update. A new URL resets health |
| `DELETE` | `/subdriver/api/admin/instances/{id}` | Delete one |
| `POST` | `/subdriver/api/admin/instances/{id}/check` | Call `GET {baseUrl}/healthcheck` |
| `POST` | `/subdriver/api/admin/instances/check` | Check all instances at once |

Base URLs must use `http` or `https`, have a host, and may include a port and path. A URL without a scheme gets `https://`. Trailing slashes are removed. Use the Piped API host (often `pipedapi.*`), not the web frontend. A frontend can answer `/healthcheck` with an HTML page and status 200; Subdriver marks an instance UP only when `/healthcheck` returns the plain-text reply `OK`.

## Riff music API

Riff is a small track API under `/riff/v1`. It uses the same profile tokens as Piped routes. Search results pass through the profile age-tier and blocklist checks. Only tracks are supported (no album or playlist browsing).

| Method | Path | Notes |
| --- | --- | --- |
| `GET` | `/riff/v1/sources` | Lists sources and whether each is available |
| `GET` | `/riff/v1/search?q=&source=&limit=` | Track search. `source` is optional; use `youtube_music`, `soundcloud`, `bandcamp`, or a comma list. `limit` is 1–25 per source (default 10) |
| `GET` | `/riff/v1/tracks/{source}/{id}` | One track with metadata and a `streamUrl` |
| `GET` | `/riff/v1/stream/{source}/{id}` | Sends the audio to the client. Bandcamp returns `302`; YouTube Music and SoundCloud are fetched through Subdriver |

Search response:

```json
{
  "query": "blue monday",
  "items": [
    {
      "source": "youtube_music",
      "id": "abc123",
      "type": "track",
      "title": "Blue Monday",
      "artist": "New Order",
      "album": null,
      "artworkUrl": "https://...",
      "durationSeconds": 270,
      "sourceUrl": "https://music.youtube.com/watch?v=abc123",
      "streamUrl": "/riff/v1/stream/youtube_music/abc123"
    }
  ],
  "filtered": 0,
  "errors": {"soundcloud": "RIFF_SOURCE_NOT_CONFIGURED: ..."}
}
```

`errors` appears only when an optional source failed. An explicit single-source request returns that error instead. A blocked direct track or stream returns `403 AGE_RESTRICTED` with `source`, `id`, `profileId`, `ageTier`, `rule`, and `reason`. Unknown source names return `400 RIFF_INVALID_SOURCE`.

Sources:

- **YouTube Music** (`youtube_music`): uses the enabled Piped instances for search with `/search?filter=music_songs` (retrying with the normal `videos` filter if every instance fails that filter). Single-track data and audio come from the custom YouTube client. If that client fails, Riff tries Piped `/streams/{id}`.
- **SoundCloud** (`soundcloud`): uses the official API at `api.soundcloud.com` with OAuth client credentials and the token endpoint at `secure.soundcloud.com`. Set `RIFF_SOUNDCLOUD_CLIENT_ID` and `RIFF_SOUNDCLOUD_CLIENT_SECRET`. Without them the source is listed as unavailable. The app token stays in memory and is never sent to clients.
- **Bandcamp** (`bandcamp`): uses Bandcamp's unauthenticated public autocomplete endpoint for search and reads the `data-tralbum` block on public track pages for metadata and a signed `mp3-128` stream link. There is no official Bandcamp catalog API. Page markup can change, and automated access may need Bandcamp's permission under its acceptable use policy.

## YouTube video parser

Subdriver has a small custom client in `youtube/` for video and stream data. It calls YouTube's InnerTube endpoints `POST https://www.youtube.com/youtubei/v1/player` and `.../next` with public device client settings and maps the reply to Piped's JSON shapes. It needs no API key and reads no HTML pages. The client settings are constants in `YouTubeClient`; YouTube can change them without notice.

Player requests try these clients in order: `VISIONOS`, `ANDROID_VR`, `ANDROID`, `IOS`, and `IOS_PRODUCER`. These device clients return stream URLs that a player can open without a PO token. Browser (`WEB`) clients are not used: their stream URLs need a PO token from YouTube's page scripts, and players get HTTP 403 errors without one.

To look like a normal client and reduce rate limits:

- On first use it opens one home page session (`GET https://www.youtube.com/` with a Chrome user agent and browser headers). It keeps the cookies, `visitorData`, and the region (`GL`) from that reply for up to 6 hours.
- It sends the session cookies and client headers (`User-Agent`, `X-Youtube-Client-Name`, `X-Youtube-Client-Version`, `X-Goog-Visitor-Id`), puts `visitorData` in each request context, and uses the session region (`gl`) for every client so results follow the server's country. Without a session it uses the Java default locale country, else `US`.
- It remembers the client that last answered and tries that one first. A client that gets HTTP 429 or 403, or a bot-check reply, is skipped for 60 seconds; the wait doubles on each repeat, up to 15 minutes.
- It keeps at least 250 ms between YouTube requests.
- Before it returns a stream, it checks that the first stream URL answers on YouTube's CDN with a one-byte range request. A URL that returns an error is not sent to the player; the next client is tried instead.
- It caches each video reply for 2 minutes (up to 200 videos) and gives each caller its own copy, so filters for one profile do not change the cache.

These steps lower the chance of rate limits, but they cannot guarantee it. Subdriver does not solve CAPTCHAs or forge PO tokens. When every client fails or returns streams that do not play, Subdriver tries Piped or returns `502 UPSTREAM_UNAVAILABLE` with the YouTube reason.

It is used for:

- `GET /streams/{videoId}` (Piped passthrough): the custom client is tried first. If it fails, Subdriver tries the enabled Piped instances as before. When no Piped instance is enabled, the YouTube error is returned as `502 UPSTREAM_UNAVAILABLE`. A video that YouTube reports as missing returns `404 VIDEO_NOT_FOUND`.
- Riff `GET /riff/v1/tracks/youtube_music/{id}` and `GET /riff/v1/stream/youtube_music/{id}`: custom client first, Piped as backup. The stream route sends the audio through Subdriver, because YouTube ties the stream URL to the server's IP address.

Piped stays the source for search, feeds, channels, playlists, comments, suggestions, sponsors, and every other passthrough route. Riff YouTube Music search still needs at least one enabled Piped instance.

What the custom parser returns:

- Video details from `videoDetails`: `videoId`, `title`, `description`, `uploader`, `uploaderUrl`, `uploaderId`, `thumbnailUrl`, `duration`, `views`, `livestream`, `tags`, `restricted`.
- `audioStreams` and `videoStreams` from `streamingData.adaptiveFormats` and `formats`: `itag`, `url`, `format`, `quality`, `mimeType`, `codec`, `bitrate`, `contentLength`, range fields, and `width`, `height`, `fps` for video. `videoOnly` is true for adaptive video formats. Formats that only have `signatureCipher` are skipped.
- `hls` when YouTube sends `hlsManifestUrl`.
- `relatedStreams` from the `ANDROID_VR` `next` reply's `compactVideoRenderer` items. That reply is small; the `ANDROID` and `IOS` next replies are much larger and use other renderer shapes. The list is empty when that call fails.
- `restricted: true` with empty stream lists when YouTube asks for sign-in because of age. The profile age policy then decides: tiers that block `RESTRICTED` return `403`, and `UNRESTRICTED_18` gets the restricted object with no streams.

## Piped passthrough

Sign in as a profile to get a profile token, then use it on Piped routes:

```bash
TOKEN=$(curl -s http://localhost:8080/subdriver/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"your-password","profileId":1,"pin":"1234"}' \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])')

curl -s "http://localhost:8080/search?q=test&filter=all" -H "Authorization: Bearer $TOKEN"
```

Any profile token can call the Piped routes. The Subdriver token is never forwarded. If the profile has a Piped token, Subdriver sends it to the upstream instance as `Authorization: Bearer ...`. Local-only profiles send no `Authorization` header.

### Failover

Enabled instances are tried by ascending `priority`, then ascending `id`. Subdriver tries the next instance on a `5xx` response, a `429` response, a connect error, or a timeout. Other responses pass through from the first instance that answers. `GET /streams/{videoId}` first tries the custom YouTube parser and uses Piped only when that parser fails (see [YouTube video parser](#youtube-video-parser)).

- No enabled instance: `503` with `NO_UPSTREAM`. `GET /streams/{videoId}` does not need Piped: it uses the custom parser, and if that parser also fails it returns `502 UPSTREAM_UNAVAILABLE` with the YouTube reason.
- Every instance fails: `502` with `UPSTREAM_UNAVAILABLE`. For `GET /streams/{videoId}`, Subdriver first tries the custom parser; the Piped failure is reported only when both fail.

### Filtered routes

- **Direct stream**, `/streams/{videoId}`: a blocked video returns `403` before stream data is sent.

  ```json
  {
    "error": "AGE_RESTRICTED",
    "message": "This video is not allowed for profile 'Kid'.",
    "videoId": "abc123",
    "profileId": 2,
    "ageTier": "EVERYONE",
    "rule": "RESTRICTED",
    "reason": "Video is age-restricted and tier EVERYONE blocks it."
  }
  ```

  `rule` is `BLOCKED_CHANNEL`, `BLOCKED_KEYWORD`, `RESTRICTED`, `MATURE_CATEGORY`, `SHORTS`, or `LIVESTREAM`. Related videos in an allowed stream response are filtered too.

- **Collections**: `/search` and `/nextpage/search` (`items`); `/feed` and `/feed/unauthenticated` (root array); `/channel/{id}`, `/c/{name}`, `/user/{name}`, `/@/{handle}`, `/nextpage/channel/{id}`, `/playlists/{id}`, and `/nextpage/playlists/{id}` (`relatedStreams`); `/channels/tabs` (`content`); `/trending` (root array); `/subscriptions` and `/subscriptions/unauthenticated` (root array of channels). Subdriver filters arrays under `items`, `relatedStreams`, `content`, `videos`, `streams`, `results`, and `feed`, including a root array.
- **Raw routes**: `/comments/{id}`, `/nextpage/comments/{id}`, `/suggestions`, `/opensearch/suggestions`, `/sponsors/{id}`, `/clips/{id}`, `/dearrow`, `/healthcheck`, `/config`, `/version`, `/feed/rss`, `/feed/unauthenticated/rss`, and `/rss/playlists/{id}` pass through unchanged.
- If nothing is removed, the original response bytes are sent back.
- If an intercepted response is not valid JSON, Subdriver returns `502 UPSTREAM_INVALID_JSON`. It does not pass unchecked content.
- If items are removed, the response has `X-Subdriver-Filtered: <count>`.

GET routes follow the Piped Backend route table. POST, PUT, PATCH, and DELETE use one wildcard handler.

### Age tiers

| Tier | Restricted | Mature category | Shorts | Livestreams |
| --- | --- | --- | --- | --- |
| `EVERYONE` | Blocked | Blocked | Blocked | Blocked |
| `TEEN_13` | Blocked | Blocked | Allowed | Allowed |
| `MATURE_16` | Blocked | Allowed | Allowed | Allowed |
| `UNRESTRICTED_18` | Allowed | Allowed | Allowed | Allowed |

- Restricted checks `restricted`, `ageRestricted`, or `isRestricted`.
- A mature category contains `adult`, `mature`, `nsfw`, `explicit`, `18+`, `restricted`, `porn`, or `xxx`.
- A livestream has a true `isLive`, `livestream`, or `live` field, a type of `livestream` or `live`, or a negative duration.
- For `EVERYONE`, Shorts means `isShort`, a Shorts type or URL, or a duration of 1–60 seconds.
- Keywords match as case-insensitive substrings in the title, description, tags, category, or channel text. Spaces are collapsed first.
- Channel entries may be an ID (`UC...`), a channel URL, an `@handle`, or an uploader name. URLs are reduced to the handle or ID, so a block on `youtube.com/channel/UCbad` also matches `/channel/UCbad` in responses.
- Blocklists apply to every tier. Feed cleanup toggles only remove items from collections. They never block a direct stream.

Limits of Piped data:

- Public Piped stream responses do not include a `restricted` field. Subdriver's custom YouTube parser fills `restricted` for `GET /streams/{id}` and Riff YouTube Music tracks, so the `RESTRICTED` rule works there. If that parser fails and a Piped instance answers instead, the `RESTRICTED` rule runs only when the instance supplies `restricted`, `ageRestricted`, or `isRestricted`.
- List items from Piped have no `category` or `livestream` field, and their type is always `stream`. The mature-category rule applies only to responses that include `category`, such as a full `/streams/{id}` response or related items from the custom parser. In Piped list items, a livestream is detected by a negative duration; `isShort` is supplied by Piped for Shorts.
- An age-restricted video from the custom parser comes back as `restricted: true` with no streams, so tiers that allow restricted content still cannot play it without a YouTube sign-in.

## Tests

```bash
./gradlew test
```

- `AgeRatingFilterTest` covers tiers, keyword and channel matching, and feed cleanup checks.
- `SubdriverIntegrationTest` runs the real router and schema against two local fake Piped servers and a local fake YouTube server. It covers setup, roles, instance management, health checks (including rejecting an HTML frontend), PIN login, failover, filtering (search, feed, channel, channel tabs, handle URLs, playlists), direct `403` responses, progress, watched filtering, RSS and raw-route passthrough, upstream tokens, profile edits, logout, token revocation, the Riff YouTube Music flow, and the custom YouTube video and Riff flow with no Piped instances.
- `YouTubeClientTest` covers the custom YouTube parser against a local fake server: client retry after a bot check, skipping a client whose stream URL returns 403, no browser client, session cookies, visitor data and region from the home page, Piped-shaped video and stream mapping, related items, age-gated replies, missing videos, and the short reply cache.
- `RiffProviderTest` covers Bandcamp search/page parsing and SoundCloud token reuse and track mapping against a local fake API server. SoundCloud streaming needs real credentials; it is not covered by live tests.
- `MdnsAdvertiserTest` checks the DNS-SD service type, instance name, port, and TXT fields. Live multicast discovery is not covered by the unit suite.

## Limits and security

- The first account can be created by anyone until one exists. Create it before the server is reachable from an untrusted network.
- Subdriver serves plain HTTP. Put it behind TLS or keep it on a trusted network.
- There is no login or PIN rate limiting.
- Piped tokens are stored in plaintext in SQLite because they must be sent upstream. Protect the database file.
- Account passwords and PINs use PBKDF2 hashes. Bearer tokens use SHA-256 hashes.
- All SQL uses prepared statements. The admin page inserts data as text, not HTML.
- Deleting a profile also deletes its rules, progress, upstream token, and auth tokens.
- Riff SoundCloud streaming prefers `preview_mp3_128_url` (progressive MP3) and falls back to SoundCloud HLS URLs. HLS playback depends on the client. SoundCloud API access needs an app registered with SoundCloud (Artist Pro subscription required as of 2026).
- Riff Bandcamp support is unofficial and reads public pages; it can break when Bandcamp changes markup.
- The custom YouTube client uses public InnerTube clients that YouTube can change or block. Its session, request spacing, client cooldowns, short reply cache, and stream URL check reduce rate limits and playback errors, but they cannot prevent them. A bot check, a `429` reply, or a stream URL that does not play moves to the next client; when all clients fail, the API returns `502 UPSTREAM_UNAVAILABLE` with the reason. Subdriver does not solve CAPTCHAs or forge PO tokens.

## Piped API references

These sources define the HTTP contract used for routing and field names. No Piped or NewPipe code is copied into Subdriver.

- Piped Backend route table: [ServerLauncher.java](https://github.com/TeamPiped/Piped-Backend/blob/master/src/main/java/me/kavin/piped/server/ServerLauncher.java)
- Piped response models: [Streams.java](https://github.com/TeamPiped/Piped-Backend/blob/master/src/main/java/me/kavin/piped/utils/obj/Streams.java), [StreamItem.java](https://github.com/TeamPiped/Piped-Backend/blob/master/src/main/java/me/kavin/piped/utils/obj/StreamItem.java), [Channel.java](https://github.com/TeamPiped/Piped-Backend/blob/master/src/main/java/me/kavin/piped/utils/obj/Channel.java)
- Piped OpenAPI spec: [swagger.yaml](https://github.com/TeamPiped/OpenAPI/blob/main/swagger.yaml)
- Piped API docs: [docs.piped.video/docs/api-documentation](https://docs.piped.video/docs/api-documentation)
