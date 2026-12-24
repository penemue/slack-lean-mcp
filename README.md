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
| `SLACK_DIRECTORY_REFRESH_MINUTES` | No | `30` | How often the cached channel and user lists are rebuilt, in minutes |
| `SLACK_LIST_LIMIT` | No | `50` | Maximum `limit` for `channels_list` and `users_list`; also the default `limit` |
| `SLACK_MESSAGE_LIMIT` | No | `50` | Maximum `limit` for `conversations_history` and `conversations_replies` |
| `SLACK_SEARCH_COUNT` | No | `20` | Maximum `count` for `search_messages` |

## Tools

| Tool | Arguments | Slack API method |
|---|---|---|
| `auth_test` | — | `auth.test` |
| `channels_list` | `channel_types`, `limit`, `filter`, `filters` | `conversations.list` |
| `channels_info` | `channel_id` | `conversations.info` |
| `conversations_history` | `channel_id`, `limit`, `cursor`, `message_ts`, `oldest`, `latest`, `detail` | `conversations.history` |
| `conversations_replies` | `channel_id`, `ts`, `limit`, `cursor`, `detail` | `conversations.replies` |
| `search_messages` | `query`, `count`, `page`, `detail` | `search.messages` |
| `users_list` | `limit`, `filter`, `filters` | `users.list` |
| `users_info` | `user_id` | `users.info` |

`channel_id`, `ts`, `user_id`, and `query` are required where listed. Limits default to and are capped by the `SLACK_LIST_LIMIT` (channel and user lists), `SLACK_MESSAGE_LIMIT` (history and replies) and `SLACK_SEARCH_COUNT` (search) environment variables (50/50/20 by default); larger values are clamped and the schema advertises the maximum. Channel types default to `public_channel,private_channel`.

`users_list` returns one line per user: `U02ABCDEF  John Doe (@john.doe) — Frontend`, with ` [bot]` and ` [deleted]` markers where applicable. The optional `filter` is a case-insensitive substring match against the formatted line, including names, usernames, IDs, and titles. Filtered searches scan up to 50 pages within a 20-second scan budget and report incomplete results; `limit` caps the number of returned user lines.

`channels_list` returns one line per channel: `C012AB3CD  #general — Company-wide announcements (128 members)`, with ` [private]` and ` [shared]` markers where applicable. Its optional `filter` works like the `users_list` filter: a case-insensitive substring match against the formatted line that scans up to 50 pages within a 20-second scan budget and reports incomplete results.

`filters` accepts several keywords in one call and returns their union; `filter` and `filters` are merged and deduplicated, so a single call replaces several single-filter calls.

The channel and user lists are cached in memory. The server downloads both lists in the background at startup and refreshes them every `SLACK_DIRECTORY_REFRESH_MINUTES` minutes (30 by default), pausing between pages to stay inside Slack's rate limits. Until the cache is ready, filtered searches scan Slack live; afterwards they match locally and the output ends with how long ago the cache was refreshed. A failed refresh keeps the previous cache and retries in 2 minutes. Cached `channels_list` calls cover `public_channel` and `private_channel` (default or explicit); any other `channel_types`, such as `mpim` or `im`, goes to Slack, and the output starts with a note saying the cache does not cover those types and the request scanned Slack live.

Slack's per-method rate limits are tracked per server process: after `rate limited, next attempt allowed in Ns` the method fails immediately for that window without another HTTP request, while other methods stay unaffected. Retries inside a single call still happen when Slack asks for a wait of 10 seconds or less.

`users_info` and `channels_info` load one exact user or channel by ID through `users.info` and `conversations.info`, respectively, and return the unmodified Slack JSON. IDs come from the output of the corresponding list tool; channel info includes the member count.

`conversations_history`, `conversations_replies`, and `search_messages` default to `detail=compact`. History and replies return one line per message: `1712345678.123456  U02ABCDEF  2024-04-05T19:34:38Z  Release is ready [thread: 2 replies] [👍×3]`; replies add `ROOT` and indentation to preserve thread structure. Text extracted from blocks or attachments is used when the primary text is empty, long text is truncated at 2000 characters (search matches at 400 characters; the full text is available through `conversations_history` with `message_ts`), and non-text content is marked for retrieval with `detail=full`. `detail=full` returns the unmodified Slack response.

History and replies accept an optional `cursor` and print the next cursor when more messages are available. `conversations_history` also accepts `oldest` and/or `latest` as Unix timestamps such as `1712345678.123456` to read a time range; both bounds are inclusive, the range combines with `limit` and `cursor`, and it cannot be combined with `message_ts`. Search results include the channel ID and name, timestamp, author, and text, preceded by total and page counts and a one-line summary of channels and dates; `page` selects a later result page.

`message_ts` on history selects one exact channel message and cannot be combined with `cursor`; if the returned timestamp differs or no message is found, the tool reports that the requested message was not found in both detail modes.
