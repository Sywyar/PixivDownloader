# URL batch download

If you have a list of work links or IDs, paste them into Batch import individual works on the download page to download them together. Input can mix illustrations, manga, animations and novels. Novels require the `novel` plugin; restricted works require a saved Pixiv cookie containing `PHPSESSID`.

## Steps

1. Open `http://localhost:6999/pixiv-batch-alt.html` and switch to Batch import individual works.
2. Paste the URL or ID list into the text box, one entry per line, and click Fetch information.
3. Check the recognized work types and count.
4. Set Additional filters and Download settings as needed, add the works to the queue and click Start download.
5. When downloading finishes, check the queue results. Completed works, existing-work skips, filter skips and failures are counted separately.

## Working with download Packets

In the new workbench and batch userscripts, works wait in a candidate Packet until you click **Start download**. Add individual works or selections from several pages to the same Packet. Filters, formats, credentials and destinations apply as selected. Sources or settings that require independent execution keep separate Packets within that submission. Queue all saves the source range for the server to discover.

Automatic submission has separate settings for an idle queue and one with active downloads. With the corresponding setting off, new works stay in the candidate list. The preview marks works across all your pending Packets. **Retry failed downloads** retries eligible failures across Packets and reuses matching successful results.

Choose **Clear all download packets** in the queue menu to remove submitted Packets on every page, including queued, paused and finished Packets. Candidate Packets and downloaded files stay in place. The workbench cancels queued and active packets before removing their records. It waits for downloads that are stopping.

Maximum concurrency and the interval between works apply across the manual queue. The server uses new values when starting more work and lets active downloads continue. You can close the page while the server downloads. Reopen the workbench and use **Select a Packet** to check progress. After a server restart, the manual queue stays paused. Check the Packet status, then click **Start download**.

A Packet remembers which entries you chose from the credential library and their order. If you submit a one-time cookie, the server uses an enabled library credential when it can verify that both belong to the same Pixiv account. Otherwise, the cookie stays in memory until the service stops. If a Packet needs credentials after a restart, select a valid cookie, choose **Use selected credentials** on that Packet and resume. Account-specific sources require the same Pixiv account.

Pausing a packet lets downloads in progress finish and stops the server from starting more works. Cancelling interrupts active downloads and marks the remaining works as cancelled. A cancelled packet cannot resume. Retrying processes only failed works.

## Input format

Enter one record per line. The work IDs below are format examples; replace them with actual works:

```text
# Full URLs
https://www.pixiv.net/artworks/12345678
https://www.pixiv.net/novel/show.php?id=87654321

# Numeric IDs (treated as illustrations by default; an optional title may follow)
12345678
12345679 | 作品标题

# Section headers: specify the work type for subsequent numeric IDs
artwork:
11111
22222
novel:
33333
44444 | 小说标题

# OneTab / N-Tab export format
https://www.pixiv.net/artworks/55555 | 标签页标题
```

- Put `artwork:` or `novel:` on its own line. Headers are case-insensitive and accept half-width or full-width colons. Subsequent numeric IDs, including `id | title` entries, are parsed as that type until the next header or the end of input.
- Full links beginning with `https://` are always parsed according to their own link type, regardless of section headers.
- You can paste a `URL | title` list exported from OneTab / N-Tab directly. Links that are not Pixiv work links are skipped automatically.

## Additional filters and download settings

Additional filters supports content rating (All / All ages / R18+ / R-18 / R-18G), AI works (All / Exclude AI / AI only), tags (comma-separated, exact or fuzzy matching, with all tags required), minimum bookmark count, illustration page count, novel word count and work type (Illustration / Manga / Animation). Each work is checked when downloading; works that do not match show a specific skip reason in the queue.

| Download setting | Effect |
| --- | --- |
| Filename template | Use variables such as `{artwork_id}`, `{author_name}` and `{page}`; see [filename template variables](/en/usage-guide#filename-template-variables) |
| Download directory (collection) | Select the local collection to save into |
| Skip downloaded works | Skip immediately when the work is found in download history |
| Check actual directory | Check whether files exist on disk as well as checking history; download again if they are missing |
| Allow deleted works to be downloaded again | Works deleted from the gallery retain a [deletion marker](/en/gallery#delete-works) and are skipped by default; enable this to download them again and clear the marker |
| Auto-bookmark | Bookmark the work through the Pixiv API after downloading; requires a valid cookie |
| Novel format | Save as TXT, HTML or EPUB |

## Download profiles and multiple Cookies

- **Download profiles (administrator only, up to 64)**: save current download settings and additional filters as a profile and switch via the dropdown (profiles exclude Cookies, proxies, download destinations and queues). After switching profiles, works added to a download packet use the current profile. Works already in a packet keep the settings they had when added.
- **State isolation**: current page settings, the profile library and scheduled tasks are stored separately. Editing page parameters does not overwrite a profile unless you explicitly save it in the profile menu, and reloading the page restores only current page settings. Editing or deleting a profile does not alter saved scheduled tasks; applying a profile while editing a scheduled task updates only the draft until saved.
- **Multiple Cookies (administrator only, up to 8)**: select active Cookies and move them up or down to set the preferred and fallback order. The server encrypts the credential store; the page reads only names and statuses (legacy single-Cookie entries are cleared only after storage and read-back verification succeed). Binding saved credentials to a scheduled task copies the candidates at that moment, so later library or page-selection changes require rebinding on the task. If all candidates become unavailable, the queue pauses automatically until you fix the credentials and resume manually.
- **API default cookie (administrator only).** Use the cookie’s **⋯** menu to set or clear the API default. The first cookie you add becomes the default. Clearing it leaves the default unset. Requests that rely on a disabled default fail.

## Troubleshooting and related guides

- **A numeric novel ID is treated as an illustration**: use the full novel URL, or add `novel:` on a separate line above the numeric IDs.
- **Fewer works are recognized than the number of input lines**: check for blank lines, section headers, non-Pixiv links or malformed URLs. Use the preview list as the result.
- **Works are skipped or downloads fail**: inspect the specific reason on the queue entry, confirm that the work is accessible on Pixiv itself, and check the cookie and proxy settings (see [FAQ](/en/faq)).

See [artist batch download](/en/user-download) for a particular artist, [search download](/en/search) for keywords, or [scheduled tasks](/en/scheduled-tasks) for automatic downloads on a schedule.
