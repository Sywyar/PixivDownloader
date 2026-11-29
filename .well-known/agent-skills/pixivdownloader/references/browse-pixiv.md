# Browse Pixiv

The `pixiv-content` plugin reads Pixiv through the instance without creating download tasks. Every operation is a `GET` under `/api/pixiv-content/`. Parameters and response fields are in the catalog:

```bash
jq '.paths | with_entries(select(.key | startswith("/api/pixiv-content/")))' pixiv-openapi.json
```

## Operations and permissions

Artworks, creators and discovery need `pixiv-content:metadata.read`:

- `GET /api/pixiv-content/search` searches artworks by keyword.
- `GET /api/pixiv-content/rankings` reads one page of a ranking.
- `GET /api/pixiv-content/discover` and `GET /api/pixiv-content/latest` list recommended and new works.
- `GET /api/pixiv-content/tags/suggest`, `GET /api/pixiv-content/tags/search` and `GET /api/pixiv-content/search/users-and-tags` look up tags and creators.
- `GET /api/pixiv-content/artworks/{id}` returns one work, including its pages and image paths. `GET /api/pixiv-content/artworks/{id}/related`, `GET /api/pixiv-content/artworks/{id}/comments` and `GET /api/pixiv-content/artworks/{id}/comments/{commentId}/replies` read related works and comments.
- `GET /api/pixiv-content/users/{id}` reads a creator. `GET /api/pixiv-content/users/{id}/artworks`, `GET /api/pixiv-content/users/{id}/series`, `GET /api/pixiv-content/users/{id}/bookmarks` and `GET /api/pixiv-content/users/{id}/collections` list their works, series, public bookmarks and collections. `GET /api/pixiv-content/users/search` finds creators.
- `GET /api/pixiv-content/series/{id}` reads a manga series. `GET /api/pixiv-content/collections/search` and `GET /api/pixiv-content/collections/{collectionId}/works` search and read collections.

Novels need `pixiv-content:novel.read`:

- `GET /api/pixiv-content/novels/search`, `GET /api/pixiv-content/novels/rankings` and `GET /api/pixiv-content/novel-series/search` search and rank novels.
- `GET /api/pixiv-content/novels/{id}` returns the text with Pixiv page, chapter and image markers. `GET /api/pixiv-content/novels/{id}/related`, `GET /api/pixiv-content/novels/{id}/comments` and `GET /api/pixiv-content/novels/{id}/comments/{commentId}/replies` read related novels and comments.
- `GET /api/pixiv-content/users/{id}/novels` lists a creator's novels. `GET /api/pixiv-content/novel-series/{id}` lists a series in reading order.

Images need `pixiv-content:image.read`:

- `GET /api/pixiv-content/artworks/{id}/pages/{pageIndex}/image` streams one page. `pageIndex` starts at 0. Use `size=preview` (the default) or `size=original`.
- `GET /api/pixiv-content/users/{id}/avatar`, `GET /api/pixiv-content/novels/{id}/cover` and `GET /api/pixiv-content/novels/{id}/images/{imageId}` stream avatars, covers and novel illustrations.

Ugoira animations need `pixiv-content:animation.read`. `GET /api/pixiv-content/artworks/{id}/animation` streams a looping `image/apng`. Only works whose details include `animationPath` have one.

The account's own feed needs `pixiv-content:personal.read` and a [Pixiv account](../SKILL.md#choose-the-pixiv-account):

- `GET /api/pixiv-content/me` checks which account is in use.
- `GET /api/pixiv-content/me/bookmarks` and `GET /api/pixiv-content/me/bookmark-tags` read the account's bookmarks. `rest=show` reads public bookmarks and `rest=hide` reads private ones.
- `GET /api/pixiv-content/me/follow-latest`, `GET /api/pixiv-content/me/following`, `GET /api/pixiv-content/me/recommendations` and `GET /api/pixiv-content/me/watchlist` read the feed, followed creators, recommendations and watch list.
- `GET /api/pixiv-content/me/collections` and `GET /api/pixiv-content/me/collections/{collectionId}/works` read the account's collections.

## Paging and other conventions

- `page` starts at 1 for searches, rankings and lists.
- Rankings take a `mode` such as `daily`, `weekly` or `monthly`. Omit `date` for the latest published edition. Restricted modes require an eligible account. A missing credential returns `400 ACQUISITION_CREDENTIAL_REQUIRED`.
- Artwork and novel rankings skip hidden works and preserve Pixiv's original `rank`. Gaps and short pages can occur with a signed-in account. Read `hasNext` for pagination. If the task needs a fuller view, check the account's browsing and display settings and compare the same `rankingDate`, mode, and page.
- Searches with `mode=r18` can return all-ages works or no results when anonymous or when the account hides age-restricted works. Check `xRestrict` on each returned work.
- `GET /api/pixiv-content/discover`, `GET /api/pixiv-content/tags/suggest` and `GET /api/pixiv-content/tags/search` always query Pixiv anonymously. In `GET /api/pixiv-content/search/users-and-tags`, only the user search uses the chosen account.
- `GET /api/pixiv-content/latest` requests `r18=false`, including when a Cookie is supplied.
- `xRestrict` values 0, 1 and 2 mean all ages, R-18 and R-18G.
- Image and animation responses are binary. Save them to a file instead of printing them.

## Errors from Pixiv

| Response | Meaning |
| --- | --- |
| `404 PIXIV_CONTENT_NOT_FOUND` | The work, creator or series does not exist or is not visible. |
| `403 PIXIV_ACCESS_DENIED` | Pixiv refused the request. If the operation accepts a credential, use an account that can see the resource. For an operation that always runs anonymously, report the refusal. |
| `403 PIXIV_PREMIUM_REQUIRED` | Filtering by bookmark count needs a Pixiv Premium account. |
| `422 PIXIV_TAG_SEARCH_TOO_BROAD` | A tag filter on a creator's works matches too many works. Use a narrower tag or one tag at a time. |
| `410 PIXIV_RECOMMENDATION_EXPIRED` | The recommendation cursor expired. Start again from the first batch. |
| `429 PIXIV_RATE_LIMITED` | Stop and report. Do not retry in a loop. |
| `503 PIXIV_ANIMATION_BUSY` | Try the animation again later. |
| `502 PIXIV_UNAVAILABLE`, `PIXIV_RESPONSE_INVALID`, `PIXIV_RESPONSE_TOO_LARGE` | Pixiv could not be reached or returned an unusable response. |
