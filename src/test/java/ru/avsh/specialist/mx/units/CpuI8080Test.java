package ru.avsh.specialist.mx.units;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static ru.avsh.specialist.mx.cpm.TestHelper.loadAndExecuteCpmProg;

/**
 * Для полной проверки работоспособности и соответствия всех недокументированных флагов
 * оригинальной архитектуре используют классические утилиты для ОС CP/M (их также можно
 * запускать на тестовых стендах без ОС):
 * • 8080exm.com (8080 Instruction Set Exerciser): Самый строгий тест, проверяющий все
 * комбинации инструкций и флагов по контрольным суммам (CRC) эталонного Intel 8080.
 * • tst8080.com и cputest.com: Базовые диагностические тесты, проверяющие корректность
 * работы АЛУ, регистров, стека и условных переходов.
 */
class CpuI8080Test {
    @Test
    void test_8080pre() {
        final String text = loadAndExecuteCpmProg(false, "8080pre.com", Duration.ofMinutes(1));
        assertEquals("8080 Preliminary tests complete", text);
    }

    @Test
    void test_8080() {
        final String text = loadAndExecuteCpmProg(false, "8080.com", Duration.ofMinutes(1));
        assertEquals("""
                        MICROCOSM ASSOCIATES 8080/8085 CPU DIAGNOSTIC VERSION 1.0  (C) 1980
                        
                        CPU IS OPERATIONAL""",
                text);
    }

    @Test
    void test_tst8080() {
        final String text = loadAndExecuteCpmProg(false, "tst8080.com", Duration.ofMinutes(1));
        assertEquals("""
                        MICROCOSM ASSOCIATES 8080/8085 CPU DIAGNOSTIC
                         VERSION 1.0  (C) 1980
                        
                         CPU IS OPERATIONAL""",
                text);
    }

    @Test
    void test_cputest() {
        final String text = loadAndExecuteCpmProg(false, "cputest.com", Duration.ofMinutes(1));
        assertEquals("""
                        \u0000\u0000\u0000\u0000\u0000\u0000
                        DIAGNOSTICS II V1.2 - CPU TEST
                        COPYRIGHT (C) 1981 - SUPERSOFT ASSOCIATES
                        
                        ABCDEFGHIJKLMNOPQRSTUVWXYZ
                        CPU IS 8080/8085
                        BEGIN TIMING TEST
                        \u0007\u0007END TIMING TEST
                        CPU TESTS OK
                        """,
                text);
    }

    // Самый точный, но очень тяжелый и долгий тест (1.5-2 минуты, на реальном I8080 2МГц около 3 часов 20 минут)
    @Test
    void test_8080exm() {
        final String text = loadAndExecuteCpmProg(false, "8080exm.com", Duration.ofMinutes(15));
        assertEquals("""
                        8080 instruction exerciser
                        dad <b,d,h,sp>................  PASS! crc is:14474ba6
                        aluop nn......................  PASS! crc is:9e922f9e
                        aluop <b,c,d,e,h,l,m,a>.......  PASS! crc is:cf762c86
                        <daa,cma,stc,cmc>.............  PASS! crc is:bb3f030c
                        <inr,dcr> a...................  PASS! crc is:adb6460e
                        <inr,dcr> b...................  PASS! crc is:83ed1345
                        <inx,dcx> b...................  PASS! crc is:f79287cd
                        <inr,dcr> c...................  PASS! crc is:e5f6721b
                        <inr,dcr> d...................  PASS! crc is:15b5579a
                        <inx,dcx> d...................  PASS! crc is:7f4e2501
                        <inr,dcr> e...................  PASS! crc is:cf2ab396
                        <inr,dcr> h...................  PASS! crc is:12b2952c
                        <inx,dcx> h...................  PASS! crc is:9f2b23c0
                        <inr,dcr> l...................  PASS! crc is:ff57d356
                        <inr,dcr> m...................  PASS! crc is:92e963bd
                        <inx,dcx> sp..................  PASS! crc is:d5702fab
                        lhld nnnn.....................  PASS! crc is:a9c3d5cb
                        shld nnnn.....................  PASS! crc is:e8864f26
                        lxi <b,d,h,sp>,nnnn...........  PASS! crc is:fcf46e12
                        ldax <b,d>....................  PASS! crc is:2b821d5f
                        mvi <b,c,d,e,h,l,m,a>,nn......  PASS! crc is:eaa72044
                        mov <bcdehla>,<bcdehla>.......  PASS! crc is:10b58cee
                        sta nnnn / lda nnnn...........  PASS! crc is:ed57af72
                        <rlc,rrc,ral,rar>.............  PASS! crc is:e0d89235
                        stax <b,d>....................  PASS! crc is:2b0471e9
                        Tests complete""",
                text);
    }

