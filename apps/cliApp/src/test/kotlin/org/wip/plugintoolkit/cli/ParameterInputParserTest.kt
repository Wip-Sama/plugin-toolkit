package org.wip.plugintoolkit.cli

import org.wip.plugintoolkit.cli.core.ParameterInputParser
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ParameterInputParserTest {

    @Test
    fun testParseKeyValueAndAtFile() {
        val tempFile = Files.createTempFile("ptk_param_", ".txt").toFile()
        try {
            tempFile.writeText("from-file-content", Charsets.UTF_8)
            val parsed = ParameterInputParser.parseKeyValuePairs(
                listOf("name=alice", "payload=@${tempFile.absolutePath}", "expr=a=b=c")
            )
            assertEquals("alice", parsed["name"])
            assertEquals("from-file-content", parsed["payload"])
            assertEquals("a=b=c", parsed["expr"])
        } finally {
            tempFile.delete()
        }

        val bad = assertFailsWith<ToolkitException> {
            ParameterInputParser.parseKeyValuePairs(listOf("missingEquals"))
        }
        assertEquals(ToolkitErrorCode.INVALID_PARAMS, bad.code)

        val missingFile = assertFailsWith<ToolkitException> {
            ParameterInputParser.parseKeyValuePairs(listOf("x=@/does/not/exist/file.txt"))
        }
        assertEquals(ToolkitErrorCode.INVALID_PARAMS, missingFile.code)
    }

    @Test
    fun testMergePrecedence() {
        val paramsFile = File.createTempFile("ptk_params_", ".json")
        try {
            paramsFile.writeText("""{"a":"file","b":"file","c":"file"}""", Charsets.UTF_8)
            val merged = ParameterInputParser.mergeParams(
                paramsFile = paramsFile.absolutePath,
                paramsJson = """{"b":"json","c":"json"}""",
                stdinParams = true,
                kvPairs = listOf("c=flag"),
                stdinReader = { """{"a":"stdin","d":"stdin"}""" }
            )
            assertEquals("file", merged["a"])
            assertEquals("json", merged["b"])
            assertEquals("flag", merged["c"])
            assertEquals("stdin", merged["d"])
        } finally {
            paramsFile.delete()
        }
    }
}
