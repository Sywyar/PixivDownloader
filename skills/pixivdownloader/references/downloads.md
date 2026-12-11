# Download works

A download is an asynchronous task. Submitting it only gets a receipt. Poll the task until it reaches a final phase, then confirm the work in the library.

## Submit a task

`POST /api/download/tasks` needs `core:downloads.create`:

```bash
curl -sS -X POST "$BASE/api/download/tasks" \
  -H "Authorization: Bearer $PIXIV_PROGRAM_KEY" \
  -H "Content-Type: application/json" \
  -d '{"requestId":"<new UUID>","workType":"artwork","workId":"<Pixiv work ID>","options":{}}'
```

- `requestId`: generate a new UUID for each new task. When you retry the same request, send the same `requestId`; the receipt then reports `"duplicate": true` instead of creating a second task.
- `workType`: `artwork` covers illustrations, manga and ugoira and comes from the `download-workbench` plugin. `novel` comes from the `novel` plugin. The catalog's top-level `x-download-submissions` lists the types enabled on this instance with each type's permission and input schema: `jq '.["x-download-submissions"]' pixiv-openapi.json`.
- `workId`: the Pixiv work ID as a string, such as `"42"`.
- `options`: string values only, such as `"false"` or `"80"`. Omit an option to use the instance's settings. For `artwork`, omit `pages` to download the whole work; `"0,2"` downloads the first and third pages. Novels are saved as `txt` by default, or `html` or `epub`, and do not accept `pages`.

The response is `202 Accepted` with a `Location` header and a receipt:

```json
{"duplicate": false,
 "task": {"attempt": {"attemptId": "47925123-6ab8-4cb8-ba11-253cdd091a00", "workType": "artwork", "workId": "42"},
          "queueType": "illust", "title": "Example", "phase": "QUEUED", "updatedAt": "2026-11-22T07:36:13Z",
          "revision": 4, "failureReason": null, "progress": null, "outputPath": "/downloads/42"}}
```

`task.attempt.attemptId` is the task ID. `202` means the task was accepted, not that the work was downloaded.

| Response | Meaning |
| --- | --- |
| `400 DOWNLOAD_TASK_INVALID` | The body is not valid. Check it against the operation's schema. |
| `400 DOWNLOAD_TASK_UNSUPPORTED_WORK_TYPE` | The type is not enabled on this instance. No task was created. |
| `404 WORK_NOT_FOUND` | Pixiv could not find the work with the account used, or anonymously if none was used. Check the account before you report the work as missing. The attempt appears as `FAILED` in the task list. |
| `409 DOWNLOAD_TASK_CONFLICT` | The `requestId` was already used with different content. |
| `413 DOWNLOAD_TASK_INVALID` | The body is larger than 128 KiB. |
| `422 DOWNLOAD_TASK_REJECTED` | An option is not acceptable for this work, such as an invalid page selection. The attempt appears as `FAILED` in the task list. |
| `503 DOWNLOAD_TASK_UNAVAILABLE`, `DOWNLOAD_TASK_CAPACITY_EXCEEDED` | Downloads are unavailable or task capacity is reached. Wait, then send the identical request with the same `requestId`. |

## Choose the account for a download

