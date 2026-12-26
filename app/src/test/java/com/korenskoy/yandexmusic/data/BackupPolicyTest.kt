package com.korenskoy.yandexmusic.data

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

class BackupPolicyTest {
    @Test fun onlyPortableSettingsAreIncludedForAllTransports() {
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        fun rules(name: String) = builder.parse(File("src/main/res/xml/$name.xml"))
        val modern = rules("data_extraction_rules")
        val scopes = listOf(
            rules("backup_rules").documentElement,
            modern.getElementsByTagName("cloud-backup").item(0) as Element,
            modern.getElementsByTagName("device-transfer").item(0) as Element
        )
        for (scope in scopes) {
            val nodes = scope.getElementsByTagName("include")
            val portable = (0 until nodes.length).map {
                val rule = nodes.item(it) as Element
                rule.getAttribute("domain") to rule.getAttribute("path")
            }.toSet()
            assertEquals(scope.tagName, setOf(
                "file" to "datastore/settings.preferences_pb",
                "file" to "datastore/radio_settings.preferences_pb",
                "sharedpref" to "wave_tuning_prefs.xml",
                "sharedpref" to "voice.xml"
            ), portable)
        }
    }
}
