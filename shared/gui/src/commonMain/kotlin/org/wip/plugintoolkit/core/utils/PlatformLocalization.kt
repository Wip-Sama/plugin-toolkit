package org.wip.plugintoolkit.core.utils

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect object PlatformLocalization {
    fun getSystemLanguage(): String
    fun setApplicationLanguage(languageCode: String)
}
