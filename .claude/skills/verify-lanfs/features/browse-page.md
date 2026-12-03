# Browse page

A LAN user opens the phone's address in a desktop browser, walks folders with breadcrumbs, sorts by name/time/size, switches grid and list views, and opens images in a built-in viewer.

## Sub-features

- `browse-root` `/` redirects to `/browse`, which lists the share root.
- `browse-crumbs` breadcrumbs and 上级目录 navigate up.
- `browse-sort` 名称/时间/大小 sort; clicking the active one flips the order.
- `browse-view` 网格 shows thumbnails, 列表 shows a table with 下载 links.
- `browse-viewer` clicking an image opens `#viewer`; ←/→ page, Esc closes.

## How to get to it (user POV)

- Open `http://<phone>:8080` in a browser and click around.

## Driving it with lanfs-verify

Preconditions:

- Baseline from README. A browser that can reach `$(V base-url)` (Claude in Chrome on this Mac).

- **Redirect.** Run `V http root /`. 302 with `Location: /browse`.
- **Folder page.** Run `V http browse "/browse?path=LanfsVerify%2Fphotos"`. 200 HTML containing four `a class="tile img"` tiles, `IMG_2.jpg` before `IMG_10.jpg`.
- **Sort by size, descending.** Run `V http sort "/browse?path=LanfsVerify&sort=size&order=desc&view=list"`. In `table.list`, `big.bin` is the first file row.
- **Breadcrumbs in a browser.** Open `$(V base-url)/browse?path=LanfsVerify%2Fphotos`, click the `LanfsVerify` link in `nav.crumbs`. The URL becomes `path=LanfsVerify` and the folder tiles `notes` and `photos` show.
- **Viewer.** Click the `IMG_2.jpg` tile. `#viewer` becomes visible, `#vname` reads `IMG_2.jpg`, `#vpos` shows its position; press ArrowRight and `#vname` changes; press Escape and `#viewer` is hidden. Take a screenshot with the viewer open.
- **HEIC in the viewer.** Open `Dahlia.heic`. The viewer image source is a `/thumb?…&size=l` URL, while `#vdl` still points at `/raw?…&dl=1`.

## Gotchas

- Claude in Chrome redacts URLs with query strings from `javascript_tool` results. Assert on booleans (`src.startsWith('/thumb?')`, `href.endsWith('dl=1')`) instead of returning the URL.
- Sorting puts folders first in every order; “first row” assertions are about the first file row.

- Ctrl/⌘-click on a tile opens the raw image in a new tab instead of the viewer; use a plain click.
- Thumbnails are lazy-loaded; scroll the tile into view before asserting it loaded.
- The page is static HTML with a small script; there is no client router, so every navigation is a full page load.
