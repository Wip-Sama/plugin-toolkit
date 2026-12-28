package org.wip.plugintoolkit.core.utils

import java.util.Locale

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual object PlatformLocalization {
    actual fun getSystemLanguage(): String = System.getProperty("user.language") ?: "en"

    actual fun setApplicationLanguage(languageCode: String) {
        Locale.setDefault(Locale.forLanguageTag(languageCode))
        java.util.ResourceBundle.clearCache()
    }
}
