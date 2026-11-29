package io.nekohasekai.sfa.vfs.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayScopeTest {
    @Test
    fun proxyGroupsHaveAClearNameAndStayHiddenUntilWired() {
        val groups = RelayScope.APP_DATA_PROXY_GROUPS
        assertEquals("app.data.proxy_groups", groups.wire)
        assertEquals("/appdata/proxy-groups", groups.root)
        assertFalse(groups.available)
        assertFalse(RelayScope.fixed.contains(groups))
        assertFalse(RelayScope.recommended().contains(groups))
        assertFalse(RelayScope.everything().contains(groups))
        assertEquals(groups, RelayScope.fromWire("app.data.proxy_groups"))
        assertNull(RelayScope.fromWire("app.data.groups"))
        assertTrue(RelayScope.fixed.isNotEmpty())
    }
}
