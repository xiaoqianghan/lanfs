package com.lanfs.server

import com.lanfs.meta.MediaKind
import com.lanfs.storage.Entry
import com.lanfs.storage.RelPath
import com.lanfs.thumb.Thumbnails
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Server-rendered directory page: breadcrumbs, sort/view controls, thumbnail pre-generation, grid or list with image and video thumbnails, image viewer. */
object HtmlPage {

    fun render(rootLabel: String, path: RelPath, entries: List<Entry>, o: BrowseOptions): String {
        val sb = StringBuilder(8192 + entries.size * 400)
        val title = if (path.isRoot) rootLabel else path.name
        sb.append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        sb.append("<title>").append(esc(title)).append(" · LanFS</title><style>").append(CSS).append("</style></head><body>")

        // Header: breadcrumbs + controls
        sb.append("<header><nav class=\"crumbs\">")
        sb.append("<a href=\"").append(browseUrl(RelPath.ROOT, o)).append("\">").append(esc(rootLabel)).append("</a>")
        var acc = RelPath.ROOT
        for (seg in path.segments) {
            acc = acc.child(seg)
            sb.append("<span>/</span><a href=\"").append(browseUrl(acc, o)).append("\">").append(esc(seg)).append("</a>")
        }
        sb.append("</nav><div class=\"ctl\">")
        for ((key, label) in listOf("name" to "名称", "time" to "时间", "size" to "大小")) {
            val active = o.sort == key
            // Clicking the active sort flips the order.
            val next = o.copy(sort = key, desc = if (active) !o.desc else key != "name")
            sb.append("<a class=\"").append(if (active) "on" else "").append("\" href=\"").append(browseUrl(path, next)).append("\">")
            sb.append(label)
            if (active) sb.append(if (o.desc) " ↓" else " ↑")
            sb.append("</a>")
        }
        sb.append("<span class=\"sep\"></span>")
        sb.append("<a class=\"").append(if (o.view == "grid") "on" else "").append("\" href=\"").append(browseUrl(path, o.copy(view = "grid"))).append("\">网格</a>")
        sb.append("<a class=\"").append(if (o.view == "list") "on" else "").append("\" href=\"").append(browseUrl(path, o.copy(view = "list"))).append("\">列表</a>")
        sb.append("<span class=\"sep\"></span><button id=\"warm\" data-under=\"").append(esc(path.toString()))
        sb.append("\" title=\"在手机上为本目录和子目录里的全部图片和视频生成缩略图\">预生成缩略图</button><span id=\"wst\"></span><button id=\"wcancel\" hidden>取消</button>")
        sb.append("</div></header><main>")

        val dirs = entries.count { it.isDirectory }
        val files = entries.size - dirs
        val bytes = entries.sumOf { it.size }
        sb.append("<p class=\"summary\">")
        path.parent?.let { sb.append("<a href=\"").append(browseUrl(it, o)).append("\">⬆ 上级目录</a> · ") }
        sb.append(dirs).append(" 个文件夹，").append(files).append(" 个文件，共 ").append(formatSize(bytes)).append("</p>")

        if (entries.isEmpty()) sb.append("<p class=\"empty\">空文件夹</p>")
        else if (o.view == "list") renderList(sb, entries, o) else renderGrid(sb, entries, o)

        sb.append("</main>")
        sb.append(VIEWER_HTML)
        sb.append("<script>").append(JS).append("</script></body></html>")
        return sb.toString()
    }

