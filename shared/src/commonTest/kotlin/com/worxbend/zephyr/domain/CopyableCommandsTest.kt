package com.worxbend.zephyr.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class CopyableCommandsTest {
    @Test
    fun rendersTypedCommandsWithoutShellExpressions() {
        val install = SdkmanTransaction.Install("java", "21.0.5-tem").commands.single()
        val uninstall = SdkmanTransaction.Uninstall("java", "17.0.1-tem").commands.single()
        val setDefault = SdkmanTransaction.SetDefault("gradle", "8.14").commands.single()
        val refresh = SdkmanTransaction.RefreshMetadata.commands.single()
        val selfUpdate = SdkmanTransaction.SelfUpdate.commands.single()

        assertEquals("sdk install java 21.0.5-tem", install.copyableCommand())
        assertEquals("sdk uninstall java 17.0.1-tem", uninstall.copyableCommand())
        assertEquals("sdk default gradle 8.14", setDefault.copyableCommand())
        assertEquals("sdk update", refresh.copyableCommand())
        assertEquals("sdk selfupdate", selfUpdate.copyableCommand())
    }
}
