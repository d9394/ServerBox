package tech.anl.library.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PortForwardRuleTest {

    @Test
    fun `three parts are listenPort, target host and target port`() {
        val rule = PortForwardRule.parse("8080:172.17.0.2:80")

        assertEquals(PortForwardRule(8080, "172.17.0.2", 80), rule)
    }

    @Test
    fun `two parts default the target host to loopback`() {
        assertEquals(PortForwardRule(9000, "127.0.0.1", 9000), PortForwardRule.parse("9000"))
        assertEquals(PortForwardRule(9000, "127.0.0.1", 80), PortForwardRule.parse("9000:80"))
        assertEquals(PortForwardRule(9000, "127.0.0.1", 80), PortForwardRule.parse("  9000 : 80  "))
    }

    @Test
    fun `arrows and equals signs work as separators`() {
        assertEquals(PortForwardRule(2222, "127.0.0.1", 22), PortForwardRule.parse("2222>22"))
        assertEquals(PortForwardRule(2222, "10.0.0.5", 22), PortForwardRule.parse("2222=10.0.0.5:22"))
    }

    @Test
    fun `blank lines, comments and garbage are ignored`() {
        assertNull(PortForwardRule.parse(""))
        assertNull(PortForwardRule.parse("   "))
        assertNull(PortForwardRule.parse("# 8080:80"))
        assertNull(PortForwardRule.parse("http:80"))
        assertNull(PortForwardRule.parse("8080:host:not-a-port"))
        assertNull(PortForwardRule.parse("0:80"))
        assertNull(PortForwardRule.parse("70000:80"))
        assertNull(PortForwardRule.parse("8080:host:80:extra"))
    }

    @Test
    fun `parseRules keeps one rule per listen port and skips the rest`() {
        val raw = """
            8080:80
            # a comment
            8080:127.0.0.1:81
            2222:22

        """.trimIndent()

        assertEquals(
            listOf(PortForwardRule(8080, "127.0.0.1", 80), PortForwardRule(2222, "127.0.0.1", 22)),
            PortForwards.parseRules(raw)
        )
    }
}
