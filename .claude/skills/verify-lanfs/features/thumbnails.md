# Thumbnails

The browse grid shows image and video thumbnails (320 px longest side, EXIF orientation or video rotation fixed), the viewer falls back to a 2048 px JPEG preview for formats browsers cannot show (HEIC/DNG), and the user can pre-generate thumbnails for a whole folder in the background.

## Sub-features

- `thumb-grid` returns a JPEG with longest side 320.
- `thumb-large` returns a JPEG with longest side ≤ 2048 for `size=l`, including from HEIC.
- `thumb-video` returns a frame of a video as a JPEG, upright: a portrait clip recorded with a rotation matrix gives a thumbnail taller than wide.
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
- **Video thumbnail.** The seed has no video. Push a portrait clip with a rotation matrix and a WebM (for example with `ffmpeg -display_rotation 270 -i landscape.mp4 -c copy portrait.mp4`, since re-encoding turns the pixels instead) with `V adb push <file> /sdcard/LanfsVerify/videos/`, then `V http t-mp4 "/thumb?path=LanfsVerify%2Fvideos%2Fportrait.mp4"`. 200 JPEG; `sips` shows height 320 and a smaller width. The WebM gives a 320 px wide JPEG. Remove the folder afterwards.
- **Warm from the page.** Open `$(V base-url)/browse?path=LanfsVerify` in a browser, click `#warm`, and capture `#wst` while it changes: `正在查找图片和视频…`, a progress text such as `缩略图 12 / 300` on folders big enough to see it, then `已完成，新生成 N 张`. `#wcancel` is hidden again at the end.
- **Cancel.** Push 300 copies of a seed JPEG to `/sdcard/LanfsVerify/many` (see Gotchas), start `V http warm-many "/api/thumbs/warm?under=LanfsVerify%2Fmany" -X POST`, and within a second `V http cancel /api/thumbs/cancel -X POST`. The response is `"state":"finished"`, `"stop":"cancelled"` with `generated` below `total`, and a later `GET /api/thumbs/warm` shows the same `generated` count. Remove the folder with `V adb shell rm -rf /sdcard/LanfsVerify/many`.

## Gotchas

- Thumbnails are cached per path + size + mtime; a second request is served from cache and cannot prove decoding. Use a fresh launch to prove a decode.
- The seed is too small for cancel to land mid-job: the emulator generates about 200 thumbnails per second, so use at least 300 images. Push a bigger folder (`V adb push <dir> /sdcard/LanfsVerify/many`) when cancel timing matters, and remove it afterwards.
- `/api/thumbs/warm` and `/api/thumbs/cancel` reject a request body (411/413); keep curl's `-X POST` with no `-d`.
