package me.custom.biliextras.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveRoomBlockRulesTest {
    private val room = LiveRoomIdentity(roomId = 12345, uid = 42, areaId = 89, areaName = "购物", shortId = 17)

    @Test fun upRuleMatchesUidAcrossRooms() {
        val rule = LiveBlockRule.manual(LiveBlockKind.UP, " 0042 ")!!
        assertEquals("42", rule.value)
        assertTrue(rule.matches(room.copy(roomId = 867)))
        assertFalse(rule.matches(room.copy(uid = 0)))
    }

    @Test fun areaRulesMatchExactIdOrName() {
        val rule = LiveBlockRule.manual(LiveBlockKind.AREA, "089")!!
        assertTrue(rule.needsAreaName)
        val namedRule = rule.copy(label = "购物")
        assertEquals("分区：购物", namedRule.displayText)
        assertTrue(namedRule.matches(room.copy(areaName = "商店")))
        assertTrue(LiveBlockRule.manual(LiveBlockKind.AREA, "购物")!!.matches(room))
        assertFalse(LiveBlockRule.manual(LiveBlockKind.AREA, "购物")!!.matches(room.copy(areaName = "卡牌购物")))
    }

    @Test fun roomRuleCanMatchShortRoomNumberWhenEnteredManually() {
        assertTrue(LiveBlockRule.manual(LiveBlockKind.ROOM, "17")!!.matches(room))
        assertTrue(LiveBlockRule(LiveBlockKind.ROOM, "12345").matches(room))
        assertFalse(LiveBlockRule(LiveBlockKind.ROOM, "17").matches(room))
        assertNull(LiveBlockRule.manual(LiveBlockKind.ROOM, "0"))
        assertNull(LiveBlockRule.manual(LiveBlockKind.UP, "name"))
    }

    @Test fun numericAreaRuleCanUseAreaIdFromRecommendationWithoutLookup() {
        val area = LiveBlockRule(LiveBlockKind.AREA, "89", "购物")
        assertFalse(area.needsMetadataWithAreaId(89))
        assertTrue(area.needsMetadataWithAreaId(0))
        assertTrue(LiveBlockRule(LiveBlockKind.AREA, "购物").needsMetadataWithAreaId(89))
        assertTrue(LiveBlockRule(LiveBlockKind.UP, "42").needsMetadataWithAreaId(89))
    }
}
