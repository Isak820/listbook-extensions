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
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * WeLib source. Usa WebView para poder pasar el challenge de Cloudflare en dispositivo real.
 * Parsing tolerante: intenta multiples patrones para no quedarse con solo 2 capitulos.
 */
class WelibSource(private val context: Context) : BookSource {
    override val id: String = "welib"
    override val name: String = "WeLib"
    override val language: String = "es"
    override val description: String = "WeLib (la.welib.org). Fuente actualizable. Usa WebView para cargar."
    override val baseUrl: String = "https://la.welib.org"

    private val fetcher by lazy { WebViewFetcher(context) }

    private suspend fun load(url: String): String = withContext(Dispatchers.Main) {
        fetcher.fetch(url)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    override suspend fun getPopular(page: Int): List<Book> = search("novela", page)

    override suspend fun search(query: String, page: Int): List<Book> = withContext(Dispatchers.IO) {
        val url = "$baseUrl/search?q=${enc(query)}&page=$page"
        val html = runCatching { load(url) }.getOrElse {
            runCatching { httpGet(url) }.getOrElse { e -> throw RuntimeException(cfMessage(e)) }
        }
        if (isCf(html)) throw RuntimeException(CF_MSG)
        parseBookList(html)
    }

    override suspend fun getBookDetails(bookId: String): Book? = withContext(Dispatchers.IO) {
        val url = bookUrl(bookId)
        val html = runCatching { load(url) }.getOrElse {
            runCatching { httpGet(url) }.getOrElse { e -> throw RuntimeException(cfMessage(e)) }
        }
        if (isCf(html)) throw RuntimeException(CF_MSG)
        parseBookDetail(html, bookId)
    }

    override suspend fun getChapters(bookId: String): List<Chapter> = withContext(Dispatchers.IO) {
        val url = bookUrl(bookId)
        val html = runCatching { load(url) }.getOrElse {
            runCatching { httpGet(url) }.getOrElse { e -> throw RuntimeException(cfMessage(e)) }
        }
        if (isCf(html)) throw RuntimeException(CF_MSG)
        val chapters = parseChapters(html, bookId)
        // if no explicit chapter list found, treat the whole book as a single chapter
        if (chapters.isEmpty()) listOf(Chapter(id = "full", bookId = bookId, title = "Leer", index = 1))
        else chapters
    }

    override suspend fun getChapterContent(bookId: String, chapterId: String): ChapterContent? = withContext(Dispatchers.IO) {
        // try chapter-specific url first, else book page
        val candidates = listOf(
            "$baseUrl/book/$bookId/$chapterId",
            "$baseUrl/book/$bookId/chapter/$chapterId",
            "$baseUrl/read/$bookId/$chapterId",
            bookUrl(bookId)
        )
        for (url in candidates) {
            val html = runCatching { load(url) }.getOrNull() ?: runCatching { httpGet(url) }.getOrNull() ?: continue
            if (isCf(html)) continue
            val paragraphs = parseContent(html)
            if (paragraphs.size >= 2) return@withContext ChapterContent(chapterId, paragraphs)
        }
        throw RuntimeException(CF_MSG)
    }

    private fun bookUrl(bookId: String): String = when {
        bookId.startsWith("http") -> bookId
        bookId.startsWith("/") -> "$baseUrl$bookId"
        else -> "$baseUrl/book/$bookId"
    }

    private fun isCf(html: String): Boolean {
        val t = html.lowercase()
        return t.contains("just a moment") || t.contains("cf-chl") || t.contains("challenge-platform") ||
            (t.contains("cloudflare") && t.contains("enable javascript"))
    }

    private fun cfMessage(e: Throwable): String = if ((e.message ?: "").contains("403") || (e.message ?: "").contains("503")) CF_MSG else (e.message ?: "Error de red")

    private fun parseBookList(html: String): List<Book> {
        val out = linkedMapOf<String, Book>()
        // pattern: links to /book/<slug-or-id>
        val linkRegex = Regex("""href\s*=\s*["'](/book/([^"'#?]+))["'][^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE)
        for (m in linkRegex.findAll(html)) {
            val href = m.groupValues[1]
            val id = m.groupValues[2].trim('/').substringBefore('/')
            if (id.isBlank() || id == "search") continue
            val rawTitle = clean(m.groupValues[3])
            val title = if (rawTitle.length >= 2) rawTitle else id.replace('-', ' ')
            if (out.containsKey(id)) continue
            // try to find nearby cover
            val windowStart = (m.range.first - 800).coerceAtLeast(0)
            val windowEnd = (m.range.last + 800).coerceAtMost(html.length)
            val chunk = html.substring(windowStart, windowEnd)
            val cover = Regex("""<img[^>]+src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(chunk)?.groupValues?.get(1)?.let { absolutize(it) }
            out[id] = Book(id = id, sourceId = id, title = title, author = "WeLib", coverUrl = cover, language = "es")
        }

        // fallback: json-ld or embedded JSON arrays with title/slug/id
        if (out.isEmpty()) {
            val jsonRegex = Regex("""\{[^{}]*"(?:slug|id)"\s*:\s*"([^"]+)"[^{}]*"(?:title|name)"\s*:\s*"([^"]+)"[^{}]*\}""")
            for (m in jsonRegex.findAll(html)) {
                val id = m.groupValues[1]
                val title = m.groupValues[2]
                if (id.isNotBlank() && title.isNotBlank()) out[id] = Book(id = id, sourceId = id, title = title, author = "WeLib", language = "es")
            }
        }
        return out.values.toList()
    }

    private fun parseBookDetail(html: String, bookId: String): Book {
        val title = Regex("""<h1[^>]*>(.*?)</h1>""", RegexOption.IGNORE_CASE).find(html)?.let { clean(it.groupValues[1]) }
            ?: Regex("""property="og:title"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: bookId
        val desc = Regex("""property="og:description"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: Regex("""name="description"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: ""
        val cover = Regex("""property="og:image"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)?.let { absolutize(it) }
        val author = Regex(""""author"[^"]*"name"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: Regex("""(?i)autor[^<]{0,40}<[^>]*>([^<]+)<""").find(html)?.let { clean(it.groupValues[1]) }
            ?: "WeLib"
        return Book(id = bookId, sourceId = id, title = clean(title), author = clean(author), coverUrl = cover, description = clean(desc), language = "es")
    }

    private fun parseChapters(html: String, bookId: String): List<Chapter> {
        val chapters = linkedMapOf<String, Chapter>()

        // 1) explicit chapter links (/book/<id>/chapter/... or /chapter/... or data-chapter)
        val patterns = listOf(
            Regex("""href\s*=\s*["']([^"']*(?:/chapter/|/capitulo/|/read/)[^"']+)["'][^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE),
            Regex("""href\s*=\s*["'](/book/${Regex.escape(bookId)}/([^"'#?]+))["'][^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE)
        )
        for (p in patterns) {
            for (m in p.findAll(html)) {
                val href = m.groupValues[1]
                val chapId = href.trim('/').substringAfterLast('/')
                val title = clean(m.groupValues.last()).ifBlank { "Capitulo ${chapters.size + 1}" }
                if (chapId.isBlank() || chapId == bookId) continue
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
                        val obj = arr.optJSONObject(i) ?: continue
                        val cid = obj.optString("id").ifBlank { obj.optString("slug").ifBlank { obj.optString("_id").ifBlank { "${i+1}" } } }
                        val title = obj.optString("title").ifBlank { obj.optString("name").ifBlank { "Capitulo ${i+1}" } }
                        val idx = obj.optInt("index", obj.optInt("order", i + 1))
                        if (!chapters.containsKey(cid)) chapters[cid] = Chapter(id = cid, bookId = bookId, title = title, index = idx)
                    }
                }
            }
        }

        // 3) any list items that look like "Capitulo N"
        if (chapters.isEmpty()) {
            val capRegex = Regex("""(?i)>(\s*cap[i]tulo\s*[\w\d\-\.]+[^<]{0,80})<""")
            var i = 1
            for (m in capRegex.findAll(html)) {
                val title = clean(m.groupValues[1])
                val cid = "cap-$i"
                if (chapters.values.none { it.title == title }) {
                    chapters[cid] = Chapter(id = cid, bookId = bookId, title = title, index = i)
                    i++
                }
            }
        }

        return chapters.values.sortedBy { it.index }.mapIndexed { i, c -> c.copy(index = i + 1) }
    }

    private fun parseContent(html: String): List<String> {
        // try common content containers
        val containers = listOf(
            Regex("""<div[^>]+class="[^"]*(?:chapter-content|reader-content|content|text|book-content|entry-content)[^"]*"[^>]*>(.*?)</div>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)),
            Regex("""<article[^>]*>(.*?)</article>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)),
            Regex("""<main[^>]*>(.*?)</main>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        )
        for (r in containers) {
            val m = r.find(html) ?: continue
            val ps = extractParagraphs(m.groupValues[1])
            if (ps.size >= 2) return ps
        }
        // fallback: all <p>
        val ps = extractParagraphs(html)
        return if (ps.size >= 2) ps else emptyList()
    }

    private fun extractParagraphs(block: String): List<String> {
        val pRegex = Regex("""<p[^>]*>(.*?)</p>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val parts = pRegex.findAll(block).map { clean(it.groupValues[1]) }.filter { it.length > 1 }.toList()
        if (parts.isNotEmpty()) return parts
        // fallback: split by <br>
        return block.split(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE))
            .map { clean(it) }
            .filter { it.length > 1 }
    }

    private fun clean(s: String): String {
        return s.replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun absolutize(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> "$baseUrl$url"
        else -> "$baseUrl/$url"
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
        }
        return try {
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            BufferedReader(InputStreamReader(stream)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        private const val CF_MSG = "WeLib esta protegido por Cloudflare (anti-bot). Abre la app en un dispositivo real: la fuente intenta cargar con WebView para pasar la verificacion. Si falla, puede que WeLib requiera resolucion manual en el navegador."
    }
}

private class WebViewFetcher(private val context: Context) {
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetch(url: String, timeoutMs: Long = 20000): String = suspendCancellableCoroutine { cont ->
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
                val timeout = Runnable {
                    if (!finished && cont.isActive) {
                        finished = true
                        runCatching { wv.evaluateJavascript("(function(){return document.documentElement.outerHTML;})()") { html ->
                            val unquoted = unquoteJsString(html)
                            runCatching { wv.stopLoading(); wv.destroy() }
                            if (cont.isActive) cont.resume(unquoted)
                        } }.onFailure {
                            runCatching { wv.destroy() }
                            if (cont.isActive) cont.resumeWithException(it)
                        }
                    }
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, urlFinished: String) {
                        handler.postDelayed({
                            if (finished || !cont.isActive) return@postDelayed
                            view.evaluateJavascript("(function(){var t=document.title||''; if(t.includes('Just a moment')||t.includes('Un momento')) return '__CF__'; return document.documentElement.outerHTML;})()") { value ->
                                if (finished || !cont.isActive) return@evaluateJavascript
                                val result = unquoteJsString(value)
                                if (result == "__CF__") {
                                    return@evaluateJavascript
                                }
                                finished = true
                                handler.removeCallbacks(timeout)
                                runCatching { view.stopLoading(); view.destroy() }
                                cont.resume(result)
                            }
                        }, 2500)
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
