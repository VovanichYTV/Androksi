package com.androksi.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Minimal Cloudflare API client used to auto-deploy the user's own Worker relay
 * from within the app (the "Свой Worker" wizard).
 *
 * The token is used in memory. The user selects an account before upload.
 * Errors are shown locally. No token or account ID belongs in the activity log.
 */
object CloudflareWorkerApi {

    const val SCRIPT_NAME = "androksi-relay"
    private const val API = "https://api.cloudflare.com/client/v4"

    /** The relay script (ES module). Mirrors Flowseal's tg-ws-proxy Worker. */
    val WORKER_CODE: String = """
import { connect } from "cloudflare:sockets";

function toBytes(data) {
	if (data instanceof ArrayBuffer) {
		return new Uint8Array(data);
	}
	if (typeof data === "string") {
		return new TextEncoder().encode(data);
	}
	if (data && typeof data.arrayBuffer === "function") {
		return data.arrayBuffer().then((ab) => new Uint8Array(ab));
	}
	return new Uint8Array();
}

export default {
	async fetch(request) {
		const url = new URL(request.url);
		if ((request.headers.get("Upgrade") || "").toLowerCase() !== "websocket") {
			return new Response("Expected websocket", { status: 426 });
		}
		if (url.pathname !== "/apiws") {
			return new Response("Not found", { status: 404 });
		}

		const dst = url.searchParams.get("dst");
		const targets = {1:"149.154.175.50",2:"149.154.167.51",3:"149.154.175.100",
			4:"149.154.167.91",5:"149.154.171.5",203:"91.105.192.100"};
		if (!dst || targets[url.searchParams.get("dc")] !== dst) {
			return new Response("Unsupported Telegram DC", {status: 400});
		}
		const pair = new WebSocketPair();
		const client = pair[0];
		const server = pair[1];
		server.binaryType = "arraybuffer";
		server.accept();

		const socket = connect({ hostname: dst, port: 443 });
		const tcpReader = socket.readable.getReader();
		const tcpWriter = socket.writable.getWriter();

		server.addEventListener("message", async (event) => {
			try {
				await tcpWriter.write(await toBytes(event.data));
			} catch {
				try {
					server.close(1011, "tcp write failed");
				} catch {}
			}
		});

		server.addEventListener("close", async () => {
			try {
				await tcpWriter.close();
			} catch {}
			try {
				socket.close();
			} catch {}
		});

		(async () => {
			try {
				while (true) {
					const { value, done } = await tcpReader.read();
					if (done) {
						break;
					}
					if (value) {
						server.send(value);
					}
				}
			} catch {
			} finally {
				try {
					server.close();
				} catch {}
				try {
					tcpReader.releaseLock();
				} catch {}
				try {
					socket.close();
				} catch {}
			}
		})();

		return new Response(null, { status: 101, webSocket: client,
            headers: { "Sec-WebSocket-Protocol": "binary" } });
	},
};
""".trimIndent()

    open class CloudflareApiException(message: String) : Exception(message)

    /**
     * The account has no workers.dev subdomain yet. Cloudflare returns a 404
     * ("You do not have a workers.dev subdomain"); the fix is simply to open the
     * Workers & Pages page once, which creates the subdomain automatically.
     */
    class SubdomainMissingException : CloudflareApiException(
        "У этого аккаунта Cloudflare ещё нет workers.dev поддомена. " +
            "Откройте страницу Workers & Pages один раз — поддомен создастся сам, " +
            "а затем нажмите «Развернуть Worker» ещё раз."
    )

    private fun isSubdomainMissing(e: CloudflareApiException): Boolean {
        val m = e.message?.lowercase() ?: return false
        return m.contains("workers.dev subdomain") || (m.contains("404") && m.contains("subdomain"))
    }

    data class Account(val id: String, val name: String)

