# Server lifecycle

The user picks what to share and which port to use on the phone, starts the server, sees the LAN address, and stops it from the app or the notification; the port is released at once.

## Sub-features

- `life-start` starts the server and shows `● 运行中 · 共享“…”` plus the URL.
- `life-stop-app` stops from the 停止服务 button; the port closes.
- `life-stop-notif` stops from the notification's 停止 action.
- `life-port-invalid` rejects a port outside 1024–65535 with an inline error.
- `life-port-busy` reports `端口 N 已被占用，请更换端口后重试` when the port is taken.
- `life-mode-all` shares all storage after all-files access is granted.
- `life-mode-tree` shares only a folder chosen in the system picker (SAF).

## How to get to it (user POV)

- Open LanFS, choose 共享范围, set 端口, tap 启动服务 / 停止服务.
- Pull down the notification shade and tap 停止 on “LanFS 文件服务运行中”.

## Driving it with lanfs-verify

Preconditions:

- Baseline from README; the server is running on device port 8080.

- **Start state.** Read the status. Run `V text status` and `V text url`. Status starts with `● 运行中`; url lists `http://<ip>:8080`.
- **Stop in app.** Tap 停止服务. Run `V shot stop-before`, `V tap toggle`, `V text status`, `V shot stop-after`. Status is `● 已停止` and `curl -s -m 3 $(V base-url)/llms.txt` fails to connect (the forward is still there, the device port is closed).
- **Invalid port.** Clear the port field and type `80` (see SKILL.md for editing), tap `toggle`. `V text error` is `端口需为 1024–65535 之间的数字`; status stays `● 已停止`.
- **Port in use.** Occupy 9090 on the device: `V adb shell "nohup nc -l -p 9090 >/dev/null 2>&1 &"`. Set the port to 9090 and tap `toggle`. `V text error` reads `端口 9090 已被占用，请更换端口后重试`. Free it with `V adb shell 'kill $(pidof nc)'` (toybox `pkill -f` rejects the `-p` in the pattern).
- **Restart on 8080.** Set the port back to `8080`, tap `toggle`. Status returns to `● 运行中`; `V http relaunch /llms.txt` is 200.
- **Stop from notification.** Run `V adb shell cmd statusbar expand-notifications`, `V ui notif`, find the node with text `停止` (`android:id/action0`) under the title `LanFS 文件服务运行中` in `notif.xml` and tap its bounds center with `V adb shell input tap X Y`. The port closes at once, and `V adb shell "dumpsys notification --noredact | grep -c 'LanFS 文件服务运行中'"` prints `0`. Then `V adb shell cmd statusbar collapse`, `V adb shell am start -n com.lanfs/.app.MainActivity`, `V text status` is `● 已停止`. Restart with `V tap toggle` afterwards.
- **Folder mode.** Stop the server, tap `modeTree`, then `rootAction` (选择目录…). The DocumentsUI picker opens at the storage root showing “Can’t use this folder”; `V ui picker` lists the folders. Tap `LanfsVerify` (an `android:id/title` node), then `USE THIS FOLDER` (`android:id/button1`), then `ALLOW` in the “Allow LanFS to access files in LanfsVerify?” dialog (`android:id/button1`). `V text rootInfo` reads `当前目录：LanfsVerify`. Start, then `V http tree-root "/api/list?path="` lists `photos`, `notes`, … at the root, and `V http tree-escape "/raw?path=..%2FDownload"` is 403, and `V http tree-noexist "/api/list?path=Download"` is 404 (the folder outside the grant is invisible). Switch back to `modeAll` and restart before the next recipe.

## Gotchas

- Mode, port and root are disabled while running; stop first.
- `adb forward` stays registered after stop, so the host side still accepts the connection: a closed device port shows as curl exit 52 (empty reply), not exit 7.
- The picker's labels follow the system language (English on this AVD, while the app itself stays Chinese). Read them from `V ui`, don't assume. The picker remembers nothing across runs because the emulator is wiped at boot.
- `NetUtil.lanIPv4()` must find an address; on the emulator that is the virtual Wi-Fi. If launch reports `没有可用的局域网 IPv4 地址`, Wi-Fi is off: `V adb shell svc wifi enable`.