    private fun renderGrid(sb: StringBuilder, entries: List<Entry>, o: BrowseOptions) {
        sb.append("<div class=\"grid\">")
        for (e in entries) {
            val name = esc(e.name)
            val kind = MediaKind.of(e)
            when {
                e.isDirectory -> {
                    sb.append("<a class=\"tile\" href=\"").append(browseUrl(e.path, o)).append("\" title=\"").append(name).append("\">")
                    sb.append("<div class=\"thumb icon\">📁</div><div class=\"name\">").append(name).append("</div></a>")
                }
                kind == MediaKind.IMAGE -> {
                    sb.append("<a class=\"tile img\" href=\"").append(rawUrl(e)).append("\" ").append(viewerAttrs(e)).append(" title=\"").append(name).append("\">")
                    sb.append("<div class=\"thumb\"><img loading=\"lazy\" decoding=\"async\" alt=\"\" src=\"").append(thumbUrl(e)).append("\" onerror=\"this.parentNode.classList.add('icon');this.parentNode.textContent='🖼'\"></div>")
                    sb.append("<div class=\"name\">").append(name).append("</div><div class=\"meta\">").append(formatSize(e.size)).append("</div></a>")
                }
                else -> {
                    // A video shows a frame; if the phone cannot make one, the img goes and the extension shows, as for other files.
                    val video = kind == MediaKind.VIDEO
                    sb.append("<a class=\"tile").append(if (video) " vid" else "").append("\" href=\"").append(rawUrl(e, download = true)).append("\" title=\"下载 ").append(name).append("\">")
                    sb.append("<div class=\"thumb").append(if (video) "" else " icon").append("\">")
                    if (video) sb.append("<img loading=\"lazy\" decoding=\"async\" alt=\"\" src=\"").append(thumbUrl(e)).append("\" onerror=\"this.parentNode.classList.add('icon');this.remove()\">")
                    sb.append("<span class=\"ext\">").append(esc(Mime.extension(e.name).uppercase().ifEmpty { "FILE" }.take(5))).append("</span></div>")
                    sb.append("<div class=\"name\">").append(name).append("</div><div class=\"meta\">").append(formatSize(e.size)).append("</div></a>")
                }
            }
        }
        sb.append("</div>")
    }

    private fun renderList(sb: StringBuilder, entries: List<Entry>, o: BrowseOptions) {
        sb.append("<table class=\"list\"><thead><tr><th></th><th>名称</th><th>类型</th><th class=\"r\">大小</th><th>修改时间</th><th></th></tr></thead><tbody>")
        for (e in entries) {
            val name = esc(e.name)
            val kind = MediaKind.of(e)
            sb.append("<tr><td class=\"ic\">")
            when {
                e.isDirectory -> sb.append("📁</td><td><a href=\"").append(browseUrl(e.path, o)).append("\">").append(name).append("</a></td><td>文件夹</td><td></td>")
                kind == MediaKind.IMAGE -> sb.append("<img loading=\"lazy\" alt=\"\" src=\"").append(thumbUrl(e)).append("\"></td><td><a class=\"img\" href=\"").append(rawUrl(e)).append("\" ").append(viewerAttrs(e)).append(">").append(name).append("</a></td>")
                else -> {
                    if (kind == MediaKind.VIDEO) sb.append("<img loading=\"lazy\" alt=\"\" src=\"").append(thumbUrl(e)).append("\" onerror=\"this.parentNode.textContent='📄'\">")
                    else sb.append("📄")
                    sb.append("</td><td><a href=\"").append(rawUrl(e)).append("\" target=\"_blank\">").append(name).append("</a></td>")
                }
            }
            if (!e.isDirectory) {
                sb.append("<td>").append(esc(Mime.extension(e.name).uppercase())).append("</td><td class=\"r\">").append(formatSize(e.size)).append("</td>")
            }
            sb.append("<td>").append(formatTime(e.lastModified)).append("</td><td>")
            if (!e.isDirectory) sb.append("<a href=\"").append(rawUrl(e, download = true)).append("\">下载</a>")
            sb.append("</td></tr>")
        }
        sb.append("</tbody></table>")
    }

    /** Attributes read by the in-page image viewer. HEIC etc. use the large JPEG preview since browsers can't show them. */
    private fun viewerAttrs(e: Entry): String {
        val view = if (Thumbnails.needsPreview(e.name)) thumbUrl(e) + "&amp;size=l" else rawUrl(e)
        return "data-i=\"1\" data-view=\"$view\" data-dl=\"${rawUrl(e, download = true)}\" data-name=\"${esc(e.name)}\""
    }

    fun browseUrl(path: RelPath, o: BrowseOptions): String {
        val sb = StringBuilder("/browse?path=").append(Http.encode(path.toString()))
        if (o.sort != "name") sb.append("&amp;sort=").append(o.sort)
        if (o.desc) sb.append("&amp;order=desc")
        if (o.view != "grid") sb.append("&amp;view=").append(o.view)
        return sb.toString()
    }

