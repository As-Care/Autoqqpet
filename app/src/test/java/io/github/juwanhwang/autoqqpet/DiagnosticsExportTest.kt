package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.diag.Diagnostics
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsExportTest {

    @Test
    fun exportFileNameHasTxtExtensionAndSecondPrecision() {
        val t1 = 1_797_409_001_000L
        val t2 = 1_797_409_002_000L
        val n1 = Diagnostics.exportFileName(t1)
        val n2 = Diagnostics.exportFileName(t2)
        assertTrue("filename should start with autoqqpet-log-: $n1", n1.startsWith("autoqqpet-log-"))
        assertTrue("filename should end with .txt: $n1", n1.endsWith(".txt"))
        assertTrue("filename format mismatch: $n1", Regex("""^autoqqpet-log-\d{8}-\d{6}\.txt$""").matches(n1))
        assertNotEquals(n1, n2)
    }
}
