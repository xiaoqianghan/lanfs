# LanFS verification map

The maintained source for verifying LanFS as its users see it. Read this index, then use the matching feature file as the recipe. `V` is `.claude/skills/verify-lanfs/scripts/lanfs-verify`.

## Baseline preconditions

- `V launch` has finished with `ready: http://127.0.0.1:18080`, and `V doctor` prints only `ok` lines.
- The share mode is 全部存储, the device port is 8080, and the seed tree is at `LanfsVerify/` (see SKILL.md).
- Never drive an emulator or phone this run did not start.

## Driving conventions

- Start each recipe from the baseline. Restore any changed state (port, share mode, running/stopped) before the next recipe.
- HTTP steps go through `V http <name> <path>` so request and response are saved. Browser steps use `$(V base-url)` and the handles listed in SKILL.md.
- Phone steps use `V tap <id>` and `V text <id>` with ids under `com.lanfs:id/`, never screen coordinates.

## Proof and skip reporting

- Capture the action and the resulting state: `.cmd` + `.headers` + `.body` for HTTP, a `V shot` before and after for UI.
- Check side effects: byte hashes against `.verify/fixtures/SHA256SUMS`, decoded image sizes, a closed port after stop.
- Name the feature ID and entry point with every artifact.
- Report an entry point you could not reach, with the command and the unmet precondition. Do not report it verified through another path.

## Features

- [Server lifecycle](./server-lifecycle.md): start and stop from the app and the notification, port validation and port-in-use error, share modes.
- [JSON API](./json-api.md): `/api/list`, `/api/search`, error JSON, `/llms.txt`.
- [Files and downloads](./raw-files.md): `/raw` streaming, Range, ETag/304, HEAD, `dl=1`, path traversal refusal.
- [Thumbnails](./thumbnails.md): `/thumb` grid and large previews, HEIC preview, pre-generation (warm and cancel).
- [Browse page](./browse-page.md): the HTML directory page, sorting, grid/list views, image viewer.
