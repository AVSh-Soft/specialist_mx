package ru.avsh.specialist.mx.units;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static ru.avsh.specialist.mx.cpm.TestHelper.loadAndExecuteCpmProg;

/**
 * zexdoc и zexall — «Z80 instruction exerciser» Фрэнка Крингла: прогоняют десятки тысяч
 * комбинаций операндов через каждую команду и сверяют CRC состояния с эталонным Zilog Z80.
 * <p>
 * zexdoc сверяет только документированные флаги, zexall — ещё и недокументированные F5/F3,
 * поэтому zexall строже. Обе программы выводят одинаковый список групп, отличаются только
 * проверяемые биты, так что ожидаемый текст у них общий.
 */
class CpuZ80Test {
    /**
     * Тайм-аут прогона zexdoc/zexall. На реальном Z80 время измеряется часами,
     * поэтому запас взят с большим избытком относительно текущих ~12 минут.
     */
    private static final Duration Z80_EXERCISER_TIMEOUT = Duration.ofMinutes(40);
    /**
     * Эталонный вывод zexdoc/zexall: заголовок, имя каждой группы с точками,
     * строка {@code "  OK"} в той же строке и финальная строка {@code "Tests complete"}.
     * <p>
     * Перевод строки после {@code "Tests complete"} программой не печатается,
     * поэтому в эталоне его тоже нет.
     */
    private static final String Z80_EXERCISER_RESULT =
            """
                    Z80 instruction exerciser
                    <adc,sbc> hl,<bc,de,hl,sp>....  OK
                    add hl,<bc,de,hl,sp>..........  OK
                    add ix,<bc,de,ix,sp>..........  OK
                    add iy,<bc,de,iy,sp>..........  OK
                    aluop a,nn....................  OK
                    aluop a,<b,c,d,e,h,l,(hl),a>..  OK
                    aluop a,<ixh,ixl,iyh,iyl>.....  OK
                    aluop a,(<ix,iy>+1)...........  OK
                    bit n,(<ix,iy>+1).............  OK
                    bit n,<b,c,d,e,h,l,(hl),a>....  OK
                    cpd<r>........................  OK
                    cpi<r>........................  OK
                    <daa,cpl,scf,ccf>.............  OK
                    <inc,dec> a...................  OK
                    <inc,dec> b...................  OK
                    <inc,dec> bc..................  OK
                    <inc,dec> c...................  OK
                    <inc,dec> d...................  OK
                    <inc,dec> de..................  OK
                    <inc,dec> e...................  OK
                    <inc,dec> h...................  OK
                    <inc,dec> hl..................  OK
                    <inc,dec> ix..................  OK
                    <inc,dec> iy..................  OK
                    <inc,dec> l...................  OK
                    <inc,dec> (hl)................  OK
                    <inc,dec> sp..................  OK
                    <inc,dec> (<ix,iy>+1).........  OK
                    <inc,dec> ixh.................  OK
                    <inc,dec> ixl.................  OK
                    <inc,dec> iyh.................  OK
                    <inc,dec> iyl.................  OK
                    ld <bc,de>,(nnnn).............  OK
                    ld hl,(nnnn)..................  OK
                    ld sp,(nnnn)..................  OK
                    ld <ix,iy>,(nnnn).............  OK
                    ld (nnnn),<bc,de>.............  OK
                    ld (nnnn),hl..................  OK
                    ld (nnnn),sp..................  OK
                    ld (nnnn),<ix,iy>.............  OK
                    ld <bc,de,hl,sp>,nnnn.........  OK
                    ld <ix,iy>,nnnn...............  OK
                    ld a,<(bc),(de)>..............  OK
                    ld <b,c,d,e,h,l,(hl),a>,nn....  OK
                    ld (<ix,iy>+1),nn.............  OK
                    ld <b,c,d,e>,(<ix,iy>+1)......  OK
                    ld <h,l>,(<ix,iy>+1)..........  OK
                    ld a,(<ix,iy>+1)..............  OK
                    ld <ixh,ixl,iyh,iyl>,nn.......  OK
                    ld <bcdehla>,<bcdehla>........  OK
                    ld <bcdexya>,<bcdexya>........  OK
                    ld a,(nnnn) / ld (nnnn),a.....  OK
                    ldd<r> (1)....................  OK
                    ldd<r> (2)....................  OK
                    ldi<r> (1)....................  OK
                    ldi<r> (2)....................  OK
                    neg...........................  OK
                    <rrd,rld>.....................  OK
                    <rlca,rrca,rla,rra>...........  OK
                    shf/rot (<ix,iy>+1)...........  OK
                    shf/rot <b,c,d,e,h,l,(hl),a>..  OK
                    <set,res> n,<bcdehl(hl)a>.....  OK
                    <set,res> n,(<ix,iy>+1).......  OK
                    ld (<ix,iy>+1),<b,c,d,e>......  OK
                    ld (<ix,iy>+1),<h,l>..........  OK
                    ld (<ix,iy>+1),a..............  OK
                    ld (<bc,de>),a................  OK
                    Tests complete""";

    @Test
    void test_z80type() {
        final String text = loadAndExecuteCpmProg(true, "z80type.com", Duration.ofMinutes(1), "/D");
        assertEquals("""
                        Z80 Processor Type Detection (C) 2024 Sergey Kiselev
                        Raw results:       Z180: 00 CMOS: FE U880: 00 XF/YF: FF
                        XF/YF flags test:  C000C000
                        Detected CPU type: Zilog Z80, Zilog Z08400 or similar NMOS CPU
                                           Mostek MK3880N, SGS/ST Z8400, Sharp LH0080A, KR1858VM1
                        """,
                text);
    }

    // Тяжелый и долгий тест: около 12 минут на текущей реализации CpuZ80
    @Test
    void test_zexdoc() {
        final String text = loadAndExecuteCpmProg(true, "zexdoc.com", Z80_EXERCISER_TIMEOUT);
        assertEquals(Z80_EXERCISER_RESULT, text);
    }

    // Тяжелый и долгий тест: около 12 минут на текущей реализации CpuZ80
    @Test
    void test_zexall() {
        final String text = loadAndExecuteCpmProg(true, "zexall.com", Z80_EXERCISER_TIMEOUT);
        assertEquals(Z80_EXERCISER_RESULT, text);
    }
}