    /** Accounts the token can access. */
    fun accounts(token: String): List<Account> {
        val body = request(token, "GET", "/accounts")
        val arr = JSONObject(body).optJSONArray("result") ?: JSONArray()
        val out = ArrayList<Account>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(Account(o.optString("id"), o.optString("name")))
        }
        if (out.isEmpty()) throw CloudflareApiException("Токен не даёт доступа ни к одному аккаунту.")
        return out
    }

    /** Current workers.dev subdomain, or null if not set. */
    fun subdomain(token: String, accountId: String): String? {
        val body = try {
            request(token, "GET", "/accounts/$accountId/workers/subdomain")
        } catch (e: CloudflareApiException) {
            if (isSubdomainMissing(e)) throw SubdomainMissingException()
            throw e
        }
        val result = JSONObject(body).optJSONObject("result")
        return result?.optString("subdomain")?.takeIf { it.isNotBlank() }
    }

    /** Ensure the account has a workers.dev subdomain; create one if missing. */
    fun ensureSubdomain(token: String, accountId: String): String {
        subdomain(token, accountId)?.let { return it }
        val desired = "androksi-" + UUID.randomUUID().toString().take(6)
        val body = try {
            request(token, "PUT", "/accounts/$accountId/workers/subdomain",
                json = """{"subdomain":"$desired"}""")
        } catch (e: CloudflareApiException) {
            if (isSubdomainMissing(e)) throw SubdomainMissingException()
            throw e
        }
        val result = JSONObject(body).optJSONObject("result")
        val sub = result?.optString("subdomain")?.takeIf { it.isNotBlank() }
            ?: throw CloudflareApiException(
                "Не удалось включить workers.dev поддомен. Откройте Cloudflare → " +
                    "Workers & Pages один раз, затем повторите попытку.")
        return sub
    }

    /**
     * Upload (create/update) the relay Worker. Returns its public URL, e.g.
     * https://androksi-relay.<subdomain>.workers.dev
     */
    fun deployWorker(token: String, accountId: String, subdomain: String): String {
        val boundary = "----androksi" + UUID.randomUUID().toString().replace("-", "")
        val metadata = """{"main_module":"worker.js","compatibility_date":"2024-01-01"}"""
        val body = buildMultipart(boundary, metadata, WORKER_CODE)
        val path = "/accounts/$accountId/workers/scripts/$SCRIPT_NAME"
        // deployWorker uses a raw multipart PUT (request() handles JSON only).
        val conn = (URL(API + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("User-Agent", "Androksi")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        val (code, text) = exchange(conn, body)
        if (code !in 200..299) {
            throw CloudflareApiException("Cloudflare отклонил деплой (HTTP $code): ${apiErrorMessage(text).replace(token, "***")}")
        }
        // Script upload and publication on workers.dev are separate operations.
        val publication = request(token, "POST", "$path/subdomain", """{"enabled":true}""")
        if (!JSONObject(publication).optBoolean("success")) {
            throw CloudflareApiException("Проверьте доступность Worker в разделе Workers & Pages.")
        }
        return "https://$SCRIPT_NAME.$subdomain.workers.dev"
    }

    /** Build the multipart/form-data body for the script upload. */
    internal fun buildMultipart(boundary: String, metadataJson: String, script: String): ByteArray {
        val out = ByteArrayOutputStream()
        fun write(s: String) = out.write(s.toByteArray(Charsets.UTF_8))
        write("--$boundary\r\n")
        write("Content-Disposition: form-data; name=\"metadata\"; filename=\"metadata\"\r\n")
        write("Content-Type: application/json\r\n\r\n")
        write(metadataJson)
        write("\r\n")
        write("--$boundary\r\n")
        write("Content-Disposition: form-data; name=\"worker.js\"; filename=\"worker.js\"\r\n")
        write("Content-Type: application/javascript+module\r\n\r\n")
        write(script)
        write("\r\n")
        write("--$boundary--\r\n")
        return out.toByteArray()
    }

    private fun request(token: String, method: String, path: String, json: String? = null): String {
        val conn = (URL(API + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("User-Agent", "Androksi")
            if (json != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        val (code, text) = exchange(conn, json?.toByteArray(Charsets.UTF_8))
        if (code == 401 || code == 403) {
            throw CloudflareApiException("Токен отклонён (HTTP $code). Проверьте, что токен создан с правом Workers Scripts: Edit.")
        }
        if (code !in 200..299) {
            throw CloudflareApiException("Cloudflare API ошибка (HTTP $code): ${apiErrorMessage(text).replace(token, "***")}")
        }
        return text
    }

    private fun exchange(conn: HttpURLConnection, data: ByteArray?): Pair<Int, String> {
        try {
            if (data != null) conn.outputStream.use { it.write(data) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            return code to stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally {
            conn.disconnect()
        }
    }

    /** Extract a human message from a Cloudflare error body, if present. */
    internal fun apiErrorMessage(body: String): String {
        return try {
            val o = JSONObject(body)
            val errors = o.optJSONArray("errors")
            if (errors != null && errors.length() > 0) {
                val e0 = errors.getJSONObject(0)
                val msg = e0.optString("message")
                if (msg.isNotBlank()) return msg
            }
            o.optString("message").takeIf { it.isNotBlank() } ?: body.take(200)
        } catch (e: Exception) {
            body.take(200)
        }
    }
}