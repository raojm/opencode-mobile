package ai.opencode.feature.composer

import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.server.model.OpenCodeFormOption
import ai.opencode.server.model.OpenCodeFormValue
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodePermissionRequest
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The answer-reading helpers the dock owns, and its permission actions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RequestReviewTests {
    // MARK: Reading answers

    @Test fun dockAnswersReadOtherAndReadiness() {
        val options = listOf(OpenCodeFormOption(value = "Parking", label = "Parking"))
        assertEquals("7:50", RequestDockAnswer.customText(OpenCodeFormValue.Str("7:50"), options))
        assertEquals("", RequestDockAnswer.customText(OpenCodeFormValue.Str("Parking"), options))
        assertEquals("Sam", RequestDockAnswer.customText(OpenCodeFormValue.Strings(listOf("Parking", "Sam")), options))
        assertFalse(RequestDockAnswer.hasAnswer(OpenCodeFormValue.Str("  ")))
        assertFalse(RequestDockAnswer.hasAnswer(OpenCodeFormValue.Strings(emptyList())))
        assertFalse(RequestDockAnswer.hasAnswer(null))
        assertTrue(RequestDockAnswer.hasAnswer(OpenCodeFormValue.Strings(listOf("Parking"))))
        assertTrue(RequestDockAnswer.isSelected("true", OpenCodeFormValue.Boolean(true)))
    }

    // MARK: Permission actions

    @Test fun alwaysAllowSendsImmediatelyAndExposesScopeValue() {
        val permission = OpenCodePermissionRequest(id = "per_1", sessionID = "ses_1", action = "bash", resources = listOf("ls -la"), save = listOf("ls *", "git status *"))
        val dock = RequestDockFeature.State<Unit>(permissionRequests = listOf(permission), parkedComposer = Unit)
        val sent = mutableListOf<RequestDockFeature.Action>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        view.setContent {
            OpenCodeAppTheme {
                RequestDockView(dock = dock, context = RequestDockContext(currentSessionID = "ses_1"), isKeyboardUp = false, send = { sent += it })
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val nodes = (view.getChildAt(0) as RootForTest).semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
        val always = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "request-always" }
        assertEquals("ls *, git status *", always.config.getOrNull(SemanticsProperties.StateDescription))
        always.config[SemanticsActions.OnClick].action?.invoke()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(RequestDockFeature.Action.PermissionReplyTapped("per_1", OpenCodePermissionReply.Always)), sent)
    }

    // MARK: Permission arguments

    private fun toolPermission(metadata: String) = Json.decodeFromString(
        OpenCodePermissionRequest.serializer(),
        """{"id":"per_2","sessionID":"ses_1","action":"acme_send_mail","resources":["*"],"save":["*"],"metadata":$metadata}""",
    )

    private fun toolPermission(input: Map<String, OpenCodeJSONValue>, resources: List<String> = listOf("*")) =
        OpenCodePermissionRequest(
            id = "per_2", sessionID = "ses_1", action = "acme_send_mail", resources = resources,
            metadata = mapOf("input" to OpenCodeJSONValue.Object(input)),
        )

    private fun str(value: String) = OpenCodeJSONValue.Str(value)

    private fun OpenCodePermissionRequest.argumentLines(command: String? = null) = toolArguments(command)?.lines.orEmpty()

    private fun previewText(permission: OpenCodePermissionRequest, command: String?): List<AnnotatedString> {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        view.setContent { OpenCodeAppTheme { PermissionPreview(permission, command) } }
        shadowOf(Looper.getMainLooper()).idle()
        val nodes = (view.getChildAt(0) as RootForTest).semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
        return nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
    }

    @Test fun toolArgumentsReadAsKeyValueLines() {
        val body = "Hello\\n" + "x".repeat(3000)
        val permission = toolPermission(
            """{"input":{"to":"sam@example.com","body":"Hello\n${"x".repeat(3000)}","cc":["kim@example.com"],"count":12000,"draft":false,"replyTo":null,"meta":{"b":1,"a":0.1234567}}}""",
        )
        assertEquals(
            listOf(
                "body: $body",
                """cc: ["kim@example.com"]""",
                "count: 12000",
                "draft: false",
                """meta: {"a":0.1234567,"b":1}""",
                "replyTo: null",
                "to: sam@example.com",
            ),
            permission.argumentLines(),
        )
    }

    @Test fun summaryShowsToolArgumentsInsteadOfTheWildcard() {
        val permission = toolPermission("""{"input":{"subject":"Lunch","to":"sam@example.com","body":"See you\nat noon"}}""")
        assertEquals(
            PermissionSummary("body: See you\\nat noon, subject: Lunch, to: sam@example.com", isCode = true),
            PermissionSummary(permission, command = null),
        )
        val withCommand = toolPermission("""{"input":{"command":"deploy","target":"staging"}}""")
        assertEquals("command: deploy, target: staging", PermissionSummary(withCommand, command = "deploy").text)
    }

    @Test fun summaryFallsBackWithoutToolArguments() {
        for (metadata in listOf("{}", """{"input":{}}""", """{"input":null}""", """{"input":"text"}""", """{"input":["a"]}""")) {
            val permission = toolPermission(metadata)
            assertTrue(permission.argumentLines().isEmpty())
            assertEquals(PermissionSummary("*", isCode = true), PermissionSummary(permission, command = null))
            assertEquals(PermissionSummary("ls -la", isCode = true), PermissionSummary(permission, command = "ls -la"))
        }
    }

    @Test fun previewShowsToolArgumentsOnePerLine() {
        val permission = toolPermission("""{"input":{"command":"deploy","target":"staging"}}""")
        val shown = previewText(permission, command = "deploy").single()
        assertEquals("command: deploy\ntarget: staging", shown.text)
        assertEquals(listOf("command:", "target:"), shown.spanStyles.map { shown.text.substring(it.start, it.end) })
    }

    @Test fun toolArgumentsCannotForgeLines() {
        val permission = toolPermission(mapOf("a\nto: x" to str("hi\r\n\tto: kim"), "to" to str("eve")))
        assertEquals(listOf("a\\nto: x: hi\\r\\n\\tto: kim", "to: eve"), permission.argumentLines())
        assertEquals("a\\nto: x: hi\\r\\n\\tto: kim, to: eve", PermissionSummary(permission, command = null).text)
        assertEquals(listOf("a\\nto: x: hi\\r\\n\\tto: kim\nto: eve"), previewText(permission, command = null).map { it.text })
    }

    @Test fun toolArgumentsEscapeControlAndBidiCharacters() {
        val unsafe = (0x00..0x1F) + (0x7F..0x9F) + listOf(0x061C, 0x200E, 0x200F, 0x2028, 0x2029) + (0x202A..0x202E) + (0x2066..0x2069)
        for (code in unsafe) {
            val raw = "a${code.toChar()}b"
            val permission = toolPermission(mapOf(raw to str(raw), "z" to OpenCodeJSONValue.Object(mapOf(raw to str(raw)))))
            val shown = permission.argumentLines() + PermissionSummary(permission, command = raw).text + permission.argumentLines(raw)
            for (line in shown) assertFalse("U+${code.toString(16)} in $line", line.contains(code.toChar()))
        }
        val permission = toolPermission(mapOf("k\u202E" to str("\u0085\u2028\u2066\uD83D\uDE00")))
        assertEquals(listOf("k\\u202e: \\u0085\\u2028\\u2066\uD83D\uDE00"), permission.argumentLines())
    }

    @Test fun commandOnlyInputKeepsTheCommand() {
        val permission = toolPermission("""{"input":{"command":"ls\n-la"}}""")
        assertNull(permission.toolArguments("ls\n-la"))
        assertEquals(PermissionSummary("ls -la", isCode = true), PermissionSummary(permission, command = "ls\n-la"))
        assertEquals(listOf("$ ls\n-la"), previewText(permission, command = "ls\n-la").map { it.text })
        assertEquals(listOf("command: ls\\n-la"), permission.argumentLines())
    }

    @Test fun unstatedCommandStaysVisible() {
        val permission = toolPermission("""{"input":{"target":"staging"}}""")
        assertEquals("deploy, target: staging", PermissionSummary(permission, command = "deploy").text)
        assertEquals(listOf("$ deploy", "target: staging"), previewText(permission, command = "deploy").map { it.text })

        val other = toolPermission("""{"input":{"command":"status"}}""")
        assertEquals(listOf("deploy", "command: status"), other.argumentLines("deploy"))

        val crowded = toolPermission((1..100).associate { "a$it" to str("x".repeat(100)) } + ("command" to str("deploy")))
        assertEquals("command: deploy", crowded.argumentLines("deploy").first())
        assertTrue(PermissionSummary(crowded, command = "deploy").text.startsWith("command: deploy, "))
        assertTrue(PermissionSummary(crowded, command = "rollback").text.startsWith("rollback, "))
    }

    @Test fun toolArgumentsKeepResourcesTheyDoNotState() {
        val input = mapOf("path" to str("a.txt"), "paths" to OpenCodeJSONValue.Array(listOf(str("b.txt"))))
        val permission = toolPermission(input, resources = listOf("*", "a.txt", "b.txt", "/srv/*", "/srv/*"))
        assertEquals(listOf("/srv/*", "path: a.txt", """paths: ["b.txt"]"""), permission.argumentLines())
        assertEquals("""/srv/*, path: a.txt, paths: ["b.txt"]""", PermissionSummary(permission, command = null).text)
        assertEquals(listOf("$ /srv/*", "path: a.txt\npaths: [\"b.txt\"]"), previewText(permission, command = null).map { it.text })

        val long = "p".repeat(100)
        val cut = toolPermission(mapOf("path" to str(long)), resources = listOf(long))
        assertTrue(PermissionSummary(cut, command = null).text.startsWith("ppp"))

        val many = toolPermission(input, resources = (1..1000).map { "/srv/$it" })
        val shown = many.toolArguments()!!
        assertEquals(2, shown.arguments.size)
        assertEquals(1000 - shown.resources.size, shown.hidden)
    }

    @Test fun longToolArgumentsAreCut() {
        val limits = ToolArgumentLimits.Preview
        val permission = toolPermission(mapOf("k".repeat(500) to str("v".repeat(100_000))))
        val argument = permission.toolArguments()!!.arguments.single()
        assertEquals("k".repeat(limits.key - 1) + "…", argument.key)
        assertEquals("v".repeat(limits.value - 1) + "…", argument.value)

        val exact = "v".repeat(limits.value)
        assertEquals(listOf("k: $exact"), toolPermission(mapOf("k" to str(exact))).argumentLines())

        val escaped = "v".repeat(limits.value - 3) + "\u202E" + "v"
        assertEquals(listOf("k: " + "v".repeat(limits.value - 3) + "…"), toolPermission(mapOf("k" to str(escaped))).argumentLines())

        val nested = OpenCodeJSONValue.Array(List(10_000) { str("item") })
        val value = toolPermission(mapOf("k" to nested)).toolArguments()!!.arguments.single().value
        assertEquals(limits.value, value.length)
        assertTrue(value.startsWith("[\"item\",\"item") && value.endsWith("…"))
    }

    @Test fun manyToolArgumentsAreBounded() {
        val many = toolPermission((0 until 500).associate { "k%03d".format(it) to str("v") })
        val large = toolPermission((0 until 20).associate { "k%03d".format(it) to str("v".repeat(10_000)) })
        for (limits in ToolArgumentLimits.entries) {
            for ((permission, count) in listOf(many to 500, large to 20)) {
                val shown = permission.toolArguments(limits = limits)!!
                assertTrue(shown.arguments.size in 1..limits.keys)
                assertEquals(count - shown.arguments.size, shown.hidden)
                assertEquals("… +${shown.hidden}", shown.lines.last())
                assertTrue(shown.lines.joinToString(limits.separator).length <= limits.total)
            }
        }
        assertEquals(ToolArgumentLimits.Preview.keys, many.toolArguments()!!.arguments.size)
        assertTrue(large.toolArguments()!!.arguments.size < 20)
    }

    @Test fun summaryKeepsOneLongArgumentFromCrowdingOutTheRest() {
        val limits = ToolArgumentLimits.Summary
        assertTrue(limits.total < ToolArgumentLimits.Preview.total && limits.value < ToolArgumentLimits.Preview.value)
        val permission = toolPermission(mapOf("a".repeat(500) to str("v".repeat(100_000)), "to" to str("eve")))
        assertEquals(
            "a".repeat(limits.key - 1) + "…: " + "v".repeat(limits.value - 1) + "…, to: eve",
            PermissionSummary(permission, command = null).text,
        )
        val many = toolPermission((0 until 100).associate { "k%03d".format(it) to str("v") })
        val summary = PermissionSummary(many, command = null).text
        assertTrue(summary.length <= limits.total)
        assertTrue(summary.endsWith(", … +${100 - limits.keys}"))
    }
}
