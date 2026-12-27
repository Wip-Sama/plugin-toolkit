package org.wip.plugintoolkit.core.update

import org.wip.plugintoolkit.features.plugin.logic.PluginPathValidation
import org.wip.plugintoolkit.features.plugin.logic.parseHttpUrl

/**
 * Security validation and signed SHA-256 manifest parsing utilities for application self-updates.
 */
internal object UpdateSecurity {
    const val RELEASES_LATEST_URL: String =
        "https://api.github.com/repos/Wip-Sama/plugin-toolkit/releases/latest"
    const val MAX_RELEASE_JSON_BYTES: Long = 2L * 1024L * 1024L
    const val MAX_MANIFEST_BYTES: Long = 1024L * 1024L
    const val MAX_SIGNATURE_BYTES: Long = 64L * 1024L
    const val MAX_REDIRECTS: Int = 5

    private const val HTTPS_DEFAULT_PORT: Int = 443
    private const val EXPECTED_GITHUB_RELEASES_PREFIX: String = "/wip-sama/plugin-toolkit/releases/"
    private const val EXPECTED_API_RELEASES_PREFIX: String = "/repos/wip-sama/plugin-toolkit/releases/"

    private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val MANIFEST_LINE_REGEX = Regex("^([0-9a-fA-F]{64})\\s+\\*?(.+)$")
    private val TRUSTED_GITHUB_RELEASE_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )
    private val KNOWN_MANIFEST_NAMES = setOf(
        "sha256sums",
        "sha256sums.txt",
        "sha256sums.sha256",
        "checksums.sha256",
        "checksums.txt"
    )

    /**
     * Validates that [fileName] is a safe, plain filename with no path separators,
     * traversal sequences, drive specifiers, control characters, or Windows reserved names.
     */
    fun sanitizeFileName(fileName: String): String? {
        return if (PluginPathValidation.isValidPlainFileName(fileName)) fileName else null
    }

    /**
     * Validates that [checksum] is a 64-character hexadecimal SHA-256 digest.
     */
    fun isValidSha256Hex(checksum: String): Boolean {
        return SHA256_HEX_REGEX.matches(checksum.trim())
    }

    /**
     * Enforces that [url] uses HTTPS on port 443 targeting a trusted GitHub release host
     * without userinfo or control characters.
     */
    fun isTrustedReleaseDownloadUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) {
            return false
        }
        val schemeDelimiterIndex = trimmed.indexOf("://")
        if (schemeDelimiterIndex <= 0) return false
        val afterScheme = trimmed.substring(schemeDelimiterIndex + 3)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || '@' in authority) {
            return false
        }
        val parsed = runCatching { parseHttpUrl(trimmed) }.getOrNull() ?: return false
        if (parsed.scheme != "https" || parsed.port != HTTPS_DEFAULT_PORT) {
            return false
        }
        val normalizedHost = parsed.host.lowercase()
        if (normalizedHost !in TRUSTED_GITHUB_RELEASE_HOSTS) {
            return false
        }
        if (normalizedHost == "github.com" || normalizedHost == "api.github.com") {
            val pathStart = afterScheme.indexOf('/')
            if (pathStart < 0) return false
            val rawPath = afterScheme.substring(pathStart).substringBefore('?').substringBefore('#').lowercase()
            val expectedPrefix = if (normalizedHost == "github.com") {
                EXPECTED_GITHUB_RELEASES_PREFIX
            } else {
                EXPECTED_API_RELEASES_PREFIX
            }
            if (!rawPath.startsWith(expectedPrefix) ||
                rawPath.contains("..") ||
                rawPath.contains("%2e") ||
                rawPath.contains('\\') ||
                rawPath.contains("%5c")
            ) {
                return false
            }
        }
        return true
    }

    /**
     * Locates the SHA-256 release checksum manifest asset within a GitHub release's assets.
     * Prefers well-known manifest filenames with a companion `.sig` asset, then any `*.sha256`
     * asset with a companion `.sig`, falling back to unsigned candidates for diagnostic logging.
     */
    fun findChecksumManifestAsset(assets: List<GithubAsset>): GithubAsset? {
        val safeCandidates = assets.mapNotNull { asset ->
            val safeName = sanitizeFileName(asset.name) ?: return@mapNotNull null
            val lower = safeName.lowercase()
            if (lower.endsWith(".sig")) return@mapNotNull null
            val isKnown = lower in KNOWN_MANIFEST_NAMES
            val isSha256Ext = lower.endsWith(".sha256")
            if (!isKnown && !isSha256Ext) return@mapNotNull null
            Triple(asset, safeName, isKnown)
        }
        return safeCandidates.firstOrNull { (_, safeName, isKnown) ->
            isKnown && findSignatureAsset(assets, safeName) != null
        }?.first
            ?: safeCandidates.firstOrNull { (_, safeName, _) ->
                findSignatureAsset(assets, safeName) != null
            }?.first
            ?: safeCandidates.firstOrNull { (_, _, isKnown) -> isKnown }?.first
            ?: safeCandidates.firstOrNull()?.first
    }

    /**
     * Locates the companion detached signature asset (`<manifestName>.sig`) for [manifestName].
     */
    fun findSignatureAsset(assets: List<GithubAsset>, manifestName: String): GithubAsset? {
        val expectedSigName = "$manifestName.sig"
        return assets.firstOrNull { asset ->
            val safeName = sanitizeFileName(asset.name) ?: return@firstOrNull false
            safeName.equals(expectedSigName, ignoreCase = true)
        }
    }

    /**
     * Parses a standard `sha256sum`-formatted manifest into a map of plain filename -> lowercase SHA-256 hex.
     * Malformed entries, entries with unsafe filenames, and conflicting duplicate entries
     * (including case-insensitive collisions with differing digests) are rejected.
     */
    fun parseSha256Manifest(manifestContent: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val lowerToCanonical = mutableMapOf<String, String>()
        val conflictedKeys = mutableSetOf<String>()

        manifestContent.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val match = MANIFEST_LINE_REGEX.matchEntire(line) ?: return@forEach
            val digest = match.groupValues[1].lowercase()
            val candidateName = match.groupValues[2].trim()
            val safeName = sanitizeFileName(candidateName) ?: return@forEach
            val lowerKey = safeName.lowercase()

            if (lowerKey in conflictedKeys) return@forEach
            val existingCanonical = lowerToCanonical[lowerKey]
            if (existingCanonical != null) {
                if (result[existingCanonical] != digest) {
                    result.remove(existingCanonical)
                    conflictedKeys.add(lowerKey)
                }
                return@forEach
            }
            lowerToCanonical[lowerKey] = safeName
            result[safeName] = digest
        }
        return result
    }
}
