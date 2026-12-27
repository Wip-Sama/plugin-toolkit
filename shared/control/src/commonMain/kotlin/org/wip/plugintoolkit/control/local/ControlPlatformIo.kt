package org.wip.plugintoolkit.control.local

/**
 * Default maximum number of trailing bytes scanned when tailing a log file.
 */
internal const val DEFAULT_TAIL_MAX_BYTES: Long = 4L * 1024L * 1024L

/**
 * Reads up to [maxLines] trailing non-empty lines from [filePath] without loading the entire file
 * into memory. At most [maxBytes] bytes from the end of the file are scanned.
 */
internal expect suspend fun readLastLinesBounded(
    filePath: String,
    maxLines: Int,
    maxBytes: Long = DEFAULT_TAIL_MAX_BYTES
): List<String>

/**
 * Counts inactive job `sandbox/` directories under [root] using the same segment-validation and
 * non-symlink-following rules as `ScratchDiskManager.cleanOrphanSandboxesInRoot`.
 */
internal expect fun countOrphanSandboxesInRoot(root: String, activeJobIds: Set<String>): Int

/**
 * Reads `manifest.plugin.id` from a plugin JAR's `manifest.json` or `META-INF/manifest.json`.
 * Returns `null` when the file is missing, unreadable, or lacks a parseable manifest.
 */
internal expect fun readManifestPluginIdFromJar(filePath: String): String?
