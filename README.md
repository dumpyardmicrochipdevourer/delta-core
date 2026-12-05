# delta-core

Downloads video and audio by link: a job queue on top of yt-dlp, with gallery-dl
for posts that only have pictures. Serves the delta page and the Telegram bot.

Spring Boot 4, Java 21. No database: a job is a json file, the queue is a directory.

## How it works

At most two workers run at once. Each worker reserves temporary disk space before
starting; if the host cannot preserve the configured free-space floor, jobs wait in
the queue instead of competing for the last bytes.
A job is taken through a ladder of heights (1080 → 720 → 480 → 360 from the chosen
one down): some sites do not tell the size before the download, and stepping down
is simpler than guessing. While yt-dlp runs, a guard watches the size on disk,
the timeout and cancellation, because `--max-filesize` trusts what a site declares.
When YouTube asks to prove it is not talking to a bot, the job is retried through
the android client and that client is used for the next half an hour.

A post without a video falls back to its pictures. A playlist is downloaded item
by item and zipped on the way out, never on disk. A public finished file is copied
to the `delta/results/` S3 prefix (up to its independent 10 GiB quota) and waits
there for `DELTA_RESULT_TTL`; HTTP downloads stream from S3 and support byte ranges.
If S3 is unavailable or full, the result stays on local disk and remains subject to
the local budget. Telegram results stay local for the Bot API server.

## Who can do what

| | public | bot (`X-Delta-Token`) |
|---|---|---|
| at once | 2 per IP | 3 per user |
| per hour | 6 per IP | — |
| file | 1 GiB | 1.9 GB |
| playlists | off by default | no |

Links to addresses instead of sites, to private networks and anything that is not
http(s) are refused: yt-dlp fetches whatever it is given, and the service lives
inside a private network.

## API

| method | path | what |
|---|---|---|
| POST | `/api/jobs` | `{url, mode, options?, items?}` → 201 job |
| GET | `/api/jobs/{id}` | state, progress, title, file name; the id is the only key |
| DELETE | `/api/jobs/{id}` | cancels a running job, frees the files of a finished one |
| GET | `/api/jobs/{id}/file` | the file (`Range` supported) or a zip for playlists and albums |
| GET | `/api/jobs/{id}/thumb` | preview, jpeg |
| POST | `/api/probe` | `{url}` → one video or a playlist with its entries |
| GET | `/api/limits` | what the caller is allowed |

### Feedback

| method | path | who | what |
|---|---|---|---|
| POST | `/api/feedback` | anyone | `{message, contact?}`, up to 8192 chars, 5 per hour per address → 204 |
| GET | `/api/feedback` | admin | latest 200, newest first: `[{id, body, createdAt, readAt}]` |
| POST | `/api/feedback/{id}/read` | admin | mark as read → 204 |

Admin is the role `ADMIN` in the token of pathos-auth. Notes are json files in `$DELTA_ROOT/feedback`,
the same shape as lambda's feedback, so one admin page reads both. The gauge `delta_feedback_unread`
counts what nobody has read yet.

`mode`: `video`, `audio`, `mute` (video without sound). `options`, each from a
closed list: `quality` 2160…360, `container` mp4/mkv/webm, `codec` h264/vp9/av1/any,
`audioFormat` mp3/m4a/opus, `bitrate` 320/256/192/128, `metadata`, `subtitles`.

States: `queued`, `running`, `done`, `failed`, `canceled`, `released`.
`error.code`: `unsupported`, `unavailable`, `live`, `too_large`, `blocked`, `failed`.
Refusals carry `code`: `busy`, `rate_limited`, `queue_full`, `playlists_disabled`, `bad_request`.

The bot sends `X-Delta-Token` and `X-Delta-User` and gets `paths` in the job:
absolute paths of the file, thumbnail, cover, photos and collage, which it hands
to a local Telegram Bot API server. For the bot a SoundCloud "video" is the sound
over its artwork, and an album also comes as one collage.

## Configuration

| variable | default | |
|---|---|---|
| `DELTA_PORT` / `DELTA_MANAGEMENT_PORT` | `8080` | health and metrics move to the second one |
| `DELTA_ROOT` | `./data` (`/data` in the image) | jobs, work |
| `DELTA_OUT` | `$DELTA_ROOT/out` | finished files; what the Bot API server mounts |
| `DELTA_BUDGET_BYTES` | 5 GiB | work + out together |
| `DELTA_DISK_MIN_FREE_BYTES` | 1 GiB | host free-space floor before starting a job |
| `DELTA_S3_ENABLED`, `DELTA_S3_ENDPOINT`, `DELTA_S3_REGION`, `DELTA_S3_BUCKET` | disabled | S3-compatible result storage |
| `DELTA_S3_MAX_BYTES` | 10 GiB | Delta's quota under `delta/results/` |
| `DELTA_RESULT_TTL` | `30m` | |
| `DELTA_BOT_TOKEN` | empty, bot API off | |
| `DELTA_AUTH_JWKS_URI`, `DELTA_AUTH_ISSUER` | pathos-auth on localhost | |
| `DELTA_SELF_UPDATE` | `false` (`true` in the image) | daily `yt-dlp -U` |

Public and bot limits: `DELTA_ANON_*` and `DELTA_BOT_*`, see `application.yaml`.

## Run

```sh
./mvnw test          # tools are replaced by scripts in src/test/resources/fake-tools
docker build -t delta-core .
docker run -p 8080:8080 delta-core
```
