# Search download

Enter keywords in Search mode on the download page. The backend calls Pixiv's search API, and you can filter the results before adding them to the download queue. This searches online Pixiv works, not the local gallery.

?> Searching without a Pixiv cookie may return fewer results. Save a cookie with a valid `PHPSESSID` to include works that require a Pixiv login.

## Steps

1. Open `http://localhost:6999/pixiv-batch.html` and switch to Search mode.
2. Enter search keywords in Chinese, Japanese or English.
3. Choose a search mode, sort order and rating. For a batch search, set the first and last pages and click **Queue all** to have the server search that range.
4. To download particular results, click **Search** to preview them. You can select works across pages and submit them together, or add just the visible works on the filtered page.
5. Click Start download and check the results in the queue.

## Search scope, sorting and filters

| Submode | Fetch scope |
| --- | --- |
| Search mode | Preview starts on page 1. You can browse other result pages. **Queue all** submits the current search page. |
| Batch work fetch mode | Preview or submit the specified range. For a manual download or preview, an end page of `-1` fetches only the starting page. |

Set the minimum delay between adjacent page requests under **Download settings → Minimum page interval (ms)** (for example, `5000` waits at least 5 seconds between page requests; page 1 is requested immediately, and saving a search scheduled task includes this value in its snapshot).

| Sort order | Description |
| --- | --- |
| Newest (`date_d`) | Descending publication time; available to all signed-in accounts |
| Popular (`popular_d`) | Sort by popularity; requires Pixiv Premium. Without permission, use Newest instead and do not treat the returned results as a complete popularity ranking |

Content rating can be All ages, R-18, R-18G or All, subject to the corresponding age settings on your Pixiv account. Once results load, Additional filters can filter the preview page live by excluding AI, minimum bookmark count, tags and page-count range.

## Check results and schedule tasks

Start with one keyword and a small number of pages to check the result, then expand the page range. If results are empty, check keywords, rating, account permissions and additional filters. If searching fails, check whether the cookie has expired and whether the backend proxy connects. A filter skip in the queue does not mean the search request failed.

To save the current search as a scheduled task, set the trigger frequency in the Save as scheduled task card at the bottom of the page. Tasks using Newest sorting with the last page set to `-1` support incremental fetching with a watermark. See [scheduled tasks](/en/scheduled-tasks) for other combinations and limits.
