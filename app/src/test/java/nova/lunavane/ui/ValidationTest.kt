package nova.lunavane.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ValidationTest {
    @Test
    fun `sanitize keeps hex characters only and limits length`() {
        assertEquals("8056c2e21c000001", sanitizeHexInput("8056-C2E2-1C00-0001", 16))
        assertEquals("abcdef", sanitizeHexInput("ABCDEF", 10))
        assertEquals("abc", sanitizeHexInput("ab cz", 16))
    }

    @Test
    fun `network id requires sixteen hex characters`() {
        assertTrue(isValidNetworkId("8056c2e21c000001"))
        assertTrue(isValidNetworkId("8056C2E21C000001"))
        assertFalse(isValidNetworkId("8056c2e21c00000"))
        assertFalse(isValidNetworkId("8056c2e21c00000g"))
    }

    @Test
    fun `moon ids must be non-zero`() {
        assertTrue(isValidMoonWorldId("8056c2e21c000001"))
        assertFalse(isValidMoonWorldId("0000000000000000"))
        assertTrue(isValidMoonSeed("abcdef1234"))
        assertFalse(isValidMoonSeed("0000000000"))
    }

    @Test
    fun `route prefixes accept ipv4 and ipv6 cidr notation`() {
        assertTrue(isValidRoutePrefix("10.0.0.0/8"))
        assertTrue(isValidRoutePrefix("0.0.0.0/0"))
        assertTrue(isValidRoutePrefix("192.168.1.1/32"))
        assertTrue(isValidRoutePrefix("fd00::/64"))
        assertTrue(isValidRoutePrefix("::/0"))
        assertTrue(isValidRoutePrefix("1:2:3:4:5:6:7:8/128"))
        assertTrue(isValidRoutePrefix(" 10.0.0.0/8 "))
    }

    @Test
    fun `route prefixes reject malformed values`() {
        assertFalse(isValidRoutePrefix(""))
        assertFalse(isValidRoutePrefix("10.0.0.0"))
        assertFalse(isValidRoutePrefix("10.0.0/8"))
        assertFalse(isValidRoutePrefix("10.0.0.0/33"))
        assertFalse(isValidRoutePrefix("256.0.0.0/8"))
        assertFalse(isValidRoutePrefix("01.0.0.0/8"))
        assertFalse(isValidRoutePrefix("not-a-prefix/8"))
        assertFalse(isValidRoutePrefix("fd00::/129"))
        assertFalse(isValidRoutePrefix("1:2:3:4:5:6:7:8:9/64"))
        assertFalse(isValidRoutePrefix("1::2::3/64"))
        assertFalse(isValidRoutePrefix("1:2:3:4:5:6:7/64"))
    }

    @Test
    fun `route prefixes become canonical routing rule keys`() {
        assertEquals("route:ipv4:10.0.0.0/8", canonicalRoutePrefixKey("10.0.0.0/8"))
        assertEquals("route:ipv4:0.0.0.0/0", canonicalRoutePrefixKey("0.0.0.0/0"))
        assertEquals("route:ipv4:192.0.2.0/24", canonicalRoutePrefixKey("192.0.2.5/24"))
        assertEquals("route:ipv6:fd00::/64", canonicalRoutePrefixKey("FD00::/64"))
        assertEquals("route:ipv6:2001:db8::/32", canonicalRoutePrefixKey("2001:0db8:0000::/32"))
        assertNull(canonicalRoutePrefixKey("not-a-prefix/8"))
        assertNull(canonicalRoutePrefixKey("10.0.0.0"))
    }
}
