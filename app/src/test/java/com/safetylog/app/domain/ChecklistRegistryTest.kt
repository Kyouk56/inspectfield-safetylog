package com.safetylog.app.domain

import com.safetylog.app.ui.equipment.COMMON_EQUIPMENT_TYPES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChecklistRegistryTest {

    @Test
    fun testAllProtocolsHaveFiveItems() {
        assertEquals(6, ChecklistRegistry.allProtocols.size)
        ChecklistRegistry.allProtocols.forEach { protocol ->
            assertEquals(
                "Protocol ${protocol.categoryName} must have exactly 5 verification items",
                5,
                protocol.items.size
            )
            assertTrue(
                "Protocol ${protocol.categoryName} must have non-empty common defect tags",
                protocol.commonDefectTags.isNotEmpty()
            )
        }
    }

    @Test
    fun testTypeMatchingForExtinguisher() {
        val checklist = ChecklistRegistry.getChecklistForType("10lb ABC Dry Chemical Extinguisher")
        assertEquals("Fire Extinguisher", checklist.categoryName)
        assertTrue(checklist.standardTitle.contains("NFPA 10"))
    }

    @Test
    fun testTypeMatchingForAed() {
        val checklist = ChecklistRegistry.getChecklistForType("ZOLL AED Defibrillator 3")
        assertEquals("Automated External Defibrillator", checklist.categoryName)
        assertTrue(checklist.standardTitle.contains("AHA & OSHA"))
    }

    @Test
    fun testTypeMatchingForEmergencyLight() {
        val checklist = ChecklistRegistry.getChecklistForType("Emergency Exit Light & Battery")
        assertEquals("Emergency & Exit Lighting", checklist.categoryName)
    }

    @Test
    fun emergencyShowerGeneratorAndWorkLightsClassifyCorrectly() {
        val eyewash = "Emergency Eyewash & Shower"
        val general = "Commercial Safety Equipment"
        val lighting = "Emergency & Exit Lighting"
        // Emergency shower is an eyewash/shower station, never lighting.
        assertEquals(eyewash, ChecklistRegistry.getChecklistForType("Emergency Shower").categoryName)
        assertEquals(eyewash, ChecklistRegistry.getChecklistForType("Safety Shower Station").categoryName)
        // Emergency generator is not lighting.
        assertEquals(general, ChecklistRegistry.getChecklistForType("Emergency Generator").categoryName)
        // Portable flood/work lights are general equipment, not exit/emergency lighting.
        assertEquals(general, ChecklistRegistry.getChecklistForType("Flood Light").categoryName)
        assertEquals(general, ChecklistRegistry.getChecklistForType("Work Light").categoryName)
        // Real emergency/exit lighting still classifies.
        assertEquals(lighting, ChecklistRegistry.getChecklistForType("Emergency Light Unit").categoryName)
        assertEquals(lighting, ChecklistRegistry.getChecklistForType("Emergency Lighting").categoryName)
        assertEquals(lighting, ChecklistRegistry.getChecklistForType("Exit Sign").categoryName)
    }

    @Test
    fun testTypeMatchingForEyeWash() {
        val checklist = ChecklistRegistry.getChecklistForType("Chemical Shower and Eye Wash Bay")
        assertEquals("Emergency Eyewash & Shower", checklist.categoryName)
    }

    @Test
    fun testTypeMatchingForFireDoor() {
        val checklist = ChecklistRegistry.getChecklistForType("Main Corridor 2-Hour Fire Door")
        assertEquals("Fire Door Assembly", checklist.categoryName)
    }

    @Test
    fun testFallbackToGeneralSafety() {
        val checklist = ChecklistRegistry.getChecklistForType("Custom Industrial Machinery Crane")
        assertEquals("Commercial Safety Equipment", checklist.categoryName)
    }

    @Test
    fun testGetChecklistByNameExact() {
        val checklist = ChecklistRegistry.getChecklistByName("Fire Extinguisher")
        assertNotNull(checklist)
        assertEquals("Fire Extinguisher", checklist.categoryName)
    }

    // Regression coverage for whole-token matching: generic words must not silently
    // map unrelated equipment onto a life-safety protocol.
    @Test
    fun testGenericWordsDoNotSelectWrongProtocol() {
        val general = "Commercial Safety Equipment"
        assertEquals(general, ChecklistRegistry.getChecklistForType("Industrial Water Pump").categoryName)
        assertEquals(general, ChecklistRegistry.getChecklistForType("Water Heater").categoryName)
        assertEquals(general, ChecklistRegistry.getChecklistForType("Chemical Storage Cabinet").categoryName)
        assertEquals(general, ChecklistRegistry.getChecklistForType("CO2 Incubator").categoryName)
        assertEquals(general, ChecklistRegistry.getChecklistForType("Door Access Control").categoryName)
        assertEquals(general, ChecklistRegistry.getChecklistForType("LED Floodlight").categoryName)
    }

    @Test
    fun testSpecificProtocolsStillMatch() {
        assertEquals("Fire Extinguisher", ChecklistRegistry.getChecklistForType("Dry Chemical Extinguisher").categoryName)
        assertEquals("Emergency Eyewash & Shower", ChecklistRegistry.getChecklistForType("Eyewash Station").categoryName)
        assertEquals("Fire Door Assembly", ChecklistRegistry.getChecklistForType("Fire Exit Door").categoryName)
        assertEquals("Emergency & Exit Lighting", ChecklistRegistry.getChecklistForType("Emergency Egress Lighting").categoryName)
    }

    @Test
    fun extinguisherAgentDesignationsMapToFireExtinguisher() {
        val agentNames = listOf(
            "10lb ABC Dry Chemical",
            "20lb ABC Dry Chemical",
            "5lb CO2 Extinguisher",
            "Class K Wet Chemical",
            "2.5gal Water Mist",
            "ABC Dry Powder",
            "Carbon Dioxide Extinguisher",
            "6L CO2"
        )
        agentNames.forEach { type ->
            assertEquals(
                "'$type' must use the Fire Extinguisher checklist",
                "Fire Extinguisher",
                ChecklistRegistry.getChecklistForType(type).categoryName
            )
        }
    }

    @Test
    fun nonPortableEquipmentSharingExtinguisherWordingStaysGeneral() {
        // Fixed detectors, monitors, incubators and suppression systems reuse extinguisher
        // agent wording but are not portable extinguishers: NFPA 10 does not apply.
        val general = "Commercial Safety Equipment"
        listOf(
            "Carbon Dioxide Detector",
            "CO2 Monitor",
            "CO2 Incubator 20lb",
            "Clean Agent Suppression System",
            "Clean Agent Suppression Unit",
            "Dry Chemical Storage Cabinet"
        ).forEach { type ->
            assertEquals(
                "'$type' is not a portable extinguisher and must stay on the general protocol",
                general,
                ChecklistRegistry.getChecklistForType(type).categoryName
            )
        }

        // An explicit "extinguisher" still classifies, even alongside those words.
        assertEquals("Fire Extinguisher", ChecklistRegistry.getChecklistForType("Dry Chemical Extinguisher Cabinet").categoryName)
        assertEquals("Fire Extinguisher", ChecklistRegistry.getChecklistForType("CO2 Extinguisher").categoryName)
    }

    @Test
    fun everyCommonEquipmentPresetMapsToItsChecklist() {
        // Guards the form dropdown presets against defaulting to the wrong protocol.
        val expected = mapOf(
            "10lb ABC Dry Chemical" to "Fire Extinguisher",
            "5lb CO2 Extinguisher" to "Fire Extinguisher",
            "20lb ABC Dry Chemical" to "Fire Extinguisher",
            "Class K Wet Chemical" to "Fire Extinguisher",
            "2.5gal Water Mist" to "Fire Extinguisher",
            "Emergency Eye Wash" to "Emergency Eyewash & Shower",
            "AED Defibrillator" to "Automated External Defibrillator",
            "Fire Blanket Station" to "Commercial Safety Equipment"
        )
        assertEquals(
            "COMMON_EQUIPMENT_TYPES changed; update the expected checklist map",
            expected.keys,
            COMMON_EQUIPMENT_TYPES.toSet()
        )
        COMMON_EQUIPMENT_TYPES.forEach { type ->
            assertEquals(
                "'$type' mapped to the wrong checklist",
                expected[type],
                ChecklistRegistry.getChecklistForType(type).categoryName
            )
        }
    }

    @Test
    fun genericChemicalOrWaterWordsStillDoNotSelectExtinguisher() {
        val general = "Commercial Safety Equipment"
        // Each of these shares a word with an extinguisher agent but has no agent phrase.
        listOf(
            "Water Heater",
            "CO2 Incubator",
            "Chemical Storage Cabinet",
            "Chemical Fume Hood",
            "Industrial Water Pump",
            "Dryer Vent Cleaning Kit",
            "Carbon Monoxide Detector"
        ).forEach { type ->
            assertEquals("'$type' must stay on the general protocol", general, ChecklistRegistry.getChecklistForType(type).categoryName)
        }
    }
}
