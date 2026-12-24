# ![Slack](slack.svg) 🔌 Slack Lean MCP

[![Build](https://github.com/penemue/slack-lean-mcp/actions/workflows/build.yml/badge.svg)](https://github.com/penemue/slack-lean-mcp/actions/workflows/build.yml)
[![Apache License 2.0](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](http://www.apache.org/licenses/LICENSE-2.0.html)
[![Pure Kotlin](https://img.shields.io/badge/100%25-kotlin-orange.svg)](https://kotlinlang.org)

Read-only [Slack](https://slack.com) MCP server designed to conserve model context. It returns compact results by default, supports filtering and pagination, and exposes raw Slack JSON only on demand. No Slack app or bot is required: the server works through the signed-in user's browser session.

> This project is not affiliated with or endorsed by Slack Technologies, LLC.

## Why not a Slack app

The usual way is a Slack app installed into the workspace with read scopes: an `xoxb` bot token, plus an extra `xoxp` user token for `search.messages`, which a bot token cannot call. This server deliberately avoids that path. There is no app to create at `api.slack.com/apps`, no installation to be approved by workspace admins, and no bot to invite to private channels: sign-in happens in a browser as the user, and the server reuses that session.

The tools therefore see exactly what the signed-in person sees — private channels, direct messages and group conversations included — and `search_messages` works without a second token. The trade-off is that these are browser session credentials rather than a scoped app token: read-only access is enforced by the tool set, not by Slack scopes, and the initial sign-in needs a Chrome window on the machine running the server.

## Prerequisites

- JDK 21.
- Google Chrome. Automatic discovery supports macOS; on other operating systems `SLACK_CHROME` holds the executable path.
- Access to the Slack workspace.

## Run

Example MCP client configuration:

```json
{
  "mcpServers": {
    "slack": {
      "command": "/absolute/path/to/slack-lean-mcp/gradlew",
      "args": ["-p", "/absolute/path/to/slack-lean-mcp", "run", "--quiet"],
      "env": {
        "SLACK_WORKSPACE": "your-workspace.slack.com"
      }
    }
  }
}
```

The command above needs only JDK 21 and the Gradle wrapper from the repository, so it works right after cloning.

A fat jar built with `./gradlew shadowJar` starts faster than going through Gradle and is configured the same way:

```json
{
  "mcpServers": {
    "slack": {
      "command": "java",
      "args": ["-jar", "/absolute/path/to/slack-lean-mcp/build/libs/slack-lean-mcp-all.jar"],
      "env": {
        "SLACK_WORKSPACE": "your-workspace.slack.com"
      }
    }
  }
}
```

Starting the server opens Chrome at the configured workspace to prepare credentials; sign-in is completed in that window. While it is in progress, requests report that sign-in is pending. Credentials stay in memory until Slack rejects them or the server stops. The persistent Chrome profile lets Slack and Google retain the email, device, session and 2FA state between runs.

Chrome uses `--use-mock-keychain`, so cookies in this profile are not protected by the macOS Keychain. Other processes running as your OS user can read the Slack session from the profile. On POSIX file systems, the server restricts the profile directory to its owner (`0700`).

The `SLACK_XOXC_TOKEN` and `SLACK_COOKIE` pair is a fallback, used when automatic sign-in is unavailable or still in progress, and is set together in `env`. When Slack rejects the pair, both values are replaced together. Values in the MCP client configuration are stored as plain text.

## Environment variables

| Variable | Required | Default | Description |
|---|---|---|---|
| `SLACK_WORKSPACE` | Yes | — | Slack workspace host or URL |
| `SLACK_CHROME` | On non-macOS | Standard macOS Chrome locations | Path to the Chrome executable |
| `SLACK_CHROME_PROFILE` | No | `~/.slack-lean-mcp` | Path to the dedicated persistent Chrome profile |
| `SLACK_XOXC_TOKEN` | Fallback only | — | Explicit `xoxc` token; must be set together with `SLACK_COOKIE` |
| `SLACK_COOKIE` | Fallback only | — | Explicit Slack cookies; must be set together with `SLACK_XOXC_TOKEN` |
| `SLACK_DIRECTORY_REFRESH_MINUTES` | No | `30` | How often the cached channel, direct message and user lists are rebuilt, in minutes |
| `SLACK_LIST_LIMIT` | No | `50` | Maximum `limit` for `channels_list` and `users_list`; also the default `limit` |
| `SLACK_MESSAGE_LIMIT` | No | `50` | Maximum `limit` for `conversations_history` and `conversations_replies` |
| `SLACK_SEARCH_COUNT` | No | `20` | Maximum `count` for `search_messages` |

## Tools

Every tool is read-only. Output is compact plain text; `detail=full` returns the unmodified Slack JSON, as `auth_test`, `channels_info` and `users_info` always do.

| Tool | Slack API method | Output |
|---|---|---|
| [`auth_test`](#auth_test) | `auth.test` | Raw JSON |
| [`channels_list`](#channels_list) | `conversations.list` | One line per channel |
| [`channels_info`](#channels_info) | `conversations.info` | Raw JSON |
| [`channel_members`](#channel_members) | `conversations.members` | One line per member |
| [`conversations_history`](#conversations_history) | `conversations.history` | One line per message |
| [`conversations_replies`](#conversations_replies) | `conversations.replies` | One line per thread message |
| [`search_messages`](#search_messages) | `search.messages` | One line per match |
| [`users_list`](#users_list) | `users.list` | One line per user |
| [`users_info`](#users_info) | `users.info` | Raw JSON |

Limits default to and are capped by `SLACK_LIST_LIMIT` (channel and user lists), `SLACK_MESSAGE_LIMIT` (history and replies) and `SLACK_SEARCH_COUNT` (search) — 50/50/20 by default; larger values are clamped and the schema advertises the maximum.

### auth_test

`auth.test` with the stored session: the raw Slack response with the current user, team and workspace IDs. Takes no arguments; use it to check that the server is ready.

### channels_list

One line per channel with the ID, `#name`, topic, member count, and `[private]`/`[shared]`/`[member]` markers; `[member]` marks a conversation the signed-in user belongs to. A direct message (`im`) prints the peer instead of a name as `@username (Real Name)`, or just the user ID when the cached user list does not know it; a group message (`mpim`) prints its own `mpdm-` name without `#`.

```
C012AB3CD  #general — Company-wide announcements (128 members)
C034CD5EF  #random — Watercooler (42 members) [private] [member]
D012AB3CD  @john.doe (John Doe) [member]
G098ZY765  mpdm-alice--bob-1 — Group messaging with: @alice @bob (3 members) [private] [member]
```

| Argument | Type | Required | Default | Description |
|---|---|---|---|---|
| `channel_types` | string | no | `public_channel,private_channel` | Channel types; archived channels are always excluded |
| `limit` | integer | no | `SLACK_LIST_LIMIT` (50) | Returned lines, not the Slack page size |
| `filter` | string | no | — | Substring match against the line; see [Filters](#filters) |
| `filters` | string[] | no | — | Several keywords in one call |
| `member_only` | boolean | no | — | Keep only the conversations the signed-in user belongs to |
| `cursor` | string | no | — | Next page of a cached list, from the cursor printed by the previous call |

Without a filter, one page of up to `limit` channels is returned and more are reported with `… more channels not shown; use filter to narrow the search`. With a filter, the tool scans up to 50 pages within a 20-second budget, reports an incomplete scan, and prints `No channels matched the filter.` on a miss; a cached list is matched locally (see [Caching](#caching)). `member_only=true` keeps only the conversations that carry the `[member]` marker, channels, direct and group messages alike, on both the cached and the live path; it combines with `filter`, `filters` and `limit`, and when nothing is left the tool prints `No channels you are a member of were found.`, or `No channels you are a member of matched the filter.` when a keyword narrowed the list. `public_channel` and `private_channel` come from the cached channel list, `im` and `mpim` from the cached direct message list, and a request spanning both lists prints the channels first and the direct and group messages after them; any other `channel_types` value scans Slack live and ends with a note. Never list all channels: for the whole list or the maximum limit, pass `limit` = `SLACK_LIST_LIMIT` with a filter.

`cursor` reads the next page of a cached list: pass the value printed after `pass cursor=` and the page continues where the previous one stopped, with no gaps and no repeats, combining with `filter`, `filters`, `member_only` and `limit`. The cursor belongs to the matched list, so once the cache is refreshed or the keywords change it is rejected with `cursor no longer matches the cached list; call the tool again without cursor`, and a value the tool never printed gives `cursor is not a valid list cursor; pass back a cursor printed by a previous call`. A live Slack scan has no cursor of its own, so a cursor passed to it fails with `cursor is printed only for the cached channels list; repeat the call without cursor`.

### channels_info

One channel by exact ID, as unmodified Slack JSON: topic, purpose, properties, sharing flags, member count.

| Argument | Type | Required | Description |
|---|---|---|---|
| `channel_id` | string | yes | Channel ID from `channels_list` |

### channel_members

The members of one channel, one line per member: the user ID and, when the cached user list knows the user, the display label `@username (Real Name)`; otherwise just the ID.

```
U02ABCDEF  @john.doe (John Doe)
U09XYZ123  @jane.roe (Jane Roe)
```

| Argument | Type | Required | Default | Description |
|---|---|---|---|---|
| `channel_id` | string | yes | — | Channel ID from `channels_list` |
| `limit` | integer | no | `SLACK_LIST_LIMIT` (50) | Returned lines, not the Slack page size |
| `cursor` | string | no | — | Next page, from the cursor printed by the previous call |
| `detail` | string | no | `compact` | `compact` or `full`; see [Detail modes](#detail-modes) |

Slack returns at most 1000 members per request, so a large channel is read page by page: the output ends with `More members available; pass cursor=…`, and passing that value back continues from there. Members past `limit` are dropped and reported with `… N more members not shown; raise limit to see them`. An empty channel prints `No members found.`, and a Slack error such as `channel_not_found` or `not_in_channel` comes back as an error. `detail=full` returns the unmodified Slack response.

### conversations_history

One line per message with the timestamp, author, UTC time and text, then the markers that apply: `[edited]`, `[bot]`, `[subtype: …]`, reactions, `[thread: N replies]`, `[files: …]`.

```
1712345678.123456  U02ABCDEF  2024-04-05T19:34:38Z  Release is ready [thumbsup×3] [thread: 2 replies]
1712345700.222400  U09XYZ123  2024-04-05T19:35:00Z  Build is green [edited] [bot]
Authors: U02ABCDEF = @john.doe (John Doe); U09XYZ123 = @jane.roe (Jane Roe)
```

| Argument | Type | Required | Default | Description |
|---|---|---|---|---|
| `channel_id` | string | yes | — | Channel ID from `channels_list` |
| `limit` | integer | no | `SLACK_MESSAGE_LIMIT` (50) | Page size |
| `cursor` | string | no | — | Continues from the cursor printed by the previous call |
| `message_ts` | string | no | — | One exact message; excludes `cursor`, `oldest` and `latest` |
| `oldest` | string | no | — | Start of a time range, Unix timestamp like `1712345678.123456`, inclusive |
| `latest` | string | no | — | End of a time range, same format, inclusive |
| `detail` | string | no | `compact` | `compact` or `full`; see [Detail modes](#detail-modes) |

`message_ts` fails instead of returning a nearby older message and prints `Message 1712345678.123456 was not found in channel C012AB3CD.` in both detail modes. `oldest` and/or `latest` read an inclusive time range that combines with `limit` and `cursor` but not with `message_ts`; otherwise `limit` caps the page and more come with `More messages available; pass cursor=…`.

An `Authors:` line after the messages maps every author ID on the page to its label from the cached user directory as `@username (Real Name)`, in first-appearance order and once per author. IDs the cache does not know, and authors printed by name such as bots, stay out of the legend; with an empty cache the line is absent.

### conversations_replies

The root is marked `ROOT` and replies are indented; each line keeps its own timestamp, author, UTC time and text. A message that is itself a thread root is read by its channel ID and `ts`. An `Authors:` line follows the thread under the same rules as in [`conversations_history`](#conversations_history).

```
ROOT  1712345678.123456  U02ABCDEF  2024-04-05T19:34:38Z  Release is ready
  ↳   1712345690.000100  U09XYZ123  2024-04-05T19:34:50Z  Shipping it now
```

| Argument | Type | Required | Default | Description |
|---|---|---|---|---|
| `channel_id` | string | yes | — | Channel ID from `channels_list` |
| `ts` | string | yes | — | Timestamp of the thread root |
| `limit` | integer | no | `SLACK_MESSAGE_LIMIT` (50) | Page size |
| `cursor` | string | no | — | Continues from the cursor printed by the previous call |
| `oldest` | string | no | — | Start of a time range, Unix timestamp like `1712345678.123456`, inclusive |
| `latest` | string | no | — | End of a time range, same format, inclusive |
| `detail` | string | no | `compact` | `compact` or `full`; see [Detail modes](#detail-modes) |

`oldest` and/or `latest` read an inclusive time range of the thread and combine with `ts`, `limit` and `cursor`; neither is sent when unset. A value Slack could not parse as a timestamp is rejected before the request.

### search_messages

The output starts with the total and the paging position, then a page summary, then one line per match:

```
Total: 12; page 1 of 3
Summary: 5 on this page; channels C012AB3CD (3), C034CD5EF (2); dates 2024-04-01..2024-04-05
C012AB3CD  #general  1712345678.123456  U02ABCDEF  2024-04-05T19:34:38Z  Release is ready
Authors: U02ABCDEF = @john.doe (John Doe)
More results available; pass page=2
```

A match line holds the channel ID and name, timestamp, author, UTC time and text, truncated at 400 characters. Permalinks are not printed: `https://<workspace-host>/archives/<channel ID>/p<ts without the dot>`, for example `https://<workspace-host>/archives/C012AB3CD/p1712345678123456`, with `<workspace-host>` from the `url` field of `auth_test`. Read a match in full with `conversations_history` and `message_ts`, or `conversations_replies` and the root `ts`. An `Authors:` line follows the matches and precedes the next-page hint.

Results are ordered by relevance by default. Passing `sort=ts` orders them by time, with `sort_dir=desc` (the default direction) putting the newest matches first and `sort_dir=asc` the oldest. `sort_dir` is rejected unless `sort=ts` is passed, and both arguments are omitted from the request when unset, leaving Slack's default order in place.

| Argument | Type | Required | Default | Description |
|---|---|---|---|---|
| `query` | string | yes | — | Slack search query |
| `count` | integer | no | `SLACK_SEARCH_COUNT` (20) | Page size |
| `page` | integer | no | `1` | Result page, at most `1000` |
| `sort` | string | no | — | `score` (relevance) or `ts` (time); omitted means Slack's default order |
| `sort_dir` | string | no | — | `asc` or `desc`; requires `sort=ts` |
| `detail` | string | no | `compact` | `compact` or `full`; see [Detail modes](#detail-modes) |

### users_list

One line per user with the ID, real name, `@username`, title, and `[bot]`/`[deleted]` markers.

```
U02ABCDEF  John Doe (@john.doe) — Frontend
U03GHIJKL  Buildbot (@buildbot) [bot]
```

Filtering, paging, caching and guidance work as in [`channels_list`](#channels_list); a miss prints `No users matched the filter.`

| Argument | Type | Required | Default | Description |
|---|---|---|---|---|
| `limit` | integer | no | `SLACK_LIST_LIMIT` (50) | Returned lines, not the Slack page size |
| `filter` | string | no | — | Substring match against the line; see [Filters](#filters) |
| `filters` | string[] | no | — | Several keywords in one call |
| `cursor` | string | no | — | Next page of the cached user list, from the cursor printed by the previous call |

### users_info

One user by exact ID, as unmodified Slack JSON: custom profile fields, avatars, timezone, account flags.

| Argument | Type | Required | Description |
|---|---|---|---|
| `user_id` | string | yes | User ID from `users_list` |

### Filters

`filter` matches substrings of the formatted line case-insensitively, covering IDs, names, usernames, titles and channel topics. `filters` takes several keywords in one call and returns their union; `filter` and `filters` are merged and deduplicated, so one call replaces several.

### Detail modes

`detail=compact`, the default of the message tools and of `channel_members`, keeps one line per item: newlines are escaped as `\n`, text comes from blocks or attachments when the primary text is empty, long text is truncated at 2000 characters (search at 400; `conversations_history` with `message_ts` returns the full text), and non-text content is marked `[non-text content; use detail=full]`. `detail=full` returns the unmodified Slack response.

### Caching

The channel, direct message and user lists are cached in memory: all three are downloaded in the background at startup and refreshed every `SLACK_DIRECTORY_REFRESH_MINUTES` minutes (30 by default), pausing between pages to stay inside rate limits. Until the cache is ready, filtered searches scan Slack live; afterwards they match locally and the output ends with the cache age. A failed refresh keeps the previous cache and retries in 2 minutes. The caches cover `public_channel`, `private_channel`, `im` and `mpim`: a request spanning the channel and the direct message lists merges both, printing the channels first and the age of the oldest of the two, while any other `channel_types` value goes to Slack and the output ends with a note. A cached list is read page by page with the printed `cursor`, which keeps working across refreshes as long as the matched lines stay the same and fails once they change.

### Rate limits

Slack's per-method rate limits are tracked per server process: after `rate limited, next attempt allowed in Ns` the method fails at once for that window without another request, while other methods are unaffected. `conversations.list` and `users.list` allow about 20 requests per minute, so repeating a rate-limited call, or a filter that already returned no matches, gives the same answer. Retries inside a call still happen when Slack asks for a wait of 10 seconds or less.
