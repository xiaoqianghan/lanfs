# Thumbnails

The browse grid shows image thumbnails (320 px longest side, EXIF orientation fixed), the viewer falls back to a 2048 px JPEG preview for formats browsers cannot show (HEIC/DNG), and the user can pre-generate thumbnails for a whole folder in the background.

## Sub-features

- `thumb-grid` returns a JPEG with longest side 320.
- `thumb-large` returns a JPEG with longest side ≤ 2048 for `size=l`, including from HEIC.
- `thumb-warm` starts a background pre-generation job and reports progress and result.
- `thumb-cancel` cancels a running job.

## How to get to it (user POV)

- Open a folder with images in grid view; open an image in the viewer.
- Click 预生成缩略图 (`#warm`) in the browse toolbar; watch `#wst`; click 取消 (`#wcancel`).
- `curl` the `/thumb` and `/api/thumbs/*` endpoints.

## Driving it with lanfs-verify

Preconditions:

- Baseline from README; for `thumb-warm` start from a fresh launch so the cache is empty.

- **Grid thumbnail.** Run `V http t-jpg "/thumb?path=LanfsVerify%2Fphotos%2FIMG_2.jpg"`. 200, `Content-Type: image/jpeg`; `sips -g pixelWidth -g pixelHeight <evidence>/t-jpg.body` has a longest side of 320.
- **HEIC grid and large preview.** Run `V http t-heic "/thumb?path=LanfsVerify%2Fphotos%2FDahlia.heic"` and `V http t-heic-l "/thumb?path=LanfsVerify%2Fphotos%2FDahlia.heic&size=l"`. Both 200 JPEGs; the large one's longest side is the original's or 2048, whichever is smaller.
- **Warm.** Run `V http warm "/api/thumbs/warm?under=LanfsVerify" -X POST`. 202 and a JSON status. Poll `V http warm-state /api/thumbs/warm` until `state` is `finished`; its result counts the four seed images as generated or skipped.
- **Warm from the page.** Open `$(V base-url)/browse?path=LanfsVerify` in a browser, click `#warm`, and capture `#wst` while it changes to a finished text such as 已完成.
- **Cancel.** Start a warm on the whole share (`V http warm-all "/api/thumbs/warm?under=" -X POST`), then `V http cancel /api/thumbs/cancel -X POST`. The returned state is `finished` with a cancelled reason, or `idle` if it had already finished (report which).

## Gotchas

- Thumbnails are cached per path + size + mtime; a second request is served from cache and cannot prove decoding. Use a fresh launch to prove a decode.
- The seed is too small for cancel to land reliably mid-job. Push a bigger folder (`V adb push <dir> /sdcard/LanfsVerify/many`) when cancel timing matters, and remove it afterwards.
- `/api/thumbs/warm` and `/api/thumbs/cancel` reject a request body (411/413); keep curl's `-X POST` with no `-d`.