    private fun rawUrl(e: Entry, download: Boolean = false) =
        "/raw?path=" + Http.encode(e.path.toString()) + if (download) "&amp;dl=1" else ""

    private fun thumbUrl(e: Entry) =
        "/thumb?path=" + Http.encode(e.path.toString()) + "&amp;v=" + e.lastModified.toString(36)

    fun esc(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) when (c) {
            '&' -> sb.append("&amp;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            '"' -> sb.append("&quot;")
            '\'' -> sb.append("&#39;")
            else -> sb.append(c)
        }
        return sb.toString()
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = bytes / 1024.0
        var i = 0
        while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
        return String.format(Locale.US, if (v < 10) "%.1f %s" else "%.0f %s", v, units[i])
    }

    private fun formatTime(ms: Long): String =
        if (ms <= 0) "" else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))

    private const val VIEWER_HTML = """<div id="viewer" hidden><div class="vbar"><span id="vname"></span><span id="vpos"></span>
<a id="vopen" target="_blank">打开原图</a><a id="vdl">下载</a><button id="vclose" title="关闭 (Esc)">✕</button></div>
<button class="vnav" id="vprev" title="上一张 (←)">‹</button><img id="vimg" alt=""><button class="vnav" id="vnext" title="下一张 (→)">›</button></div>"""

    private val CSS = """
:root{--bg:#f6f7f9;--fg:#1d2330;--mut:#6b7385;--card:#fff;--line:#e3e6ec;--acc:#2f6fed;--hl:#eaf0fd}
@media (prefers-color-scheme:dark){:root{--bg:#15171c;--fg:#e6e8ec;--mut:#949bab;--card:#1f2229;--line:#2e323b;--acc:#7aa2ff;--hl:#23304d}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:14px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Microsoft YaHei",sans-serif}
a{color:var(--acc);text-decoration:none}a:hover{text-decoration:underline}
header{position:sticky;top:0;z-index:2;display:flex;flex-wrap:wrap;gap:8px 16px;align-items:center;justify-content:space-between;padding:10px 16px;background:var(--card);border-bottom:1px solid var(--line)}
.crumbs{font-size:15px;font-weight:600;word-break:break-all}.crumbs span{color:var(--mut);margin:0 4px}
.ctl{display:flex;gap:4px;align-items:center}.ctl a{padding:3px 10px;border-radius:6px;color:var(--mut)}.ctl a.on{background:var(--hl);color:var(--acc)}.ctl a:hover{text-decoration:none;color:var(--fg)}
.sep{width:1px;height:18px;background:var(--line);margin:0 6px}
.ctl button{font:inherit;padding:3px 10px;border:0;border-radius:6px;background:none;color:var(--acc);cursor:pointer}.ctl button:hover{background:var(--hl)}#wst{color:var(--mut);margin-left:4px}
main{padding:12px 16px 40px}.summary{color:var(--mut);margin:0 0 12px}.empty{color:var(--mut);text-align:center;padding:60px 0}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:12px}
.tile{display:block;background:var(--card);border:1px solid var(--line);border-radius:10px;overflow:hidden;color:var(--fg)}
.tile:hover{text-decoration:none;border-color:var(--acc)}
.thumb{aspect-ratio:1;display:flex;align-items:center;justify-content:center;background:var(--bg);overflow:hidden}
.thumb img{width:100%;height:100%;object-fit:cover;display:block}.thumb.icon{font-size:48px}.thumb:not(.icon) .ext{display:none}
.vid .thumb{position:relative}.vid .thumb:not(.icon)::after{content:"▶";position:absolute;right:6px;bottom:6px;padding:0 6px;border-radius:4px;background:rgba(0,0,0,.55);color:#fff;font-size:12px}
.ext{font-size:15px;font-weight:700;color:var(--mut);border:2px solid var(--line);border-radius:6px;padding:8px 10px}
.name{padding:6px 8px 0;font-size:13px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.meta{padding:0 8px 6px;font-size:12px;color:var(--mut)}
.tile:not(.img) .name{padding-bottom:6px}.tile:not(.img) .meta{margin-top:-6px}
table.list{width:100%;border-collapse:collapse;background:var(--card);border:1px solid var(--line);border-radius:10px;overflow:hidden}
.list th,.list td{padding:6px 10px;border-bottom:1px solid var(--line);text-align:left;white-space:nowrap}.list th{color:var(--mut);font-weight:500}
.list td:nth-child(2){white-space:normal;word-break:break-all;width:100%}.list .r{text-align:right}
.list .ic{width:44px;text-align:center;font-size:18px}.list .ic img{width:36px;height:36px;object-fit:cover;border-radius:4px;display:block}
.list tr:hover td{background:var(--hl)}
#viewer{position:fixed;inset:0;z-index:10;background:rgba(0,0,0,.92);display:flex;align-items:center;justify-content:center}
#viewer[hidden]{display:none}#vimg{max-width:calc(100% - 120px);max-height:calc(100% - 70px);object-fit:contain;margin-top:40px}
.vbar{position:absolute;top:0;left:0;right:0;display:flex;gap:14px;align-items:center;padding:10px 16px;color:#ddd;background:rgba(0,0,0,.5)}
.vbar a{color:#9cb9ff}#vname{flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}#vpos{color:#999}
.vbar button,.vnav{background:none;border:0;color:#ddd;cursor:pointer;font-size:20px}.vnav{font-size:48px;width:60px;height:100%;opacity:.6}.vnav:hover{opacity:1}
@media (max-width:600px){.grid{grid-template-columns:repeat(auto-fill,minmax(110px,1fr));gap:8px}.list td:nth-child(3),.list th:nth-child(3),.list td:nth-child(5),.list th:nth-child(5){display:none}#vimg{max-width:100%}.vnav{position:absolute;width:44px}#vprev{left:0}#vnext{right:0}}
""".trimIndent()

    private val JS = """
(function(){var items=[].slice.call(document.querySelectorAll('a[data-i]')),v=document.getElementById('viewer'),img=document.getElementById('vimg'),cur=-1;
function show(i){if(i<0||i>=items.length)return;cur=i;var a=items[i];img.src=a.dataset.view;document.getElementById('vname').textContent=a.dataset.name;
document.getElementById('vpos').textContent=(i+1)+' / '+items.length;document.getElementById('vopen').href=a.dataset.view;document.getElementById('vdl').href=a.dataset.dl;v.hidden=false;
if(items[i+1])new Image().src=items[i+1].dataset.view;}
function close(){v.hidden=true;img.removeAttribute('src');cur=-1;}
items.forEach(function(a,i){a.addEventListener('click',function(e){if(e.ctrlKey||e.metaKey||e.shiftKey||e.button!==0)return;e.preventDefault();show(i);});});
document.getElementById('vclose').onclick=close;document.getElementById('vprev').onclick=function(){show(cur-1)};document.getElementById('vnext').onclick=function(){show(cur+1)};
v.addEventListener('click',function(e){if(e.target===v)close();});
document.addEventListener('keydown',function(e){if(v.hidden)return;if(e.key==='Escape')close();else if(e.key==='ArrowLeft')show(cur-1);else if(e.key==='ArrowRight')show(cur+1);});})();
(function(){var b=document.getElementById('warm'),c=document.getElementById('wcancel'),st=document.getElementById('wst'),seen=false,t;
var END={complete:'已完成',cache_full:'缓存已满',cancelled:'已取消',scan_truncated:'文件过多，只处理了一部分'};
function show(s){clearTimeout(t);c.hidden=s.state!=='running';if(s.error){st.textContent=s.message;return;}
var where=s.under===undefined||s.under===b.dataset.under?'':(s.under||'根目录')+'：';
if(s.state==='running'){seen=true;st.textContent=where+(s.total?'缩略图 '+s.done+' / '+s.total:'正在查找图片和视频…');t=setTimeout(poll,1000);}
else if(s.state==='finished'&&seen)st.textContent=where+END[s.stop]+'，新生成 '+s.generated+' 张'+(s.failed?'，'+s.failed+' 个无法解码':'');}
function call(url,opt){fetch(url,opt).then(function(r){return r.json();}).then(show).catch(function(){});}
function poll(){call('/api/thumbs/warm');}
b.onclick=function(){call('/api/thumbs/warm?under='+encodeURIComponent(b.dataset.under),{method:'POST'});};
c.onclick=function(){call('/api/thumbs/cancel',{method:'POST'});};
poll();})();
""".trimIndent()
}
