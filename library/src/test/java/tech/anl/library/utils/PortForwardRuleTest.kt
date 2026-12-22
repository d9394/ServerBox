package tech.anl.library.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PortForwardRuleTest {

    @Test
    fun `three parts are listenPort, target host and target port`() {
        val rule = PortForwardRule.parse("8080:172.17.0.2:80")

        assertEquals(PortForwardRule(8080, "172.17.0.2", 80), rule)
        assertEquals(PortForwardProtocol.TCP, rule!!.protocol)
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
    fun `a udp suffix selects udp and tcp stays the default`() {
        assertEquals(
            PortForwardRule(5353, "127.0.0.1", 53, PortForwardProtocol.UDP),
            PortForwardRule.parse("5353:53/udp")
        )
        assertEquals(
            PortForwardRule(5353, "172.17.0.2", 53, PortForwardProtocol.UDP),
            PortForwardRule.parse("5353:172.17.0.2:53/UDP")
        )
        assertEquals(
            PortForwardRule(8080, "127.0.0.1", 80, PortForwardProtocol.TCP),
            PortForwardRule.parse("8080:80/tcp")
        )
        assertNull(PortForwardRule.parse("8080:80/sctp"))
        assertNull(PortForwardRule.parse("8080:80/"))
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
    fun `parseRules keeps one rule per protocol and listen port`() {
        val raw = """
            8080:80
            # a comment
            8080:127.0.0.1:81
            2222:22
            8080:53/udp
            8080:54/udp

        """.trimIndent()

        assertEquals(
            listOf(
                PortForwardRule(8080, "127.0.0.1", 80),
                PortForwardRule(2222, "127.0.0.1", 22),
                PortForwardRule(8080, "127.0.0.1", 53, PortForwardProtocol.UDP)
            ),
            PortForwards.parseRules(raw)
        )
    }
}
