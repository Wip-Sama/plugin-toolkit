package org.wip.plugintoolkit.api.processor

import com.google.devtools.ksp.processing.SymbolProcessorProvider
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertTrue

class ManifestProcessorProviderServiceTest {

    @Test
    fun testSymbolProcessorProviderRegistered() {
        val providers = ServiceLoader.load(SymbolProcessorProvider::class.java)
        assertTrue(
            providers.any { it is ManifestProcessorProvider },
            "Expected ManifestProcessorProvider to be registered via META-INF/services"
        )
    }
}
