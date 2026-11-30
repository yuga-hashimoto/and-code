package com.yugahashimoto.andcode.runtime

import okhttp3.HttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.TimeUnit

/** Which wire protocol the fake server should speak. */
enum class FakeOpenCodeProtocol {
    V1,
    V2,
}

/**
 * A MockWebServer answering the OpenCode routes the protocol detector and the session list use.
 *
 * Routes are matched by path and query, never by request order, so tests can inspect exactly what
 * the target asked for. The V1 routes reproduce a 1.19.6 server: `api/info` is the web UI's HTML,
 * `global/health` is the JSON health check, and `session?scope=project` returns the whole project.
 */
class FakeOpenCodeServer(
    private val protocol: FakeOpenCodeProtocol,
) {
    private val server = MockWebServer()

    init {
        server.dispatcher = RoutingDispatcher()
        server.start()
    }

    val port: Int
        get() = server.port

    val baseUrl: String
        get() = server.url("/").toString()

    fun shutdown() {
        server.shutdown()
    }

    /** Every request that completed so far, in arrival order. Read once, after the operation. */
    fun requests(): List<RecordedRequest> {
        val count = server.requestCount
        return List(count) {
            server.takeRequest(5, TimeUnit.SECONDS)
                ?: error("The fake server recorded $count requests but returned fewer")
        }
    }

    fun sessionRequests(): List<RecordedRequest> {
        val sessionPath = if (protocol == FakeOpenCodeProtocol.V1) "/session" else "/api/session"
        return requests().filter { it.requestUrl?.encodedPath == sessionPath }
    }

    private inner class RoutingDispatcher : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = request.requestUrl ?: return notFound()
            if (request.method != "GET") return notFound()
            return when (protocol) {
                FakeOpenCodeProtocol.V1 -> dispatchV1(url)
                FakeOpenCodeProtocol.V2 -> dispatchV2(url)
            }
        }
    }

    private fun dispatchV1(url: HttpUrl): MockResponse =
        when (url.encodedPath) {
            "/api/info" -> html()
            "/global/health" -> json("""{"healthy":true,"version":"1.19.6"}""")
            "/project" -> json(V1_PROJECTS)
            "/session" -> v1Sessions(url)
            else -> notFound()
        }

    private fun v1Sessions(url: HttpUrl): MockResponse {
        val directory = url.queryParameter("directory")
        val scope = url.queryParameter("scope")
        val body =
            when {
                directory == PROJECT_WORKTREE && scope == "project" -> V1_PROJECT_SESSIONS
                directory == PROJECT_WORKTREE && scope == null -> V1_ROOT_SESSION
                directory == null && scope == null -> V1_UNSCOPED_SESSIONS
                else -> return notFound()
            }
        return json(body)
    }

    private fun dispatchV2(url: HttpUrl): MockResponse =
        when (url.encodedPath) {
            "/api/info" -> json("""{"version":"2.0.28","pid":1,"urls":[],"paths":{},"capabilities":{}}""")
            "/api/project" -> json(V2_PROJECTS)
            "/api/session" -> v2Sessions(url)
            else -> notFound()
        }

    private fun v2Sessions(url: HttpUrl): MockResponse {
        val directory = url.queryParameter("directory")
        val body =
            when {
                directory == null -> V2_ALL_SESSIONS
                directory == PROJECT_WORKTREE -> V2_ROOT_SESSION
                else -> return notFound()
            }
        return json(body)
    }

    private fun json(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun html(): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/html")
            .setBody("<html><body>OpenCode</body></html>")

    private fun notFound(): MockResponse = MockResponse().setResponseCode(404)

    private companion object {
        const val PROJECT_WORKTREE = "/repo"

        val V1_PROJECTS =
            """[{"id":"global","worktree":"/","name":"Global"},""" +
                """{"id":"repo","worktree":"/repo","name":"Repo"}]"""

        val V1_ROOT_CHAT = v1Session("ses_root", "/repo", "Root chat", created = 3000)

        // The root chat is repeated here so that the unscoped and project listings overlap.
        val V1_UNSCOPED_SESSIONS =
            jsonArray(V1_ROOT_CHAT, v1Session("ses_global", "/", "Global chat", created = 1000))

        val V1_ROOT_SESSION = jsonArray(V1_ROOT_CHAT)

        val V1_PROJECT_SESSIONS =
            jsonArray(
                v1Session("ses_archived_sub", "/repo/sub", "Archived subfolder chat", created = 9000, archived = 9000),
                v1Session("ses_sub", "/repo/sub", "Subfolder chat", created = 4000),
                V1_ROOT_CHAT,
            )

        val V2_PROJECTS =
            """{"data":[{"id":"global","canonical":"/","name":"Global"},""" +
                """{"id":"repo","canonical":"/repo","name":"Repo"}]}"""

        val V2_ALL_SESSIONS =
            jsonDataArray(
                v2Session("ses_sub", "repo", "Subfolder chat", "/repo/sub", created = 4000),
                v2Session("ses_root", "repo", "Root chat", "/repo", created = 3000),
                v2Session("ses_global", "global", "Global chat", "/", created = 1000),
            )

        val V2_ROOT_SESSION = jsonDataArray(v2Session("ses_root", "repo", "Root chat", "/repo", created = 3000))
    }
}

private fun jsonArray(vararg elements: String): String = elements.joinToString(prefix = "[", postfix = "]")

private fun jsonDataArray(vararg elements: String): String = """{"data":${jsonArray(*elements)}}"""

private fun v1Session(
    id: String,
    directory: String,
    title: String,
    created: Long,
    archived: Long? = null,
): String {
    val archivedField = archived?.let { ""","archived":$it""" }.orEmpty()
    return """{"id":"$id","directory":"$directory","title":"$title",""" +
        """"time":{"created":$created,"updated":$created$archivedField}}"""
}

private fun v2Session(
    id: String,
    projectId: String,
    title: String,
    directory: String,
    created: Long,
): String =
    """{"id":"$id","projectID":"$projectId","title":"$title",""" +
        """"location":{"directory":"$directory"},"time":{"created":$created,"updated":$created}}"""
