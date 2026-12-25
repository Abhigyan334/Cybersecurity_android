package dev.ldah.harness.enrollment

import dev.ldah.harness.audit.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** D52 A: enrollment record load and validation against enrollment.schema.json. */
class EnrollmentTest {

    private fun validJson(
        deviceClass: String = "\"TEST_TARGET\"",
        extra: String = "",
        assetTag: String? = "\"asset_tag\":\"LAB-01\"",
        networks: String = "[{\"ssid\":\"LabNet\",\"bssid\":\"aa:bb:cc:dd:ee:ff\"}]",
    ): String {
        val parts = mutableListOf(
            "\"enrollment_id\":\"11111111-1111-4111-8111-111111111111\"",
            "\"device_id\":\"LAB-DEV-01\"",
        )
        if (assetTag != null) parts.add(assetTag)
        parts.add("\"device_class\":$deviceClass")
        parts.add("\"campaign_id\":\"campaign-1\"")
        parts.add("\"lab_networks\":$networks")
        parts.add("\"enrolled_at\":\"2026-01-01T00:00:00Z\"")
        return "{" + parts.joinToString(",") + extra + "}"
    }

    private fun load(text: String?): EnrollmentLoad {
        val file = File.createTempFile("enrollment-test", ".json")
        file.deleteOnExit()
        if (text != null) file.writeText(text)
        return EnrollmentStore.load(file)
    }

    @Test
    fun validRecordLoadsWithLiveFields() {
        val load = load(validJson())
        assertTrue(load is EnrollmentLoad.Enrolled)
        val r = (load as EnrollmentLoad.Enrolled).record
        assertEquals("LAB-DEV-01", r.deviceId)
        assertEquals("LAB-01", r.assetTag)
        assertEquals(DeviceClass.TEST_TARGET, r.deviceClass)
        assertEquals("campaign-1", r.campaignId)
        assertEquals(listOf(LabNetwork("LabNet", "aa:bb:cc:dd:ee:ff")), r.labNetworks)
    }

    @Test
    fun optionalAssetTagAndEmptyLabNetworksAreValid() {
        val load = load(validJson(assetTag = null, networks = "[]", deviceClass = "\"LAB_INFRA\""))
        val r = (load as EnrollmentLoad.Enrolled).record
        assertNull(r.assetTag)
        assertEquals(DeviceClass.LAB_INFRA, r.deviceClass)
        assertEquals(emptyList<LabNetwork>(), r.labNetworks)
    }

    @Test
    fun missingFileGivesSafeDefaultUnenrolled() {
        val file = File.createTempFile("enrollment-missing", ".json")
        file.delete()
        val load = EnrollmentStore.load(file)
        assertEquals(EnrollmentLoad.SafeDefault("record_missing"), load)
        assertEquals(DeviceClass.UNENROLLED, (load as EnrollmentLoad.SafeDefault).deviceClass)
    }

    @Test
    fun invalidJsonGivesSafeDefault() {
        assertEquals(EnrollmentLoad.SafeDefault("invalid_json"), load("{not json"))
    }

    @Test
    fun missingRequiredFieldGivesSafeDefault() {
        val text = validJson().replace("\"campaign_id\":\"campaign-1\",", "")
        assertEquals(EnrollmentLoad.SafeDefault("missing_campaign_id"), load(text))
    }

    @Test
    fun unknownFieldGivesSafeDefault() {
        val text = validJson(extra = ",\"secret\":\"x\"")
        assertTrue(load(text) is EnrollmentLoad.SafeDefault)
        assertTrue((load(text) as EnrollmentLoad.SafeDefault).reason.startsWith("unknown_fields"))
    }

    @Test
    fun deviceClassUnenrolledIsNeverAStoredRecord() {
        assertEquals(EnrollmentLoad.SafeDefault("bad_device_class"), load(validJson(deviceClass = "\"UNENROLLED\"")))
        assertEquals(EnrollmentLoad.SafeDefault("bad_device_class"), load(validJson(deviceClass = "\"OPERATOR_SEAT\"")))
    }

    @Test
    fun badAssetTagGivesSafeDefault() {
        assertEquals(
            EnrollmentLoad.SafeDefault("bad_asset_tag"),
            load(validJson(assetTag = "\"asset_tag\":\"LAB 01/..\"")),
        )
    }

    @Test
    fun badLabNetworksGiveSafeDefault() {
        assertEquals(
            EnrollmentLoad.SafeDefault("bad_lab_networks"),
            load(validJson(networks = "[{\"ssid\":\"LabNet\",\"bssid\":\"zz:bb:cc:dd:ee:ff\"}]")),
        )
        assertEquals(
            EnrollmentLoad.SafeDefault("bad_lab_networks"),
            load(validJson(networks = "[{\"ssid\":\"\"}]")),
        )
        val nine = "[" + List(9) { "{\"ssid\":\"n$it\"}" }.joinToString(",") + "]"
        assertEquals(EnrollmentLoad.SafeDefault("bad_lab_networks"), load(validJson(networks = nine)))
    }

    @Test
    fun validatorReadsSchemaShapedJson() {
        val parsed = JsonParser.parse(validJson())
        assertTrue(EnrollmentValidator.validate(parsed) is EnrollmentLoad.Enrolled)
    }
}
