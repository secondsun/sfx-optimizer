package dev.secondsun.sfxoptimizer.compiler

import dev.secondsun.sfxoptimizer.Constants
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SfxCompilerTest {
    @Test
    fun `test function parameters return and call lowering`() {
        val source =
            """
            function add_values a, b : sum
                from a
                to sum
                add b
                return sum
            endfunction

            register x, y, result = r3
            iwt x, #10
            iwt y, #20
            call add_values x, y : result
            stop
            """.trimIndent()

        val compiler = SfxCompiler()
        val compiled = compiler.compileSource(source)

        val addInfo = compiled.functionInfos["add_values"]
        assertNotNull(addInfo)
        assertEquals(2, addInfo.paramRegs.size)
        assertNotNull(addInfo.returnReg)
        // Parameter registers a and b must be distinct
        assertTrue(addInfo.paramRegs[0] != addInfo.paramRegs[1])

        // Main result was precolored to R3
        assertEquals(Constants.Register.R3, compiled.mainAllocations["result"])

        // Lowered code should contain standard `function add_values`, `call add_values`, `return`
        assertTrue(compiled.loweredSource.contains("function add_values"))
        assertTrue(compiled.loweredSource.contains("call add_values"))
        assertTrue(compiled.loweredSource.contains("return"))
        // And no raw `register ` declarations remaining
        assertFalse(
            compiled.loweredSource
                .lines()
                .any { it.trim().startsWith("register ") },
        )
    }

    @Test
    fun `test caller save push pop when live variable is clobbered by callee`() {
        val source =
            """
            function clobber_r1 in : out
                register a = r1
                move a, in
                with a
                add a
                move out, a
                return out
            endfunction

            function caller ptr : total
                register pinned = r1, temp
                iwt pinned, #42
                call clobber_r1 ptr : temp
                from pinned
                to total
                add temp
                return total
            endfunction
            """.trimIndent()

        val compiler = SfxCompiler()
        val compiled = compiler.compileSource(source)

        // Since `pinned` is forced to R1 and is live across `call clobber_r1` (which clobbers R1),
        // the compiler must emit `gsu_stack_push r1` before the call and `gsu_stack_pop r1` after.
        assertTrue(compiled.loweredSource.contains("gsu_stack_push r1"))
        assertTrue(compiled.loweredSource.contains("gsu_stack_pop r1"))
    }

    @Test
    fun `test loop liveness prevents clobbering variable defined before loop`() {
        val source =
            """
            function sum_loop ptr, count : acc
                register item
                iwt acc, #0
                forR count
                    to item
                    ldw (ptr)
                    with acc
                    add item
                    inc ptr
                    inc ptr
                endfor
                return acc
            endfunction
            """.trimIndent()

        val compiler = SfxCompiler()
        val compiled = compiler.compileSource(source)
        val info = compiled.functionInfos["sum_loop"]
        assertNotNull(info)

        val ptrReg = info.allocatedMap["ptr"]
        val accReg = info.allocatedMap["acc"]
        val itemReg = info.allocatedMap["item"]
        assertNotNull(ptrReg)
        assertNotNull(accReg)
        assertNotNull(itemReg)

        // ptr, acc, and item are all live inside the loop and must get distinct registers
        assertEquals(3, setOf(ptrReg, accReg, itemReg).size)
        // ptr is used in ldw (ptr), so it must not be R12, R13, R14, R15
        assertTrue(ptrReg !in setOf(Constants.Register.R12, Constants.Register.R13, Constants.Register.R14, Constants.Register.R15))
    }

    @Test
    fun `test local label loop back-edge preserves variable across call`() {
        val source =
            """
            function plot_item x, y : out
                register clobber = r1
                from x
                to clobber
                add y
                move out, clobber
                return out
            endfunction

            register row = r1, col, dummy
            ibt row, #0
            @row_loop:
                ibt col, #0
                @col_loop:
                    call plot_item col, row : dummy
                    inc col
                    from col
                    sub #4
                    bne @col_loop
                    nop
                inc row
                from row
                sub #4
                bne @row_loop
                nop
            stop
            """.trimIndent()

        val compiler = SfxCompiler(enableInlining = false)
        val compiled = compiler.compileSource(source)

        val rowReg = compiled.mainAllocations["row"]
        val colReg = compiled.mainAllocations["col"]
        assertNotNull(rowReg)
        assertNotNull(colReg)
        assertTrue(rowReg != colReg)
        assertEquals(Constants.Register.R1, rowReg)

        // Because @row_loop: is a local label back-edge target, `row` (pinned to R1) is live across
        // `call plot_item` inside `@col_loop:` and must be caller-saved around the call.
        assertTrue(compiled.loweredSource.contains("gsu_stack_push r1"))
        assertTrue(compiled.loweredSource.contains("gsu_stack_pop r1"))
    }

    @Test
    fun `test iwt r15 label loop back-edge preserves variable across call`() {
        val source =
            """
            function plot_item x, y : out
                register clobber = r1
                from x
                to clobber
                add y
                move out, clobber
                return out
            endfunction

            register limit = r1, col, dummy
            ibt limit, #4
            ibt col, #0
            xLoop:
                call plot_item col, limit : dummy
                inc col
                from col
                sub limit
                bge doneLoop
                nop
                iwt r15, #xLoop
                nop
            doneLoop:
            stop
            """.trimIndent()

        val compiler = SfxCompiler(enableInlining = false)
        val compiled = compiler.compileSource(source)

        val limitReg = compiled.mainAllocations["limit"]
        val colReg = compiled.mainAllocations["col"]
        assertNotNull(limitReg)
        assertNotNull(colReg)
        assertTrue(limitReg != colReg)
        assertEquals(Constants.Register.R1, limitReg)

        // Because `iwt r15, #xLoop` is a long-jump loop back-edge to `xLoop:`, `limit` (pinned to R1)
        // is live across `call plot_item` and must be caller-saved around the call.
        assertTrue(compiled.loweredSource.contains("gsu_stack_push r1"))
        assertTrue(compiled.loweredSource.contains("gsu_stack_pop r1"))
    }

    @Test
    fun `test immediate and struct namespace tokens are not replaced with registers`() {
        val source =
            """
            function test_ns camera, up : out
                iwt camera, #(CAMERA + camera::up)
                to out
                ldw (camera)
                with out
                add up
                return out
            endfunction
            """.trimIndent()

        val compiler = SfxCompiler()
        val compiled = compiler.compileSource(source)

        // #(CAMERA + camera::up) must remain intact
        assertTrue(compiled.loweredSource.contains("#(CAMERA + camera::up)"))
    }

    @Test
    fun `test unified SfxProgramAnalyzer and SfxCompiler produce identical register allocation`() {
        val source =
            """
            function transform_point in_pt, out_pt : ok
                register temp_x, temp_y, scale = r5
                to temp_x
                ldw (in_pt)
                inc in_pt
                inc in_pt
                to temp_y
                ldw (in_pt)
                with temp_x
                mult scale
                with temp_y
                mult scale
                from temp_x
                stw (out_pt)
                inc out_pt
                inc out_pt
                from temp_y
                stw (out_pt)
                iwt ok, #1
                return ok
            endfunction

            function process_all points, count : total
                register cur_pt, out_buf, status
                iwt total, #0
                forR count
                    call transform_point cur_pt, out_buf : status
                    with total
                    add status
                endfor
                return total
            endfunction

            register main_pts, main_count, main_res = r3
            iwt main_pts, #100
            iwt main_count, #10
            call process_all main_pts, main_count : main_res
            stop
            """.trimIndent()

        val compiler = SfxCompiler(enableInlining = false)
        val compiled = compiler.compileSource(source)

        val tokenized =
            dev.secondsun.retro.util
                .CA65Scanner()
                .tokenize(source)
        val analysis =
            dev.secondsun.sfxoptimizer.analysis.SfxProgramAnalyzer
                .analyze(tokenized, source.lines())

        // Main allocations match
        val main = analysis.main
        assertNotNull(main)
        assertEquals(main.allocatedMap, compiled.mainAllocations)

        // Function allocations match
        val analysisFnMap = analysis.functions.associateBy { it.name }
        assertEquals(analysisFnMap.keys, compiled.functionInfos.keys)
        for ((fnName, fnAnalysis) in analysisFnMap) {
            val compiledFn = compiled.functionInfos[fnName]
            assertNotNull(compiledFn)
            assertEquals(fnAnalysis.allocatedMap, compiledFn.allocatedMap, "Allocations differ for function $fnName")
            assertEquals(fnAnalysis.paramRegs, compiledFn.paramRegs, "Param registers differ for function $fnName")
            assertEquals(fnAnalysis.returnReg, compiledFn.returnReg, "Return register differs for function $fnName")
        }
    }

    @Test
    fun `test plot implicit r1 write sbk sreg read and zero-byte label modal preservation`() {
        val source =
            """
            .macro write_pair dst, src
                to dst
                add src
                with r4
                inc r4
            .endmacro

            function raster_step x0, val : out
                register acc, live_across_macro
                iwt live_across_macro, #7
                move r1, x0
                plot
                from val
                sbk
                with acc
            @carry_lbl:
                rol
                write_pair out, acc
                from out
                to out
                add live_across_macro
                return out
            endfunction
            """.trimIndent()

        val tokenized =
            dev.secondsun.retro.util
                .CA65Scanner()
                .tokenize(source)
        val analysis =
            dev.secondsun.sfxoptimizer.analysis.SfxProgramAnalyzer
                .analyze(tokenized, source.lines())
        val fn = analysis.functions.single { it.name == "raster_step" }

        // plot clobbers R1; write_pair macro clobbers R4 -> live_across_macro must avoid R4!
        assertTrue(Constants.Register.R1 in fn.clobberedRegisters)
        assertTrue(Constants.Register.R4 in fn.clobberedRegisters)
        assertFalse(fn.allocatedMap["live_across_macro"] == Constants.Register.R4)

        // Zero-byte label @carry_lbl: must NOT clear `with acc` before `rol`, and `from val` feeds `sbk`
        val accInterval =
            fn.intervals.getValue(
                dev.secondsun.sfxoptimizer.IntervalKey
                    .LabelKey("acc"),
            )
        val rolLine = source.lines().indexOfFirst { it.trim() == "rol" }
        assertTrue(rolLine in accInterval.reads && rolLine in accInterval.writes)
        val valInterval =
            fn.intervals.getValue(
                dev.secondsun.sfxoptimizer.IntervalKey
                    .LabelKey("val"),
            )
        val sbkLine = source.lines().indexOfFirst { it.trim() == "sbk" }
        assertTrue(sbkLine in valInterval.reads)
    }

    @Test
    fun `cfg liveness allocates variable in dead gap between macro clobbers and later overwrites`() {
        val source =
            """
            .struct dummy_vec
                xPos .word
                yPos .word
            .endstruct

            .macro clobber_all_regs
                ibt r1, #0
                ibt r2, #0
                ibt r3, #0
                ibt r4, #0
                ibt r5, #0
                ibt r6, #0
                ibt r7, #0
                ibt r8, #0
                ibt r9, #0
                ibt r11, #0
                ibt r12, #0
                ibt r13, #0
                jmp r11
                nop
            .endmacro

            clobber_all_regs

            GSU_Code:
                register idx_val
                ibt r7, #4
                to idx_val
                ldw (r7)
                from idx_val
                sub #1
                bne @done
                nop
                ibt r1, #1
                ibt r2, #2
                ibt r3, #3
                ibt r4, #4
                ibt r5, #5
                ibt r6, #6
                ibt r7, #7
                ibt r8, #8
                ibt r9, #9
                ibt r11, #11
                ibt r12, #12
                ibt r13, #13
            @done:
                stop
            """.trimIndent()

        val result = SfxCompiler().compileSource(source)
        assertTrue(result.warnings.isEmpty(), "Expected zero unresolved macro warnings on .struct fields: ${result.warnings}")
        assertTrue("idx_val" in result.mainAllocations, "Expected idx_val to be allocated in dead gap")
    }

    @Test
    fun `test sm and lm direct memory operands are not replaced with same-named register alias`() {
        val source =
            """
            .segment "GSURAM"
            PRODUCED:
                .res 2
            .segment "GSUCODE"
            register produced
            lm produced, (PRODUCED)
            inc produced
            sm (PRODUCED), produced
            stop
            """.trimIndent()

        val compiled = SfxCompiler(enableInlining = false, enablePeephole = false).compileSource(source)
        val reg = compiled.mainAllocations["produced"]
        assertNotNull(reg)
        val r = reg.name.lowercase()
        assertTrue(compiled.loweredSource.contains("lm $r, (PRODUCED)"), "Expected lm to preserve (PRODUCED):\n${compiled.loweredSource}")
        assertTrue(compiled.loweredSource.contains("sm (PRODUCED), $r"), "Expected sm to preserve (PRODUCED):\n${compiled.loweredSource}")
    }

    @Test
    fun `test spilled return variable is assigned returnReg and reloaded before return`() {
        val source =
            """
            function helper x : y
                move y, x
                return y
            endfunction

            function spill_return arg : ret_val
                register a, b, c, d, e, f, g, h, i, j, k, l
                iwt ret_val, #7
                iwt a, #1
                iwt b, #2
                iwt c, #3
                iwt d, #4
                iwt e, #5
                iwt f, #6
                iwt g, #8
                iwt h, #9
                iwt i, #10
                iwt j, #11
                iwt k, #12
                iwt l, #13
                call helper arg : arg
                with ret_val
                add a
                with ret_val
                add b
                with ret_val
                add c
                with ret_val
                add d
                with ret_val
                add e
                with ret_val
                add f
                with ret_val
                add g
                with ret_val
                add h
                with ret_val
                add i
                with ret_val
                add j
                with ret_val
                add k
                with ret_val
                add l
                return ret_val
            endfunction

            register in_val, out_val
            iwt in_val, #0
            call spill_return in_val : out_val
            stop
            """.trimIndent()

        val compiled = SfxCompiler(enableInlining = false, enablePeephole = false).compileSource(source)
        val fnInfo = compiled.functionInfos["spill_return"]
        assertNotNull(fnInfo)
        assertTrue(compiled.stats.spilledVariableCount > 0, "Expected at least one spilled variable in spill_return")
        assertNotNull(fnInfo.returnReg, "Expected non-null returnReg even when return variable is spilled")

        val retReg = fnInfo.returnReg!!.name.lowercase()
        val lines = compiled.loweredSource.lines().map { it.trim() }
        val retIdx = lines.indexOfLast { it == "return" }
        assertTrue(retIdx > 0, "Expected return instruction in lowered source")
        val beforeReturn = lines.subList(maxOf(0, retIdx - 12), retIdx).joinToString("\n")
        assertTrue(
            beforeReturn.contains("ldw ($retReg)") || beforeReturn.contains("move $retReg,"),
            "Expected spilled return value to be reloaded into $retReg before return:\n$beforeReturn",
        )
    }
}
