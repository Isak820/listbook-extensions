package com.app.listbook.extension.remote

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.app.listbook.extension.BookSource
import com.app.listbook.model.Book
import com.app.listbook.model.Chapter
import com.app.listbook.model.ChapterContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * WeLib source. Usa WebView para poder pasar la verificacion en dispositivo real.
 * Parsing tolerante para obtener el libro completo.
 */
class WelibSource(private val context: Context) : BookSource {
    override val id: String = "welib"
    override val name: String = "WeLib"
    override val language: String = "es"
    override val description: String = "WeLib. Fuente actualizable. Intenta cargar el libro completo."
    override val baseUrl: String = "https://la.welib.gl"

    private val domains = listOf(
        "https://la.welib.gl",
        "https://la.welib.org",
        "https://welib.org",
        "https://welib.gl"
    )

    private val fetcher by lazy { WebViewFetcher(context) }

    private suspend fun load(url: String): String = withContext(Dispatchers.Main) {
        fetcher.fetch(url)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    override suspend fun getPopular(page: Int): List<Book> = search("novela", page)

    override suspend fun search(query: String, page: Int): List<Book> = withContext(Dispatchers.IO) {
        var lastErr: Throwable? = null
        for (domain in domains) {
            val url = "$domain/search?q=${enc(query)}&page=$page"
            val html = runCatching { load(url) }.getOrElse {
                runCatching { httpGet(url) }.getOrElse { e -> lastErr = e; null }
            } ?: continue
            if (isBlocked(html)) { lastErr = RuntimeException(CF_MSG); continue }
            val books = parseBookList(html, domain)
            if (books.isNotEmpty()) return@withContext books
        }
        throw RuntimeException(cfMessage(lastErr ?: RuntimeException(CF_MSG)))
    }

    override suspend fun getBookDetails(bookId: String): Book? = withContext(Dispatchers.IO) {
        val (domain, path) = resolveBook(bookId)
        val html = fetchHtml(domain + path) ?: fetchHtml(bookUrl(bookId))
            ?: throw RuntimeException(CF_MSG)
        parseBookDetail(html, bookId, domain)
    }

    override suspend fun getChapters(bookId: String): List<Chapter> = withContext(Dispatchers.IO) {
        val (domain, path) = resolveBook(bookId)
        val html = fetchHtml(domain + path) ?: fetchHtml(bookUrl(bookId))
            ?: throw RuntimeException(CF_MSG)

        // Try to discover chapters from API-like payloads embedded in page
        val chapters = parseChapters(html, bookId, domain).toMutableList()

        // If page links to a reader/toc url, fetch and parse it too
        if (chapters.size <= 1) {
            val tocLinks = extractTocLinks(html, domain, bookId)
            for (toc in tocLinks) {
                val tocHtml = fetchHtml(toc) ?: continue
                val more = parseChapters(tocHtml, bookId, domain)
                for (c in more) if (chapters.none { it.id == c.id }) chapters += c
            }
        }

        // If still nothing, try common read endpoints
        if (chapters.isEmpty()) {
            val readCandidates = listOf(
                "$domain/read/$path".replace("/read//", "/read/"),
                "$domain/book/${path.trimStart('/').removePrefix("book/")}/read",
                "$domain/api/book/${path.trimStart('/').removePrefix("book/")}/chapters"
            )
            for (u in readCandidates.distinct()) {
                val h = fetchHtml(u) ?: continue
                val more = parseChapters(h, bookId, domain)
                if (more.isNotEmpty()) { chapters += more; break }
                val content = parseContent(h)
                if (content.size >= 2) {
                    return@withContext splitIntoChapters(content, bookId)
                }
            }
        }

        val result = chapters.distinctBy { it.id }.sortedBy { it.index }.mapIndexed { i, c -> c.copy(index = i + 1) }
        if (result.isEmpty()) {
            // Fallback: full book as one chapter (complete content)
            listOf(Chapter(id = "full", bookId = bookId, title = "Libro completo", index = 1))
        } else result
    }

    override suspend fun getChapterContent(bookId: String, chapterId: String): ChapterContent? = withContext(Dispatchers.IO) {
        val (domain, path) = resolveBook(bookId)
        val cleanId = chapterId.removePrefix("$bookId/")
        val candidates = mutableListOf<String>()
        // chapter-specific urls
        if (chapterId.startsWith("http")) candidates += chapterId
        candidates += "$domain/book/${path.trimStart('/').removePrefix("book/")}/$cleanId"
        candidates += "$domain/book/${path.trimStart('/').removePrefix("book/")}/chapter/$cleanId"
        candidates += "$domain/read/${path.trimStart('/').removePrefix("book/")}/$cleanId"
        candidates += "$domain/chapter/$cleanId"
        // book page as fallback
        candidates += bookUrl(bookId)
        candidates += "$domain$path"

        var best: List<String> = emptyList()
        for (url in candidates.distinct()) {
            val html = fetchHtml(url) ?: continue
            val paragraphs = parseContent(html)
            if (paragraphs.size > best.size) best = paragraphs
            // if we got a good amount of content for a specific chapter, return it
            if (paragraphs.size >= 2 && !url.endsWith(path) && !url.endsWith(bookId)) {
                return@withContext ChapterContent(chapterId, paragraphs)
            }
        }

        // If asking for full or we only got book page content, try to return full/sliced content
        if (best.isNotEmpty()) {
            if (chapterId == "full" || chapterId.startsWith("part-")) {
                // If content was split into parts, return the requested part
                val parts = splitIntoChapters(best, bookId)
                val match = parts.find { it.id == chapterId }
                if (match != null) {
                    val slice = sliceForChapter(best, match.index, parts.size)
                    return@withContext ChapterContent(chapterId, slice)
                }
                return@withContext ChapterContent(chapterId, best)
            }
            return@withContext ChapterContent(chapterId, best)
        }
        throw RuntimeException(CF_MSG)
    }

    private suspend fun fetchHtml(url: String): String? {
        val html = runCatching { load(url) }.getOrNull() ?: runCatching { httpGet(url) }.getOrNull() ?: return null
        if (isBlocked(html)) return null
        return html
    }

    private fun resolveBook(bookId: String): Pair<String, String> {
        if (bookId.startsWith("http")) {
            val d = domains.firstOrNull { bookId.startsWith(it) } ?: baseUrl
            val path = bookId.removePrefix(d)
            return d to (if (path.startsWith("/")) path else "/$path")
        }
        val clean = bookId.trim().trimStart('/')
        val path = if (clean.startsWith("book/")) "/$clean" else "/book/$clean"
        return baseUrl to path
    }

    private fun bookUrl(bookId: String): String = when {
        bookId.startsWith("http") -> bookId
        bookId.startsWith("/") -> "$baseUrl$bookId"
        else -> "$baseUrl/book/$bookId"
    }

    private fun isBlocked(html: String): Boolean {
        val t = html.lowercase()
        return t.contains("just a moment") || t.contains("cf-chl") || t.contains("challenge-platform") ||
            t.contains("verify_captcha") || t.contains("hcaptcha") && t.contains("completando") ||
            (t.contains("cloudflare") && t.contains("enable javascript"))
    }

    private fun cfMessage(e: Throwable): String {
        val m = e.message ?: ""
        return when {
            m.contains("403") || m.contains("503") || m.contains("captcha", true) || m.contains("cloudflare", true) -> CF_MSG
            else -> if (m.isBlank()) CF_MSG else m
        }
    }

    private fun parseBookList(html: String, domain: String): List<Book> {
        val out = linkedMapOf<String, Book>()
        // pattern: links to /book/<slug-or-id>
        val linkRegex = Regex("""href\s*=\s*["']((?:https?://[^"']+)?/book/([^"'#?]+))["'][^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE)
        for (m in linkRegex.findAll(html)) {
            val href = m.groupValues[1]
            val id = m.groupValues[2].trim('/').substringBefore('/')
            if (id.isBlank() || id == "search") continue
            val rawTitle = clean(m.groupValues[3])
            val title = if (rawTitle.length >= 2) rawTitle else id.replace('-', ' ')
            if (out.containsKey(id)) continue
            val windowStart = (m.range.first - 800).coerceAtLeast(0)
            val windowEnd = (m.range.last + 800).coerceAtMost(html.length)
            val chunk = html.substring(windowStart, windowEnd)
            val cover = Regex("""<img[^>]+(?:src|data-src)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(chunk)?.groupValues?.get(1)?.let { absolutize(it, domain) }
            val abs = absolutize(href, domain)
            out[id] = Book(id = abs, sourceId = id, title = title, author = "WeLib", coverUrl = cover, language = "es")
        }

        // fallback: embedded JSON with title/slug/id
        if (out.isEmpty()) {
            val jsonRegex = Regex("""\{[^{}]*"(?:slug|id)"\s*:\s*"([^"]+)"[^{}]*"(?:title|name)"\s*:\s*"([^"]+)"[^{}]*\}""")
            for (m in jsonRegex.findAll(html)) {
                val id = m.groupValues[1]
                val title = m.groupValues[2]
                if (id.isNotBlank() && title.isNotBlank()) out[id] = Book(id = id, sourceId = id, title = clean(title), author = "WeLib", language = "es")
            }
        }
        return out.values.toList()
    }

    private fun parseBookDetail(html: String, bookId: String, domain: String): Book {
        val title = Regex("""<h1[^>]*>(.*?)</h1>""", RegexOption.IGNORE_CASE).find(html)?.let { clean(it.groupValues[1]) }
            ?: Regex("""property="og:title"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: Regex("""<title>(.*?)</title>""", RegexOption.IGNORE_CASE).find(html)?.let { clean(it.groupValues[1]).substringBefore(" - WeLib").trim() }
            ?: bookId.substringAfterLast('/')
        val desc = Regex("""property="og:description"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: Regex("""name="description"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: ""
        val cover = Regex("""property="og:image"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)?.let { absolutize(it, domain) }
        val author = Regex(""""author"[^"]*"name"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: Regex("""(?i)(?:autor|author)[^<]{0,40}<[^>]*>([^<]+)<""").find(html)?.let { clean(it.groupValues[1]) }
            ?: Regex("""<a[^>]+href="[^"]*/author/[^"]*"[^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE).find(html)?.let { clean(it.groupValues[1]) }
            ?: "WeLib"
        return Book(id = bookId, sourceId = id, title = clean(title), author = clean(author), coverUrl = cover, description = clean(desc), language = "es")
    }

    private fun extractTocLinks(html: String, domain: String, bookId: String): List<String> {
        val out = mutableListOf<String>()
        val r = Regex("""href\s*=\s*["']([^"']*(?:chapters|toc|indice|contenido|read)[^"']*)["']""", RegexOption.IGNORE_CASE)
        for (m in r.findAll(html)) {
            val u = absolutize(m.groupValues[1], domain)
            if (bookId in u || u.contains("/read/")) out += u
        }
        return out.distinct()
    }

    private fun parseChapters(html: String, bookId: String, domain: String): List<Chapter> {
        val chapters = linkedMapOf<String, Chapter>()

        // 1) explicit chapter links (/book/<id>/chapter/... or /chapter/... or data-chapter)
        val patterns = listOf(
            Regex("""href\s*=\s*["']([^"']*(?:/chapter/|/capitulo/|/read/)[^"']+)["'][^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE),
            Regex("""href\s*=\s*["'](/book/${Regex.escape(bookId.substringAfterLast('/'))}/([^"'#?]+))["'][^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE),
            Regex("""<a[^>]+data-chapter[^>]*href\s*=\s*["']([^"']+)["'][^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE)
        )
        for (p in patterns) {
            for (m in p.findAll(html)) {
                val href = absolutize(m.groupValues[1], domain)
                val chapId = href.trim('/').substringAfterLast('/').ifBlank { href }
                val title = clean(m.groupValues.last()).ifBlank { "Capitulo ${chapters.size + 1}" }
                if (chapId.isBlank() || chapId == bookId.substringAfterLast('/')) continue
                if (!chapters.containsKey(chapId)) {
                    chapters[chapId] = Chapter(id = chapId, bookId = bookId, title = title, index = chapters.size + 1)
                }
            }
        }

        // 2) JSON embedded chapters arrays
        if (chapters.isEmpty()) {
            val arrayRegex = Regex(""""chapters"\s*:\s*(\[.*?\])""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            val arrMatch = arrayRegex.find(html)
            if (arrMatch != null) {
                runCatching {
                    val arr = JSONArray(arrMatch.groupValues[1])
                    for (i in 0 until arr.length()) {
                        val obj = arr.opt(i)
                        val (cid, title, idx) = when (obj) {
                            is JSONObject -> Triple(
                                obj.optString("id").ifBlank { obj.optString("slug").ifBlank { obj.optString("_id").ifBlank { obj.optString("url").ifBlank { "${i+1}" } } } },
                                obj.optString("title").ifBlank { obj.optString("name").ifBlank { obj.optString("label").ifBlank { "Capitulo ${i+1}" } } },
                                obj.optInt("index", obj.optInt("order", obj.optInt("number", i + 1)))
                            )
                            is String -> Triple("${i+1}", obj, i + 1)
                            else -> Triple("${i+1}", "Capitulo ${i+1}", i + 1)
                        }
                        if (!chapters.containsKey(cid)) chapters[cid] = Chapter(id = cid, bookId = bookId, title = clean(title), index = idx)
                    }
                }
            }
        }

        // 3) any list items / headings that look like "Capitulo N"
        if (chapters.isEmpty()) {
            val capRegex = Regex("""(?i)>\s*((?:cap[íi]tulo|chapter|parte|part)\s*[\w\d\-\.]+[^<]{0,80})\s*<""")
            var i = 1
            for (m in capRegex.findAll(html)) {
                val title = clean(m.groupValues[1])
                val cid = "cap-$i"
                if (title.isNotBlank() && chapters.values.none { it.title.equals(title, true) }) {
                    chapters[cid] = Chapter(id = cid, bookId = bookId, title = title, index = i)
                    i++
                }
            }
        }

        // 4) if content is one big block, split into parts by headings inside content
        // (handled at getChapters level when no explicit chapters but content exists)

        return chapters.values.sortedBy { it.index }.mapIndexed { i, c -> c.copy(index = i + 1) }
    }

    private fun splitIntoChapters(paragraphs: List<String>, bookId: String): List<Chapter> {
        val headingIdx = mutableListOf<Pair<Int, String>>()
        val headRe = Regex("""(?i)^(cap[íi]tulo|chapter|parte|part)\b[\s\d\.\-:]+.*""")
        for ((i, p) in paragraphs.withIndex()) {
            val t = p.trim()
            if (t.length in 3..90 && headRe.matches(t)) headingIdx += i to t
        }
        if (headingIdx.size >= 2) {
            return headingIdx.mapIndexed { idx, (pIdx, title) -> Chapter(id = "part-${idx+1}", bookId = bookId, title = clean(title), index = idx + 1) }
        }
        // no headings: single full chapter (complete book)
        return listOf(Chapter(id = "full", bookId = bookId, title = "Libro completo", index = 1))
    }

    private fun sliceForChapter(paragraphs: List<String>, chapterIndex: Int, total: Int): List<String> {
        if (total <= 1) return paragraphs
        val headRe = Regex("""(?i)^(cap[íi]tulo|chapter|parte|part)\b[\s\d\.\-:]+.*""")
        val headingPositions = paragraphs.withIndex().filter { (_, p) -> val t=p.trim(); t.length in 3..90 && headRe.matches(t) }.map { it.index }
        if (headingPositions.size >= 2) {
            val start = headingPositions.getOrNull(chapterIndex - 1) ?: 0
            val end = headingPositions.getOrNull(chapterIndex) ?: paragraphs.size
            val slice = paragraphs.subList(start, end).filter { it.isNotBlank() }
            if (slice.isNotEmpty()) return slice
        }
        // fallback: split evenly
        val size = (paragraphs.size + total - 1) / total
        val from = ((chapterIndex - 1) * size).coerceIn(0, paragraphs.size)
        val to = (from + size).coerceIn(from, paragraphs.size)
        return paragraphs.subList(from, to).ifEmpty { paragraphs }
    }

    private fun parseContent(html: String): List<String> {
        // try common content containers
        val containers = listOf(
            Regex("""<div[^>]+id="[^"]*(?:chapter|content|reader|book)[^"]*"[^>]*>(.*?)</div>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)),
            Regex("""<div[^>]+class="[^"]*(?:chapter-content|reader-content|reader|book-content|entry-content|post-content|text-content|content)[^"]*"[^>]*>(.*?)</div>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)),
            Regex("""<article[^>]*>(.*?)</article>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)),
            Regex("""<main[^>]*>(.*?)</main>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        )
        for (r in containers) {
            val m = r.find(html) ?: continue
            val ps = extractParagraphs(m.groupValues[1])
            if (ps.size >= 2 && ps.sumOf { it.length } > 200) return ps
        }
        // fallback: all <p> with reasonable length
        val ps = extractParagraphs(html)
        val meaningful = ps.filter { it.length > 20 }
        return if (meaningful.size >= 2) meaningful else ps
    }

    private fun extractParagraphs(block: String): List<String> {
        val cleanedBlock = block
            .replace(Regex("""<script[^>]*>.*?</script>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), " ")
            .replace(Regex("""<style[^>]*>.*?</style>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), " ")
        val pRegex = Regex("""<(?:p|li|h1|h2|h3|h4|blockquote)[^>]*>(.*?)</(?:p|li|h1|h2|h3|h4|blockquote)>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val parts = pRegex.findAll(cleanedBlock).map { clean(it.groupValues[1]) }.filter { it.isNotBlank() }.toList()
        if (parts.isNotEmpty()) return parts
        // fallback: split by <br>
        return cleanedBlock.split(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE))
            .map { clean(it) }
            .filter { it.isNotBlank() }
    }

    private fun clean(s: String): String {
        return s.replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&#x27;", "'")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun absolutize(url: String, domain: String = baseUrl): String = when {
        url.startsWith("http") -> url
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> "$domain$url"
        else -> "$domain/$url"
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
            setRequestProperty("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
        }
        return try {
            val stream = if (conn.responseCode in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            BufferedReader(InputStreamReader(stream)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        private const val CF_MSG = "WeLib esta protegido por verificacion anti-bot. Abre la app en un dispositivo real e intenta de nuevo (la fuente carga con WebView). Si aparece verificacion, completala en el navegador y vuelve a intentar."
    }
}

private class WebViewFetcher(private val context: Context) {
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetch(url: String, timeoutMs: Long = 25000): String = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        handler.post {
            try {
                val wv = WebView(context.applicationContext)
                val settings: WebSettings = wv.settings
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = WelibSourceUA
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                var finished = false
                fun finishWith(value: String) {
                    if (finished || !cont.isActive) return
                    finished = true
                    runCatching { wv.stopLoading(); wv.destroy() }
                    cont.resume(value)
                }
                val timeout = Runnable {
                    if (!finished && cont.isActive) {
                        runCatching { wv.evaluateJavascript("(function(){return document.documentElement.outerHTML;})()") { html ->
                            if (!cont.isActive) return@evaluateJavascript
                            if (!finished) {
                                finished = true
                                val unquoted = unquoteJsString(html)
                                runCatching { wv.stopLoading(); wv.destroy() }
                                cont.resume(unquoted)
                            }
                        } }.onFailure {
                            runCatching { wv.destroy() }
                            if (cont.isActive && !finished) { finished = true; cont.resume("") }
                        }
                    }
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, urlFinished: String) {
                        // give CF/hcaptcha challenge a moment to complete
                        handler.postDelayed({
                            if (finished || !cont.isActive) return@postDelayed
                            view.evaluateJavascript("(function(){var t=(document.title||'').toLowerCase(); var b=(document.body?document.body.innerText:'').toLowerCase(); if(t.includes('just a moment')||t.includes('un momento')||b.includes('completando la accion')||b.includes('verify you are human')||b.includes('confirma te hominem')) return '__BLOCKED__'; return document.documentElement.outerHTML;})()") { value ->
                                if (finished || !cont.isActive) return@evaluateJavascript
                                val result = unquoteJsString(value)
                                if (result == "__BLOCKED__") {
                                    // still blocked; let timeout try later
                                    return@evaluateJavascript
                                }
                                handler.removeCallbacks(timeout)
                                finishWith(result)
                            }
                        }, 3000)
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false
                }

                cont.invokeOnCancellation {
                    handler.post { runCatching { wv.stopLoading(); wv.destroy() } }
                }
                handler.postDelayed(timeout, timeoutMs)
                wv.loadUrl(url)
            } catch (e: Throwable) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        }
    }

    private fun unquoteJsString(value: String?): String {
        if (value == null || value == "null") return ""
        var s = value
        if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) s = s.substring(1, s.length - 1)
        return s.replace("\\u003C", "<")
            .replace("\\u003E", ">")
            .replace("\\u0026", "&")
            .replace("\\n", "\n")
            .replace("\\t", "\t")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
    }
}

private const val WelibSourceUA =
    "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
