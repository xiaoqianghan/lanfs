---
name: verify-lanfs
description: Drive the real LanFS Android app on a disposable headless emulator and prove behavior over its HTTP surface (browse page, /raw, /thumb, /api/*, /llms.txt) and its phone UI (start/stop, port, share mode). Use after changing anything under app/src/main, or when asked to run, check, or prove a LanFS change works on a device rather than only in unit tests.
---

# Verify LanFS

LanFS is an Android app whose user surface is two things: the phone screen (`MainActivity`: share mode, port, 启动服务/停止服务) and the HTTP server it starts, which a LAN browser or agent uses. This skill boots a private emulator, installs the current debug build, starts the server **through the app UI**, forwards it to the Mac, and gives you one helper for every step:

```
.claude/skills/verify-lanfs/scripts/lanfs-verify <command>
```

Below, `V` means that path. Run it from anywhere; it finds the repo itself.

## Isolation

- Runs only on its own AVD `lanfs-verify` (stored in `.verify/avd/`, never in `~/.android/avd`) at serial `emulator-5584`, booted with `-wipe-data`, so every run starts from an empty device.
- Refuses to start if `emulator-5584` already exists and was not started by this helper. It never drives a physical phone or the user's own AVDs (e.g. `lanfs35`).
- One run at a time per checkout (state in `.verify/state/`). To run two checkouts side by side, give the second `LANFS_HOST_PORT=18081`; the emulator serial is fixed, so a second concurrent run in the same machine is refused rather than shared.

## Launch

```
V launch          # 3–6 min cold: create AVD if missing, build debug APK, boot, install, seed, start server
```

What it does, in order: `./gradlew assembleDebug` (via `mise exec`), boots the emulator headless, disables animations, installs `app-debug.apk`, grants all-files access (`appops MANAGE_EXTERNAL_STORAGE allow`) and notifications, pushes the seed tree to `/sdcard/LanfsVerify`, opens the app, taps **全部存储** (`com.lanfs:id/modeAll`) and **启动服务** (`com.lanfs:id/toggle`), waits for the status line `● 运行中`, then `adb forward tcp:18080 tcp:8080`.

Ready means the last line reads `ready: http://127.0.0.1:18080 (run <id>, evidence <dir>)`, and `GET /api/list?path=LanfsVerify` has answered 200. Any failure exits non-zero with the reason; run `V cleanup` before retrying.

The SAF (“指定目录”) mode is not set up by `launch`: it needs the system folder picker. See `features/server-lifecycle.md` for how to drive it by hand.

Seed data (generated once into `.verify/fixtures/`, hashes in `.verify/fixtures/SHA256SUMS`), share-root-relative:

```
LanfsVerify/photos/Dahlia.heic  IMG_2.jpg  IMG_10.jpg  flower.png   (no EXIF capture time)
LanfsVerify/notes/readme.txt     "hello from lanfs verify\n"
LanfsVerify/中文文件.txt           "中文内容\n"
LanfsVerify/big.bin              1 MiB random
```

## Doctor

```
V doctor
```

Read-only checks, one `ok`/`FAIL` line each: active run, emulator process is ours, device booted, **installed APK sha256 equals the local `app-debug.apk`** (catches a stale install after you rebuild), port forward present, app UI says running, `/llms.txt` returns 200. Run it first whenever anything looks off. After changing code, rebuild and reinstall with `V adb install -r app/build/outputs/apk/debug/app-debug.apk` (after `mise exec -- ./gradlew assembleDebug`). The install kills the app and its server, so reopen it with `V adb shell am start -W -n com.lanfs/.app.MainActivity`, tap 启动服务 (`V tap toggle`), and re-run doctor.

## Drive

HTTP (the primary surface):

```
V http <name> <path> [curl args]     # saves <name>.cmd/.headers/.body/.status in the evidence dir, prints the status
V http list   "/api/list?path=LanfsVerify%2Fphotos"
V http range  "/raw?path=LanfsVerify%2Fbig.bin" -H "Range: bytes=0-99"
V http dl     "/raw?path=LanfsVerify%2Fnotes%2Freadme.txt&dl=1"
V http warm   "/api/thumbs/warm?under=LanfsVerify" -X POST
V base-url                           # http://127.0.0.1:18080, for a browser
```

Paths are share-root-relative and URL-encoded (`/` → `%2F`). POSTs carry no body.

For the browse page as a user sees it, open `$(V base-url)/browse?path=LanfsVerify` in a browser (Claude in Chrome) and use the stable handles: breadcrumb `nav.crumbs a`, sort/view links in `div.ctl` (text 名称/时间/大小, 网格/列表), image tiles `a.tile.img`, folder tiles `a.tile`, list table `table.list`, warm button `#warm` with status `#wst` and `#wcancel`, viewer `#viewer` with `#vname`, `#vpos`, `#vopen`, `#vdl`, `#vclose`.

Phone UI (resource ids under `com.lanfs:id/`): `status`, `url`, `error`, `toggle`, `modeTree`, `modeAll`, `rootInfo`, `rootAction`, `port`, `screenOn`.

```
V text status        # current text of a view
V tap toggle         # tap a view by id (finds bounds from a fresh uiautomator dump)
V type 9090          # adb input text into the focused field
V ui <name>          # save the full view hierarchy XML as evidence
V shot <name>        # save a screenshot as evidence
V adb <args>         # raw adb against the verification emulator only
```

To edit the port: `V tap port`, `V adb shell input keyevent KEYCODE_MOVE_END`, then `KEYCODE_DEL` five times, then `V type 9090`.

## Evidence

Everything lands in `.verify/evidence/<run-id>/` (`V evidence-dir` prints it); `.verify/` is git-ignored. `launch` already saves `launch-running.png`.

Proof standards:

- Drive the real user path: the app's own buttons for lifecycle, and real HTTP requests for the server. Never call internal Kotlin, unit-test helpers, or `am startservice` to fake a tap.
- Capture the action and the result: the `.cmd` file holds the request, `.headers`/`.status`/`.body` the response; for UI steps take `V shot` before and after.
- Check side effects, not just status codes: compare downloaded bytes with `.verify/fixtures/SHA256SUMS`, decode thumbnails (`sips -g pixelWidth -g pixelHeight <file>`), confirm the port is actually closed after stop (`curl` fails), confirm warm progress moves in `/api/thumbs/warm`.
- No mocks: the server reads the real emulator filesystem.

## Cleanup

```
V cleanup
```

Removes the port forward, kills the emulator this run started (`adb emu kill`, then its recorded PID; never by process name), and deletes `.verify/state/`. It keeps `.verify/evidence/`, `.verify/fixtures/` and the AVD in `.verify/avd/` (reused by the next launch, wiped at boot). Delete `.verify/avd/` to reclaim its disk space.

## Feature map

`features/README.md` indexes one recipe per user-facing feature. Read it before proving a change, and drive every entry point the matching feature lists.
