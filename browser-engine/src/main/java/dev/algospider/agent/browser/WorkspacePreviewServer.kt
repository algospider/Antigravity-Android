package dev.algospider.agent.browser

import android.webkit.MimeTypeMap
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.FileInputStream
import java.net.URLDecoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class WorkspacePreviewServer(private val workspaceRootProvider: () -> File) {
    private var httpd: InternalServer? = null
    private val _serverUrl = MutableStateFlow<String?>(null)
    val serverUrl: StateFlow<String?> = _serverUrl.asStateFlow()

    @Synchronized
    fun ensureStarted(): String {
        val current = _serverUrl.value
        if (current != null && httpd?.isAlive == true) return current
        stop()
        val server = InternalServer()
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        httpd = server
        val url = "http://127.0.0.1:${server.listeningPort}/"
        _serverUrl.value = url
        return url
    }

    @Synchronized
    fun stop() {
        runCatching { httpd?.stop() }
        httpd = null
        _serverUrl.value = null
    }

    private inner class InternalServer : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            val root = workspaceRootProvider().canonicalFile
            val rawUri = session.uri.orEmpty().substringBefore('?')
            val decoded = runCatching { URLDecoder.decode(rawUri, "UTF-8") }.getOrDefault(rawUri)
            val relative = decoded.trimStart('/').ifEmpty { "index.html" }

            var target = File(root, relative).canonicalFile
            if (target != root && !target.path.startsWith(root.path + File.separator)) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden")
            }
            if (target.isDirectory) {
                val index = File(target, "index.html")
                if (index.isFile) target = index
            }
            if (!target.exists() || !target.isFile) {
                val safeRel = relative.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                val notFoundHtml =
                    """<!doctype html><html><body style="margin:0;padding:24px;background:#0e1117;color:#e2e8f0;font-family:sans-serif"><h3 style="margin:0 0 8px">404 Not Found: $safeRel</h3><p style="margin:0;color:#94a3b8">No static file at <code>$safeRel</code>. For framework dev servers (Next.js/Vite), use <code>start_server</code> and open its localhost URL.</p></body></html>"""
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/html; charset=utf-8", notFoundHtml)
                    .apply { addHeader("Cache-Control", "no-store") }
            }
            return newChunkedResponse(
                    Response.Status.OK,
                    guessMime(target.extension.lowercase()),
                    FileInputStream(target),
                )
                .apply { addHeader("Cache-Control", "no-store") }
        }

        private fun guessMime(ext: String): String =
            when (ext) {
                "html",
                "htm" -> "text/html; charset=utf-8"
                "css" -> "text/css; charset=utf-8"
                "js",
                "mjs" -> "application/javascript; charset=utf-8"
                "json" -> "application/json; charset=utf-8"
                "svg" -> "image/svg+xml"
                "png" -> "image/png"
                "jpg",
                "jpeg" -> "image/jpeg"
                "webp" -> "image/webp"
                "woff2" -> "font/woff2"
                "wasm" -> "application/wasm"
                "txt",
                "md" -> "text/plain; charset=utf-8"
                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            }
    }
}
