# JSON API

Agents and scripts on the LAN list folders and search recursively as JSON, read the API guide at `/llms.txt`, and get JSON errors.

## Sub-features

- `api-list` lists a folder, folders first, natural name order, images and videos carry `taken`, `width`, `height`, `thumb`, and videos also `duration`.
- `api-search` searches by name, type, ext, time and size with cursor paging.
- `api-errors` returns `{"error":…,"message":…}` for bad paths and parameters.
- `api-llms` serves the plain-text guide.

## How to get to it (user POV)

- `curl http://<phone>:8080/api/list?path=…` and `/api/search?…` from a computer on the LAN.
- `curl http://<phone>:8080/llms.txt`.

## Driving it with lanfs-verify

Preconditions:

- Baseline from README.

- **List seed root.** Run `V http list-root "/api/list?path=LanfsVerify"`. Status 200; the body's entries are `notes`, `photos` (folders first), then `big.bin` and `中文文件.txt`.
- **Natural order and image fields.** Run `V http list-photos "/api/list?path=LanfsVerify%2Fphotos"`. `IMG_2.jpg` comes before `IMG_10.jpg`; each image entry has numeric `width` and `height` and `taken: null` (the seed has no EXIF time). Compare the JPEG sizes with `sips -g pixelWidth -g pixelHeight .verify/fixtures/LanfsVerify/photos/IMG_2.jpg`.
- **Video fields.** The seed has no video; push one (see `thumbnails.md`) and list its folder. An MP4 or MOV entry has `taken` in UTC (`…Z`), `width` and `height` as displayed (a portrait clip with a rotation matrix lists height > width), and `duration` in seconds; compare with `ffprobe -show_entries format=duration:format_tags=creation_time:stream=width,height:stream_side_data=rotation <file>`. A WebM entry has those four fields null and a `thumb` URL.
- **Search by name.** Run `V http search-img "/api/search?under=LanfsVerify&q=IMG"`. Both `IMG_*.jpg` are returned; no `.txt` file is.
- **Search by ext and size.** Run `V http search-big "/api/search?under=LanfsVerify&min_size=1000000"`. Only `big.bin` (plus any image over 1 MB) is returned.
- **Paging.** Run `V http page1 "/api/search?under=LanfsVerify&limit=2"`; take `next_cursor` from the body and run `V http page2 "/api/search?under=LanfsVerify&limit=2&cursor=<it>"`. No entry repeats across pages, and the final page has `next_cursor: null`.
- **Errors.** Run `V http err-missing "/api/list?path=LanfsVerify%2Fnope"` (404, `"error":"not_found"`) and `V http err-escape "/api/list?path=..%2F.."` (403 JSON).
- **Guide.** Run `V http llms /llms.txt`. 200, `text/plain`, mentions `/api/search`.

## Gotchas

- `path`/`under` are share-root-relative; in 全部存储 mode the root is `/sdcard`, so the seed lives under `LanfsVerify`.
- First `time=taken` searches may return short or empty pages with a `next_cursor`; follow it until null instead of asserting on page one.
- `jq` may be missing; `python3 -c 'import json,sys; …' < .verify/evidence/<run>/<name>.body` works everywhere.
