package com.lsdlite

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.NEARBY_WIFI_DEVICES
import com.lsdlite.webshare.LocalHotspotHelper
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class PrivacyReleaseTest {
    private fun parse(name: String) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/$name")).documentElement

    @Test fun backupsExcludeMessagesStagingPreferencesAndStorageForBothFormats() {
        val app = parse("AndroidManifest.xml").getElementsByTagName("application").item(0) as Element
        assertEquals("false", app.getAttribute("android:allowBackup"))
        assertEquals("@xml/backup_rules", app.getAttribute("android:fullBackupContent"))
        assertEquals("@xml/data_extraction_rules", app.getAttribute("android:dataExtractionRules"))
        val modern = parse("res/xml/data_extraction_rules.xml")
        for (scope in listOf(parse("res/xml/backup_rules.xml"),
            modern.getElementsByTagName("cloud-backup").item(0) as Element,
            modern.getElementsByTagName("device-transfer").item(0) as Element)) {
            val excludes = scope.getElementsByTagName("exclude")
            val domains = (0 until excludes.length).map {
                val node = excludes.item(it) as Element
                assertEquals(".", node.getAttribute("path"))
                node.getAttribute("domain")
            }.toSet()
            assertTrue(domains.containsAll(listOf("root", "file", "database", "external", "sharedpref")))
            assertEquals(0, scope.getElementsByTagName("include").length)
        }
    }

    @Test fun requestLocationOnlyForLegacyHotspots() {
        assertArrayEquals(arrayOf(ACCESS_FINE_LOCATION), LocalHotspotHelper.hotspotPermissions(30))
        for (sdk in 31..32) {
            assertArrayEquals(arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION), LocalHotspotHelper.hotspotPermissions(sdk))
        }
        for (sdk in 33..36) {
            assertArrayEquals(arrayOf(NEARBY_WIFI_DEVICES), LocalHotspotHelper.hotspotPermissions(sdk))
        }
        val permissions = parse("AndroidManifest.xml").getElementsByTagName("uses-permission")
        val limits = (0 until permissions.length).map { permissions.item(it) as Element }
            .associate { it.getAttribute("android:name") to it.getAttribute("android:maxSdkVersion") }
        assertEquals("32", limits[ACCESS_FINE_LOCATION])
        assertEquals("32", limits[ACCESS_COARSE_LOCATION])
    }
}