    // Вариант 8080exm.com, но без вывода контрольных сумм
    @Disabled
    @Test
    void test_8080exer() {
        final String text = loadAndExecuteCpmProg(false, "8080exer.com", Duration.ofMinutes(15));
        assertEquals("""
                        8080 instruction exerciser
                        dad <b,d,h,sp>................  OK
                        aluop nn......................  OK
                        aluop <b,c,d,e,h,l,m,a>.......  OK
                        <daa,cma,stc,cmc>.............  OK
                        <inr,dcr> a...................  OK
                        <inr,dcr> b...................  OK
                        <inx,dcx> b...................  OK
                        <inr,dcr> c...................  OK
                        <inr,dcr> d...................  OK
                        <inx,dcx> d...................  OK
                        <inr,dcr> e...................  OK
                        <inr,dcr> h...................  OK
                        <inx,dcx> h...................  OK
                        <inr,dcr> l...................  OK
                        <inr,dcr> m...................  OK
                        <inx,dcx> sp..................  OK
                        lhld nnnn.....................  OK
                        shld nnnn.....................  OK
                        lxi <b,d,h,sp>,nnnn...........  OK
                        ldax <b,d>....................  OK
                        mvi <b,c,d,e,h,l,m,a>,nn......  OK
                        mov <bcdehla>,<bcdehla>.......  OK
                        sta nnnn / lda nnnn...........  OK
                        <rlc,rrc,ral,rar>.............  OK
                        stax <b,d>....................  OK
                        Tests complete""",
                text);
    }

    // Вариант 8080exm.com, но без вывода контрольных сумм и с заголовком KR580VM80A CPU
    @Disabled
    @Test
    void test_8080ex1() {
        final String text = loadAndExecuteCpmProg(false, "8080ex1.com", Duration.ofMinutes(15));
        assertEquals("""
                        8080 instruction exerciser (KR580VM80A CPU)
                        dad <b,d,h,sp>................  OK
                        aluop nn......................  OK
                        aluop <b,c,d,e,h,l,m,a>.......  OK
                        <daa,cma,stc,cmc>.............  OK
                        <inr,dcr> a...................  OK
                        <inr,dcr> b...................  OK
                        <inx,dcx> b...................  OK
                        <inr,dcr> c...................  OK
                        <inr,dcr> d...................  OK
                        <inx,dcx> d...................  OK
                        <inr,dcr> e...................  OK
                        <inr,dcr> h...................  OK
                        <inx,dcx> h...................  OK
                        <inr,dcr> l...................  OK
                        <inr,dcr> m...................  OK
                        <inx,dcx> sp..................  OK
                        lhld nnnn.....................  OK
                        shld nnnn.....................  OK
                        lxi <b,d,h,sp>,nnnn...........  OK
                        ldax <b,d>....................  OK
                        mvi <b,c,d,e,h,l,m,a>,nn......  OK
                        mov <bcdehla>,<bcdehla>.......  OK
                        sta nnnn / lda nnnn...........  OK
                        <rlc,rrc,ral,rar>.............  OK
                        stax <b,d>....................  OK
                        Tests complete""",
                text);
    }
}