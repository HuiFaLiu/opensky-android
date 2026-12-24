package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryGraphContradictionTest {

    private data class ContradictionSequence(
        val name: String,
        val subject: String,
        val predicate: String,
        val kind: FactKind,
        val values: List<String>
    )

    private val thirtyTwoContradictionSequences = listOf(
        ContradictionSequence("饮品冰度", "user", "drink_ice", FactKind.PREFERENCE, listOf("少冰", "去冰", "温热")),
        ContradictionSequence("饮品甜度", "user", "drink_sugar", FactKind.PREFERENCE, listOf("全糖", "半糖", "三分糖", "无糖")),
        ContradictionSequence("居住城市", "user", "city", FactKind.FACT, listOf("北京", "上海", "深圳", "杭州")),
        ContradictionSequence("咖啡杯型", "user", "coffee_size", FactKind.PREFERENCE, listOf("中杯", "大杯", "超大杯")),
        ContradictionSequence("辣度偏好", "user", "spice_level", FactKind.PREFERENCE, listOf("特辣", "中辣", "微辣", "不辣")),
        ContradictionSequence("饮食限制", "user", "diet_restriction", FactKind.CONSTRAINT, listOf("无限制", "少油少盐", "素食", "无麸质")),
        ContradictionSequence("过敏源", "user", "allergy", FactKind.CONSTRAINT, listOf("无", "花生", "花生和海鲜")),
        ContradictionSequence("外卖默认地址", "user", "delivery_address", FactKind.FACT, listOf("公司A座", "家里3栋", "公司B座")),
        ContradictionSequence("常用支付方式", "user", "payment_method", FactKind.PREFERENCE, listOf("支付宝", "微信支付", "银行卡")),
        ContradictionSequence("座位偏好", "user", "seat_pref", FactKind.PREFERENCE, listOf("靠窗", "靠过道", "前排靠窗")),
        ContradictionSequence("航班舱位", "user", "flight_cabin", FactKind.PREFERENCE, listOf("经济舱", "超级经济舱", "商务舱")),
        ContradictionSequence("酒店房型", "user", "hotel_room", FactKind.PREFERENCE, listOf("大床房", "双床房", "静音高楼层大床房")),
        ContradictionSequence("出行方式", "user", "commute_mode", FactKind.PREFERENCE, listOf("地铁", "打车", "骑行")),
        ContradictionSequence("导航偏好", "user", "nav_pref", FactKind.PREFERENCE, listOf("最快路线", "少收费", "避开高速")),
        ContradictionSequence("起床闹钟", "user", "wake_time", FactKind.FACT, listOf("07:00", "07:30", "08:00")),
        ContradictionSequence("就寝时间", "user", "sleep_time", FactKind.FACT, listOf("23:00", "23:30", "00:00")),
        ContradictionSequence("语言偏好", "user", "language", FactKind.PREFERENCE, listOf("中文", "English", "中英双语")),
        ContradictionSequence("默认音乐App", "user", "music_app", FactKind.PREFERENCE, listOf("网易云音乐", "QQ音乐", "Spotify")),
        ContradictionSequence("默认视频App", "user", "video_app", FactKind.PREFERENCE, listOf("B站", "腾讯视频", "YouTube")),
        ContradictionSequence("外卖平台", "user", "food_app", FactKind.PREFERENCE, listOf("美团", "饿了么", "美团")),
        ContradictionSequence("工作时段", "user", "work_hours", FactKind.CONSTRAINT, listOf("09:00-18:00", "10:00-19:00", "弹性工作")),
        ContradictionSequence("勿扰时段", "user", "dnd_window", FactKind.CONSTRAINT, listOf("22:00-07:00", "23:00-08:00", "21:30-07:30")),
        ContradictionSequence("预算上限", "user", "lunch_budget", FactKind.CONSTRAINT, listOf("30元", "50元", "40元")),
        ContradictionSequence("联系人别名-老妈", "contact_mom", "alias", FactKind.ALIAS, listOf("妈妈", "老妈", "母亲")),
        ContradictionSequence("联系人别名-老板", "contact_boss", "alias", FactKind.ALIAS, listOf("张总", "Alex", "部门主管")),
        ContradictionSequence("地点别名-家", "place_home", "alias", FactKind.ALIAS, listOf("翠苑小区", "望京SOHO家", "新家")),
        ContradictionSequence("地点别名-公司", "place_office", "alias", FactKind.ALIAS, listOf("科技园", "软件园二期", "总部大楼")),
        ContradictionSequence("咖啡豆偏好", "user", "coffee_bean", FactKind.PREFERENCE, listOf("中烘", "深烘", "浅烘SOE")),
        ContradictionSequence("奶类偏好", "user", "milk_type", FactKind.PREFERENCE, listOf("全脂奶", "脱脂奶", "燕麦奶")),
        ContradictionSequence("空调温度", "user", "ac_temp", FactKind.PREFERENCE, listOf("24度", "26度", "25度")),
        ContradictionSequence("屏幕亮度", "user", "screen_brightness", FactKind.PREFERENCE, listOf("自动", "偏低", "偏高")),
        ContradictionSequence("周报发送日", "user", "weekly_report_day", FactKind.FACT, listOf("周五", "周四", "周一上午"))
    )

    @Test
    fun `thirty two temporal contradiction sequences maintain single active truth and full chain`() {
        assertTrue("Expected at least 30 contradiction sequences", thirtyTwoContradictionSequences.size >= 30)

        for ((seqIndex, seq) in thirtyTwoContradictionSequences.withIndex()) {
            val graph = MemoryGraph()
            var previousId: String? = null
            val baseTime = 1_700_000_000_000L + seqIndex * 100_000L

            seq.values.forEachIndexed { stepIndex, value ->
                val now = baseTime + stepIndex * 1_000L
                val outcome = graph.upsert(
                    subject = seq.subject,
                    predicate = seq.predicate,
                    objectValue = value,
                    kind = seq.kind,
                    source = MemorySource.USER_EXPLICIT,
                    nowMs = now
                )
                assertTrue("Sequence ${seq.name} step $stepIndex should succeed", outcome.accepted)
                val inserted = outcome.fact
                assertNotNull(inserted)

                if (stepIndex == 0) {
                    assertNull(outcome.supersededFactId)
                    assertEquals("inserted", outcome.reason)
                } else {
                    assertEquals("Sequence ${seq.name} step $stepIndex should supersede previous", previousId, outcome.supersededFactId)
                    assertEquals("superseded_previous", outcome.reason)
                    val prevFact = graph.allFacts().first { it.id == previousId }
                    assertFalse(prevFact.isActive())
                    assertEquals(now, prevFact.validToMs)
                    assertEquals(inserted!!.id, prevFact.supersededById)
                }

                val active = graph.activeFacts()
                assertEquals("Sequence ${seq.name} must have exactly 1 active fact", 1, active.size)
                assertEquals(value, active.first().objectValue)
                assertEquals(value, graph.activeFactFor(seq.subject, seq.predicate)?.objectValue)
                assertEquals(stepIndex + 1, graph.allFacts().size)

                previousId = inserted!!.id
            }
        }
    }

    @Test
    fun `untrusted screen source is always rejected`() {
        val graph = MemoryGraph()
        val outcome = graph.upsert(
            subject = "user",
            predicate = "drink_ice",
            objectValue = "加冰",
            source = MemorySource.UNTRUSTED_SCREEN,
            nowMs = 1_000L
        )
        assertFalse(outcome.accepted)
        assertNull(outcome.fact)
        assertNull(outcome.supersededFactId)
        assertEquals("untrusted_screen_rejected", outcome.reason)
        assertTrue(graph.allFacts().isEmpty())
    }

    @Test
    fun `case insensitive duplicate refreshes metadata without creating duplicate row`() {
        val graph = MemoryGraph()
        val first = graph.upsert(
            subject = "User",
            predicate = "Drink_Ice",
            objectValue = "少冰",
            source = MemorySource.INFERRED_HABIT,
            confidence = 0.6f,
            nowMs = 1_000L,
            pinned = false
        )
        assertTrue(first.accepted)

        val second = graph.upsert(
            subject = "  user ",
            predicate = " drink_ice  ",
            objectValue = "  少冰 ",
            source = MemorySource.USER_EXPLICIT,
            confidence = 0.95f,
            nowMs = 2_500L,
            pinned = true
        )
        assertTrue(second.accepted)
        assertEquals("refreshed_duplicate", second.reason)
        assertNull(second.supersededFactId)
        assertEquals(1, graph.allFacts().size)

        val stored = graph.activeFactFor("user", "drink_ice")!!
        assertEquals(first.fact!!.id, stored.id)
        assertEquals(2_500L, stored.lastUsedAtMs)
        assertEquals(2, stored.usageCount)
        assertTrue(stored.pinned)
        assertEquals(MemorySource.USER_EXPLICIT, stored.source)
    }

    @Test
    fun `lower trust source cannot overwrite higher trust active fact`() {
        val graph = MemoryGraph()
        val correction = graph.upsert(
            subject = "user",
            predicate = "city",
            objectValue = "上海",
            kind = FactKind.FACT,
            source = MemorySource.USER_CORRECTION,
            nowMs = 1_000L
        )
        assertTrue(correction.accepted)

        val inferredBlocked = graph.upsert(
            subject = "user",
            predicate = "city",
            objectValue = "北京",
            kind = FactKind.FACT,
            source = MemorySource.INFERRED_HABIT,
            nowMs = 2_000L
        )
        assertFalse(inferredBlocked.accepted)
        assertEquals("lower_trust_cannot_overwrite", inferredBlocked.reason)
        assertEquals("上海", graph.activeFactFor("user", "city")?.objectValue)
        assertEquals(1, graph.allFacts().size)

        val explicit = graph.upsert(
            subject = "user",
            predicate = "city",
            objectValue = "杭州",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            nowMs = 3_000L
        )
        assertTrue(explicit.accepted)
        assertEquals("superseded_previous", explicit.reason)
        assertEquals(correction.fact!!.id, explicit.supersededFactId)

        val correctionBlockedByExplicit = graph.upsert(
            subject = "user",
            predicate = "city",
            objectValue = "广州",
            kind = FactKind.FACT,
            source = MemorySource.USER_CORRECTION,
            nowMs = 4_000L
        )
        assertFalse(correctionBlockedByExplicit.accepted)
        assertEquals("lower_trust_cannot_overwrite", correctionBlockedByExplicit.reason)
        assertEquals("杭州", graph.activeFactFor("user", "city")?.objectValue)
    }

    @Test
    fun `forgetFactAndHistory removes entire chain and leaves unrelated facts intact`() {
        val graph = MemoryGraph()
        val s1 = graph.upsert("user", "drink_ice", "少冰", nowMs = 100L).fact!!
        val s2 = graph.upsert("user", "drink_ice", "去冰", nowMs = 200L).fact!!
        val s3 = graph.upsert("user", "drink_ice", "温热", nowMs = 300L).fact!!
        val unrelated = graph.upsert("user", "city", "上海", kind = FactKind.FACT, nowMs = 400L).fact!!

        // Forget from the middle of the chain
        val deletedCount = graph.forgetFactAndHistory(s2.id)
        assertEquals(3, deletedCount)
        assertEquals(1, graph.allFacts().size)
        assertNull(graph.activeFactFor("user", "drink_ice"))
        assertEquals(unrelated.id, graph.activeFacts().single().id)
        assertFalse(graph.allFacts().any { it.id == s1.id || it.id == s2.id || it.id == s3.id })

        // Forgetting nonexistent ID returns 0
        assertEquals(0, graph.forgetFactAndHistory("nonexistent-id"))
    }

    @Test
    fun `json round trip preserves active state history chains and metadata`() {
        val graph = MemoryGraph()
        val f1 = graph.upsert("user", "drink_ice", "少冰", nowMs = 1_000L).fact!!
        val f2 = graph.upsert("user", "drink_ice", "去冰", nowMs = 2_000L, pinned = true).fact!!
        graph.touchUsage(f2.id, nowMs = 2_500L)
        graph.upsert("user", "city", "深圳", kind = FactKind.FACT, nowMs = 3_000L)

        val serialized = graph.toJsonString()
        val restored = MemoryGraph()
        restored.loadFromJsonString(serialized)

        assertEquals(3, restored.allFacts().size)
        assertEquals(2, restored.activeFacts().size)

        val restoredOld = restored.allFacts().first { it.id == f1.id }
        assertFalse(restoredOld.isActive())
        assertEquals(2_000L, restoredOld.validToMs)
        assertEquals(f2.id, restoredOld.supersededById)

        val restoredActive = restored.activeFactFor("user", "drink_ice")!!
        assertEquals(f2.id, restoredActive.id)
        assertEquals("去冰", restoredActive.objectValue)
        assertTrue(restoredActive.pinned)
        assertEquals(2, restoredActive.usageCount)
        assertEquals(2_500L, restoredActive.lastUsedAtMs)

        // Superseding works seamlessly after reload
        val f3 = restored.upsert("user", "drink_ice", "温热", nowMs = 4_000L)
        assertTrue(f3.accepted)
        assertEquals(f2.id, f3.supersededFactId)
        assertEquals("温热", restored.activeFactFor("user", "drink_ice")?.objectValue)
    }

    @Test
    fun `setPinned and clearAll behave as expected`() {
        val graph = MemoryGraph()
        val f = graph.upsert("user", "coffee_size", "大杯", nowMs = 100L).fact!!
        assertFalse(f.pinned)
        assertTrue(graph.setPinned(f.id, true))
        assertTrue(graph.activeFactFor("user", "coffee_size")!!.pinned)
        assertFalse(graph.setPinned("missing", true))

        graph.clearAll()
        assertTrue(graph.allFacts().isEmpty())
        assertTrue(graph.activeFacts().isEmpty())
    }

    @Test
    fun `exportMarkdown groups active facts by kind and scrubs PII`() {
        val graph = MemoryGraph()
        graph.upsert("user", "drink_ice", "少冰", kind = FactKind.PREFERENCE, nowMs = 100L)
        graph.upsert("user", "drink_ice", "温热", kind = FactKind.PREFERENCE, nowMs = 200L, pinned = true)
        graph.upsert("user", "phone", "13812345678", kind = FactKind.FACT, nowMs = 300L)
        graph.upsert("user", "allergy", "花生", kind = FactKind.CONSTRAINT, nowMs = 400L)
        graph.upsert("contact_mom", "alias", "老妈", kind = FactKind.ALIAS, nowMs = 500L)

        val md = graph.exportMarkdown()
        assertTrue(md.contains("## 偏好"))
        assertTrue(md.contains("## 事实"))
        assertTrue(md.contains("## 约束"))
        assertTrue(md.contains("## 别名"))

        // Active value present, superseded value absent
        assertTrue(md.contains("温热"))
        assertTrue(md.contains("[pinned]"))
        assertFalse(md.contains("少冰"))
        assertTrue(md.contains("花生"))
        assertTrue(md.contains("老妈"))

        // Raw phone number scrubbed via PiiScrubber.redactForLog
        assertFalse("Raw phone number must be redacted in Markdown export", md.contains("13812345678"))
    }
}
