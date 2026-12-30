package eu.coredo.flipcalls

import eu.coredo.flipcalls.CallModel.Action
import eu.coredo.flipcalls.CallModel.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AuditTest {
    @get:Rule val tmp = TemporaryFolder()
    private val t = 1_798_000_000_000L
    private val hash = AuditHash(ByteArray(32) { it.toByte() })
    private fun json(t: Long, ev: String, fields: List<Pair<String, Any?>>) = AuditJson.line(t, ev, fields, hash)

    private val ringing = Snapshot("org.thoughtcrime.securesms", "0|org.thoughtcrime.securesms|71|+420777123456|10234",
        tag = "+420777123456", channel = "calls_v4", category = "call", ongoing = true, fullScreen = true, callStyleType = 1,
        hasAnswerIntent = true, hasDeclineIntent = true, actions = listOf(Action("Decline", false), Action("Answer", true)),
        title = "Jana Novakova", text = "Incoming Signal call from Jana Novakova", personName = "Jana Novakova",
        postTime = t - 500)

    private fun notif(s: Snapshot, posted: String = s.pkg) = json(t, "notif", AuditJson.notif(s, posted, 71,
        AuditJson.phase(s, CallModel.classify(s, listOf(s), t), listOf(s), t), repost = false, ongoing = true, fgs = false,
        summary = false, category = s.category, buttons = listOf(
            AuditJson.Button("broadcast", AuditJson.sem("Decline", "decline")),
            AuditJson.Button("activity", AuditJson.sem("Answer")))))

    @Test fun stringsAreEscaped() {
        assertEquals("\"a\\\"b\\\\c\\nd\\te\\u0001\\u2028\"", AuditJson.quote("a\"b\\c\nd\te\u0001\u2028"))
        assertEquals("{\"t\":5,\"ev\":\"x\",\"s\":\"q\\\"\",\"n\":null,\"b\":true,\"i\":3,\"f\":null,\"l\":[{\"k\":1}]}",
            json(5, "x", listOf("s" to "q\"", "n" to null, "b" to true, "i" to 3, "f" to Float.NaN,
                "l" to listOf(mapOf("k" to 1)))))
    }

    @Test fun notifHasNothingOfTheCaller() {
        val line = notif(ringing)
        for (secret in listOf("Jana", "Novakova", "420777", "777123456", "Incoming Signal", "Decline\"", "Answer"))
            assertFalse("$secret in $line", secret in line)
        assertEquals("{\"t\":$t,\"ev\":\"notif\",\"pkg\":\"org.thoughtcrime.securesms\",\"key\":\"${hash.of(ringing.key)}\"," +
            "\"id\":71,\"ch\":\"calls_v4\",\"phase\":\"INCOMING\",\"ongoing\":true,\"fgs\":false,\"summary\":false," +
            "\"cat\":\"call\",\"style\":\"call\",\"acts\":[{\"kind\":\"broadcast\",\"sem\":\"decline\"}," +
            "{\"kind\":\"activity\",\"sem\":\"answer\"}],\"fsi\":\"activity\",\"posted\":${t - 500}}", line)
    }

    @Test fun anImitationSaysBothPackages() {
        val line = notif(ringing, posted = CallListener.TEST_PKG)
        assertTrue(line, "\"pkg\":\"${CallListener.TEST_PKG}\",\"as\":\"org.thoughtcrime.securesms\"" in line)
    }

    @Test fun keysAreHashedUnderTheInstallsSecret() {
        val other = AuditHash(ByteArray(32) { 1 })
        assertEquals(hash.of(ringing.key), AuditHash(ByteArray(32) { it.toByte() }).of(ringing.key))
        assertEquals(12, hash.of(ringing.key).length)
        assertNotEquals(hash.of("a"), hash.of("b"))
        assertNotEquals(hash.of(ringing.key), other.of(ringing.key))
        // HMAC-SHA256 of "abc" under an all-zero key of 32 bytes, its first six bytes.
        assertEquals("fd7adb152c05", AuditHash(ByteArray(32)).of("abc"))
        assertEquals("{\"t\":1,\"ev\":\"x\",\"key\":null,\"ch\":null}",
            json(1, "x", listOf("key" to AuditKey(null), "ch" to AuditChannel(null))))
    }

    private fun channel(id: String) = json(1, "x", listOf("ch" to AuditChannel(id))).substringAfter("\"ch\":\"").dropLast(2)

    @Test fun channelIdsKeepNoNumbersOrAddresses() {
        assertEquals("incoming_calls42", channel("incoming_calls42"))
        assertEquals("chat_#_v2", channel("chat_420777123456_v2"))
        for (id in listOf("420777123456@s.whatsapp.net", "Jana Novakova", "+420777123456")) {
            val out = channel(id)
            assertEquals("other:${hash.of(id)}", out)
        }
    }

    @Test fun aRepostThatChangesNothingIsNoNews() {
        fun fields(s: Snapshot) = AuditJson.notif(s, s.pkg, 71, "INCOMING", false, true, false, false, "call", emptyList())
        assertEquals(AuditJson.signature(fields(ringing)), AuditJson.signature(fields(ringing.copy(postTime = t + 5_000))))
        for (changed in listOf(ringing.copy(channel = "calls_v3"), ringing.copy(key = "other"), ringing.copy(callStyleType = null),
                ringing.copy(fullScreen = false)))
            assertNotEquals(AuditJson.signature(fields(ringing)), AuditJson.signature(fields(changed)))
    }

    /** The writes are made on the audit's thread, in the order they were asked for; a read sees those before it. */
    @Test fun theLogWritesOffTheCallersThreadInOrder() {
        val tasks = ArrayDeque<Runnable>()
        val file = File(tmp.root, "log.jsonl")
        val log = AuditLog({ tasks.add(it) }, { AuditRing(file, 100, 10) }, { hash })
        for (i in 1..20) log.add(i.toLong(), "x", listOf("key" to AuditKey("k$i")))
        var read = emptyList<String>()
        log.read(0) { read = it() }
        log.add(21, "x", emptyList())
        assertFalse(file.exists())   // nothing done by the caller
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
        assertEquals((1..20).map { json(it.toLong(), "x", listOf("key" to AuditKey("k$it"))) }, read)
        assertEquals(21, file.readLines().size)
    }

    @Test fun aFailingWriteStaysInTheLog() {
        val failed = mutableListOf<Exception>()
        val log = AuditLog({ it.run() }, { AuditRing(tmp.root, 5, 2) }, { hash }) { failed += it }   // a directory: cannot append
        log.add(1, "x", emptyList())
        assertEquals(1, failed.size)
    }

    @Test fun phases() {
        val missed = ringing.copy(tag = "missed_call", callStyleType = null)
        assertEquals("ENDED", AuditJson.phase(missed, null, listOf(missed), t))
        val old = ringing.copy(tag = "ringing_call", callStyleType = null, postTime = t - CallModel.RING_MAX_MS - 1)
        assertEquals("ENDED", AuditJson.phase(old, null, listOf(old), t))
        val other = Snapshot("com.whatsapp", "k", channel = "other", ongoing = true, postTime = t)
        assertEquals("OTHER", AuditJson.phase(other, null, listOf(other), t))
    }

    @Test fun codes() {
        assertEquals("app_cancel", AuditJson.removal(8))
        assertEquals("timeout", AuditJson.removal(19))
        assertEquals("lockdown", AuditJson.removal(23))
        assertEquals("reason_99", AuditJson.removal(99))
        assertEquals(listOf("OFF", "ON", "DOZE", "DOZE_SUSPEND", "UNKNOWN"), listOf(1, 2, 3, 4, 0).map(AuditJson::display))
    }

    @Test fun cardDecisionsAreRecordedWhenNew() {
        val log = CardLog()
        assertTrue(log.news("k", "show", "new", 1))
        assertFalse(log.news("k", "keep", "unchanged", 1))
        assertTrue(log.news("k", "show", "new", 1))   // a show is a start: always
        assertTrue(log.news("k", "hide", "inner_lit", 1))
        assertFalse(log.news("k", "hide", "inner_lit", 1))
        assertFalse(log.news("k", "hide", "inner_lit", null))   // the card gone meanwhile: the same decision
        assertTrue(log.news("other", "hide", "another_call", null))
        assertFalse(log.news("k", "hide", "inner_lit", 1))
        log.retain(setOf("other"))
        assertTrue(log.news("k", "hide", "inner_lit", 1))   // a next call on the key
        assertFalse(log.news("other", "hide", "another_call", null))
    }

    // ---- the ring ---------------------------------------------------------------------------------------------

    private fun line(i: Int) = json(i.toLong(), "x", listOf("i" to i))

    @Test fun ringKeepsTheLastRecordsAndStaysBounded() {
        val file = File(tmp.root, "a.jsonl")
        val ring = AuditRing(file, max = 5, slack = 2)
        for (i in 1..50) {
            ring.append(line(i))
            assertTrue(file.readLines().size <= 7)
        }
        assertEquals((46..50).map(::line), ring.lines())
        assertEquals(listOf(line(49), line(50)), ring.lines(since = 49))
    }

    @Test fun ringOutlivesARestartAndACutLine() {
        val file = File(tmp.root, "a.jsonl")
        AuditRing(file, max = 5, slack = 2).apply { append(line(1)); append(line(2)) }
        file.appendText("{\"t\":3,\"ev\":\"x")   // killed in the middle of a write
        val again = AuditRing(file, max = 5, slack = 2)
        again.append(line(4))
        assertEquals(listOf(line(1), line(2), line(4)), again.lines())
        for (i in 5..20) again.append(line(i))
        assertEquals((16..20).map(::line), again.lines())
    }

    @Test fun theRealBound() = assertEquals(3000, Audit.MAX)

    /** A call on the closed phone with the inner display lit by the app (О29), as the records would read. */
    @Test fun sample() {
        val key = AuditKey(ringing.key)
        val lines = listOf(
            json(t - 900, "test", listOf("on" to true, "lease" to 900000L, "why" to "command")),
            notif(ringing, posted = CallListener.TEST_PKG),
            json(t + 1, "env", listOf("lid" to "closed", "lidClosed" to true, "angle" to 0f, "angleSrc" to "sensor",
                "inner" to AuditJson.display(2), "cover" to AuditJson.display(1), "locked" to true, "dnd" to AuditJson.dnd(1),
                "car" to false, "route" to AuditJson.route(1))),
            json(t + 2, "card", listOf("key" to key, "action" to "hide", "reason" to "inner_lit", "display" to null,
                "closed" to true, "innerLit" to true)),
            json(t + 4000, "flip", listOf("key" to key, "edge" to "open", "phase" to "INCOMING", "policy" to "ANSWER",
                "act" to "ANSWER", "why" to null)),
            json(t + 4300, "act", listOf("key" to key, "what" to "answer", "by" to "open", "result" to "sent")),
            json(t + 9000, "gone", listOf("key" to key, "reason" to AuditJson.removal(8))),
        )
        lines.forEach(::println)
        assertTrue(lines.all { it.startsWith("{\"t\":") && it.endsWith("}") && '\n' !in it })
    }
}