A download uses the [Pixiv account](../SKILL.md#choose-the-pixiv-account) resolved at submission. Use an account that can view restricted works or perform the `bookmark` action. An anonymous lookup can return `404 WORK_NOT_FOUND` for a restricted work. An otherwise successful anonymous download skips `bookmark`. For an idempotent retry, keep the same explicit credential or continue using the API default if that was how the original submission selected its credential. To submit a new attempt with a different account, use a new `requestId`.

## Follow the task

`GET /api/download/tasks/{taskId}` needs `core:downloads.read`. Poll every 2 seconds. While `revision` stays the same, lengthen the interval step by step up to 10 seconds, and go back to 2 seconds after it changes. Honor `Retry-After` when present.

`phase` moves through `ACCEPTED`, `QUEUED` and `STARTED`. Stop polling when it is `COMPLETED`, `FAILED` or `CANCELLED`. While the task runs, `progress` may give a `unit` with `completed` and `total` counts. After `FAILED`, `failureReason` gives the reason.

- `GET /api/download/tasks` returns a snapshot of the tasks this key can see, with a process `epoch`. The epoch changes when the instance restarts.
- `GET /api/download/tasks/history` pages through finished tasks, including those from before a restart. Omit `beforeTime` and `beforeId` for the first page. To continue, send both values exactly as the previous page returned them.

Tasks belong to the key that submitted them. Another key gets `404 DOWNLOAD_TASK_NOT_FOUND`, the same response as an unknown task ID.

## Cancel a task

`POST /api/download/tasks/{taskId}/cancel` needs `core:downloads.cancel`. Ask the user first. `REQUESTED` means cancellation was requested, `TERMINAL` means the task had already ended, and `409` means the task cannot be cancelled right now. A request is not the end of the task: keep polling until the phase is final, because the task may finish before the cancellation takes effect.

## Confirm the result

`COMPLETED` means the task finished. To confirm that the work is in the library, see [library.md](library.md):

- Illustrations: `GET /api/library/artworks/{artworkId}` returns the download record. An empty `400` means there is no record.
- Novels: `GET /api/gallery/novel/{novelId}` returns the saved novel.

## Many works at once

Use `POST /api/download/batches` to submit a Packet to the backend queue. To download an entire source, submit its definition once. The server discovers the works. To send selected works, choose the work type's explicit-list source and follow its input schema. Agree on the scope with the user before submitting.

1. Read `GET /api/schedule/sources` with `core:schedule.sources.read`. Use the source type, activation token and definition schema from the same entry.
2. Submit the name, source type, activation token and definition with `core:batches.create`. The key also needs the source and work executor plugins' `batches.execute` grants. Save the UUID and `Location` from the 202 receipt. For an explicit selection, the queue admits only works that are still available to add. If all are already queued for this key, the receipt identifies an existing Packet. A 409 with `batch.work-in-candidate` means a candidate already holds a requested work.
3. Read `GET /api/download/batches` with `core:batches.read` for queue status and the first page of this key's Packets. Read `Location` for one Packet and append `/items?offset=0&limit=100` to inspect individual works. Read `items` and `undiscoveredWorks` together for a submitted Packet. The latter lists selected works still awaiting discovery. Candidate packets list their selections in `candidateWorks`. A Packet keeps the submitted download options. Queue concurrency and the interval between works apply to all Packets.
4. After a server restart the queue waits for an explicit start. If the user authorizes starting **all** queued Packets, use `POST /api/download/batches/queue/start` with `core:batches.queue`. Starting the queue and resuming a paused Packet are separate operations. A Packet suspended with `batch.credentials-required` needs credentials before it can resume.
5. Pausing a Packet lets works that are already downloading finish. Cancelling interrupts them and marks every unfinished work cancelled. A cancelled Packet stays cancelled and can only be deleted, so ask the user before cancelling. `retry` reruns failed works only. A work waiting for a decision is resolved first and then resumed. `attention` in the queue response counts failed works and paused or blocked Packets across all pages. Use it to tell the user what still needs handling.

Use `GET /api/download/batches/groups` to page by display row. Automatic explicit-list packets can share a row. Use its group ID with `GET /api/download/batches/groups/{id}/packets` or `GET /api/download/batches/groups/{id}/items`. Each work carries its own `packetId` for single-work actions. Match it to the member in the page’s `packets` list for its current run. The page also identifies active work outside the visible range. Set `exportOrder=true` for stable export positions. Group pause, resume, cancel, retry and delete use the same permissions as the corresponding packet actions. Check `applied` and `skipped` in the response.

Set `concurrency` and `intervalMs` together with `PUT /api/download/batches/queue/settings`. For manual packets, read `GET /api/batch/pacing` and send changed fields to `PUT /api/batch/pacing`. Both `imageDelayMs` and `pageDelayMs` accept nonnegative integers in milliseconds. Set `pageDelayMs` to `null` to use the source default. Scheduled tasks use their own pacing.

The host settings control packet capacity (default 256, maximum 4096) and automatic reclamation (off by default). A program key receives `null` for the global count `capacityUsed`. When enabled, admission can remove successful packets from the same submitter after checking whether another packet still needs their success records.

For Pixiv artwork batches, the executor grant is `download-workbench:batches.execute`. To replace missing credentials across a group, use `PUT /api/download/batches/groups/{id}/credentials` with `core:batches.credentials` and the selected credential headers.

Administrators migrating an old workbench queue can read `GET /api/batch/legacy-queue`. Submit accepted entries as candidates before removing their keys with `POST /api/batch/legacy-queue/remove`. Use the fingerprint of the page you read. On a conflict, read it again. Discarding the whole queue requires the user's explicit choice.

Library credential IDs keep their submission order. At execution the server reads their current values. A supplied one-time credential stays in memory unless it can be matched to a verified library account. To control one work, send its `workType` and `id` to `POST /api/download/batches/{id}/items/{action}` with `core:batches.items`. Check the catalog for actions, state requirements and path-resolution options. To follow changes, read the event stream at `GET /api/download/batches/events`. Reload the visible page on a `reset` event.
