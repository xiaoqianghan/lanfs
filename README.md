# LanFS：局域网 HTTP 文件与图片服务

一个自用的 Android 应用。它把手机上的指定目录或整个内部存储，以 HTTP 服务的形式开放给同一局域网内的电脑浏览器：可以浏览目录、查看图片缩略图和原图、复制或下载文件。

## 使用方法

1. 安装 APK：`./gradlew installDebug`（或 `adb install -r app/build/outputs/apk/debug/app-debug.apk`）。
2. 打开 LanFS，选择共享范围：
   - **指定目录**（默认）：点击“选择目录…”，在系统选择器中选中一个文件夹（例如 `DCIM`），再点“使用此文件夹 → 允许”。授权会一直保留。
   - **全部存储**：点击“去授权…”，在系统设置中开启“允许管理所有文件”（Android 11+）。Android 8–10 会弹出普通的存储权限请求。
3. 按需修改端口（默认 `8080`，范围 1024–65535），然后点击 **启动服务**。
4. 在电脑浏览器中打开界面上显示的地址，例如 `http://192.168.1.50:8080`。点击地址即可复制。
5. 用完后点击 **停止服务**，或点击通知栏里的“停止”。端口会立即释放。

### 网页端

- 顶部是面包屑导航；可以按名称（自然排序，`IMG_2` 排在 `IMG_10` 前面）、时间、大小排序；再次点击当前排序项会切换升序或降序。
- **网格**视图：图片显示缩略图，文件夹和其他文件显示图标。**列表**视图：显示名称、类型、大小、修改时间和下载链接。
- 点击图片会打开内置查看器：方向键 ← → 翻页，Esc 关闭；可以“打开原图”或“下载”。在原图上右键即可“复制图像”或“存储图像为…”。按住 Ctrl/⌘ 点击会直接在新标签页打开原图。
- HEIC/HEIF/DNG 等浏览器无法显示的格式，查看器会改用手机端生成的 2048px JPEG 预览；“下载”拿到的仍然是原文件。

## HTTP 接口

| 接口 | 说明 |
| --- | --- |
| `GET /` | 302 重定向到 `/browse` |
| `GET /browse?path=&sort=name\|time\|size&order=asc\|desc&view=grid\|list` | 目录页面（HTML） |
| `GET /raw?path=[&dl=1]` | 以流式方式返回原始文件；支持 `Range`（视频可拖动进度）、`ETag`/304、`HEAD`；`dl=1` 时强制下载 |
| `GET /thumb?path=[&size=l]` | JPEG 缩略图（最长边 320px，已按 EXIF 方向矫正，带磁盘缓存）；`size=l` 返回 2048px 预览 |
| `GET /api/list?path=` | 列出一个目录，返回 JSON；文件夹在前，按名称自然排序 |
| `GET /api/search?q=&under=&type=&ext=&after=&before=&min_size=&max_size=&limit=&cursor=` | 递归搜索，返回 JSON；可按文件名关键词、类型、扩展名、修改时间和大小过滤，用 `cursor` 分页 |
| `POST /api/thumbs/warm?under=` | 在后台为 `under` 目录（含子目录）中的全部图片预生成网格缩略图，立即返回 202 和任务状态 JSON |
| `GET /api/thumbs/warm` | 预生成任务的状态 JSON：`idle`、`running`（含进度）或 `finished`（含结果和结束原因） |
| `POST /api/thumbs/cancel` | 取消预生成任务，返回任务状态 JSON |
| `GET /llms.txt` | 写给 AI Agent 的接口说明（纯文本，英文） |

`path` 是相对于共享根目录的路径，需要 URL 编码，例如 `DCIM%2FCamera`。POST 请求不能带请求体（带了会返回 411 或 413），参数一律放在查询字符串里。

### 给 AI Agent 使用

让电脑上的 AI Agent 先读取 `/llms.txt`，例如 `http://192.168.1.50:8080/llms.txt`。这份文档列出了全部接口和参数、条目的 JSON 格式、错误码和分页方式，并附有 `curl` 示例。Agent 用 `/api/list` 和 `/api/search` 获取 JSON，不需要解析 HTML 页面；下载文件仍然使用 `/raw`。

`/api/*` 的错误也是 JSON，格式为 `{"error":"not_found","message":"…"}`。一次搜索最多扫描 20 万个条目，超过时返回 `"truncated":true`，此时应缩小 `under` 范围或增加过滤条件。

## 设计要点

