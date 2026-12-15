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

To add works without starting a download, use `POST /api/download/batches/queue/enqueue` with `core:batches.create`. Set `whenIdle` and `whileDownloading` to `false`. Give each request a unique `submissionId` (UUID). If the source changed or is unavailable, reload `GET /api/schedule/sources` and check the definition against the current entry before retrying.

Check the root of the source's `inputSchemaJson` for `x-packet-items`. For a declared list, send its size before deduplication as `expectedItems`. Without that declaration, omit the count for ordinary submissions. The server accepts the whole definition as one entry and returns `itemCount=0`. Legacy queue imports always require a verified count.

If the response is lost, use the same program key with `core:batches.read` to check `GET /api/download/batches/queue/receipts/{submissionId}`. A 200 returns the current packet and two counts from the original request. `itemCount` includes verified works already in the queue. `added` only counts new entries and can be zero. A 204 means this key has no saved receipt. Retry the same request with the same ID. Changing the definition can cause `409 batch.action-changed`.

`GET /api/download/batches/groups` lists candidates separately from the paged `rows`. Automatic explicit-list packets can share a row. Use its group ID with `GET /api/download/batches/groups/{id}/packets` or `GET /api/download/batches/groups/{id}/items`. The same work can occur in several packets. Match each work's `packetId` to the member in the page's `packets` list for its current run. Outside export mode, `offPageActiveWork` can identify an active work on another page.

Use `POST /api/download/batches/queue/submit` with `core:batches.queue` to submit candidates and start the queue. For a user-confirmed list, send `candidates` with each displayed `id` and its `candidateRevision` as `revision`. Include all pages and set `requireAll` to `true`. Omit the flag for an explicit subset. An empty selection returns `409 batch.action-changed` and leaves a paused queue paused. Use `POST /api/download/batches/queue/start` to start the queue alone.

To export a packet or group, set `exportOrder=true` and `finishedLast=false`, and omit `category`. For a single packet, use `workOrder` to merge `items` and `undiscoveredWorks` when both contain entries. Hidden positions count toward `total`. Advance `offset` by `limit` even on an empty page. Check `exportInfo.revision` and `total` on every page before using the results. If either changes, discard the partial export and start again. Each page reports work status at the time of the read.

For a single packet, keep using its packet ID even if its group grows. To delete a candidate, pass the `candidateRevision` you confirmed as `expectedCandidateRevision` to `DELETE /api/download/batches/{id}` with `core:batches.delete`. Omit this parameter for submitted packets. On `409 batch.action-changed`, reload and confirm the new selection.

Before asking the user to clear or replace all candidates, save the `candidateSnapshot` from the queue or group list you show them. Both operations require `core:batches.delete`. To clear, pass the saved value as `expectedCandidateSnapshot` to `POST /api/download/batches/queue/clear-candidates`. To replace, pass it as `replaceCandidateSnapshot` on the enqueue request with a `submissionId`. If the snapshot is stale, show the updated list and ask again.

To clear submitted packets, save `submittedSnapshot` before confirmation. Send it as `expectedSubmittedSnapshot` to `POST /api/download/batches/queue/clear-submitted` with `core:batches.delete`. This covers all pages for the caller and preserves candidates and downloaded files. HTTP 200 reports the number removed in `cleared`. If any packet is active, the default response is `409 batch.clear-active`.

With permission to cancel all unfinished packets in that selection, add `cancelActive=true` and grant `core:batches.cancel`. On HTTP 202, wait for every UUID in `stopping` to reach `CANCELLED` or `COMPLETED`. Repeat the clear request with the original snapshot and omit `cancelActive`. On `409 batch.action-changed`, refresh and ask again. A later deletion failure (`batch.clear-failed`) leaves accepted cancellations in effect.

Group actions use the corresponding packet permissions. Check `canResume` even on a `QUEUED` row. `POST /api/download/batches/groups/{id}/resume` queues eligible members together. For `POST /api/download/batches/groups/{id}/retry`, use `retryableFailed` to show the number of works eligible for retry. The `failed` count includes failures in cancelled packets. If any retry target needs credentials, `retryableFailed` is zero. A 409 on group resume or retry leaves all members unchanged.

For queue-wide retry, check `attention.retryNeedsCredentials`. When it is true, both `attention.failedWorks` and `attention.failedPackets` are zero. Bind the missing credentials first or retry other packets individually.

