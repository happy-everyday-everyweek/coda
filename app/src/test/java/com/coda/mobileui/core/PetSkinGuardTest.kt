package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/** 皮肤 manifest 的可信范围：超出的部件与超长的行一律跳过，不让渲染层去分配。 */
class PetSkinGuardTest {
    @Test
    fun originStaysWithinTheHandDrawnRange() {
        assertTrue(isPlausiblePartOrigin(0, 0))
        assertTrue(isPlausiblePartOrigin(-64, 64))
        assertFalse(isPlausiblePartOrigin(-65, 0))
        assertFalse(isPlausiblePartOrigin(0, 65))
        assertFalse(isPlausiblePartOrigin(Int.MIN_VALUE, 0))
    }

    @Test
    fun emptyInteractionsCoversEveryField() {
        // OCR low：EMPTY 目前只靠「新增字段无默认值 → 少写一行编译报错」防漂移；
        // 若未来加带默认值的字段，漏写也能编译通过。这里按主构造函数参数个数与
        // 声明字段个数比对，并断言每个字段的值都是空串/空集合。
        val cls = PetInteractions::class.java
        val ctor =
            cls.declaredConstructors.maxByOrNull { it.parameterCount }
                ?: throw AssertionError("PetInteractions 缺少构造函数")
        val fields = cls.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
        assertEquals(
            "PetInteractions 构造参数个数应与声明字段个数一致（EMPTY 需覆盖全部字段）",
            ctor.parameterCount,
            fields.size,
        )
        val empty = PetInteractions.EMPTY
        for (f in fields) {
            f.isAccessible = true
            val v = f.get(empty)
            when (v) {
                is String -> assertTrue("PetInteractions.EMPTY.${f.name} 应为空串", v.isEmpty())
                is Collection<*> -> assertTrue("PetInteractions.EMPTY.${f.name} 应为空集合", v.isEmpty())
                else -> throw AssertionError("PetInteractions.EMPTY.${f.name} 存在未覆盖类型：${v?.javaClass}")
            }
        }
    }

    @Test
    fun absurdlyWideRowsAreRejected() {
        assertTrue(isPlausiblePartLine("."))
        assertTrue(isPlausiblePartLine("x".repeat(PET_PART_MAX_LINE)))
        assertFalse(isPlausiblePartLine("x".repeat(PET_PART_MAX_LINE + 1)))
    }
}