- **路径安全**：`RelPath.parse` 会拒绝 `..`、反斜杠和控制字符（返回 403）；`FileStorage` 还会比对规范路径，防止通过符号链接跳出根目录；SAF 模式下路径只能从授权目录逐级解析。
- **流式传输**：文件以 64KB 缓冲块写出，不会整体读入内存。实测 50MB 文件的 MD5 一致。
- **缩略图**：先用 `inSampleSize` 降采样解码，然后按 EXIF 方向旋转，再编码为 JPEG。最多同时生成 2 张，结果按“路径 + 大小 + 修改时间”缓存在应用缓存目录（缩略图 1GB + 大图预览 96MB，合计约 1.1GB；超出上限时删除最早生成的文件，直到只剩上限的 3/4）。解码失败的图片会被记住，不再重复尝试；读取文件时出现的异常（例如 SAF 偶发错误）不会被记住，下次请求会重试。
- **预生成缩略图**：只生成网格缩略图，不生成大图预览。任务在一个后台线程里逐张生成，按修改时间从新到旧；缩略图缓存用到上限的 3/4（即清理后保留的量）就停止，所以不会把自己刚生成的缩略图挤出缓存。任务不记录进度，重新运行会重新扫描，已有缩略图的图片直接跳过。
- **运行方式**：服务运行在前台服务（带通知）中，同时持有 Wi-Fi 锁和 CPU 唤醒锁，因此切到后台或息屏后电脑端仍然可以访问。它不会自动重启，也不会开机自启；停止后立即释放所有锁和端口。
- **无鉴权**：网页端没有任何密码，请只在可信局域网中使用，用完即停。`/raw` 返回的文件带有 `Content-Security-Policy: sandbox`，避免共享目录里的 HTML 文件在本站点下执行脚本。

## 构建与测试

需要 JDK 17 和 Android SDK（platform 35）。JDK 由 [mise](https://mise.jdx.dev) 管理，配置见 `mise.toml`；Android SDK 默认位于 `~/Library/Android/sdk`，可以通过 Android Studio 安装。

```sh
mise trust && mise install           # 首次：安装 JDK 17（Temurin）
./gradlew testDebugUnitTest assembleDebug
./gradlew installDebug               # 构建并通过 adb 安装到已连接的手机
```

进入项目目录后，mise 会自动设置 `JAVA_HOME`、`ANDROID_HOME`，并把 `platform-tools` 加入 `PATH`，因此可以直接使用 `adb`。小米/HyperOS 设备除了开启“USB 调试”，还要在开发者选项中开启“USB 安装”，否则安装时会报 `INSTALL_FAILED_USER_RESTRICTED`。

单元测试（53 个，纯 JVM）通过 `LanServer`（与 App 相同的组装）在本机随机端口上启动真实的 HTTP 服务器，并对临时目录进行测试。覆盖范围包括：启动和停止的生命周期（停止后端口不可连接、可重新绑定）、端口占用时抛出 `BindException`、目录列举与子目录跳转、各种路径穿越写法、Range、416、304、HEAD、下载头、中文文件名、缩略图缓存与失效、缓存上限、大图预览（含 HEIC/DNG 查看器入口）、临时错误重试、keep-alive、拒绝带请求体的 POST、8 路并发下载，JSON 接口（目录列举、搜索的各项过滤、游标分页、扫描上限、参数错误）和 `/llms.txt`，以及缩略图预生成（从新到旧、缓存满时停止、取消、重跑不重复生成）。测试数量可用 `grep -r '@Test' app/src/test | wc -l` 核对。

## 已在模拟器上验证（Android 15，arm64）

- 两种共享模式（全部存储 / SAF 选择 DCIM）都能浏览、下载和生成缩略图；越界路径返回 403；SAF 模式下无法访问授权目录以外的内容。
- EXIF Orientation=6 的 4000×3000 照片生成的缩略图为 240×320，方向正确；PNG、WebP 和中文文件名都正常。
- 停止服务后端口立即释放；端口被占用时，界面提示“端口 9090 已被占用”。
- 应用切到后台并息屏 20 秒后，电脑端请求仍然返回 200。

## 已知限制

- 只有 IPv4 地址显示。网络切换（例如更换 Wi-Fi）后，界面上的地址不会自动刷新，需要重启服务。
- 视频文件没有缩略图，只显示扩展名图标。不过 `/raw` 支持 Range，浏览器能直接播放 MP4/WebM。
- HEIC 缩略图依赖系统解码器（Android 9+）。
- “全部存储”模式受 Android 分区存储限制，`Android/data`、`Android/obb` 无法访问。
- 仅支持只读访问：不支持上传、删除或重命名。
- 通知栏的“停止”按钮在代码中与应用内的停止走同一条路径，但这次没有在模拟器上点击过它来验证。