For `POST /api/download/batches/queue/retry`, send `Prefer: return=representation` to receive HTTP 200 with counts of submitted packets queued for retry (`applied`) and skipped (`skipped`). Without that header, success returns HTTP 204. Retry requires `core:batches.resume` and the source’s `batchSubmitPermission` for each affected packet. If the response does not confirm that any packet was queued, refresh the list and leave the queue paused.

Before cancelling or deleting a group, save the row’s `memberSnapshot` and confirm the scope with the user. Pass that value as `expectedMembers` to `POST /api/download/batches/groups/{id}/cancel` or `DELETE /api/download/batches/groups/{id}`. Check `applied` and `skipped` after each group action. For a group pause or cancellation, `500 batch.stop-failed` means the server could not save the request and sent no control signals. Refresh before retrying.

A write failure returns `500 batch.resume-failed` for group resume, `500 batch.retry-failed` for group or queue-wide retry, or `500 batch.delete-failed` for group deletion. Refresh the queue and confirm the members again before deleting a group.

If a write fails, the server returns `500 batch.enqueue-failed` for enqueue, `500 batch.submit-failed` for candidate submission or `500 batch.settings-save-failed` for queue settings. If dispatch fails after a successful write, the queue pauses with `pauseReason` set to `FAILURE`. Packets that have yet to start stay queued. Refresh the queue and start it after resolving the problem. Do not resubmit the packets.

Use `PUT /api/download/batches/queue/settings` to change `concurrency`, `intervalMs` or both. Send at least one field. For example, `{"concurrency":7}` changes concurrency and keeps the current interval. The server saves both fields atomically if you supply both. For manual packets, read `GET /api/batch/pacing` and send changed fields to `PUT /api/batch/pacing`. Both `imageDelayMs` and `pageDelayMs` accept nonnegative integers in milliseconds. Set `pageDelayMs` to `null` to use the source default. Scheduled tasks use their own pacing.

The host settings control packet capacity (default 256, maximum 4096) and automatic reclamation (off by default). A program key receives `null` for the global count `capacityUsed`. When enabled, admission can remove successful packets from the same submitter after checking whether another packet still needs their success records.

On `409 batch.preparation-busy`, retry the same request later with the same `submissionId`. On `409 batch.capacity-exceeded`, check `capacity` and `autoReclaim`. Even with automatic reclamation enabled, the server keeps packets whose successful results an unfinished packet may reuse, including during source discovery. On `409 batch.receipt-limit`, the packet identified by `packetId` has reached its own `receiptLimit`. Existing receipts remain available. Skip works already queued. If the packet is a candidate, ask the user before submitting it to make room for new works.

For Pixiv artwork batches, the executor grant is `download-workbench:batches.execute`. Check `needsCredentials` independently of `retryableFailed`. The `codes` list can include past reasons from cancelled members. For members in `SUSPENDED` or `PAUSED` with code `batch.credentials-required`, use `PUT /api/download/batches/groups/{id}/credentials` with `core:batches.credentials` and the selected credential headers. The server skips members whose state or credentials changed during binding. It saves the remaining bindings in one transaction. On `500 batch.credentials-save-failed`, refresh the group before retrying.

Only administrators can migrate an old workbench queue. Read `GET /api/batch/legacy-queue` and submit unfinished works as candidates. Group works by source and send at most 1,000 per list. Follow the `minItems` and `maxItems` constraints on the array identified by `x-packet-items.array`. Check conditional branches. If the limits are unclear, keep those records and continue with other sources.

If the minimum exceeds one, check up to 200 typed work keys at a time with `POST /api/download/batches/queue/membership?forEnqueue=true`. This excludes packets submitted with program keys. Plan the lists before sending the first one. After deduplication, a list with fewer new works than the minimum needs a compatible candidate with enough space. A list of duplicates can still receive a receipt with `added=0`.

Keep the original records unless the receipt’s `itemCount` matches the positive `expectedItems` you sent. If a response is lost, look up the same `submissionId` before regrouping. For each verified list, send its keys and the current `fingerprint` to `POST /api/batch/legacy-queue/remove`. Use the returned fingerprint for the next removal. On a conflict or a lost removal response, reload the remaining entries. Discarding the whole queue requires the user’s explicit choice.

Library credential IDs keep their submission order. At execution the server reads their current values. Unless it matches a verified library account, a one-time credential stays in memory only. The packet keeps it while paused and releases it on completion or cancellation. To control one work, send its `workType` and `id` to `POST /api/download/batches/{id}/items/{action}` with `core:batches.items`. Check the catalog for actions, state requirements and path-resolution options. To follow changes, read the event stream at `GET /api/download/batches/events`. Reload the visible page on a `reset` event.
