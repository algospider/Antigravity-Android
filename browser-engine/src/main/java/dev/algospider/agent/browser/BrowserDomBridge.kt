package dev.algospider.agent.browser

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.util.Base64
import android.webkit.WebView
import java.io.ByteArrayOutputStream

/**
 * Browser DOM/accessibility snapshot extractor, LCS diff engine, React-safe input injector, and screenshot renderer for
 * Android WebView.
 */
object BrowserDomBridge {

    /**
     * Line-level LCS diffing (`n * m <= 1,000,000`) to emit compact `+`/`-`/`...` deltas instead of re-sending
     * redundant unchanged page DOM trees on every action.
     */
    fun diffSnapshots(before: String, after: String): String {
        val a = before.lines()
        val b = after.lines()
        if (a == b) return "(no visible DOM changes)"

        var prefix = 0
        while (prefix < a.size && prefix < b.size && a[prefix] == b[prefix]) prefix++

        var suffix = 0
        while (
            suffix < a.size - prefix && suffix < b.size - prefix && a[a.size - 1 - suffix] == b[b.size - 1 - suffix]
        ) {
            suffix++
        }

        val midA = a.subList(prefix, a.size - suffix)
        val midB = b.subList(prefix, b.size - suffix)
        if (midA.size.toLong() * midB.size.toLong() > 1_000_000L) {
            return after
        }

        val m = midA.size
        val n = midB.size
        val dp = IntArray((m + 1) * (n + 1))
        val cols = n + 1
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i * cols + j] =
                    if (midA[i] == midB[j]) dp[(i + 1) * cols + (j + 1)] + 1
                    else maxOf(dp[(i + 1) * cols + j], dp[i * cols + (j + 1)])
            }
        }

        val out = StringBuilder()
        if (prefix > 0) out.appendLine("  ... ($prefix unchanged lines) ...")
        var i = 0
        var j = 0
        var omittedRun = 0
        while (i < m && j < n) {
            if (midA[i] == midB[j]) {
                if (omittedRun == 0) out.appendLine("  " + midA[i])
                omittedRun++
                i++
                j++
            } else if (dp[(i + 1) * cols + j] >= dp[i * cols + (j + 1)]) {
                omittedRun = 0
                out.appendLine("- " + midA[i])
                i++
            } else {
                omittedRun = 0
                out.appendLine("+ " + midB[j])
                j++
            }
        }
        while (i < m) {
            out.appendLine("- " + midA[i])
            i++
        }
        while (j < n) {
            out.appendLine("+ " + midB[j])
            j++
        }
        if (suffix > 0) out.append("  ... ($suffix unchanged trailing lines) ...")
        return out.toString().trimEnd()
    }

    /**
     * Generates JS that extracts prioritized structured text + numbered interactive refs (`e1`, `e2`...) with password
     * redaction.
     */
    fun buildSnapshotScript(maxChars: Int = 18_000, includeBoxes: Boolean = false): String =
        """
        (() => {
            const MAX = $maxChars;
            const BOXES = $includeBoxes;
            const lines = [];
            lines.push('URL: ' + location.href);
            lines.push('TITLE: ' + (document.title || ''));
            let refId = 1;
            const isVisible = (el) => {
                if (!el || !el.getBoundingClientRect) return false;
                const st = getComputedStyle(el);
                if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                const r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            };
            const q = document.querySelectorAll('h1,h2,h3,nav,main,form,dialog,[role="alert"],[role="dialog"],button,a[href],input,select,textarea,[role="button"],[role="link"],[role="textbox"]');
            for (const el of q) {
                if (!isVisible(el)) continue;
                const tag = el.tagName.toLowerCase();
                const role = el.getAttribute('role') || '';
                const text = (el.innerText || el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') || '').replace(/\s+/g, ' ').trim().slice(0, 120);
                const interactive = ['button','a','input','select','textarea'].includes(tag) || ['button','link','textbox'].includes(role);
                let refStr = '';
                if (interactive) {
                    const id = 'e' + (refId++);
                    el.setAttribute('data-ag-ref', id);
                    refStr = ' [' + id + ']';
                }
                let valStr = '';
                if (tag === 'input' || tag === 'textarea' || tag === 'select') {
                    const t = (el.getAttribute('type') || 'text').toLowerCase();
                    if (t === 'password') valStr = ' value=<hidden>';
                    else if (el.value) valStr = ' value=' + JSON.stringify(String(el.value).slice(0, 60));
                }
                let boxStr = '';
                if (BOXES) {
                    const r = el.getBoundingClientRect();
                    boxStr = ' @(' + Math.round(r.left) + ',' + Math.round(r.top) + ',' + Math.round(r.width) + 'x' + Math.round(r.height) + ')';
                }
                const entry = tag + (role ? ':' + role : '') + refStr + (text ? ' ' + JSON.stringify(text) : '') + valStr + boxStr;
                lines.push(entry);
                if (lines.join('\n').length >= MAX) break;
            }
            const mainText = (document.body ? document.body.innerText : '').replace(/\n{3,}/g, '\n\n').trim().slice(0, Math.max(800, Math.floor(MAX * 0.4)));
            if (mainText) {
                lines.push('--- PAGE TEXT ---');
                lines.push(mainText);
            }
            return lines.join('\n').slice(0, MAX);
        })();
        """
            .trimIndent()

    /** Safely targets either `eN` ref, CSS selector, or visible text with pure-Kotlin JSON literal escaping. */
    fun buildClickScript(target: String): String {
        val quoted = jsStringLiteral(target.trim())
        return """
        (() => {
            const q = $quoted;
            let el = null;
            if (/^e\d+$/.test(q)) {
                el = document.querySelector('[data-ag-ref="' + q + '"]');
            }
            if (!el) {
                try { el = document.querySelector(q); } catch (_) {}
            }
            if (!el) {
                const lower = q.toLowerCase();
                for (const cand of document.querySelectorAll('button,a,[role="button"],[role="link"],input[type="submit"]')) {
                    const t = (cand.innerText || cand.getAttribute('aria-label') || cand.value || '').trim().toLowerCase();
                    if (t === lower || t.includes(lower)) { el = cand; break; }
                }
            }
            if (!el) return 'error: element not found for ' + q;
            el.scrollIntoView({ block: 'center', inline: 'center' });
            el.focus();
            el.click();
            return 'clicked ' + el.tagName.toLowerCase() + ' (' + ((el.innerText || el.getAttribute('aria-label') || '').trim().slice(0, 48)) + ')';
        })();
        """
            .trimIndent()
    }

    /**
     * React/Vue controlled-input compatible typing using native HTMLInputElement prototype setter + input/change
     * events.
     */
    fun buildTypeScript(target: String, text: String, submitEnter: Boolean = false): String {
        val qTarget = jsStringLiteral(target.trim())
        val qText = jsStringLiteral(text)
        return """
        (() => {
            const q = $qTarget;
            const val = $qText;
            let el = /^e\d+$/.test(q) ? document.querySelector('[data-ag-ref="' + q + '"]') : null;
            if (!el) { try { el = document.querySelector(q); } catch (_) {} }
            if (!el) return 'error: input element not found for ' + q;
            el.scrollIntoView({ block: 'center', inline: 'center' });
            el.focus();
            if (el.isContentEditable) {
                el.textContent = val;
            } else {
                const proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
                if (setter) setter.call(el, val); else el.value = val;
            }
            el.dispatchEvent(new Event('input', { bubbles: true }));
            el.dispatchEvent(new Event('change', { bubbles: true }));
            if ($submitEnter) {
                el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true }));
                el.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true }));
                if (el.form && typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
                else if (el.form) el.form.submit();
            }
            return 'typed into ' + el.tagName.toLowerCase();
        })();
        """
            .trimIndent()
    }

    fun buildWaitProbeScript(text: String?, textGone: String?, selector: String?): String {
        val qText = jsStringLiteral(text.orEmpty())
        val qGone = jsStringLiteral(textGone.orEmpty())
        val qSel = jsStringLiteral(selector.orEmpty())
        return """
        (() => {
            const wantText = $qText;
            const goneText = $qGone;
            const sel = $qSel;
            const body = (document.body ? document.body.innerText : '') || '';
            const htmlLen = document.documentElement ? document.documentElement.innerHTML.length : 0;
            const textOk = !wantText || body.includes(wantText);
            const goneOk = !goneText || !body.includes(goneText);
            let selOk = true;
            if (sel) { try { selOk = !!document.querySelector(sel); } catch (_) { selOk = false; } }
            return JSON.stringify({ ready: textOk && goneOk && selOk, htmlLen: htmlLen, title: document.title || '' });
        })();
        """
            .trimIndent()
    }

    /** Captures a PNG/WebP base64 snapshot of [webView] scaled down safely to fit memory & LLM limits. */
    fun captureScreenshotBase64(webView: WebView, maxWidthPx: Int = 1080): Pair<String, String>? {
        val w = webView.width.coerceAtLeast(360)
        val h = webView.height.coerceAtLeast(640)
        val scale = if (w > maxWidthPx) maxWidthPx.toFloat() / w.toFloat() else 1f
        val outW = (w * scale).toInt().coerceAtLeast(1)
        val outH = (h * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            canvas.scale(scale, scale)
            webView.draw(canvas)
            val stream = ByteArrayOutputStream()
            val webpFmt =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
                else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
            val okWebp = bitmap.compress(webpFmt, 82, stream)
            if (okWebp && stream.size() > 0) {
                Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP) to "image/webp"
            } else {
                stream.reset()
                bitmap.compress(Bitmap.CompressFormat.PNG, 95, stream)
                Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP) to "image/png"
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Pure-Kotlin RFC-8259 string literal escaper (works on JVM unit tests without Android org.json stubs). */
    internal fun jsStringLiteral(raw: String): String =
        buildString(raw.length + 2) {
            append('"')
            for (ch in raw) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    '<' -> append("\\u003C")
                    '\u2028' -> append("\\u2028")
                    '\u2029' -> append("\\u2029")
                    else -> if (ch.code < 0x20) append("\\u%04X".format(ch.code)) else append(ch)
                }
            }
            append('"')
        }
}
