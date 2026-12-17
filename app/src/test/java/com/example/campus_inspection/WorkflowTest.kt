package com.example.campus_inspection

import org.junit.Assert.*
import org.junit.Test

class WorkflowTest {
    @Test fun fullCycleAndRework() {
        val path = listOf("待处理", "处理中", "待复查", "处理中", "待复查", "已关闭")
        for ((before, after) in path.zipWithNext()) assertTrue(transition(before, after))
    }

    @Test fun invalidTransitionsAreRejected() {
        assertFalse(transition("正常", "处理中"))
        assertFalse(transition("待处理", "已关闭"))
        assertFalse(transition("处理中", "已关闭"))
        for (next in stages) assertFalse(transition("已关闭", next))
    }
}
