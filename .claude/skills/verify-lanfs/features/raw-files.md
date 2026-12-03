# Files and downloads

A LAN user opens or downloads any shared file. The server streams the original bytes, supports resumable and seekable reads, and refuses paths outside the share.

## Sub-features

- `raw-get` returns the exact bytes with the right content type.
- `raw-dl` forces a download with `dl=1` (Content-Disposition, Chinese names intact).
- `raw-range` serves `206` partial content; an unsatisfiable range is `416`.
- `raw-cache` returns an `ETag` and answers `If-None-Match` with `304`.
- `raw-head` answers `HEAD` with headers only.
- `raw-escape` refuses `..`, backslashes and control characters with 403.

## How to get to it (user POV)

- Click a non-image file or 下载 on the browse page, or 打开原图 / 下载 in the image viewer.
- `curl http://<phone>:8080/raw?path=…`.

## Driving it with lanfs-verify

Preconditions:

- Baseline from README.

- **Exact bytes.** Run `V http big "/raw?path=LanfsVerify%2Fbig.bin"`. 200; `shasum -a 256 <evidence>/big.body` equals the `./big.bin` line in `.verify/fixtures/SHA256SUMS`.
- **Chinese name download.** Run `V http zh-dl "/raw?path=LanfsVerify%2F%E4%B8%AD%E6%96%87%E6%96%87%E4%BB%B6.txt&dl=1"`. 200; headers contain `Content-Disposition: attachment` with the UTF-8 file name; body is `中文内容`.
- **Range.** Run `V http range "/raw?path=LanfsVerify%2Fbig.bin" -H "Range: bytes=100-199"`. 206, `Content-Range: bytes 100-199/1048576`, body is 100 bytes equal to `dd if=.verify/fixtures/LanfsVerify/big.bin bs=1 skip=100 count=100`.
- **Bad range.** Run `V http range-bad "/raw?path=LanfsVerify%2Fbig.bin" -H "Range: bytes=9999999-"`. 416.
- **ETag.** Read `ETag` from `big.headers`, run `V http etag "/raw?path=LanfsVerify%2Fbig.bin" -H 'If-None-Match: <etag>'`. 304 with an empty body.
- **HEAD.** Run `V http head "/raw?path=LanfsVerify%2Fbig.bin" -I`. 200, `Content-Length: 1048576`.
- **Traversal.** Run `V http esc1 "/raw?path=LanfsVerify%2F..%2F..%2Fdata"` and `V http esc2 "/raw?path=LanfsVerify%5Cnotes"`. Both 403.

## Gotchas

- With `-I` or a 304, the `.body` file is empty by design; assert on the headers.
- The `dl=1` header carries an ASCII fallback (`filename="____.txt"`) plus `filename*=UTF-8''…`; the UTF-8 form is the one to check.
- `/raw` adds `Content-Security-Policy: sandbox`; a shared `.html` file opens without script. That is intended.
- A directory path redirects to `/browse` (302). Use `-L` only when you mean to follow it.
